package channels;

import com.google.gson.JsonParser;
import it.auties.whatsapp.model.info.ChatMessageInfo;
import models.MessageAttachment;
import models.WhatsAppBinding;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.AttachmentService;
import services.EventLogger;
import utils.Filenames;
import utils.HttpFactories;
import utils.HttpKeys;
import utils.SsrfGuard;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Downloads inbound WhatsApp media into the agent's staging dir, returning
 * {@link AttachmentService.Input}s the runner finalizes — the same shape Slack /
 * Telegram inbound produce, so the downstream agent path is unchanged.
 *
 * <p>One class, branched only at the byte-fetch step: the Cloud-API path does the
 * Graph media two-step ({@code GET /{mediaId}} → CDN URL → bytes, SSRF-guarded)
 * and the WhatsApp-Web path pulls bytes from the live Cobalt session. Each
 * transport fills its own private method (disjoint hunks → conflict-free merge of
 * the two tracks); the shared {@link #downloadAll} dispatch + the
 * {@link AttachmentService.Input} contract live here so nothing transport-specific
 * escapes.
 */
public final class WhatsAppMediaDownloader {

    private WhatsAppMediaDownloader() {}

    /** Per-message inbound media cap, matching Slack. */
    static final int MAX_INBOUND_FILES = 8;

    /** Cloud-API media size cap: 20 MiB (single-sourced by {@link StagedDownload#MAX_FILE_BYTES}). */
    static final long MAX_FILE_BYTES = StagedDownload.MAX_FILE_BYTES;

    private static final String API_BASE = "https://graph.facebook.com/v21.0/";
    private static final Duration META_TIMEOUT = Duration.ofSeconds(15);
    private static final String LOG_CATEGORY = "channel";
    private static final String CHANNEL_WHATSAPP = "whatsapp";

    /** WhatsApp media CDN hosts — the {@code /{mediaId}} lookup returns a URL that must match these
     *  or {@link #CDN_HOSTS} before we attach the token or stream bytes. */
    private static final List<String> CDN_HOST_SUFFIXES =
            List.of(".fbcdn.net", ".whatsapp.net", ".cdn.whatsapp.net");

    /** Matched whole: the Graph lookup returns Meta's media download host, and fbsbx.com's other hosts serve
     *  user-uploaded files, which must never receive the access token. */
    private static final Set<String> CDN_HOSTS = Set.of("lookaside.fbsbx.com");

    /**
     * SSRF-hardened client for the second-step CDN byte fetch — the shared recipe from
     * {@link StagedDownload#newSsrfClient()} ({@link SsrfGuard#SAFE_DNS} + redirects
     * disabled so a 302 can't bounce past the CDN host allowlist). Package-private
     * non-final so tests can swap a socket-free interceptor client.
     */
    static OkHttpClient DOWNLOAD_CLIENT = StagedDownload.newSsrfClient();

    /** Visible for testing: assert the download client carries the SSRF DNS gate. */
    public static OkHttpClient downloadClient() {
        return DOWNLOAD_CLIENT;
    }

    /**
     * What {@link #downloadAll} staged, and how many of the message's media parts it did not: each part yields at
     * most one staged input, so the rest failed, were refused or lay past {@link #MAX_INBOUND_FILES}. {@code tooLarge}
     * counts the missed parts refused for being over {@link #MAX_FILE_BYTES}, which sending again cannot cure.
     */
    public record Downloads(List<AttachmentService.Input> staged, int missed, int tooLarge) {
        static final Downloads NONE = new Downloads(List.of(), 0, 0);
    }

    /** What became of one media part. */
    private sealed interface Part permits Staged, TooLarge, Failed {}

    private record Staged(AttachmentService.Input input) implements Part {}

    private record TooLarge() implements Part {}

    private record Failed() implements Part {}

    private static final Part TOO_LARGE = new TooLarge();
    private static final Part FAILED = new Failed();

    /** Parts collected for {@link Downloads}. */
    private static final class Tally {
        private final List<AttachmentService.Input> staged = new ArrayList<>();
        private int tooLarge;

        void add(Part part) {
            switch (part) {
                case Staged(var input) -> staged.add(input);
                case TooLarge _ -> tooLarge++;
                case Failed _ -> { }
            }
        }

        Downloads of(int parts) {
            return new Downloads(List.copyOf(staged), parts - staged.size(), tooLarge);
        }
    }

    /** Stage every media part on {@code msg} for {@code binding}'s transport. */
    public static Downloads downloadAll(WhatsAppBinding binding, WhatsAppInboundMessage msg, String agentName) {
        return downloadAll(binding, msg, agentName, API_BASE);
    }

    /** {@link #downloadAll(WhatsAppBinding, WhatsAppInboundMessage, String)} against another Graph API base: the
     *  test seam, as {@link #downloadOne(String, WhatsAppInboundMessage.PendingMedia, String, String)} is. */
    public static Downloads downloadAll(
            WhatsAppBinding binding, WhatsAppInboundMessage msg, String agentName, String apiBase) {
        var parts = msg.media();
        if (parts == null || parts.isEmpty()) {
            return Downloads.NONE;
        }
        var tally = new Tally();
        switch (binding.transport) {
            case CLOUD_API -> downloadCloudApi(binding, msg, agentName, apiBase, tally);
            case WHATSAPP_WEB -> downloadCobalt(binding, msg, agentName, tally);
        }
        return tally.of(parts.size());
    }

    /**
     * Cloud-API Graph media download (JCLAW-446). For each pending media part (up
     * to {@link #MAX_INBOUND_FILES}) it runs the Graph two-step:
     * {@code GET /v21.0/{mediaId}} (Bearer) → {@code {"url": <cdn>}} →
     * {@code GET <cdn>} (Bearer) → bytes, staging into the agent's
     * {@code attachments/staging} dir so {@link AttachmentService#finalizeAttachment}
     * can finalize + re-sniff. The CDN host is SSRF-gated and allowlisted to Meta's media hosts,
     * with a {@link #MAX_FILE_BYTES} cap. A failed part is
     * logged and skipped (the message still delivers with whatever parts succeeded).
     */
    private static void downloadCloudApi(
            WhatsAppBinding binding, WhatsAppInboundMessage msg, String agentName, String apiBase, Tally tally) {
        var token = binding.accessToken;
        if (token == null || token.isBlank()) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "Cloud-API media download skipped: binding has no access token");
            return;
        }
        int count = 0;
        for (var pending : msg.media()) {
            if (count++ >= MAX_INBOUND_FILES) break;
            tally.add(cloudPart(token, pending, agentName, apiBase));
        }
    }

    /**
     * Download a single Cloud-API media part via the Graph two-step. Returns the
     * staged {@link AttachmentService.Input}, or {@code null} on any failure (the
     * caller skips it). Public (with the {@code apiBase} param) as the test seam —
     * jclaw tests live in the default package and can't see package-private methods.
     */
    public static AttachmentService.@Nullable Input downloadOne(String token,
                                                      WhatsAppInboundMessage.PendingMedia pending,
                                                      String agentName, String apiBase) {
        return cloudPart(token, pending, agentName, apiBase) instanceof Staged(var input) ? input : null;
    }

    private static Part cloudPart(String token, WhatsAppInboundMessage.PendingMedia pending, String agentName,
                                  String apiBase) {
        var mediaId = pending.mediaId();
        if (mediaId == null || mediaId.isBlank()) return FAILED;

        var cdnUrl = resolveCdnUrl(token, mediaId, apiBase, agentName);
        if (cdnUrl == null) return FAILED;

        var uuid = UUID.randomUUID().toString();
        var extension = Filenames.extensionOf(pending.filename());
        var leaf = uuid + extension;

        var stagingDir = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
        try {
            Files.createDirectories(stagingDir);
        } catch (IOException e) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "Cloud-API media staging dir failed: " + e.getMessage());
            return FAILED;
        }
        Path stagedPath = WorkspacePathGuard.acquireContained(stagingDir, leaf);
        var streamed = streamCdnToStaging(cdnUrl, token, stagedPath, agentName);
        if (streamed != null) {
            StagedDownload.bestEffortDelete(stagedPath);
            return streamed;
        }

        var mime = pending.mimeType() != null && !pending.mimeType().isBlank()
                ? stripParams(pending.mimeType()) : HttpKeys.APPLICATION_OCTET_STREAM;
        var kind = MessageAttachment.kindForMime(mime);
        var originalFilename = pending.filename() != null && !pending.filename().isBlank()
                ? pending.filename() : "whatsapp-" + mediaId + extension;
        long size;
        try {
            size = Files.size(stagedPath);
        } catch (IOException _) {
            size = 0L;
        }
        return new Staged(new AttachmentService.Input(uuid, originalFilename, mime, size, kind));
    }

    /**
     * Step 1: {@code GET /v21.0/{mediaId}} (Bearer) → the temporary CDN URL. Uses
     * the general (non-SSRF) client because the Graph host is a fixed, trusted
     * operator endpoint. Returns null on any error.
     */
    private static @Nullable String resolveCdnUrl(String token, String mediaId, String apiBase, String agentName) {
        try {
            var url = WhatsAppGraphIds.nodeUrl(apiBase, mediaId);
            if (url == null) {
                EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                        "Cloud-API media: refusing a media id that is not all digits");
                return null;
            }
            var req = new Request.Builder()
                    .url(url.build())
                    .header(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + token)
                    .get()
                    .build();
            var call = HttpFactories.general().newCall(req);
            call.timeout().timeout(META_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            try (var resp = call.execute()) {
                var body = resp.body().string();
                if (resp.code() != 200) {
                    EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                            "Cloud-API media lookup HTTP " + resp.code());
                    return null;
                }
                var json = JsonParser.parseString(body).getAsJsonObject();
                if (!json.has("url") || json.get("url").isJsonNull()) {
                    return null;
                }
                var cdn = json.get("url").getAsString();
                return (cdn == null || cdn.isBlank()) ? null : cdn;
            }
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "Cloud-API media lookup failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * Step 2: {@code GET <cdnUrl>} (Bearer) → bytes into {@code stagedPath} via
     * {@link StagedDownload}. Scheme + CDN-host allowlist are validated before the
     * request is built (the SSRF DNS gate on {@link #DOWNLOAD_CLIENT} covers hostname
     * resolution); the byte transfer, {@link #MAX_FILE_BYTES} cap, and cleanup are
     * owned by {@link StagedDownload#fetch}. Returns null on success, else why the part was missed.
     */
    private static @Nullable Part streamCdnToStaging(String cdnUrl, String token,
                                                     Path stagedPath, String agentName) {
        final URI uri;
        try {
            uri = URI.create(cdnUrl);
            SsrfGuard.assertSafeScheme(uri);
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "Cloud-API media download failed: " + e.getMessage());
            return FAILED;
        }
        if (!isCdnHost(uri.getHost())) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "Cloud-API media: refusing non-CDN host " + uri.getHost());
            return FAILED;
        }
        var req = new Request.Builder()
                .url(cdnUrl)
                .header(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + token)
                .get()
                .build();
        return switch (StagedDownload.fetch(DOWNLOAD_CLIENT, req, stagedPath)) {
            case StagedDownload.Ok _ -> null;
            case StagedDownload.TooBig _ -> {
                EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                        "Cloud-API media exceeds 20 MiB cap; dropped");
                yield TOO_LARGE;
            }
            case StagedDownload.Redirect(int code, _) -> {
                EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                        "Cloud-API media download HTTP " + code);
                yield FAILED;
            }
            case StagedDownload.HttpError(int code) -> {
                EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                        "Cloud-API media download HTTP " + code);
                yield FAILED;
            }
            case StagedDownload.Failed(String message) -> {
                EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                        "Cloud-API media download failed: " + message);
                yield FAILED;
            }
        };
    }

    /** True when {@code host} is Meta's media download host or resolves under one of WhatsApp's media CDN
     *  suffixes. Public for the default-package test seam. */
    public static boolean isCdnHost(String host) {
        if (host == null) return false;
        var h = host.toLowerCase(Locale.ROOT);
        if (CDN_HOSTS.contains(h)) return true;
        for (var suffix : CDN_HOST_SUFFIXES) {
            if (h.endsWith(suffix)) return true;
        }
        return false;
    }

    private static String stripParams(String contentType) {
        int semi = contentType.indexOf(';');
        return (semi >= 0 ? contentType.substring(0, semi) : contentType).trim();
    }

    /** Bound on a single {@code downloadMedia} call before giving up on a part. */
    private static final long DOWNLOAD_TIMEOUT_SECONDS = 90;

    /** Minimal MIME→extension fallback for staging leaves when the media carries
     *  no filename (images/audio/video/stickers). Cosmetic only — the final MIME
     *  and kind are re-sniffed from disk by {@link AttachmentService#finalizeAttachment}. */
    private static final Map<String, String> MIME_EXT = Map.of(
            "image/jpeg", ".jpg",
            "image/png", ".png",
            "image/webp", ".webp",
            "video/mp4", ".mp4",
            "audio/ogg", ".ogg",
            "audio/mpeg", ".mp3",
            "application/pdf", ".pdf");

    /**
     * WhatsApp-Web (Cobalt) media download (JCLAW-450). Each {@code PendingMedia}'s
     * {@code mediaId} is the inbound message id; the live
     * {@link WhatsAppCobaltSession} (resolved by binding id from the runner) holds
     * the matching {@link ChatMessageInfo}, which Cobalt's
     * {@code Whatsapp.downloadMedia} decrypts to bytes. Bytes are staged under the
     * agent's {@code attachments/staging/<uuid>} leaf — the exact same shape the
     * Cloud-API and Telegram paths produce — so the downstream multimodal assembly
     * path is unchanged. Oversized or failed parts are skipped (logged), never
     * thrown.
     */
    private static void downloadCobalt(
            WhatsAppBinding binding, WhatsAppInboundMessage msg, String agentName, Tally tally) {
        var session = WhatsAppCobaltRunner.session(binding.id);
        if (session == null || session.whatsapp() == null) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "No live WhatsApp-Web session for binding %s; skipping media".formatted(binding.id));
            return;
        }

        var parts = msg.media();
        int limit = Math.min(parts.size(), MAX_INBOUND_FILES);
        for (int i = 0; i < limit; i++) {
            tally.add(cobaltPart(session, parts.get(i), agentName));
        }
    }

    /** Download and stage one media part. */
    private static Part cobaltPart(
            WhatsAppCobaltSession session, WhatsAppInboundMessage.PendingMedia part, String agentName) {
        var info = session.recentMessage(part.mediaId());
        if (info == null) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "Inbound media message %s no longer cached; skipping".formatted(part.mediaId()));
            return FAILED;
        }
        // Read the session once: downloadCobalt checked it, but disconnect() nulls this volatile
        // field, so an unlink racing an inbound media message would NPE here (JCLAW-1161).
        var whatsapp = session.whatsapp();
        if (whatsapp == null) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "WhatsApp-Web session closed mid-download for %s; skipping".formatted(part.mediaId()));
            return FAILED;
        }
        byte[] bytes;
        try {
            bytes = whatsapp.downloadMedia(info).get(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return FAILED;
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "WhatsApp-Web media download failed for %s: %s".formatted(part.mediaId(), e.getMessage()));
            return FAILED;
        }
        if (bytes == null || bytes.length == 0) return FAILED;
        if (bytes.length > MAX_FILE_BYTES) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "WhatsApp-Web media %s exceeds %d bytes; skipping".formatted(part.mediaId(), MAX_FILE_BYTES));
            return TOO_LARGE;
        }
        var input = stage(bytes, part, agentName);
        return input != null ? new Staged(input) : FAILED;
    }

    /** Write the decrypted bytes into the agent's staging dir under a fresh UUID
     *  leaf and return the {@link AttachmentService.Input} the runner finalizes. */
    private static AttachmentService.@Nullable Input stage(
            byte[] bytes, WhatsAppInboundMessage.PendingMedia part, String agentName) {
        var uuid = UUID.randomUUID().toString();
        var extension = extensionFor(part);
        var leaf = uuid + extension;
        var stagingDir = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
        try {
            Files.createDirectories(stagingDir);
            Path stagedPath = WorkspacePathGuard.acquireContained(stagingDir, leaf);
            Files.write(stagedPath, bytes);
        } catch (IOException e) {
            EventLogger.warn(LOG_CATEGORY, agentName, CHANNEL_WHATSAPP,
                    "Failed to stage WhatsApp-Web media %s: %s".formatted(part.mediaId(), e.getMessage()));
            return null;
        }
        var originalFilename = part.filename() != null && !part.filename().isBlank()
                ? part.filename() : "whatsapp-" + uuid + extension;
        return new AttachmentService.Input(
                uuid, originalFilename, part.mimeType(), bytes.length, kindFor(part.mimeType()));
    }

    /** Best-effort staging extension: from the declared filename, else the MIME
     *  fallback table, else empty (finalize re-sniffs regardless). */
    private static String extensionFor(WhatsAppInboundMessage.PendingMedia part) {
        var fromName = Filenames.extensionOf(part.filename());
        if (!fromName.isEmpty()) return fromName;
        var mime = part.mimeType();
        return mime != null ? MIME_EXT.getOrDefault(mime.toLowerCase(Locale.ROOT), "") : "";
    }

    private static String kindFor(@Nullable String mime) {
        return MessageAttachment.kindForMime(mime);
    }
}
