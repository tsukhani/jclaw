package channels;

import models.MessageAttachment;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.AttachmentService;
import utils.Filenames;
import utils.HttpKeys;
import utils.SsrfGuard;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;

/**
 * Downloads inbound Slack files (JCLAW-344) authenticating with the agent's
 * binding bot token. Unlike Telegram's two-step Bot API flow, Slack's
 * {@code url_private_download} is the direct byte URL; we GET it with an
 * {@code Authorization: Bearer <botToken>} header. The result lands in the
 * agent's {@code attachments/staging/} dir under a fresh UUID leaf so the
 * existing {@link AttachmentService#finalizeAttachment} pipeline can move it
 * into the conversation directory and re-sniff the MIME — no Slack-specific data
 * leaks into the runner (the returned {@link AttachmentService.Input} is the same
 * shape the web upload path produces).
 *
 * <p>Security: the download URL arrives inside the (HMAC-verified) event payload,
 * so defense-in-depth gates it through {@link SsrfGuard#assertSafeScheme(URI)} +
 * the {@link SsrfGuard#SAFE_DNS} resolver AND an allowlist of Slack's file hosts,
 * checked on the parsed {@link HttpUrl} that is then sent, before the bot token is
 * attached or any byte is read. Redirects are followed manually (one hop) so a 302
 * can't bounce past those gates; the {@code Authorization} header is dropped on a
 * cross-origin hop (Slack CDN URLs are pre-signed, so the token is both unnecessary
 * and a leak risk there).
 *
 * <p>Size cap: 20 MiB, matching {@link TelegramFileDownloader#MAX_FILE_BYTES}.
 */
public final class SlackFileDownloader {

    private SlackFileDownloader() {}

    /** Cap inbound Slack downloads at 20 MiB (single-sourced by
     *  {@link StagedDownload#MAX_FILE_BYTES}). */
    public static final long MAX_FILE_BYTES = StagedDownload.MAX_FILE_BYTES;

    private static final String AUDIO_SUBTYPE = "slack_audio";
    private static final String VIDEO_PREFIX = "video/";

    /** The host {@code url_private_download} names. Only file hosts are admitted: {@code slack.com}
     *  serves the Web API, where a bearer attached on a host check alone is a confused deputy. */
    private static final String FILE_HOST = "files.slack.com";

    /** Slack's file CDN, the other host a download may start on or redirect to. */
    private static final String CDN_HOST_SUFFIX = ".slack-edge.com";

    /**
     * SSRF-hardened client — the shared recipe from {@link StagedDownload#newSsrfClient()}
     * ({@link SsrfGuard#SAFE_DNS} + redirect-following disabled so we hop manually past
     * the host allowlist). A test answers a download through
     * {@link SlackChannel#installFileDownloadsForTest} instead.
     */
    private static final OkHttpClient DOWNLOAD_CLIENT = StagedDownload.newSsrfClient();

    /** Visible for testing: assert the download client carries the SSRF DNS gate. */
    public static OkHttpClient downloadClient() {
        return DOWNLOAD_CLIENT;
    }

    public sealed interface Result permits Ok, SizeExceeded, DownloadFailed {}

    public record Ok(AttachmentService.Input input) implements Result {}

    public record SizeExceeded(long actualBytes, long limit) implements Result {}

    public record DownloadFailed(String reason) implements Result {}

    /**
     * Download a Slack file into the agent's staging directory. Returns an
     * {@link AttachmentService.Input} on success that the caller feeds into the
     * runner's multimodal assembly path. Size-limit rejections and network/host
     * errors return distinct result variants so callers can emit an appropriate
     * user-visible reply.
     */
    public static Result download(String botToken, SlackPendingFile file, String agentName) {
        String url = file.urlPrivateDownload();
        if (url == null || url.isBlank()) {
            return new DownloadFailed("missing url_private_download");
        }
        // Early reject from Slack's reported size (the stream is also capped below).
        if (file.sizeBytes() > MAX_FILE_BYTES) {
            return new SizeExceeded(file.sizeBytes(), MAX_FILE_BYTES);
        }

        var uuid = UUID.randomUUID().toString();
        var extension = Filenames.extensionOf(file.name(), url);
        var leaf = uuid + extension;

        Path stagingDir;
        try {
            stagingDir = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
            Files.createDirectories(stagingDir);
        } catch (IOException | SecurityException e) {
            return new DownloadFailed("Failed to create staging dir: " + e.getMessage());
        }
        Path stagedPath = WorkspacePathGuard.acquireContained(stagingDir, leaf);

        var client = SlackChannel.fileDownloads(botToken, DOWNLOAD_CLIENT);
        var fetched = fetchToStaging(client, url, botToken, stagedPath, true, 1);
        if (fetched instanceof FetchFailed(String reason)) {
            StagedDownload.bestEffortDelete(stagedPath);
            return new DownloadFailed(reason);
        }
        if (fetched instanceof FetchSize(long bytes)) {
            StagedDownload.bestEffortDelete(stagedPath);
            return new SizeExceeded(bytes, MAX_FILE_BYTES);
        }
        var ok = (FetchOk) fetched;

        var effectiveMime = effectiveMime(file.subtype(), file.mimeType(), ok.contentType());
        var kind = MessageAttachment.kindForMime(effectiveMime);
        var originalFilename = (file.name() != null && !file.name().isBlank())
                ? file.name()
                : "slack-" + file.id() + extension;
        return new Ok(new AttachmentService.Input(
                uuid, originalFilename, effectiveMime, ok.sizeBytes(), kind));
    }

