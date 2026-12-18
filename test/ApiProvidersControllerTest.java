import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationService;
import services.Tx;

import java.util.Arrays;
import java.util.List;

/**
 * Functional HTTP tests for {@code ApiProvidersController}.
 * Its {@code discoverModels} surfaces three distinct error contracts before invoking the
 * remote model-discovery call:
 *
 * <ul>
 *   <li>401 — unauthenticated.</li>
 *   <li>400 — missing or blank {@code provider.{name}.baseUrl}.</li>
 *   <li>400 — missing or blank {@code provider.{name}.apiKey} (only checked
 *       once baseUrl passes its guard).</li>
 * </ul>
 *
 * <p>{@code ControllerApiTest.emptyBodyPostRejection} covers
 * the missing-baseUrl path against an unconfigured provider; this file adds
 * the remaining error contracts and guards the auth boundary directly.
 */
class ApiProvidersControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        AuthFixture.seedAdminPassword("changeme");
    }

    @AfterEach
    void teardown() {
        // Defensive cleanup — every test that pokes the config table also
        // cleans up explicitly, but a thrown assertion could leave keys
        // behind that would leak into the next test's view.
        ConfigService.delete("provider.test-provider.baseUrl");
        ConfigService.delete("provider.test-provider.apiKey");
        ConfigService.delete("provider.test-provider.models");
        ConfigService.delete("provider.vllm.baseUrl");
        for (var key : List.of("subagent.modelProvider", "subagent.modelId", "subagent.acp.modelProvider",
                "subagent.acp.modelId", "caption.provider", "caption.model", "chromeBridge.find.provider",
                "chromeBridge.find.model", "skillsPromotion.provider", "skillsPromotion.model",
                "transcription.diarization.provider", "transcription.diarization.model", "router.classifier.provider",
                "router.classifier.model", "router.chat.models", "router.coding.models", "router.summarize.models",
                "memory.jpa.vector.provider", "memory.jpa.vector.model", "memory.rerank.provider", "memory.rerank.model")) {
            ConfigService.delete(key);
        }
        ConfigService.clearCache();
    }

    private void login() {
        var body = """
                {"username": "admin", "password": "changeme"}
                """;
        var response = POST("/api/auth/login", "application/json", body);
        assertIsOk(response);
    }

    @Test
    void discoverModelsRequiresAuth() {
        var response = POST("/api/providers/openrouter/discover-models",
                "application/json", "{}");
        assertEquals(401, response.status.intValue());
    }

    @Test
    void discoverModelsReturns400WhenBaseUrlMissing() {
        login();
        var response = POST("/api/providers/test-provider/discover-models",
                "application/json", "{}");
        assertEquals(400, response.status.intValue());
        assertTrue(getContent(response).toLowerCase().contains("base url"),
                "error message should mention base URL: " + getContent(response));
    }

    @Test
    void discoverModelsReturns400WhenBaseUrlIsBlank() {
        login();
        ConfigService.set("provider.test-provider.baseUrl", "   ");
        var response = POST("/api/providers/test-provider/discover-models",
                "application/json", "{}");
        assertEquals(400, response.status.intValue());
    }

    @Test
    void discoverModelsReturns400WhenApiKeyMissing() {
        login();
        ConfigService.set("provider.test-provider.baseUrl", "https://example.invalid/v1");
        // No apiKey set → second guard fires.
        var response = POST("/api/providers/test-provider/discover-models",
                "application/json", "{}");
        assertEquals(400, response.status.intValue());
        assertTrue(getContent(response).toLowerCase().contains("api key"),
                "error message should mention API key: " + getContent(response));
    }

    @Test
    void discoverModelsReturns400WhenApiKeyIsBlank() {
        login();
        ConfigService.set("provider.test-provider.baseUrl", "https://example.invalid/v1");
        ConfigService.set("provider.test-provider.apiKey", "");
        var response = POST("/api/providers/test-provider/discover-models",
                "application/json", "{}");
        assertEquals(400, response.status.intValue());
    }

    // --- reachable ---

    @Test
    void reachableRequiresAuth() {
        assertEquals(401, GET("/api/providers/vllm/reachable").status.intValue());
    }

    @Test
    void reachableReturnsNotConfiguredWhenBaseUrlMissing() {
        login();
        // No provider.vllm.baseUrl → 200 with reachable=false + "not configured" (never an error,
        // so the UI renders a hint rather than failing).
        var resp = GET("/api/providers/vllm/reachable");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"reachable\":false"), "expected reachable=false: " + body);
        assertTrue(body.contains("not configured"), "expected 'not configured' reason: " + body);
    }

    // --- video-models ---

    @Test
    void videoModelsRequiresAuth() {
        assertEquals(401, GET("/api/providers/openrouter/video-models").status.intValue());
    }

    @Test
    void videoModelsReturns400WhenBaseUrlMissing() {
        login();
        var resp = GET("/api/providers/test-provider/video-models");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).toLowerCase().contains("base url"),
                "error should mention base URL: " + getContent(resp));
    }

    @Test
    void videoModelsDoesNotRequireApiKey() {
        // Unlike discover-models, the video-models endpoint tolerates a missing API key (vLLM has
        // none): with a baseUrl set but no key it proceeds to the discovery call (which fails to
        // connect to the bogus host → 502), never a 400 "no API key".
        login();
        ConfigService.set("provider.test-provider.baseUrl", "http://127.0.0.1:1/v1");
        var resp = GET("/api/providers/test-provider/video-models");
        assertNotEquals(400, resp.status.intValue(),
                "missing API key must not 400 on video-models: " + resp.status);
    }

    @Test
    void videoModelsReturnsVideoCapableModelsOnly() throws Exception {
        // The picker offers any model whose input_modalities include "video" (the interpreter sends a
        // provider-agnostic video_url). Mock a mixed catalog: a video model (Gemini), an image-only
        // model (a Qwen-VL route, which on OpenRouter really is image-only), and a text model — only
        // the video one survives.
        login();
        try (var server = new mockwebserver3.MockWebServer()) {
            server.start();
            ConfigService.set("provider.test-provider.baseUrl", server.url("/").toString());
            ConfigService.set("provider.test-provider.apiKey", "sk-test");
            var catalog = "{\"data\":["
                    + "{\"id\":\"google/gemini-2.5-flash\",\"architecture\":{\"input_modalities\":[\"text\",\"image\",\"video\"]}},"
                    + "{\"id\":\"qwen/qwen3-vl-30b\",\"architecture\":{\"input_modalities\":[\"text\",\"image\"]}},"
                    + "{\"id\":\"qwen/qwen3-32b\",\"architecture\":{\"input_modalities\":[\"text\"]}}]}";
            var buf = new okio.Buffer();
            buf.writeUtf8(catalog);
            server.enqueue(new mockwebserver3.MockResponse.Builder()
                    .code(200).addHeader("Content-Type", "application/json").body(buf).build());

            var resp = GET("/api/providers/test-provider/video-models");
            assertIsOk(resp);
            var body = getContent(resp);
            assertTrue(body.contains("gemini-2.5-flash"), "video-capable model must be offered: " + body);
            assertFalse(body.contains("qwen3-vl-30b"), "image-only model must be excluded: " + body);
            assertFalse(body.contains("qwen3-32b"), "text-only model must be excluded: " + body);
            assertTrue(body.contains("\"count\":1"), "exactly one video-capable model expected: " + body);
        }
    }

    @Test
    void videoModelsForMultiImageProviderIncludesVisionModels() throws Exception {
        // A MULTI_IMAGE provider (vLLM/Ollama) interprets sampled frames, so the picker offers ANY
        // vision-capable model, not just video-capable ones. Mock a mixed catalog: a vision-only model,
        // a video model (also vision), and a text model — the first two survive, the text one is excluded.
        login();
        try (var server = new mockwebserver3.MockWebServer()) {
            server.start();
            ConfigService.set("provider.vllm.baseUrl", server.url("/").toString());
            var catalog = "{\"data\":["
                    + "{\"id\":\"vendor/vision-only\",\"architecture\":{\"input_modalities\":[\"text\",\"image\"]}},"
                    + "{\"id\":\"google/gemini-2.5-flash\",\"architecture\":{\"input_modalities\":[\"text\",\"image\",\"video\"]}},"
                    + "{\"id\":\"vendor/text-only\",\"architecture\":{\"input_modalities\":[\"text\"]}}]}";
            var buf = new okio.Buffer();
            buf.writeUtf8(catalog);
            server.enqueue(new mockwebserver3.MockResponse.Builder()
                    .code(200).addHeader("Content-Type", "application/json").body(buf).build());

            var resp = GET("/api/providers/vllm/video-models");
            assertIsOk(resp);
            var body = getContent(resp);
            assertTrue(body.contains("vision-only"), "vision-only model must be offered for MULTI_IMAGE: " + body);
            assertTrue(body.contains("gemini-2.5-flash"), "video model must also be offered: " + body);
            assertFalse(body.contains("text-only"), "text-only model must be excluded: " + body);
            assertTrue(body.contains("\"count\":2"), "two vision-capable models expected: " + body);
        } finally {
            ConfigService.delete("provider.vllm.baseUrl");
        }
    }

    // --- list ---

    @Test
    void listRequiresAuth() {
        assertEquals(401, GET("/api/providers").status.intValue());
    }

    @Test
    void listReturnsJsonArray() {
        login();
        var resp = GET("/api/providers");
        assertIsOk(resp);
        assertContentType("application/json", resp);
        assertTrue(getContent(resp).startsWith("["));
    }

    @Test
    void listReflectsSeededProvider() {
        // Seed openrouter so ProviderRegistry.refresh() picks it up, then GET
        // /api/providers must surface it. Exercises the full list+map+toJson
        // path that the 0%-covered lambda$0 lives inside.
        login();
        ConfigService.set("provider.openrouter.baseUrl", "http://127.0.0.1:1/api/v1");
        ConfigService.set("provider.openrouter.apiKey", "sk-test");
        ConfigService.set("provider.openrouter.models", "[]");
        llm.ProviderRegistry.refresh();
        var resp = GET("/api/providers");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"openrouter\""),
                "seeded provider must appear in listing: " + body);
    }

    // --- models (GET) + addModel (POST) ---

    /** Mark test-provider configured so the {name} guard passes. */
    private void configureProvider() {
        ConfigService.set("provider.test-provider.baseUrl", "https://example.invalid/v1");
        ConfigService.set("provider.test-provider.apiKey", "sk-test");
    }

    @Test
    void modelsRequiresAuth() {
        assertEquals(401, GET("/api/providers/test-provider/models").status.intValue());
    }

    @Test
    void addModelRequiresAuth() {
        var resp = POST("/api/providers/test-provider/models",
                "application/json", "{\"id\":\"gpt-x\"}");
        assertEquals(401, resp.status.intValue());
    }

    @Test
    void modelsReturns404WhenProviderNotConfigured() {
        login();
        assertEquals(404, GET("/api/providers/test-provider/models").status.intValue());
    }

    @Test
    void addModelReturns404WhenProviderNotConfigured() {
        login();
        var resp = POST("/api/providers/test-provider/models",
                "application/json", "{\"id\":\"gpt-x\"}");
        assertEquals(404, resp.status.intValue());
    }

    @Test
    void modelsReturnsEmptyForConfiguredProviderWithNoModels() {
        login();
        configureProvider();
        var resp = GET("/api/providers/test-provider/models");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"count\":0"), "expected count 0: " + body);
        assertTrue(body.contains("\"models\":[]"), "expected empty models: " + body);
    }

    @Test
    void addModelThenModelsListsIt() {
        login();
        configureProvider();

        var add = POST("/api/providers/test-provider/models",
                "application/json",
                "{\"id\":\"vendor/gpt-x\",\"name\":\"GPT X\"}");
        assertIsOk(add);
        var addBody = getContent(add);
        assertTrue(addBody.contains("\"vendor/gpt-x\""), "add response missing id: " + addBody);
        assertTrue(addBody.contains("\"count\":1"), "add response missing count: " + addBody);

        var list = GET("/api/providers/test-provider/models");
        assertIsOk(list);
        var listBody = getContent(list);
        assertTrue(listBody.contains("\"id\":\"vendor/gpt-x\""), "list missing id: " + listBody);
        assertTrue(listBody.contains("\"name\":\"GPT X\""), "list missing name: " + listBody);
    }

    @Test
    void addModelPersistsAnExplicitThinkingLadder() {
        // Ladders are not uniform — GLM-5.3 takes low/high/max with no medium rung —
        // and an unlisted level is answered 200 and billed at the vendor default
        // rather than rejected. Dropping the field on save silently collapsed every
        // model to DEFAULT_THINKING_LEVELS.
        login();
        configureProvider();

        var add = POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"glm-5.3-flash\",\"supportsThinking\":true,\"alwaysThinks\":true,"
                        + "\"thinkingLevels\":[\"low\",\"high\",\"max\"]}");
        assertIsOk(add);

        var stored = ConfigService.get("provider.test-provider.models");
        assertTrue(stored.contains("\"thinkingLevels\":[\"low\",\"high\",\"max\"]"),
                "ladder must survive the save verbatim and in order: " + stored);
    }

    @Test
    void addModelDropsBlankLadderEntries() {
        login();
        configureProvider();

        var add = POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"m\",\"supportsThinking\":true,"
                        + "\"thinkingLevels\":[\" low \",\"\",\"   \",\"max\"]}");
        assertIsOk(add);

        var stored = ConfigService.get("provider.test-provider.models");
        assertTrue(stored.contains("\"thinkingLevels\":[\"low\",\"max\"]"),
                "blank rungs must be dropped and survivors trimmed: " + stored);
    }

    @Test
    void addModelOmitsTheLadderWhenNotSupplied() {
        // Absent must stay absent so effectiveThinkingLevels() keeps supplying the
        // shared default — writing an empty array would read as "no levels at all".
        login();
        configureProvider();

        var add = POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"m\",\"supportsThinking\":true}");
        assertIsOk(add);

        var stored = ConfigService.get("provider.test-provider.models");
        assertFalse(stored.contains("thinkingLevels"),
                "no ladder supplied means no ladder stored: " + stored);
    }

    @Test
    void addModelDerivesNameFromIdWhenOmitted() {
        login();
        configureProvider();

        var add = POST("/api/providers/test-provider/models",
                "application/json", "{\"id\":\"vendor/gpt-x\"}");
        assertIsOk(add);
        // name defaults to the last path segment of the id.
        assertTrue(getContent(add).contains("\"name\":\"gpt-x\""),
                "expected derived name 'gpt-x': " + getContent(add));
    }

    @Test
    void addModelReturns409OnDuplicateId() {
        login();
        configureProvider();
        ConfigService.set("provider.test-provider.models",
                "[{\"id\":\"gpt-x\",\"name\":\"GPT X\"}]");

        var resp = POST("/api/providers/test-provider/models",
                "application/json", "{\"id\":\"gpt-x\"}");
        assertEquals(409, resp.status.intValue());
    }

    @Test
    void addModelReportsAWriteTheConfigRulesRefuseAndStoresNothing() {
        // A base URL saved before the name was reserved: set() runs no write rule, as that row's own save did not.
        var provider = services.decision.BasetenDecision.PROVIDER;
        login();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:1/v1");
        try {
            var resp = POST("/api/providers/" + provider + "/models", "application/json", "{\"id\":\"jf294-model\"}");

            var body = JsonParser.parseString(getContent(resp)).getAsJsonObject();
            assertEquals(java.util.List.of("400", "invalid_request",
                            "The provider name 'baseten-decision' is reserved for the model router's Baseten classifier."),
                    java.util.List.of(String.valueOf(resp.status), String.valueOf(body.get("code")).replace("\"", ""),
                            String.valueOf(body.get("message")).replace("\"", "")));
            assertNull(ConfigService.get("provider." + provider + ".models"));
        } finally {
            ConfigService.delete("provider." + provider + ".baseUrl");
            ConfigService.delete("provider." + provider + ".models");
            llm.ProviderRegistry.refresh();
        }
    }

    @Test
    void addModelPersistsOptionalFieldsAndStripsUnsetPrices() {
        login();
        configureProvider();

        var add = POST("/api/providers/test-provider/models",
                "application/json",
                "{\"id\":\"gpt-x\",\"contextWindow\":128000,\"supportsVision\":true,\"promptPrice\":1.5}");
        assertIsOk(add);

        // Verify the persisted JSON: contextWindow + supportsVision + the one set
        // price are present; the three unset prices are omitted entirely.
        var saved = ConfigService.get("provider.test-provider.models");
        assertTrue(saved.contains("\"contextWindow\":128000"), "missing contextWindow: " + saved);
        assertTrue(saved.contains("\"supportsVision\":true"), "missing supportsVision: " + saved);
        assertTrue(saved.contains("\"promptPrice\":1.5"), "missing promptPrice: " + saved);
        assertFalse(saved.contains("completionPrice"), "unset price should be stripped: " + saved);
    }

    // --- refreshPrices ---

    @Test
    void refreshPricesRequiresAuth() {
        assertEquals(401, POST("/api/providers/refresh-prices",
                "application/json", "{}").status.intValue());
    }

    @Test
    void refreshPricesReturnsEnvelopeShape() {
        login();
        var resp = POST("/api/providers/refresh-prices", "application/json", "{}");
        assertIsOk(resp);
        var body = getContent(resp);
        // Response shape: skipped + providersScanned + modelsUpdated + warnings.
        assertTrue(body.contains("\"skipped\""), "envelope missing skipped: " + body);
        assertTrue(body.contains("\"providersScanned\""), "envelope missing providersScanned: " + body);
        assertTrue(body.contains("\"modelsUpdated\""), "envelope missing modelsUpdated: " + body);
    }

    // --- discoverModels: the switch over DiscoveryResult (past both 400 guards) ---

    private static void enqueueJson(mockwebserver3.MockWebServer server, int code, String json) {
        var buf = new okio.Buffer();
        buf.writeUtf8(json);
        server.enqueue(new mockwebserver3.MockResponse.Builder()
                .code(code).addHeader("Content-Type", "application/json").body(buf).build());
    }

    @Test
    void discoverModelsReturnsOkCatalogFromLiveApi() throws Exception {
        // Past both the baseUrl and apiKey guards, discover() runs and the
        // DiscoveryResult.Ok switch arm renders the normalized catalog + count.
        // Every existing discoverModels test stops at a 400 guard, so this is
        // the only path that exercises the Ok arm.
        login();
        try (var server = new mockwebserver3.MockWebServer()) {
            server.start();
            ConfigService.set("provider.test-provider.baseUrl", server.url("/").toString());
            ConfigService.set("provider.test-provider.apiKey", "sk-test");
            enqueueJson(server, 200,
                    "{\"data\":[{\"id\":\"acme/talker-one\"},{\"id\":\"acme/talker-two\"}]}");

            var resp = POST("/api/providers/test-provider/discover-models",
                    "application/json", "{}");
            assertIsOk(resp);
            assertContentType("application/json", resp);
            var body = getContent(resp);
            assertTrue(body.contains("\"count\":2"), "both live models counted: " + body);
            assertTrue(body.contains("acme/talker-one"), "first model present: " + body);
            assertTrue(body.contains("acme/talker-two"), "second model present: " + body);
        }
    }

    @Test
    void discoverModelsReturns502WhenUpstreamErrors() throws Exception {
        // The DiscoveryResult.Error arm maps the service's status code straight
        // to the HTTP response (502 for a non-200 upstream) with code=upstream_error.
        login();
        try (var server = new mockwebserver3.MockWebServer()) {
            server.start();
            ConfigService.set("provider.test-provider.baseUrl", server.url("/").toString());
            ConfigService.set("provider.test-provider.apiKey", "sk-test");
            enqueueJson(server, 500, "{\"error\":\"boom\"}");

            var resp = POST("/api/providers/test-provider/discover-models",
                    "application/json", "{}");
            assertEquals(502, resp.status.intValue());
            assertTrue(getContent(resp).contains("\"code\":\"upstream_error\""),
                    "error body must carry the upstream_error code: " + getContent(resp));
        }
    }

    /**
     * JCLAW-1131 AC4: a test-connection failure names the provider and offers the retry path
     * rather than surfacing the raw upstream status. The wire code stays upstream_error so no
     * client branch moves; only the template it carries becomes specific.
     */
    @Test
    void discoverModelsNamesTheProviderOnAnAuthFailure() throws Exception {
        login();
        try (var server = new mockwebserver3.MockWebServer()) {
            server.start();
            ConfigService.set("provider.test-provider.baseUrl", server.url("/").toString());
            ConfigService.set("provider.test-provider.apiKey", "sk-wrong");
            enqueueJson(server, 401, "{\"error\":\"invalid_api_key\"}");

            var resp = POST("/api/providers/test-provider/discover-models",
                    "application/json", "{}");
            var body = getContent(resp);
            assertEquals(502, resp.status.intValue());
            assertTrue(body.contains("\"code\":\"upstream_error\""), body);
            assertTrue(body.contains("test-provider"),
                    "the remedy must name the provider, not just the status: " + body);
            assertTrue(body.contains("Settings"),
                    "the remedy must point at where the key is set: " + body);
        }
    }

    /**
     * A non-auth upstream failure falls to the generic model-call remedy rather than telling the
     * operator to check a key that is fine — the wrong remedy is worse than a vague one.
     */
    @Test
    void discoverModelsDoesNotBlameTheKeyOnAServerError() throws Exception {
        login();
        try (var server = new mockwebserver3.MockWebServer()) {
            server.start();
            ConfigService.set("provider.test-provider.baseUrl", server.url("/").toString());
            ConfigService.set("provider.test-provider.apiKey", "sk-test");
            enqueueJson(server, 500, "{\"error\":\"boom\"}");

            var body = getContent(POST("/api/providers/test-provider/discover-models",
                    "application/json", "{}"));
            assertFalse(body.contains("rejected the API key"),
                    "a 500 is not a key problem: " + body);
        }
    }

    /**
     * A refused base URL never reached the provider, so its template points at the URL and offers
     * no retry — the SPA shows a Retry button only where one can help, and repeating this cannot.
     */
    @Test
    void discoverModelsPointsARefusedBaseUrlAtTheUrlWithNoRetry() {
        login();
        ConfigService.set("provider.test-provider.baseUrl", "http://169.254.169.254/");
        ConfigService.set("provider.test-provider.apiKey", "sk-test");

        var resp = POST("/api/providers/test-provider/discover-models", "application/json", "{}");
        var body = getContent(resp);
        assertEquals(400, resp.status.intValue(), body);
        var template = JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("template");
        assertTrue(template.get("whatToCheck").getAsString().contains("base URL"), body);
        assertTrue(template.get("howToRetry").isJsonNull(), "retrying a refused URL cannot help: " + body);
        assertFalse(body.contains("status page"), "nothing upstream failed: " + body);
    }

    // --- reachable: the live-probe path (baseUrl configured, not the "not configured" short-circuit) ---

    @Test
    void reachableReportsReachableWhenModelsEndpointResponds() throws Exception {
        // baseUrl set → the not-configured short-circuit is skipped and the real
        // probe runs. A 200 /models with a data array yields reachable=true and a
        // model count equal to the array size.
        login();
        try (var server = new mockwebserver3.MockWebServer()) {
            server.start();
            ConfigService.set("provider.vllm.baseUrl", server.url("/").toString());
            enqueueJson(server, 200, "{\"data\":[{\"id\":\"m1\"},{\"id\":\"m2\"}]}");

            var resp = GET("/api/providers/vllm/reachable");
            assertIsOk(resp);
            var body = getContent(resp);
            assertTrue(body.contains("\"reachable\":true"), "probe hit a live endpoint: " + body);
            assertTrue(body.contains("\"modelCount\":2"), "modelCount reflects the data array: " + body);
        }
    }

    @Test
    void reachableReportsUnreachableWithReasonWhenEndpointErrors() throws Exception {
        // A configured-but-erroring endpoint stays HTTP 200 (never an error) with
        // reachable=false and a reason naming the upstream status, so the UI can
        // render a hint. Distinct from the "not configured" reason.
        login();
        try (var server = new mockwebserver3.MockWebServer()) {
            server.start();
            ConfigService.set("provider.vllm.baseUrl", server.url("/").toString());
            enqueueJson(server, 503, "unavailable");

            var resp = GET("/api/providers/vllm/reachable");
            assertIsOk(resp);
            var body = getContent(resp);
            assertTrue(body.contains("\"reachable\":false"), "erroring endpoint is not reachable: " + body);
            assertTrue(body.contains("HTTP 503"), "reason names the upstream status: " + body);
            assertFalse(body.contains("not configured"),
                    "a configured endpoint must not report 'not configured': " + body);
        }
    }

    // --- models (GET): parse-array edge cases (non-object rows, blank ids, non-array config) ---

    @Test
    void modelsSkipsNonObjectAndBlankIdEntries() {
        login();
        configureProvider();
        // A number row (not an object), a blank-id object, and one real model.
        ConfigService.set("provider.test-provider.models",
                "[123, {\"id\":\"\"}, {\"id\":\"vendor/real\"}]");

        var resp = GET("/api/providers/test-provider/models");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"count\":1"), "only the valid row survives: " + body);
        assertTrue(body.contains("\"id\":\"vendor/real\""), "real model present: " + body);
        // No display name in the stored row → deriveName picks the last path segment.
        assertTrue(body.contains("\"name\":\"real\""), "name derived from id: " + body);
    }

    @Test
    void modelsReturnsEmptyWhenConfigIsNotJsonArray() {
        // parseModelsArray parses a valid-but-non-array config (a JSON object) and
        // returns an empty array rather than throwing.
        login();
        configureProvider();
        ConfigService.set("provider.test-provider.models", "{\"not\":\"an array\"}");

        var resp = GET("/api/providers/test-provider/models");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"count\":0"),
                "non-array config yields zero models: " + getContent(resp));
    }

    @Test
    void modelsReturnsEmptyWhenConfigIsMalformedJson() {
        // parseModelsArray's catch arm: unparseable JSON degrades to an empty list.
        login();
        configureProvider();
        ConfigService.set("provider.test-provider.models", "{oops not json");

        var resp = GET("/api/providers/test-provider/models");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"count\":0"),
                "malformed config yields zero models: " + getContent(resp));
    }

    // --- addModel: id-validation sub-branches + buildModelObject branches ---

    /**
     * addModel rejects a missing, explicit-null, or blank id with 400 — one
     * behavior, three malformed bodies (was three near-identical tests; S5976).
     */
    @ParameterizedTest(name = "addModelReturns400For[{0}]")
    @CsvSource(delimiter = '|', value = {
            "MissingId    | {\"name\":\"no id here\"}",
            "ExplicitNull | {\"id\":null}",
            "BlankId      | {\"id\":\"   \"}"
    })
    void addModelReturns400ForInvalidId(String label, String body) {
        login();
        configureProvider();
        var resp = POST("/api/providers/test-provider/models",
                "application/json", body);
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void addModelPersistsAlwaysThinksWhenThinkingEnabled() {
        // buildModelObject only writes alwaysThinks when supportsThinking is also
        // true (alwaysThinks ⇒ supportsThinking). Both-true is the only path that
        // emits the field.
        login();
        configureProvider();
        var add = POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"reasoner\",\"supportsThinking\":true,\"alwaysThinks\":true}");
        assertIsOk(add);
        var saved = ConfigService.get("provider.test-provider.models");
        assertTrue(saved.contains("\"supportsThinking\":true"), "thinking persisted: " + saved);
        assertTrue(saved.contains("\"alwaysThinks\":true"), "alwaysThinks persisted: " + saved);
    }

    @Test
    void addModelOmitsAlwaysThinksWhenThinkingWithoutAlwaysThinks() {
        // supportsThinking=true but alwaysThinks unset → the field is omitted.
        login();
        configureProvider();
        var add = POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"thinker\",\"supportsThinking\":true}");
        assertIsOk(add);
        var saved = ConfigService.get("provider.test-provider.models");
        assertTrue(saved.contains("\"supportsThinking\":true"), "thinking persisted: " + saved);
        assertFalse(saved.contains("alwaysThinks"),
                "alwaysThinks must be omitted when not always-thinking: " + saved);
    }

    @Test
    void addModelTreatsNonNumericPriceAsUnsetAndStripsIt() {
        // optPrice catches NumberFormatException on a non-numeric price and returns
        // -1, so addPriceIfSet omits the field (never poisoning the cost fallbacks).
        login();
        configureProvider();
        var add = POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"m\",\"promptPrice\":\"abc\"}");
        assertIsOk(add);
        var saved = ConfigService.get("provider.test-provider.models");
        assertFalse(saved.contains("promptPrice"),
                "a non-numeric price must be stripped, not persisted: " + saved);
    }

    @Test
    void addModelWritesSupportsVideoAndSupportsToolsAsTheSettingsFormDoes() {
        login();
        configureProvider();

        assertIsOk(POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"m\",\"supportsVideo\":true,\"supportsTools\":false}"));

        assertEquals(json("[{\"id\":\"m\",\"name\":\"m\",\"contextWindow\":0,\"maxTokens\":0,\"supportsThinking\":false,"
                        + "\"supportsVision\":false,\"supportsAudio\":false,\"supportsVideo\":true,\"supportsTools\":false}]"),
                storedModels());
    }

    // --- updateModel (PUT) and deleteModel (DELETE), JF-720 ---

    private static final String MODELS_KEY = "provider.test-provider.models";
    private static final String MODELS_URL = "/api/providers/test-provider/models/";
    private static final String ENTRY_A = "{\"id\":\"vendor/a\",\"name\":\"A\",\"contextWindow\":200000,\"maxTokens\":8000,"
            + "\"supportsThinking\":true,\"alwaysThinks\":true,\"thinkingLevels\":[\"low\",\"high\"],\"supportsVision\":false,"
            + "\"supportsAudio\":false,\"promptPrice\":0.3,\"completionPrice\":1.2,\"pricingNote\":\"kept\"}";
    private static final String ENTRY_B = "{\"id\":\"vendor/b\",\"name\":\"B\",\"contextWindow\":1000}";

    @Test
    void updateModelRequiresAuth() {
        assertEquals(401, PUT(MODELS_URL + "vendor/a", "application/json", "{}").status.intValue());
    }

    @Test
    void deleteModelRequiresAuth() {
        assertEquals(401, DELETE(MODELS_URL + "vendor/a").status.intValue());
    }

    @Test
    void updateAndDeleteOfAnUnconfiguredProviderAreNotFound() {
        login();
        var notConfigured = List.of("404", "not_found", "Provider 'test-provider' is not configured");
        assertEquals(List.of(notConfigured, notConfigured), List.of(
                statusCodeAndMessage(PUT(MODELS_URL + "vendor/a", "application/json", "{\"name\":\"x\"}")),
                statusCodeAndMessage(DELETE(MODELS_URL + "vendor/a"))));
    }

    @Test
    void updateChangesOnlyTheFieldsItNamesAndKeepsTheRestAsStored() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_A + "," + ENTRY_B + "]");

        var resp = PUT(MODELS_URL + "vendor/a", "application/json",
                "{\"contextWindow\":1000000,\"name\":\"MiniMax M4\"}");

        var updated = ENTRY_A.replace("\"name\":\"A\"", "\"name\":\"MiniMax M4\"")
                .replace("\"contextWindow\":200000", "\"contextWindow\":1000000");
        assertIsOk(resp);
        assertEquals(json("{\"provider\":\"test-provider\",\"model\":" + updated + ",\"count\":2}"), json(getContent(resp)));
        assertEquals(json("[" + updated + "," + ENTRY_B + "]"), storedModels());
    }

    @Test
    void updateRemovesAPriceSentAsNullAndStoresAPriceSentAsANumber() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_A + "]");

        assertIsOk(PUT(MODELS_URL + "vendor/a", "application/json", "{\"promptPrice\":null,\"completionPrice\":2.5}"));

        assertEquals(json("[" + ENTRY_A.replace("\"promptPrice\":0.3,", "")
                .replace("\"completionPrice\":1.2", "\"completionPrice\":2.5,\"operatorPrices\":[\"completionPrice\"]")
                + "]"), storedModels());
    }

    @Test
    void aPriceTheOperatorSetsIsRecordedAsTheirsAndOneTheyClearIsNotAnyMore() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_A.replace("\"pricingNote\":\"kept\"", "\"pricingNote\":\"kept\",\"operatorPrices\":[\"promptPrice\"]") + "]");

        assertIsOk(PUT(MODELS_URL + "vendor/a", "application/json", "{\"promptPrice\":null,\"cachedReadPrice\":0.03}"));

        assertEquals(json("[" + ENTRY_A.replace("\"promptPrice\":0.3,", "")
                .replace("\"pricingNote\":\"kept\"", "\"pricingNote\":\"kept\",\"cachedReadPrice\":0.03,"
                        + "\"operatorPrices\":[\"cachedReadPrice\"]") + "]"), storedModels());
    }

    @Test
    void pricesSentAsDiscoveredAreLeftForThePriceRefreshToKeepCurrent() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        assertIsOk(PUT(MODELS_URL + "vendor/b", "application/json",
                "{\"promptPrice\":0.4,\"completionPrice\":1.6,\"priceSource\":\"discovered\"}"));

        assertEquals(json("[{\"id\":\"vendor/b\",\"name\":\"B\",\"contextWindow\":1000,\"promptPrice\":0.4,"
                + "\"completionPrice\":1.6}]"), storedModels());
    }

    @Test
    void addingAModelRecordsItsPricesAsTheOperatorsUnlessTheyWereDiscovered() {
        login();
        configureProvider();

        assertIsOk(POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"typed\",\"promptPrice\":1.5,\"completionPrice\":null,\"priceSource\":\"operator\"}"));
        assertIsOk(POST("/api/providers/test-provider/models", "application/json",
                "{\"id\":\"found\",\"promptPrice\":0.4,\"priceSource\":\"discovered\"}"));

        var defaults = "\"contextWindow\":0,\"maxTokens\":0,\"supportsThinking\":false,\"supportsVision\":false,"
                + "\"supportsAudio\":false,\"supportsVideo\":false";
        assertEquals(json("[{\"id\":\"typed\",\"name\":\"typed\"," + defaults + ",\"promptPrice\":1.5,"
                + "\"operatorPrices\":[\"promptPrice\"]},"
                + "{\"id\":\"found\",\"name\":\"found\"," + defaults + ",\"promptPrice\":0.4}]"), storedModels());
    }

    @Test
    void aPriceSourceOtherThanOperatorOrDiscoveredIsRefusedAndStoresNothing() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        var resp = PUT(MODELS_URL + "vendor/b", "application/json", "{\"promptPrice\":0.4,\"priceSource\":\"litellm\"}");

        assertEquals(List.of("400", "invalid_request", "'priceSource' must be \"operator\" or \"discovered\""),
                statusCodeAndMessage(resp));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @Test
    void updateTurningThinkingOffDropsAlwaysThinksAndTheLadder() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_A + "]");

        assertIsOk(PUT(MODELS_URL + "vendor/a", "application/json", "{\"supportsThinking\":false}"));

        assertEquals(json("[" + ENTRY_A.replace("\"supportsThinking\":true,\"alwaysThinks\":true,"
                + "\"thinkingLevels\":[\"low\",\"high\"]", "\"supportsThinking\":false") + "]"), storedModels());
    }

    @Test
    void updateWritesSupportsVideoAndSupportsToolsAsTheSettingsFormDoes() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        assertIsOk(PUT(MODELS_URL + "vendor/b", "application/json", "{\"supportsVideo\":true,\"supportsTools\":false}"));
        var withToolsOff = storedModels();
        // Absent supportsTools reads as supported, so the form writes the key only to say no.
        assertIsOk(PUT(MODELS_URL + "vendor/b", "application/json", "{\"supportsTools\":true}"));

        var b = "{\"id\":\"vendor/b\",\"name\":\"B\",\"contextWindow\":1000,\"supportsVideo\":true";
        assertEquals(List.of(json("[" + b + ",\"supportsTools\":false}]"), json("[" + b + "}]")),
                List.of(withToolsOff, storedModels()));
    }

    @Test
    void updateOfAModelTheProviderDoesNotListIsNotFoundAndStoresNothing() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        var resp = PUT(MODELS_URL + "vendor/a", "application/json", "{\"name\":\"x\"}");

        assertEquals(List.of("404", "not_found", "Provider 'test-provider' lists no model 'vendor/a'"),
                statusCodeAndMessage(resp));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @Test
    void updateNamingAnotherIdIsRefusedAndStoresNothing() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        var resp = PUT(MODELS_URL + "vendor/b", "application/json", "{\"id\":\"vendor/c\",\"name\":\"C\"}");

        assertEquals(List.of("400", "invalid_request",
                        "A model's id cannot change: delete 'vendor/b' and add 'vendor/c' instead"),
                statusCodeAndMessage(resp));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @Test
    void updateNamingItsOwnIdChangesTheOtherFields() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        assertIsOk(PUT(MODELS_URL + "vendor/b", "application/json", "{\"id\":\"vendor/b\",\"maxTokens\":4096}"));

        assertEquals(json("[{\"id\":\"vendor/b\",\"name\":\"B\",\"contextWindow\":1000,\"maxTokens\":4096}]"), storedModels());
    }

    @Test
    void updateSetsEveryModelFieldInOneRequest() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        assertIsOk(PUT(MODELS_URL + "vendor/b", "application/json", "{\"name\":\"B Pro\",\"contextWindow\":1000000,"
                + "\"maxTokens\":131072,\"supportsThinking\":true,\"alwaysThinks\":true,\"thinkingLevels\":[\"low\",\"max\"],"
                + "\"supportsVision\":true,\"supportsAudio\":true,\"supportsVideo\":true,\"supportsTools\":false,"
                + "\"promptPrice\":0.3,\"completionPrice\":1.2,\"cachedReadPrice\":0.03,\"cacheWritePrice\":0.375}"));

        assertEquals(json("[{\"id\":\"vendor/b\",\"name\":\"B Pro\",\"contextWindow\":1000000,\"maxTokens\":131072,"
                + "\"supportsThinking\":true,\"alwaysThinks\":true,\"thinkingLevels\":[\"low\",\"max\"],"
                + "\"supportsVision\":true,\"supportsAudio\":true,\"supportsVideo\":true,\"supportsTools\":false,"
                + "\"promptPrice\":0.3,\"completionPrice\":1.2,\"cachedReadPrice\":0.03,\"cacheWritePrice\":0.375,"
                + "\"operatorPrices\":[\"cacheWritePrice\",\"cachedReadPrice\",\"completionPrice\",\"promptPrice\"]}]"),
                storedModels());
    }

    private static final List<String> NEEDS_THINKING = List.of("400", "invalid_request",
            "'alwaysThinks' and 'thinkingLevels' need a model that supports thinking: send \"supportsThinking\": true "
                    + "with them");

    @Test
    void updateRefusesAlwaysThinksOnAModelThatDoesNotThinkAndStoresNothing() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        var resp = PUT(MODELS_URL + "vendor/b", "application/json", "{\"alwaysThinks\":true}");

        assertEquals(NEEDS_THINKING, statusCodeAndMessage(resp));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @Test
    void updateRefusesAThinkingLadderOnAModelThatDoesNotThinkAndStoresNothing() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        var resp = PUT(MODELS_URL + "vendor/b", "application/json", "{\"thinkingLevels\":[\"low\",\"high\"]}");

        assertEquals(NEEDS_THINKING, statusCodeAndMessage(resp));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @Test
    void updateRefusesAlwaysThinksSentWithThinkingTurnedOffAndStoresNothing() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_A + "]");

        var resp = PUT(MODELS_URL + "vendor/a", "application/json", "{\"supportsThinking\":false,\"alwaysThinks\":true}");

        assertEquals(NEEDS_THINKING, statusCodeAndMessage(resp));
        assertEquals(json("[" + ENTRY_A + "]"), storedModels());
    }

    @Test
    void updateTurnsThinkingOnWithAlwaysThinksAndALadderInOneRequest() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        assertIsOk(PUT(MODELS_URL + "vendor/b", "application/json",
                "{\"supportsThinking\":true,\"alwaysThinks\":true,\"thinkingLevels\":[\"low\",\"max\"]}"));

        assertEquals(json("[{\"id\":\"vendor/b\",\"name\":\"B\",\"contextWindow\":1000,\"supportsThinking\":true,"
                + "\"alwaysThinks\":true,\"thinkingLevels\":[\"low\",\"max\"]}]"), storedModels());
    }

    @Test
    void updateTurningThinkingOffWithTheFlagAndLadderClearedIsAccepted() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_A + "]");

        // What the Settings form sends when the operator unticks thinking.
        assertIsOk(PUT(MODELS_URL + "vendor/a", "application/json",
                "{\"supportsThinking\":false,\"alwaysThinks\":false,\"thinkingLevels\":[]}"));

        assertEquals(json("[" + ENTRY_A.replace("\"supportsThinking\":true,\"alwaysThinks\":true,"
                + "\"thinkingLevels\":[\"low\",\"high\"]", "\"supportsThinking\":false") + "]"), storedModels());
    }

    @Test
    void addRefusesAlwaysThinksOrALadderWithoutThinkingAndAddsNothing() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        assertEquals(List.of(NEEDS_THINKING, NEEDS_THINKING), List.of(
                statusCodeAndMessage(POST("/api/providers/test-provider/models", "application/json",
                        "{\"id\":\"m\",\"alwaysThinks\":true}")),
                statusCodeAndMessage(POST("/api/providers/test-provider/models", "application/json",
                        "{\"id\":\"m\",\"supportsThinking\":false,\"thinkingLevels\":[\"high\"]}"))));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @Test
    void updateWithNoJsonObjectBodyIsRefused() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        var resp = PUT(MODELS_URL + "vendor/b", "application/json", "[]");

        assertEquals(List.of("400", "invalid_request", "The body must be a JSON object of the fields to change"),
                statusCodeAndMessage(resp));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @Test
    void updateAndDeleteReportAWriteTheConfigRulesRefuseAndStoreNothing() {
        // A list saved before the name was reserved: set() runs no write rule, as that row's own save did not.
        var provider = services.decision.BasetenDecision.PROVIDER;
        var key = "provider." + provider + ".models";
        login();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set(key, "[{\"id\":\"jf720-model\"}]");
        try {
            var refusal = List.of("400", "invalid_request",
                    "The provider name 'baseten-decision' is reserved for the model router's Baseten classifier.");
            var url = "/api/providers/" + provider + "/models/jf720-model";

            assertEquals(List.of(refusal, refusal), List.of(
                    statusCodeAndMessage(PUT(url, "application/json", "{\"name\":\"x\"}")),
                    statusCodeAndMessage(DELETE(url))));
            assertEquals("[{\"id\":\"jf720-model\"}]", ConfigService.get(key));
        } finally {
            ConfigService.delete("provider." + provider + ".baseUrl");
            ConfigService.delete(key);
            llm.ProviderRegistry.refresh();
        }
    }

    @Test
    void deleteRemovesTheOneEntryWhoseIdHasASlashAndAColonAndKeepsTheOthersInOrder() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_A + ",{\"id\":\"vendor/m4-20261203:nitro\"}," + ENTRY_B + "]");

        var resp = DELETE(MODELS_URL + "vendor/m4-20261203:nitro");

        assertIsOk(resp);
        assertEquals(json("{\"provider\":\"test-provider\",\"removed\":\"vendor/m4-20261203:nitro\",\"count\":2,"
                + "\"clearedChats\":[]}"), json(getContent(resp)));
        assertEquals(json("[" + ENTRY_A + "," + ENTRY_B + "]"), storedModels());
    }

    @Test
    void deleteOfAModelTheProviderDoesNotListIsNotFound() {
        login();
        configureProvider();
        seedModels("[" + ENTRY_B + "]");

        assertEquals(List.of("404", "not_found", "Provider 'test-provider' lists no model 'vendor/a'"),
                statusCodeAndMessage(DELETE(MODELS_URL + "vendor/a")));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @ParameterizedTest(name = "deleteIsRefusedWhileAnAgentsSlotNamesTheModel[{0}]")
    @CsvSource({"modelId", "fallbackModelId", "compactionModel", "memoryAutocaptureModel"})
    void deleteIsRefusedWhileAnAgentsSlotNamesTheModel(String field) {
        login();
        configureProvider();
        seedModels("[{\"id\":\"m\"}," + ENTRY_B + "]");
        var agentId = seedAgent("jf720-agent", field);

        var resp = DELETE(MODELS_URL + "m");

        assertRefusedNaming(resp, "[{\"kind\":\"agent\",\"id\":\"" + agentId + "\",\"name\":\"jf720-agent\","
                + "\"field\":\"" + field + "\"}]");
        assertEquals(json("[{\"id\":\"m\"}," + ENTRY_B + "]"), storedModels());
    }

    @Test
    void deleteSucceedsOnceTheReferenceIsRepointed() {
        login();
        configureProvider();
        seedModels("[{\"id\":\"m\"}," + ENTRY_B + "]");
        var agentId = seedAgent("jf720-repointed", "fallbackModelId");
        assertEquals(409, DELETE(MODELS_URL + "m").status.intValue());

        Tx.run(() -> {
            Agent agent = Agent.findById(agentId);
            agent.fallbackModelId = "vendor/b";
            agent.save();
        });

        assertIsOk(DELETE(MODELS_URL + "m"));
        assertEquals(json("[" + ENTRY_B + "]"), storedModels());
    }

    @Test
    void deleteIsRefusedWhileALiveTaskPinsTheModelButNotWhileAFinishedOneDoes() {
        login();
        configureProvider();
        seedModels("[{\"id\":\"m\"}]");
        var agentId = seedAgent("jf720-tasks", null);
        var live = new java.util.ArrayList<String>();
        for (var status : Task.Status.values()) {
            var id = seedTask(agentId, "jf720-" + status, status);
            if (status != Task.Status.COMPLETED && status != Task.Status.CANCELLED && status != Task.Status.FAILED) {
                live.add("{\"kind\":\"task\",\"id\":\"" + id + "\",\"name\":\"jf720-" + status + "\",\"field\":\"modelId\"}");
            }
        }

        assertRefusedNaming(DELETE(MODELS_URL + "m"), "[" + String.join(",", live) + "]");
        assertEquals(json("[{\"id\":\"m\"}]"), storedModels());
    }

    @ParameterizedTest(name = "deleteIsRefusedWhileASettingNamesTheModel[{1}]")
    @CsvSource(delimiter = '|', value = {
            "subagent.modelProvider             | subagent.modelId",
            "subagent.acp.modelProvider         | subagent.acp.modelId",
            "caption.provider                   | caption.model",
            "chromeBridge.find.provider         | chromeBridge.find.model",
            "skillsPromotion.provider           | skillsPromotion.model",
            "transcription.diarization.provider | transcription.diarization.model",
            "router.classifier.provider         | router.classifier.model"
    })
    void deleteIsRefusedWhileASettingNamesTheModel(String providerKey, String modelKey) {
        login();
        configureProvider();
        seedModels("[{\"id\":\"m\"}]");
        ConfigService.set(providerKey, "test-provider");
        ConfigService.set(modelKey, "m");

        assertRefusedNaming(DELETE(MODELS_URL + "m"),
                "[{\"kind\":\"setting\",\"id\":\"" + modelKey + "\",\"name\":null,\"field\":null}]");
        assertEquals(json("[{\"id\":\"m\"}]"), storedModels());
    }

    @Test
    void deleteIsRefusedWhileARouterListNamesTheModel() {
        login();
        configureProvider();
        seedModels("[{\"id\":\"m\"}]");
        var list = "[{\"provider\":\"other\",\"model\":\"x\"},{\"provider\":\"test-provider\",\"model\":\"m\"}]";
        ConfigService.set("router.chat.models", list);
        ConfigService.set("router.coding.models", list);
        ConfigService.set("router.summarize.models", "[{\"provider\":\"other\",\"model\":\"m\"}]");

        assertRefusedNaming(DELETE(MODELS_URL + "m"),
                "[{\"kind\":\"setting\",\"id\":\"router.chat.models\",\"name\":null,\"field\":null},"
                        + "{\"kind\":\"setting\",\"id\":\"router.coding.models\",\"name\":null,\"field\":null}]");
    }

    @Test
    void deleteIgnoresTheMemoryEmbeddingAndRerankerSettings() {
        // Their pickers read the provider's live catalog first, so the saved entry is not what they run on.
        login();
        configureProvider();
        seedModels("[{\"id\":\"m\"}]");
        for (var prefix : List.of("memory.jpa.vector.", "memory.rerank.")) {
            ConfigService.set(prefix + "provider", "test-provider");
            ConfigService.set(prefix + "model", "m");
        }

        assertIsOk(DELETE(MODELS_URL + "m"));
        assertEquals(json("[]"), storedModels());
    }

    @Test
    void deleteClearsEveryChatChoiceNamingTheModelAndListsThoseChats() {
        login();
        configureProvider();
        seedModels("[{\"id\":\"vendor/m\"}," + ENTRY_B + "]");
        var agentId = seedAgent("jf720-chats", null);
        var named = List.of(seedChat(agentId, "test-provider", "vendor/m"), seedChat(agentId, "test-provider", "vendor/m"));
        var otherModel = seedChat(agentId, "test-provider", "vendor/b");
        var otherProvider = seedChat(agentId, "other", "vendor/m");

        var resp = DELETE(MODELS_URL + "vendor/m");

        assertIsOk(resp);
        assertEquals(json("{\"provider\":\"test-provider\",\"removed\":\"vendor/m\",\"count\":1,\"clearedChats\":["
                + named.get(0) + "," + named.get(1) + "]}"), json(getContent(resp)));
        assertEquals(Arrays.asList(null, null, "test-provider/vendor/b", "other/vendor/m"),
                chatChoices(named.get(0), named.get(1), otherModel, otherProvider));
    }

    private static void seedModels(String json) {
        ConfigService.set(MODELS_KEY, json);
    }

    private static com.google.gson.JsonElement storedModels() {
        return json(ConfigService.get(MODELS_KEY));
    }

    private static com.google.gson.JsonElement json(String raw) {
        return JsonParser.parseString(raw);
    }

    private static List<String> statusCodeAndMessage(play.mvc.Http.Response resp) {
        var body = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        return List.of(String.valueOf(resp.status), body.get("code").getAsString(), body.get("message").getAsString());
    }

    /** The refusal's fields, and the help the Settings page shows under its message; the envelope's {@code type} is ApiResponses'. */
    private static void assertRefusedNaming(play.mvc.Http.Response resp, String references) {
        var body = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        var owned = new com.google.gson.JsonObject();
        for (var key : List.of("code", "message", "template", "references")) owned.add(key, body.get(key));
        assertEquals(json("{\"code\":\"model_in_use\",\"message\":\"Model 'm' of provider 'test-provider' is still in use: "
                        + "point each reference at another model, then delete it\",\"template\":{"
                        + "\"whatBroke\":\"The model is still in use, so it was not deleted.\","
                        + "\"whatToCheck\":\"The list with this error names each agent, task or setting that still uses the model.\","
                        + "\"howToRetry\":\"Switch each one to another model, then delete the model again.\"},"
                        + "\"references\":" + references + "}"),
                owned);
        assertEquals(409, resp.status.intValue());
    }

    /** An agent on another provider, with {@code field}'s slot, when given, on test-provider's {@code m}. */
    private static Long seedAgent(String name, @org.jspecify.annotations.Nullable String field) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "other";
            agent.modelId = "x";
            agent.enabled = true;
            if (field != null) {
                switch (field) {
                    case "modelId" -> { agent.modelProvider = "test-provider"; agent.modelId = "m"; }
                    case "fallbackModelId" -> { agent.fallbackProvider = "test-provider"; agent.fallbackModelId = "m"; }
                    case "compactionModel" -> { agent.compactionProvider = "test-provider"; agent.compactionModel = "m"; }
                    case "memoryAutocaptureModel" -> {
                        agent.memoryAutocaptureProvider = "test-provider";
                        agent.memoryAutocaptureModel = "m";
                    }
                    default -> throw new IllegalArgumentException(field);
                }
            }
            agent.save();
            return agent.id;
        });
    }

    private static Long seedTask(Long agentId, String name, Task.Status status) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agentId);
            task.name = name;
            task.description = "the prompt of " + name;
            task.type = Task.Type.IMMEDIATE;
            task.status = status;
            task.modelProvider = "test-provider";
            task.modelId = "m";
            task.save();
            return task.id;
        });
    }

    private static Long seedChat(Long agentId, String provider, String modelId) {
        return Tx.run(() -> {
            var chat = ConversationService.create(Agent.findById(agentId), "web", null);
            ConversationService.setModelOverride(chat, provider, modelId);
            return chat.id;
        });
    }

    /** Each chat's saved choice as provider/model, or null where it has none. */
    private static List<String> chatChoices(Long... ids) {
        return Tx.run(() -> {
            var out = new java.util.ArrayList<String>();
            for (var id : ids) {
                Conversation chat = Conversation.findById(id);
                out.add(chat.modelIdOverride == null ? null : chat.modelProviderOverride + "/" + chat.modelIdOverride);
            }
            return out;
        });
    }

    // --- internal providers (JCLAW-936) ---

    @Test
    void listHidesTheLoadTestHarnessProvider() {
        login();
        // Configured exactly as the harness leaves it, including the disabled flag it
        // carries between runs.
        ConfigService.set("provider.loadtest-mock.baseUrl", "http://127.0.0.1:19999/v1");
        ConfigService.set("provider.loadtest-mock.apiKey", "mock");
        ConfigService.set("provider.loadtest-mock.enabled", "false");
        try {
            var body = getContent(GET("/api/providers"));
            assertFalse(body.contains("loadtest-mock"),
                    "the harness provider is not an operator choice: " + body);
        }
        finally {
            ConfigService.delete("provider.loadtest-mock.baseUrl");
            ConfigService.delete("provider.loadtest-mock.apiKey");
            ConfigService.delete("provider.loadtest-mock.enabled");
            ConfigService.clearCache();
        }
    }

    @Test
    void listStillHidesTheHarnessProviderWhileALoadTestIsRunning() {
        login();
        // enabled=true is exactly the state a run leaves it in, which is why the filter
        // keys on the reserved name rather than on the enabled flag.
        ConfigService.set("provider.loadtest-mock.baseUrl", "http://127.0.0.1:19999/v1");
        ConfigService.set("provider.loadtest-mock.apiKey", "mock");
        ConfigService.set("provider.loadtest-mock.enabled", "true");
        try {
            assertFalse(getContent(GET("/api/providers")).contains("loadtest-mock"));
        }
        finally {
            ConfigService.delete("provider.loadtest-mock.baseUrl");
            ConfigService.delete("provider.loadtest-mock.apiKey");
            ConfigService.delete("provider.loadtest-mock.enabled");
            ConfigService.clearCache();
        }
    }

    // --- embedding probe (JCLAW-931) ---
    //
    // The guards are deterministic and covered here. The two paths that depend on a
    // live provider — a real embedding model returning its dimension, and a chat-only
    // model being reported as not serving embeddings — are covered by UAT against the
    // running instance, because ProviderRegistry caches its snapshot for 60s with no
    // reset seam, so a provider configured mid-test is not reliably visible to it.

    @Test
    void embeddingProbeRequiresAuth() {
        var response = POST("/api/providers/test-provider/embedding-probe",
                "application/json", "{\"model\":\"nomic-embed-text\"}");
        assertEquals(401, response.status.intValue());
    }

    @Test
    void embeddingProbeReturns404ForUnconfiguredProvider() {
        login();
        var response = POST("/api/providers/test-provider/embedding-probe",
                "application/json", "{\"model\":\"whatever\"}");
        assertEquals(404, response.status.intValue());
    }

    @Test
    void embeddingProbeReturns400WhenModelMissing() {
        login();
        configureProvider();
        var response = POST("/api/providers/test-provider/embedding-probe",
                "application/json", "{}");
        assertEquals(400, response.status.intValue());
        assertTrue(getContent(response).toLowerCase().contains("model"),
                "error should name the missing field: " + getContent(response));
    }

    @Test
    void embeddingProbeReturns400WhenModelIsBlank() {
        login();
        configureProvider();
        var response = POST("/api/providers/test-provider/embedding-probe",
                "application/json", "{\"model\":\"   \"}");
        assertEquals(400, response.status.intValue());
    }

    @Test
    void embeddingProbeRefusesARemoteProvider() {
        // JCLAW-939: probing sends text to the provider and its answer is what unlocks
        // saving the vector settings, so a remote provider has to be refused here and not
        // only hidden in the Settings picker — this endpoint is reachable directly.
        login();
        configureProvider();   // https://example.invalid/v1
        var response = POST("/api/providers/test-provider/embedding-probe",
                "application/json", "{\"model\":\"nomic-embed-text\"}");
        assertEquals(403, response.status.intValue());
        assertTrue(getContent(response).toLowerCase().contains("local"),
                "the refusal should say why: " + getContent(response));
    }

    @Test
    void embeddingProbeAllowsADeclaredLocalProvider() {
        // Guards against the refusal being unconditional: a declared provider must get past
        // the policy check and fail (if at all) on reachability instead.
        //
        // JCLAW-1102: the loopback address is not what admits it — a cloud API behind a local
        // proxy has one too. Its own provider name, so the sibling refusal test cannot see
        // this declaration in the config rows the tests share.
        login();
        ConfigService.set("provider.test-provider-declared.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.test-provider-declared.local", "true");
        var response = POST("/api/providers/test-provider-declared/embedding-probe",
                "application/json", "{\"model\":\"nomic-embed-text\"}");
        assertNotEquals(403, response.status.intValue(),
                "a declared self-hosted provider must not be refused as remote: " + getContent(response));
    }

    private static boolean substituted(String requested, String served) throws Exception {
        var m = controllers.ApiProvidersController.class.getDeclaredMethod("substituted", String.class, String.class);
        m.setAccessible(true);
        return (boolean) m.invoke(null, requested, served);
    }

    @Test
    void probeRejectsAModelTheProviderSilentlySwapped() throws Exception {
        // Verified against LM Studio: /v1/embeddings ignores the requested model and
        // serves whichever embedding model is loaded, so a chat model id returns a
        // perfectly good 768-dim vector. Only the echoed name reveals the swap.
        assertTrue(substituted("qwen3.5-4b-mlx", "text-embedding-nomic-embed-text-v1.5"));
        assertTrue(substituted("totally-made-up-model-xyz", "text-embedding-nomic-embed-text-v1.5"));
    }

    @Test
    void probeAcceptsTheModelItAskedFor() throws Exception {
        assertFalse(substituted("nomic-embed-text", "nomic-embed-text"));
        assertFalse(substituted("Nomic-Embed-Text", "nomic-embed-text"),
                "case alone is not a substitution");
    }

    @Test
    void probeToleratesProviderSideIdNormalization() throws Exception {
        // A provider that drops or adds a vendor prefix is still serving what was asked
        // for; rejecting that would make legitimate models unselectable.
        assertFalse(substituted("nomic-ai/nomic-embed-text", "nomic-embed-text"));
        assertFalse(substituted("nomic-embed-text", "nomic-ai/nomic-embed-text"));
    }

    @Test
    void probeTreatsASilentProviderAsNoEvidenceOfSubstitution() throws Exception {
        // No model field in the response means the provider did not say, which is not
        // the same as saying something different.
        assertFalse(substituted("some-model", null));
        assertFalse(substituted("some-model", "   "));
    }
}
