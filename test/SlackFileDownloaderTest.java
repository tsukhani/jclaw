import channels.SlackChannel;
import channels.SlackFileDownloader;
import channels.SlackPendingFile;
import models.MessageAttachment;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.AgentService;
import services.EventLogger;
import utils.SsrfGuard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Unit tests for {@link SlackFileDownloader} (JCLAW-344). Slack's
 * {@code url_private_download} is a direct byte URL (no getFile indirection), so
 * the download is a single GET with a Bearer token. Each test answers the token's
 * downloads through {@link SlackChannel#installFileDownloadsForTest}, which returns
 * canned responses without a socket — so {@link SsrfGuard#SAFE_DNS} never fires and a
 * non-literal Slack host (e.g. {@code files.slack.com}) makes
 * {@link SsrfGuard#assertSafeScheme} pass.
 * Covers the happy path, the {@code slack_audio} MIME remap, size + host + HTML
 * rejections, and the CDN redirect (auth dropped cross-origin).
 */
class SlackFileDownloaderTest extends TransactionalUnitTest {

    private final List<Request> seen = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        seen.clear();
    }

    @AfterEach
    void teardown() throws Exception {
        SlackChannel.clearForTest("xoxb-t");
    }

    /** Answer {@code xoxb-t}'s downloads with the responder's canned response, recording
     *  each request: no socket, so SAFE_DNS never fires, and a 302 reaches the
     *  downloader's manual hop. */
    private void install(Function<Request, Response> responder) {
        SlackChannel.installFileDownloadsForTest("xoxb-t", req -> {
            seen.add(req);
            return responder.apply(req);
        });
    }

    private static Response ok200(Request req, byte[] body, String contentType) {
        return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(ResponseBody.create(body, MediaType.parse(contentType)))
                .build();
    }

    private static Response redirect(Request req, String location) {
        return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(302).message("Found")
                .header("Location", location)
                .body(ResponseBody.create("".getBytes(), MediaType.parse("text/plain")))
                .build();
    }

    private List<String> urlsSeen() {
        return seen.stream().map(r -> r.url().toString()).toList();
    }

    private static SlackPendingFile file(String url, String name, String mime, long size, String subtype) {
        return new SlackPendingFile("F1", url, name, mime, size, subtype);
    }

    @Test
    void downloadsImageIntoStagingOnHappyPath() throws Exception {
        var agent = AgentService.create("sk-dl-ok", "openrouter", "gpt-4.1");
        var payload = "fake-png-bytes".getBytes();
        install(req -> ok200(req, payload, "image/png"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack.com/files-pri/T1/F1/photo.png", "photo.png", "image/png", payload.length, null),
                agent.name);

        assertTrue(result instanceof SlackFileDownloader.Ok, "happy path → Ok, got: " + result);
        var ok = (SlackFileDownloader.Ok) result;
        assertEquals("photo.png", ok.input().originalFilename());
        assertEquals(MessageAttachment.KIND_IMAGE, ok.input().kind());
        assertEquals("image/png", ok.input().mimeType());
        assertEquals("Bearer xoxb-t", seen.get(0).header("Authorization"),
                "bot token attached on the same-host download");
        var staging = AgentService.acquireWorkspacePath(agent.name, "attachments/staging");
        Path staged = staging.resolve(ok.input().attachmentId() + ".png");
        assertTrue(Files.exists(staged), "bytes must land at staging/UUID.png: " + staged);
        assertArrayEquals(payload, Files.readAllBytes(staged));
    }

    @Test
    void slackAudioVideoMimeRemappedToAudio() throws Exception {
        var agent = AgentService.create("sk-dl-audio", "openrouter", "gpt-4.1");
        var payload = "voice".getBytes();
        // Slack serves voice clips as a video/* container; the downloader uses the
        // actual response Content-Type and remaps video/* → audio/* for slack_audio.
        install(req -> ok200(req, payload, "video/mp4"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack.com/files-pri/T1/F2/clip.mp4", "clip.mp4", "video/mp4", payload.length, "slack_audio"),
                agent.name);

        assertTrue(result instanceof SlackFileDownloader.Ok, "→ Ok, got: " + result);
        var ok = (SlackFileDownloader.Ok) result;
        assertEquals("audio/mp4", ok.input().mimeType(), "slack_audio video/* must remap to audio/*");
        assertEquals(MessageAttachment.KIND_AUDIO, ok.input().kind());
    }

    @Test
    void rejectsOversizeFromReportedSize() throws Exception {
        var agent = AgentService.create("sk-dl-size", "openrouter", "gpt-4.1");
        install(req -> { throw new AssertionError("must reject before any request"); });

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack.com/files-pri/T1/F3/big.bin", "big.bin", "application/octet-stream",
                        SlackFileDownloader.MAX_FILE_BYTES + 1, null),
                agent.name);

        assertTrue(result instanceof SlackFileDownloader.SizeExceeded, "oversize → SizeExceeded, got: " + result);
        assertTrue(seen.isEmpty(), "must reject from reported size without a request");
    }

    @Test
    void refusesNonSlackHost() throws Exception {
        var agent = AgentService.create("sk-dl-host", "openrouter", "gpt-4.1");
        install(req -> { throw new AssertionError("must refuse before any request"); });

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://evil.example.com/files/photo.png", "photo.png", "image/png", 10, null),
                agent.name);

        assertEquals(new SlackFileDownloader.DownloadFailed("refusing non-file host: evil.example.com"), result);
        assertTrue(seen.isEmpty(), "must refuse the host before attaching the token / opening a socket");
    }

    @Test
    void aSlackEdgeUrlDownloadsWithTheBearer() throws Exception {
        var agent = AgentService.create("sk-dl-edge", "openrouter", "gpt-4.1");
        var payload = "edge-bytes".getBytes();
        install(req -> ok200(req, payload, "image/png"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack-edge.com/files-pri/T0/F6/photo.png", "photo.png", "image/png", payload.length, null),
                agent.name);

        assertTrue(result instanceof SlackFileDownloader.Ok, "a *.slack-edge.com file → Ok, got: " + result);
        assertEquals(List.of("https://files.slack-edge.com/files-pri/T0/F6/photo.png"), urlsSeen());
        assertEquals("Bearer xoxb-t", seen.get(0).header("Authorization"));
    }

    @Test
    void theWebApiOriginIsRefusedWithNoRequestSent() throws Exception {
        var agent = AgentService.create("sk-dl-webapi", "openrouter", "gpt-4.1");
        install(req -> ok200(req, "{\"ok\":true}".getBytes(), "image/png"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://slack.com/api/users.list", "users.png", "image/png", 10, null), agent.name);

        assertEquals(new SlackFileDownloader.DownloadFailed("refusing non-file host: slack.com"), result);
        assertEquals(List.of(), urlsSeen(), "the bot token must never reach a Web API method");
    }

    @Test
    void aWorkspaceSubdomainIsRefusedWithNoRequestSent() throws Exception {
        var agent = AgentService.create("sk-dl-workspace", "openrouter", "gpt-4.1");
        install(req -> ok200(req, "{\"ok\":true}".getBytes(), "image/png"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://acme.slack.com/api/auth.test", "auth.png", "image/png", 10, null), agent.name);

        assertEquals(new SlackFileDownloader.DownloadFailed("refusing non-file host: acme.slack.com"), result);
        assertEquals(List.of(), urlsSeen());
    }

    @Test
    void aLookAlikeOfAFileHostIsRefusedWithNoRequestSent() throws Exception {
        var agent = AgentService.create("sk-dl-lookalike", "openrouter", "gpt-4.1");
        install(req -> ok200(req, "x".getBytes(), "image/png"));

        for (var host : List.of("files.acme.slack.com", "files.slack.com.evil.example", "evilslack-edge.com")) {
            var result = SlackFileDownloader.download("xoxb-t",
                    file("https://" + host + "/files-pri/T0/F7/x.png", "x.png", "image/png", 10, null), agent.name);

            assertEquals(new SlackFileDownloader.DownloadFailed("refusing non-file host: " + host), result);
        }
        assertEquals(List.of(), urlsSeen());
    }

    @Test
    void aRedirectToTheWebApiOriginIsRefusedWithoutASecondRequest() throws Exception {
        var agent = AgentService.create("sk-dl-redir-api", "openrouter", "gpt-4.1");
        install(req -> req.url().host().equals("files.slack.com")
                ? redirect(req, "https://slack.com/api/users.list")
                : ok200(req, "{\"ok\":true}".getBytes(), "image/png"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack.com/files-pri/T0/F8/x.png", "x.png", "image/png", 10, null), agent.name);

        assertEquals(new SlackFileDownloader.DownloadFailed("refusing non-file host: slack.com"), result);
        assertEquals(List.of("https://files.slack.com/files-pri/T0/F8/x.png"), urlsSeen());
    }

    @Test
    void aSameOriginRedirectKeepsTheBearer() throws Exception {
        var agent = AgentService.create("sk-dl-redir-same", "openrouter", "gpt-4.1");
        var payload = "moved".getBytes();
        install(req -> req.url().encodedPath().endsWith("/old.png")
                ? redirect(req, "https://files.slack.com/files-pri/T0/F9/new.png")
                : ok200(req, payload, "image/png"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack.com/files-pri/T0/F9/old.png", "old.png", "image/png", payload.length, null),
                agent.name);

        assertTrue(result instanceof SlackFileDownloader.Ok, "same-origin redirect → Ok, got: " + result);
        assertEquals(List.of("https://files.slack.com/files-pri/T0/F9/old.png",
                "https://files.slack.com/files-pri/T0/F9/new.png"), urlsSeen());
        assertEquals("Bearer xoxb-t", seen.get(1).header("Authorization"));
    }

    @Test
    void aRedirectThatDowngradesToHttpDropsTheBearer() throws Exception {
        var agent = AgentService.create("sk-dl-redir-http", "openrouter", "gpt-4.1");
        var payload = "plain".getBytes();
        install(req -> req.url().isHttps()
                ? redirect(req, "http://files.slack.com/files-pri/T0/F10/x.png")
                : ok200(req, payload, "image/png"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack.com/files-pri/T0/F10/x.png", "x.png", "image/png", payload.length, null),
                agent.name);

        assertTrue(result instanceof SlackFileDownloader.Ok, "→ Ok, got: " + result);
        assertEquals(List.of("https://files.slack.com/files-pri/T0/F10/x.png",
                "http://files.slack.com/files-pri/T0/F10/x.png"), urlsSeen());
        assertNull(seen.get(1).header("Authorization"), "the bot token must not cross to cleartext");
    }

    @Test
    void rejectsHtmlLoginPage() throws Exception {
        var agent = AgentService.create("sk-dl-html", "openrouter", "gpt-4.1");
        // files:read missing → Slack serves an HTML login page instead of bytes.
        install(req -> ok200(req, "<!doctype html><html>login</html>".getBytes(), "text/html; charset=utf-8"));

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack.com/files-pri/T1/F4/x.png", "x.png", "image/png", 20, null),
                agent.name);

        assertTrue(result instanceof SlackFileDownloader.DownloadFailed, "HTML page → DownloadFailed, got: " + result);
    }

    @Test
    void followsSlackCdnRedirectOnceDroppingAuth() throws Exception {
        var agent = AgentService.create("sk-dl-redir", "openrouter", "gpt-4.1");
        var payload = "cdn-bytes".getBytes();
        install(req -> {
            if (req.url().host().equals("files.slack.com")) {
                return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(302).message("Found")
                        .header("Location", "https://files.slack-edge.com/cdn/photo.png")
                        .body(ResponseBody.create("".getBytes(), MediaType.parse("text/plain")))
                        .build();
            }
            return ok200(req, payload, "image/png");
        });

        var result = SlackFileDownloader.download("xoxb-t",
                file("https://files.slack.com/files-pri/T1/F5/photo.png", "photo.png", "image/png", payload.length, null),
                agent.name);

        assertTrue(result instanceof SlackFileDownloader.Ok, "CDN redirect → Ok, got: " + result);
        assertEquals(2, seen.size(), "exactly one redirect hop");
        assertEquals("Bearer xoxb-t", seen.get(0).header("Authorization"), "auth on the first (slack.com) leg");
        assertNull(seen.get(1).header("Authorization"), "auth dropped on the cross-origin CDN leg");
    }

    // ── JF-1458: in test mode no Slack file download leaves the JVM ──

    private static final String REFUSED = "Slack's file download from files.slack.com refused in test mode:"
            + " no stand-in for its token (SlackChannel.installFileDownloadsForTest)";

    @Test
    @ExpectsSlackRefusals
    void aDownloadWhoseTokenHasNoStandInIsRefusedBeforeItLeavesTheJvm() throws Exception {
        var agent = AgentService.create("sk-dl-refused", "openrouter", "gpt-4.1");
        var result = new SlackFileDownloader.Result[1];

        var events = EventLogger.captureForTest(() -> result[0] = SlackFileDownloader.download("xoxb-" + "jf1458-none",
                file("https://files.slack.com/files-pri/T0/F11/x.png", "x.png", "image/png", 10, null), agent.name));

        assertEquals(new SlackFileDownloader.DownloadFailed("download: " + REFUSED), result[0]);
        assertEquals(List.of("ERROR " + REFUSED), events.stream().map(e -> e.level() + " " + e.message()).toList());
    }

    @Test
    @ExpectsSlackRefusals
    void aStandInAnswersOnlyTheDownloadsOfTheTokenItWasInstalledFor() throws Exception {
        var agent = AgentService.create("sk-dl-other-token", "openrouter", "gpt-4.1");
        install(req -> ok200(req, "x".getBytes(), "image/png"));
        var result = new SlackFileDownloader.Result[1];

        var events = EventLogger.captureForTest(() -> result[0] = SlackFileDownloader.download("xoxb-" + "jf1458-other",
                file("https://files.slack.com/files-pri/T0/F12/x.png", "x.png", "image/png", 1, null), agent.name));

        assertEquals(new SlackFileDownloader.DownloadFailed("download: " + REFUSED), result[0]);
        assertEquals(List.of("ERROR " + REFUSED), events.stream().map(e -> e.level() + " " + e.message()).toList());
        assertEquals(List.of(), urlsSeen());
    }

    @Test
    void downloadClientWiresSafeDnsAndDisablesRedirects() {
        // The production client must carry the SSRF DNS gate and not auto-follow
        // redirects (we hop manually past the host allowlist).
        var client = SlackFileDownloader.downloadClient();
        assertSame(SsrfGuard.SAFE_DNS, client.dns(), "download client must use SAFE_DNS");
        assertFalse(client.followRedirects(), "auto-redirect must be disabled");
    }
}