    /** Sealed result of a single fetch leg (recursed once for a CDN redirect). */
    private sealed interface FetchResult permits FetchOk, FetchFailed, FetchSize {}
    private record FetchOk(@Nullable String contentType, long sizeBytes) implements FetchResult {}
    private record FetchFailed(String reason) implements FetchResult {}
    private record FetchSize(long actualBytes) implements FetchResult {}

    /**
     * GET {@code url} (optionally with the Bearer token) and stream the body into
     * {@code stagedPath} via {@link StagedDownload}. Validates scheme + Slack file host
     * on the parsed URL before that same URL is requested. A 3xx is followed once: the
     * redirect target is re-validated, and the token is dropped on a cross-origin hop.
     * Returns {@link FetchOk} with the response content-type + on-disk size, else a
     * failure / size variant.
     */
    private static FetchResult fetchToStaging(OkHttpClient client, String url, String botToken,
                                              Path stagedPath, boolean withAuth, int redirectsLeft) {
        var parsed = HttpUrl.parse(url);
        if (parsed == null) {
            return new FetchFailed("unsafe url: not an http(s) URL");
        }
        try {
            SsrfGuard.assertSafeScheme(parsed.uri());
        } catch (Exception e) {
            return new FetchFailed("unsafe url: " + e.getMessage());
        }
        if (!isSlackFileHost(parsed.host())) {
            return new FetchFailed("refusing non-file host: " + parsed.host());
        }
        var builder = new Request.Builder().url(parsed).get();
        if (withAuth) {
            builder.header("Authorization", "Bearer " + botToken);
        }
        return switch (StagedDownload.fetch(client, builder.build(), stagedPath)) {
            case StagedDownload.Redirect(_, String loc) ->
                    followRedirect(client, parsed, loc, botToken, stagedPath, withAuth, redirectsLeft);
            case StagedDownload.HttpError(int code) -> new FetchFailed("download HTTP " + code);
            case StagedDownload.Failed(String message) -> new FetchFailed("download: " + message);
            case StagedDownload.TooBig(long size) -> new FetchSize(size);
            case StagedDownload.Ok(String ct, long size) -> {
                // Slack serves an HTML login page (not bytes) when the token lacks
                // files:read or url_private (not _download) was used. Reject it.
                if (ct.toLowerCase(Locale.ROOT).startsWith("text/html")) {
                    StagedDownload.bestEffortDelete(stagedPath);
                    yield new FetchFailed("got HTML (check files:read scope / url_private_download)");
                }
                yield new FetchOk(ct.isBlank() ? null : ct, size);
            }
        };
    }

    /**
     * Follow a single Slack CDN redirect. Re-validates the target through
     * {@link #fetchToStaging} and drops the bot token on a cross-origin hop (another
     * host, scheme or port, e.g. files.slack.com → *.slack-edge.com), where the CDN URL
     * is pre-signed.
     */
    private static FetchResult followRedirect(OkHttpClient client, HttpUrl from, String loc, String botToken,
                                              Path stagedPath, boolean withAuth, int redirectsLeft) {
        if (redirectsLeft <= 0) {
            return new FetchFailed("too many redirects");
        }
        if (loc == null || loc.isBlank()) {
            return new FetchFailed("redirect without Location");
        }
        var to = HttpUrl.parse(loc);
        boolean sameOrigin = to != null
                && to.scheme().equals(from.scheme())
                && to.host().equals(from.host())
                && to.port() == from.port();
        return fetchToStaging(client, loc, botToken, stagedPath, sameOrigin && withAuth, redirectsLeft - 1);
    }

    /**
     * The MIME to record. Prefer the actual response Content-Type (more reliable
     * than Slack's declared metadata), falling back to the file object's declared
     * mimetype. Slack delivers {@code slack_audio} voice clips as {@code video/*}
     * (an mp4 container); remap the prefix to {@code audio/} so the transcription
     * path picks them up.
     */
    static String effectiveMime(String subtype, String declaredMime,
                                @Nullable String fetchedContentType) {
        String mime = (fetchedContentType != null && !fetchedContentType.isBlank())
                ? stripParams(fetchedContentType)
                : declaredMime;
        if (mime == null || mime.isBlank()) {
            mime = HttpKeys.APPLICATION_OCTET_STREAM;
        }
        if (AUDIO_SUBTYPE.equals(subtype) && mime.toLowerCase(Locale.ROOT).startsWith(VIDEO_PREFIX)) {
            mime = "audio/" + mime.substring(VIDEO_PREFIX.length());
        }
        return mime;
    }

    private static String stripParams(String contentType) {
        int semi = contentType.indexOf(';');
        return (semi >= 0 ? contentType.substring(0, semi) : contentType).trim();
    }

    /** {@code host} comes from {@link HttpUrl}, which has already lowercased it. */
    private static boolean isSlackFileHost(String host) {
        return host.equals(FILE_HOST) || host.endsWith(CDN_HOST_SUFFIX);
    }
}
