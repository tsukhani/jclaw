import channels.WhatsAppCobaltRunner;
import channels.WhatsAppCobaltSession;
import channels.WhatsAppInboundMessage;
import channels.WhatsAppMediaDownloader;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.AgentService;
import utils.HttpFactories;
import utils.SsrfGuard;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Unit coverage for {@link WhatsAppMediaDownloader}'s Cloud-API branch (JCLAW-446).
 *
 * <p>The Graph two-step is {@code GET /v21.0/{mediaId}} (metadata → CDN url) then
 * {@code GET <cdn>} (bytes). The metadata leg uses the shared general client and is
 * driven here against a {@link MockWebServer} via the {@code apiBase} overload; the
 * byte leg goes through the SSRF-hardened {@code DOWNLOAD_CLIENT}, swapped (as in
 * {@link SlackFileDownloaderTest}) for a socket-free interceptor so
 * {@link SsrfGuard#SAFE_DNS} never fires and a real-looking {@code *.whatsapp.net}
 * host passes the allowlist. Also covers the CDN-host allowlist refusal and the
 * pure host/wiring helpers.
 */
class WhatsAppMediaDownloaderTest extends TransactionalUnitTest {

    private static final Field DOWNLOAD_CLIENT_FIELD;
    static {
        try {
            DOWNLOAD_CLIENT_FIELD = WhatsAppMediaDownloader.class.getDeclaredField("DOWNLOAD_CLIENT");
            DOWNLOAD_CLIENT_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    private OkHttpClient original;
    private final List<Request> seen = new ArrayList<>();
    private MockWebServer graph;

    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        seen.clear();
        original = (OkHttpClient) DOWNLOAD_CLIENT_FIELD.get(null);
        graph = new MockWebServer();
        graph.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        DOWNLOAD_CLIENT_FIELD.set(null, original);
        graph.close();
    }

    private void installCdnClient(Function<Request, Response> responder) throws Exception {
        Interceptor stub = chain -> {
            seen.add(chain.request());
            return responder.apply(chain.request());
        };
        DOWNLOAD_CLIENT_FIELD.set(null, new OkHttpClient.Builder()
                .addInterceptor(stub)
                .followRedirects(false)
                .followSslRedirects(false)
                .build());
    }

    private static Response cdnOk(Request req, byte[] body, String contentType) {
        return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(ResponseBody.create(body, MediaType.parse(contentType)))
                .build();
    }

    private static WhatsAppInboundMessage.PendingMedia media(String id, String mime, String filename) {
        return new WhatsAppInboundMessage.PendingMedia(id, mime, 0L, filename, false);
    }

    @Test
    void downloadsCloudApiMediaTwoStepIntoStaging() throws Exception {
        var agent = AgentService.create("wa-dl-ok", "openrouter", "gpt-4.1");
        var payload = "fake-jpeg-bytes".getBytes();
        // Step 1: the Graph metadata lookup returns a *.whatsapp.net CDN url.
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://mmg.whatsapp.net/d/abc.enc\","
                        + "\"mime_type\":\"image/jpeg\",\"id\":\"1001\"}")
                .build());
        // Step 2: the CDN byte fetch (interceptor-stubbed).
        installCdnClient(req -> cdnOk(req, payload, "image/jpeg"));

        var input = WhatsAppMediaDownloader.downloadOne(
                "tok", media("1001", "image/jpeg", null), agent.name,
                graph.url("/v21.0/").toString());

        assertNotNull(input, "two-step download should produce an Input");
        assertEquals("image/jpeg", input.mimeType());
        assertEquals("whatsapp-1001", input.originalFilename(),
                "no filename → synthesized from the media id");
        // The metadata request carried the Bearer token.
        var metaReq = graph.takeRequest();
        assertEquals("Bearer tok", metaReq.getHeaders().get("Authorization"));
        // The CDN leg carried the Bearer token too (Graph media CDN requires it).
        assertEquals("Bearer tok", seen.get(0).header("Authorization"));
        var staging = AgentService.acquireWorkspacePath(agent.name, "attachments/staging");
        Path staged = staging.resolve(input.attachmentId());
        assertTrue(Files.exists(staged), "bytes must land in staging: " + staged);
        assertEquals(payload.length, Files.size(staged));
    }

    @Test
    void refusesNonCdnHostFromMetadata() throws Exception {
        var agent = AgentService.create("wa-dl-host", "openrouter", "gpt-4.1");
        // Metadata points at a non-WhatsApp host — the byte fetch must be refused.
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://evil.example.com/d/abc.enc\"}")
                .build());
        installCdnClient(req -> { throw new AssertionError("must refuse before any CDN request"); });

        var input = WhatsAppMediaDownloader.downloadOne(
                "tok", media("1002", "image/jpeg", null), agent.name,
                graph.url("/v21.0/").toString());

        assertNull(input, "a non-CDN host must abort the download");
        assertTrue(seen.isEmpty(), "the CDN client must never be called for a refused host");
    }

    @Test
    void metadataLookupFailureYieldsNull() throws Exception {
        var agent = AgentService.create("wa-dl-meta", "openrouter", "gpt-4.1");
        graph.enqueue(new MockResponse.Builder().code(404).body("{\"error\":{\"message\":\"not found\"}}").build());
        installCdnClient(req -> { throw new AssertionError("no CDN request on metadata failure"); });

        var input = WhatsAppMediaDownloader.downloadOne(
                "tok", media("1003", "image/jpeg", null), agent.name,
                graph.url("/v21.0/").toString());

        assertNull(input);
        assertTrue(seen.isEmpty());
    }

    @Test
    void documentKeepsItsFilename() throws Exception {
        var agent = AgentService.create("wa-dl-doc", "openrouter", "gpt-4.1");
        var payload = "%PDF-1.4 fake".getBytes();
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://media.whatsapp.net/d/doc.enc\"}")
                .build());
        installCdnClient(req -> cdnOk(req, payload, "application/pdf"));

        var input = WhatsAppMediaDownloader.downloadOne(
                "tok", media("1004", "application/pdf", "invoice.pdf"), agent.name,
                graph.url("/v21.0/").toString());

        assertNotNull(input);
        assertEquals("invoice.pdf", input.originalFilename());
        assertEquals(models.MessageAttachment.KIND_FILE, input.kind());
        var staging = AgentService.acquireWorkspacePath(agent.name, "attachments/staging");
        // The .pdf extension is salvaged from the document filename.
        assertTrue(Files.exists(staging.resolve(input.attachmentId() + ".pdf")),
                "extension salvaged from the document filename");
    }

    // The address shape the Graph API returned on the live instance and documents for media downloads (JF-1155).
    @Test
    void downloadsMediaFromMetasLookasideHostWithTheToken() throws Exception {
        var agent = AgentService.create("wa-dl-lookaside", "openrouter", "gpt-4.1");
        var payload = "fake-jpeg-bytes".getBytes();
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://lookaside.fbsbx.com/whatsapp_business/attachments/?mid=1005&ext=1734270524&hash=ATsample\","
                        + "\"mime_type\":\"image/jpeg\",\"id\":\"1005\"}")
                .build());
        installCdnClient(req -> cdnOk(req, payload, "image/jpeg"));

        var input = WhatsAppMediaDownloader.downloadOne(
                "tok", media("1005", "image/jpeg", null), agent.name,
                graph.url("/v21.0/").toString());

        assertNotNull(input, "Meta's lookaside address must be downloaded");
        assertEquals("image/jpeg", input.mimeType());
        assertEquals(1, seen.size());
        assertEquals("lookaside.fbsbx.com", seen.get(0).url().host());
        assertEquals("Bearer tok", seen.get(0).header("Authorization"));
        var staged = AgentService.acquireWorkspacePath(agent.name, "attachments/staging").resolve(input.attachmentId());
        assertEquals(payload.length, Files.size(staged));
    }

    @Test
    void refusesAnotherFbsbxHostBeforeSendingTheToken() throws Exception {
        var agent = AgentService.create("wa-dl-fbsbx", "openrouter", "gpt-4.1");
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://cdn.fbsbx.com/v/t59/abc.jpg\"}")
                .build());
        installCdnClient(req -> { throw new AssertionError("must refuse before any CDN request"); });

        var input = WhatsAppMediaDownloader.downloadOne(
                "tok", media("1006", "image/jpeg", null), agent.name,
                graph.url("/v21.0/").toString());

        assertNull(input);
        assertTrue(seen.isEmpty(), "the token must never go to another fbsbx.com host");
    }

    @Test
    void isCdnHostAllowlist() {
        assertTrue(WhatsAppMediaDownloader.isCdnHost("mmg.whatsapp.net"));
        assertTrue(WhatsAppMediaDownloader.isCdnHost("scontent.xx.fbcdn.net"));
        assertTrue(WhatsAppMediaDownloader.isCdnHost("media.cdn.whatsapp.net"));
        assertTrue(WhatsAppMediaDownloader.isCdnHost("lookaside.fbsbx.com"));
        assertTrue(WhatsAppMediaDownloader.isCdnHost("LOOKASIDE.FBSBX.COM"));
        assertFalse(WhatsAppMediaDownloader.isCdnHost("cdn.fbsbx.com"));
        assertFalse(WhatsAppMediaDownloader.isCdnHost("fbsbx.com"));
        assertFalse(WhatsAppMediaDownloader.isCdnHost("evil-lookaside.fbsbx.com"));
        assertFalse(WhatsAppMediaDownloader.isCdnHost("lookaside.fbsbx.com.evil.com"));
        assertFalse(WhatsAppMediaDownloader.isCdnHost("evil.example.com"));
        assertFalse(WhatsAppMediaDownloader.isCdnHost("notwhatsapp.net.evil.com"));
        assertFalse(WhatsAppMediaDownloader.isCdnHost(null));
    }

    @Test
    void downloadClientWiresSafeDnsAndDisablesRedirects() {
        var client = WhatsAppMediaDownloader.downloadClient();
        assertSame(SsrfGuard.SAFE_DNS, client.dns(), "download client must use SAFE_DNS");
        assertFalse(client.followRedirects(), "auto-redirect must be disabled");
    }

    // ── downloadAll dispatch (JCLAW-446/450) ──
    //
    // The Cloud-API branch of downloadAll calls downloadOne with the REAL Graph
    // API_BASE (no apiBase seam at the dispatch level), so only the paths that
    // return before the metadata HTTP call — no token, blank media ids — are
    // driven through it here. The two-step network logic itself is exercised
    // above through the public downloadOne(apiBase) seam.

    @Test
    void downloadAllYieldsEmptyWhenMessageHasNoMedia() {
        var binding = cloudBinding("tok");
        assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 0, 0),
                WhatsAppMediaDownloader.downloadAll(binding, msgWithMedia(List.of()), "wa-dl-none"),
                "an empty media list must short-circuit to no inputs and no missed part");
        assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 0, 0),
                WhatsAppMediaDownloader.downloadAll(binding, msgWithMedia(null), "wa-dl-none"),
                "a null media list must short-circuit to no inputs and no missed part");
    }

    @Test
    void downloadAllCloudApiWithoutATokenStagesNothing() {
        var binding = cloudBinding(null);
        var msg = msgWithMedia(List.of(media("1015", "image/jpeg", null)));
        services.EventLogger.clear();
        var logged = services.EventLogger.captureForTest(() -> {
            assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 1, 0),
                    WhatsAppMediaDownloader.downloadAll(binding, msg, "wa-dl-notoken"),
                    "a binding with no access token must skip every part (no way to authenticate) and count it");
            binding.accessToken = "   ";
            assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 1, 0),
                    WhatsAppMediaDownloader.downloadAll(binding, msg, "wa-dl-notoken"),
                    "a blank token is as unusable as a missing one");
        });
        // The guard's log line distinguishes "guard fired before any HTTP"
        // from "guard deleted and a live graph.facebook.com call failed" —
        // downloadAll returns empty either way, so the result alone can't.
        assertEquals(2L, logged.stream().filter(e -> e.category().equals("channel")
                        && e.message().contains("binding has no access token")).count(),
                "each guarded call must log the skip, proving no wire attempt was made");
    }

    // JF-1156: what downloadAll could not stage is counted, so the turn can tell the agent.

    @Test
    void downloadAllCountsNoMissedPartWhenEveryPartStages() throws Exception {
        var agent = AgentService.create("wa-dl-all-ok", "openrouter", "gpt-4.1");
        graph.enqueue(graphUrl("2001"));
        graph.enqueue(graphUrl("2002"));
        installCdnClient(req -> cdnOk(req, "img".getBytes(), "image/jpeg"));

        var downloads = WhatsAppMediaDownloader.downloadAll(cloudBinding("tok"),
                msgWithMedia(List.of(media("2001", "image/jpeg", null), media("2002", "image/jpeg", null))),
                agent.name, graph.url("/v21.0/").toString());

        assertEquals(2, downloads.staged().size());
        assertEquals(0, downloads.missed());
    }

    @Test
    void downloadAllCountsThePartItCouldNotStageAndKeepsTheOther() throws Exception {
        var agent = AgentService.create("wa-dl-one-missed", "openrouter", "gpt-4.1");
        graph.enqueue(graphUrl("2003"));
        graph.enqueue(new MockResponse.Builder().code(404).body("{\"error\":{\"code\":100}}").build());
        installCdnClient(req -> cdnOk(req, "img".getBytes(), "image/jpeg"));

        var downloads = WhatsAppMediaDownloader.downloadAll(cloudBinding("tok"),
                msgWithMedia(List.of(media("2003", "image/jpeg", null), media("2004", "image/jpeg", null))),
                agent.name, graph.url("/v21.0/").toString());

        assertEquals(1, downloads.staged().size());
        assertEquals("whatsapp-2003", downloads.staged().get(0).originalFilename());
        assertEquals(1, downloads.missed());
        assertEquals(0, downloads.tooLarge(), "a failed lookup is not a size refusal");
    }

    @Test
    void downloadAllCountsAPartRefusedForItsHostAsMissed() throws Exception {
        var agent = AgentService.create("wa-dl-refused", "openrouter", "gpt-4.1");
        graph.enqueue(new MockResponse.Builder().code(200)
                .body("{\"url\":\"https://cdn.fbsbx.com/v/t59/abc.jpg\",\"mime_type\":\"image/jpeg\",\"id\":\"2005\"}")
                .build());
        installCdnClient(req -> cdnOk(req, "img".getBytes(), "image/jpeg"));

        var downloads = WhatsAppMediaDownloader.downloadAll(cloudBinding("tok"),
                msgWithMedia(List.of(media("2005", "image/jpeg", null))), agent.name, graph.url("/v21.0/").toString());

        assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 1, 0), downloads);
        assertTrue(seen.isEmpty(), "the refused host must never be asked");
    }

    // JF-1162: a part over the download limit is counted apart, as sending it again cannot help.

    @Test
    void downloadAllCountsAPartOverTheSizeLimitAsTooLarge() throws Exception {
        var agent = AgentService.create("wa-dl-too-large", "openrouter", "gpt-4.1");
        graph.enqueue(graphUrl("2101"));
        var big = new byte[20 * 1024 * 1024 + 1];
        installCdnClient(req -> cdnOk(req, big, "video/mp4"));

        var downloads = WhatsAppMediaDownloader.downloadAll(cloudBinding("tok"),
                msgWithMedia(List.of(media("2101", "video/mp4", null))), agent.name, graph.url("/v21.0/").toString());

        assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 1, 1), downloads);
    }

    @Test
    void downloadAllAcceptsAPartAtExactlyTheSizeLimit() throws Exception {
        var agent = AgentService.create("wa-dl-at-limit", "openrouter", "gpt-4.1");
        graph.enqueue(graphUrl("2102"));
        var atLimit = new byte[20 * 1024 * 1024];
        installCdnClient(req -> cdnOk(req, atLimit, "video/mp4"));

        var downloads = WhatsAppMediaDownloader.downloadAll(cloudBinding("tok"),
                msgWithMedia(List.of(media("2102", "video/mp4", null))), agent.name, graph.url("/v21.0/").toString());

        assertEquals(1, downloads.staged().size());
        assertEquals(0, downloads.missed());
        assertEquals(0, downloads.tooLarge());
    }

    @Test
    void downloadAllTellsATooLargePartFromAFailedOne() throws Exception {
        var agent = AgentService.create("wa-dl-mixed", "openrouter", "gpt-4.1");
        graph.enqueue(graphUrl("2103"));
        graph.enqueue(new MockResponse.Builder().code(500).body("{}").build());
        graph.enqueue(graphUrl("2105"));
        var big = new byte[20 * 1024 * 1024 + 1];
        installCdnClient(req -> req.url().encodedPath().contains("2103")
                ? cdnOk(req, big, "video/mp4") : cdnOk(req, "ok".getBytes(), "video/mp4"));

        var downloads = WhatsAppMediaDownloader.downloadAll(cloudBinding("tok"),
                msgWithMedia(List.of(media("2103", "video/mp4", null), media("2104", "video/mp4", null),
                        media("2105", "video/mp4", null))),
                agent.name, graph.url("/v21.0/").toString());

        assertEquals(1, downloads.staged().size());
        assertEquals(2, downloads.missed());
        assertEquals(1, downloads.tooLarge());
    }

    @Test
    void downloadAllCloudApiSkipsPartsWithoutAMediaId() {
        var binding = cloudBinding("tok");
        // 10 parts (over the 8-file cap) that all lack a media id: each is skipped
        // before any Graph call, and the result is empty rather than a throw.
        var parts = new ArrayList<WhatsAppInboundMessage.PendingMedia>();
        for (int i = 0; i < 10; i++) {
            parts.add(media(i % 2 == 0 ? "" : null, "image/jpeg", null));
        }
        assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 10, 0),
                WhatsAppMediaDownloader.downloadAll(binding, msgWithMedia(parts), "wa-dl-blank"),
                "every part is missed, the two past the cap included");
    }

    // ── resolveCdnUrl (step 1) failure mapping ──

    @Test
    void metadataWithoutAUsableUrlYieldsNull() throws Exception {
        var agent = AgentService.create("wa-dl-nourl", "openrouter", "gpt-4.1");
        installCdnClient(req -> { throw new AssertionError("no CDN request without a CDN url"); });
        var apiBase = graph.url("/v21.0/").toString();

        graph.enqueue(new MockResponse.Builder().code(200).body("{\"id\":\"1005\"}").build());
        assertNull(WhatsAppMediaDownloader.downloadOne(
                        "tok", media("1005", "image/jpeg", null), agent.name, apiBase),
                "metadata without a url key must abort the part");

        graph.enqueue(new MockResponse.Builder().code(200).body("{\"url\":null}").build());
        assertNull(WhatsAppMediaDownloader.downloadOne(
                        "tok", media("1006", "image/jpeg", null), agent.name, apiBase),
                "a JSON-null url must abort the part");

        graph.enqueue(new MockResponse.Builder().code(200).body("{\"url\":\"   \"}").build());
        assertNull(WhatsAppMediaDownloader.downloadOne(
                        "tok", media("1007", "image/jpeg", null), agent.name, apiBase),
                "a blank url must abort the part");
        assertTrue(seen.isEmpty(), "the CDN client must never fire for an unusable url");
    }

    @Test
    void malformedMetadataJsonYieldsNull() throws Exception {
        var agent = AgentService.create("wa-dl-badjson", "openrouter", "gpt-4.1");
        installCdnClient(req -> { throw new AssertionError("no CDN request on a metadata parse error"); });
        graph.enqueue(new MockResponse.Builder().code(200).body("not-json{").build());

        assertNull(WhatsAppMediaDownloader.downloadOne(
                        "tok", media("1008", "image/jpeg", null), agent.name,
                        graph.url("/v21.0/").toString()),
                "a Gson parse failure must be caught and mapped to a skipped part, not thrown");
        assertTrue(seen.isEmpty());
    }

    @Test
    void metadataConnectionFailureYieldsNull() throws Exception {
        var agent = AgentService.create("wa-dl-conn", "openrouter", "gpt-4.1");
        installCdnClient(req -> { throw new AssertionError("no CDN request when the Graph host is down"); });
        var dead = new MockWebServer();
        dead.start();
        var deadBase = dead.url("/v21.0/").toString();
        dead.close(); // nothing listening → connect fails fast

        assertNull(WhatsAppMediaDownloader.downloadOne(
                        "tok", media("1009", "image/jpeg", null), agent.name, deadBase),
                "a connection failure on the metadata leg must be caught, not thrown");
        assertTrue(seen.isEmpty());
    }

    // ── streamCdnToStaging (step 2) failure mapping ──

    @Test
    void cdnHttpErrorYieldsNullAndLeavesNoStagedFile() throws Exception {
        var agent = AgentService.create("wa-dl-cdn500", "openrouter", "gpt-4.1");
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://mmg.whatsapp.net/d/gone.enc\"}")
                .build());
        installCdnClient(req -> cdnResponse(req, 500, "cdn exploded".getBytes()));

        assertNull(WhatsAppMediaDownloader.downloadOne(
                "tok", media("1010", "image/jpeg", null), agent.name,
                graph.url("/v21.0/").toString()));
        assertEquals(1, seen.size(), "the CDN leg was attempted exactly once");
        assertStagingEmpty(agent.name);
    }

    @Test
    void cdnIoFailureYieldsNullAndLeavesNoStagedFile() throws Exception {
        var agent = AgentService.create("wa-dl-cdnio", "openrouter", "gpt-4.1");
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://mmg.whatsapp.net/d/flaky.enc\"}")
                .build());
        installFailingCdnClient("simulated mid-stream I/O failure");

        assertNull(WhatsAppMediaDownloader.downloadOne(
                        "tok", media("1011", "image/jpeg", null), agent.name,
                        graph.url("/v21.0/").toString()),
                "an I/O failure while streaming must be caught and mapped to a skipped part");
        assertStagingEmpty(agent.name);
    }

    @Test
    void oversizeCdnPayloadIsDroppedAndCleaned() throws Exception {
        var agent = AgentService.create("wa-dl-oversize", "openrouter", "gpt-4.1");
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://mmg.whatsapp.net/d/huge.enc\"}")
                .build());
        // One byte over the 20 MiB Cloud-API inbound cap.
        var big = new byte[20 * 1024 * 1024 + 1];
        installCdnClient(req -> cdnOk(req, big, "video/mp4"));

        assertNull(WhatsAppMediaDownloader.downloadOne(
                        "tok", media("1012", "video/mp4", null), agent.name,
                        graph.url("/v21.0/").toString()),
                "a payload over the 20 MiB cap must be dropped");
        assertStagingEmpty(agent.name);
    }

    // ── Input shaping ──

    @Test
    void mimeParametersAreStrippedFromTheStagedInput() throws Exception {
        var agent = AgentService.create("wa-dl-mimeparam", "openrouter", "gpt-4.1");
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://mmg.whatsapp.net/d/img.enc\"}")
                .build());
        installCdnClient(req -> cdnOk(req, "img".getBytes(), "image/jpeg"));

        var input = WhatsAppMediaDownloader.downloadOne(
                "tok", media("1013", "image/jpeg; charset=utf-8", null), agent.name,
                graph.url("/v21.0/").toString());

        assertNotNull(input);
        assertEquals("image/jpeg", input.mimeType(), "MIME parameters must be stripped");
        assertEquals(models.MessageAttachment.KIND_IMAGE, input.kind(),
                "the kind derives from the stripped MIME");
    }

    @Test
    void missingMimeFallsBackToOctetStream() throws Exception {
        var agent = AgentService.create("wa-dl-nomime", "openrouter", "gpt-4.1");
        graph.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"url\":\"https://mmg.whatsapp.net/d/blob.enc\"}")
                .build());
        installCdnClient(req -> cdnOk(req, "blob".getBytes(), "application/octet-stream"));

        var input = WhatsAppMediaDownloader.downloadOne(
                "tok", media("1014", null, null), agent.name,
                graph.url("/v21.0/").toString());

        assertNotNull(input);
        assertEquals("application/octet-stream", input.mimeType(),
                "no declared MIME → generic binary type (finalize re-sniffs from disk)");
        assertEquals(models.MessageAttachment.KIND_FILE, input.kind());
    }

    @Test
    void blankMediaIdYieldsNullWithoutAnyRequest() throws Exception {
        installCdnClient(req -> { throw new AssertionError("no request for a blank media id"); });
        assertNull(WhatsAppMediaDownloader.downloadOne(
                "tok", media("  ", "image/jpeg", null), "wa-dl-blank-one",
                graph.url("/v21.0/").toString()));
        assertNull(WhatsAppMediaDownloader.downloadOne(
                "tok", media(null, "image/jpeg", null), "wa-dl-blank-one",
                graph.url("/v21.0/").toString()));
        assertEquals(0, graph.getRequestCount(), "the Graph metadata leg must never fire");
        assertTrue(seen.isEmpty());
    }

    // ── media id shape (JCLAW-1024) ──

    @Test
    void aDigitsOnlyMediaIdIsLookedUpAsOnePathSegment() throws Exception {
        var agent = AgentService.create("wa-dl-digits", "openrouter", "gpt-4.1");
        var payload = "jpeg".getBytes();
        installCdnClient(req -> cdnOk(req, payload, "image/jpeg"));

        var input = withGraph(CDN_LOOKUP, () -> WhatsAppMediaDownloader.downloadOne(
                "tok", media("1037543291543636", "image/jpeg", null), agent.name, GRAPH_BASE));

        assertNotNull(input, "a numeric media id must still download");
        assertEquals(List.of("https://graph.facebook.com/v21.0/1037543291543636"), graphUrls());
        assertEquals(List.of("v21.0", "1037543291543636"), graphSeen.get(0).url().pathSegments());
        assertEquals("Bearer tok", graphSeen.get(0).header("Authorization"));
        assertEquals(payload.length, input.sizeBytes());
    }

    @Test
    void aMediaIdThatIsNotDigitsIsRefusedWithNoRequestSent() throws Exception {
        var agent = AgentService.create("wa-dl-badid", "openrouter", "gpt-4.1");
        installCdnClient(req -> cdnOk(req, "jpeg".getBytes(), "image/jpeg"));

        for (var id : List.of("../me/accounts?fields=access_token", "1037543291543636?fields=access_token",
                "%2e%2e/me/accounts", "1037543291543636/../../me", "1037543291543636%2F..%2F..%2Fme")) {
            var logged = services.EventLogger.captureForTest(() -> {
                var input = withGraph(CDN_LOOKUP, () -> WhatsAppMediaDownloader.downloadOne(
                        "tok", media(id, "image/jpeg", null), agent.name, GRAPH_BASE));
                assertNull(input, "media id " + id + " must be refused; Graph saw " + graphUrls());
            });

            assertEquals(List.of(), graphUrls(), "no Graph request for media id " + id);
            assertEquals(List.of("Cloud-API media: refusing a media id that is not all digits"),
                    logged.stream().map(services.EventLogger.Captured::message).toList());
        }
        assertTrue(seen.isEmpty(), "the CDN client must never fire for a refused id");
    }

    // ── WhatsApp-Web (Cobalt) branch ──

    @Test
    void cobaltDownloadWithoutALiveSessionYieldsEmpty() throws Exception {
        var binding = new WhatsAppBinding();
        binding.transport = WhatsAppTransport.WHATSAPP_WEB;
        binding.id = 9_450_201L; // synthetic key owned by this test only
        var msg = msgWithMedia(List.of(media("COBALT-MSG-1", "image/jpeg", null)));

        // No session registered for the binding: every part is skipped.
        assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 1, 0),
                WhatsAppMediaDownloader.downloadAll(binding, msg, "wa-dl-cobalt"),
                "no live session → media skipped (message still delivers without it) and counted");

        // A registered but never-connected session has no Cobalt handle: same skip.
        var handlesField = WhatsAppCobaltRunner.class.getDeclaredField("HANDLES");
        handlesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var handles = (Map<Long, WhatsAppCobaltSession>) handlesField.get(null);
        handles.put(binding.id, new WhatsAppCobaltSession(binding.id));
        try {
            assertEquals(new WhatsAppMediaDownloader.Downloads(List.of(), 1, 0),
                    WhatsAppMediaDownloader.downloadAll(binding, msg, "wa-dl-cobalt"),
                    "a session without a Cobalt handle must degrade the same way");
        } finally {
            handles.remove(binding.id);
        }
    }

    // ── helpers (media id shape) ──

    private static final String GRAPH_BASE = "https://graph.facebook.com/v21.0/";
    private static final String CDN_LOOKUP = "{\"url\":\"https://mmg.whatsapp.net/d/abc.enc\"}";

    private final List<Request> graphSeen = new ArrayList<>();

    /** Run {@code call} with the Graph metadata leg answered by {@code body} through the HttpFactories seam. */
    private <T> T withGraph(String body, Supplier<T> call) {
        Interceptor canned = chain -> {
            graphSeen.add(chain.request());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(ResponseBody.create(body, MediaType.parse("application/json")))
                    .build();
        };
        return HttpFactories.callWith(new OkHttpClient.Builder().addInterceptor(canned).build(), call);
    }

    private List<String> graphUrls() {
        return graphSeen.stream().map(r -> r.url().toString()).toList();
    }

    // ── helpers (dispatch tests) ──

    private static MockResponse graphUrl(String mediaId) {
        return new MockResponse.Builder().code(200)
                .body("{\"url\":\"https://mmg.whatsapp.net/d/" + mediaId + ".enc\",\"mime_type\":\"image/jpeg\",\"id\":\""
                        + mediaId + "\"}")
                .build();
    }

    private static WhatsAppBinding cloudBinding(String token) {
        var binding = new WhatsAppBinding();
        binding.transport = WhatsAppTransport.CLOUD_API;
        binding.accessToken = token;
        return binding;
    }

    private static WhatsAppInboundMessage msgWithMedia(List<WhatsAppInboundMessage.PendingMedia> parts) {
        return new WhatsAppInboundMessage(
                "mid-" + System.nanoTime(), "447900000001", "447900000001",
                WhatsAppInboundMessage.CHAT_DIRECT, "PNID", WhatsAppInboundMessage.MessageType.IMAGE,
                null, null, null, parts, true, null, null);
    }

    private static Response cdnResponse(Request req, int code, byte[] body) {
        return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(code).message("HTTP " + code)
                .body(ResponseBody.create(body, MediaType.parse("text/plain")))
                .build();
    }

    /** Swap in a CDN client whose interceptor fails with an {@link IOException},
     *  as a real socket would mid-stream ({@code Interceptor.intercept} may throw
     *  checked IO, unlike the {@code Function}-based responder installer). */
    private void installFailingCdnClient(String message) throws Exception {
        Interceptor stub = chain -> {
            seen.add(chain.request());
            throw new IOException(message);
        };
        DOWNLOAD_CLIENT_FIELD.set(null, new OkHttpClient.Builder()
                .addInterceptor(stub)
                .followRedirects(false)
                .followSslRedirects(false)
                .build());
    }

    private static void assertStagingEmpty(String agentName) throws IOException {
        var staging = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
        if (!Files.exists(staging)) return;
        try (var files = Files.list(staging)) {
            assertTrue(files.findAny().isEmpty(),
                    "no staged file may survive a failed download");
        }
    }
}
