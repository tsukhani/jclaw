import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import llm.ProviderRegistry;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.ConfigService;
import services.MainConfigWrites;
import services.Tx;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

/**
 * {@code PATCH /api/config}: the one config write open to an agent, and to no agent but {@code main} (JF-1002).
 *
 * <p>{@code main} itself is not driven over HTTP, since it cannot be seeded per test: {@code RequestPrincipalPolicyTest}
 * pins the {@code isOperatorOrMain} matrix this route asks. Here the operator is allowed and a custom agent refused.
 */
class ApiConfigOpenKeysTest extends FunctionalTest {

    private static final String TEST_PASSWORD = "testpass-123";
    private static final String FIND_PROVIDER = "chromeBridge.find.provider";
    private static final String FIND_MODEL = "chromeBridge.find.model";
    private static final String DIARIZE_PROVIDER = "transcription.diarization.provider";
    private static final String DIARIZE_MODEL = "transcription.diarization.model";
    private static final String MULTIPLIER = "jtokkit.safetyMultiplier.";
    private static final String OPEN_KEYS = "chromeBridge.find.provider, chromeBridge.find.model, subagent.modelProvider, "
            + "subagent.modelId, subagent.acp.modelProvider, subagent.acp.modelId, caption.provider, caption.model, "
            + "skillsPromotion.provider, skillsPromotion.model, transcription.diarization.provider, "
            + "transcription.diarization.model, jtokkit.safetyMultiplier.*";

    /** Provider key to model key, for every model setting the route writes. */
    private static final Map<String, String> PAIRS = pairs();

    private static Map<String, String> pairs() {
        var pairs = new LinkedHashMap<String, String>();
        pairs.put(FIND_PROVIDER, FIND_MODEL);
        pairs.put("subagent.modelProvider", "subagent.modelId");
        pairs.put("subagent.acp.modelProvider", "subagent.acp.modelId");
        pairs.put("caption.provider", "caption.model");
        pairs.put("skillsPromotion.provider", "skillsPromotion.model");
        pairs.put(DIARIZE_PROVIDER, DIARIZE_MODEL);
        return pairs;
    }

    /** What each key this class writes held before it, so a sibling class finds its settings as they were. */
    private final Map<String, String> before = new LinkedHashMap<>();
    private String provider;
    private Long customAgentId;

    @BeforeEach
    void seed() {
        provider = "ock-" + UUID.randomUUID().toString().substring(0, 8);
        PAIRS.forEach((providerKey, modelKey) -> {
            remember(providerKey);
            remember(modelKey);
        });
        remember(MULTIPLIER + "unmatched");
        remember("alerts.delivery");
        customAgentId = Tx.run(() -> {
            before.keySet().forEach(ConfigService::delete);
            seedProvider(provider);
            return customAgent().id;
        });
        ProviderRegistry.refreshNow();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the provider must register");
        AuthFixture.seedAdminPassword(TEST_PASSWORD);
        login();
    }

    @AfterEach
    void cleanUp() {
        clearCookies();
        AuthFixture.clearAdminPassword();
        Tx.run(() -> {
            before.forEach((key, value) -> {
                if (value == null) ConfigService.delete(key);
                else ConfigService.set(key, value);
            });
            ConfigService.entriesUnder("provider." + provider + ".").forEach(row -> ConfigService.delete(row.key()));
            ConfigService.entriesUnder(MULTIPLIER + provider).forEach(row -> ConfigService.delete(row.key()));
        });
        ProviderRegistry.refreshNow();
    }

    // --- a model setting ---

    @Test
    void aStaleModelSettingIsCorrectedInOneRequest() {
        store(FIND_PROVIDER, provider);
        store(FIND_MODEL, "never-listed");

        var resp = patch(change(FIND_PROVIDER, provider, FIND_MODEL, "plain/m1:cloud"));

        assertReply("{\"set\":{\"%s\":\"%s\",\"%s\":\"plain/m1:cloud\"},\"cleared\":[],\"notSet\":[]}"
                .formatted(FIND_PROVIDER, provider, FIND_MODEL), resp);
        assertEquals(List.of(provider, "plain/m1:cloud"), stored(FIND_PROVIDER, FIND_MODEL));
    }

    @Test
    void theModelAloneIsCheckedAgainstTheStoredProvider() {
        store(FIND_PROVIDER, provider);
        store(FIND_MODEL, "never-listed");

        assertIsOk(patch(change(FIND_MODEL, "plain/m1:cloud")));

        assertEquals(List.of(provider, "plain/m1:cloud"), stored(FIND_PROVIDER, FIND_MODEL));
    }

    @Test
    void everyPairTakesAModelOnItsProvidersListAndNullForBothClearsIt() {
        for (var pair : List.of("subagent.modelProvider", "subagent.acp.modelProvider", "skillsPromotion.provider",
                FIND_PROVIDER, DIARIZE_PROVIDER)) {
            var modelKey = PAIRS.get(pair);
            assertEquals(200, patch(change(pair, provider, modelKey, "hears")).status, pair);
            assertEquals(List.of(provider, "hears"), stored(pair, modelKey));

            assertReply("{\"set\":{},\"cleared\":[\"%s\",\"%s\"],\"notSet\":[]}".formatted(pair, modelKey),
                    patch(change(pair, null, modelKey, null)));
            assertEquals(Arrays.asList(null, null), stored(pair, modelKey));
        }
    }

    @Test
    void aBlankValueClearsAsNullDoes() {
        store(FIND_PROVIDER, provider);
        store(FIND_MODEL, "never-listed");

        assertReply("{\"set\":{},\"cleared\":[\"%s\",\"%s\"],\"notSet\":[]}".formatted(FIND_PROVIDER, FIND_MODEL),
                patch(change(FIND_PROVIDER, "", FIND_MODEL, "  ")));

        assertEquals(Arrays.asList(null, null), stored(FIND_PROVIDER, FIND_MODEL));
    }

    @Test
    void aModelNotOnItsProvidersListIsRefusedAndThePairIsUnchanged() {
        store(FIND_PROVIDER, provider);
        store(FIND_MODEL, "plain/m1:cloud");

        assertRefused(400, "invalid_request", "Provider '%s' lists no model 'plain/m9'. GET /api/providers/%s/models lists the ones it has."
                .formatted(provider, provider), patch(change(FIND_PROVIDER, provider, FIND_MODEL, "plain/m9")));

        assertEquals(List.of(provider, "plain/m1:cloud"), stored(FIND_PROVIDER, FIND_MODEL));
    }

    @Test
    void aProviderThatIsNotConfiguredIsRefused() {
        for (var name : List.of("jf1002-none", "router")) {
            assertRefused(400, "invalid_request", "Provider '%s' is not configured. GET /api/providers lists the ones that are."
                    .formatted(name), patch(change(FIND_PROVIDER, name, FIND_MODEL, "auto")));
        }
        assertEquals(Arrays.asList(null, null), stored(FIND_PROVIDER, FIND_MODEL));
    }

    @Test
    void halfAPairIsRefusedWhicheverHalfIsMissing() {
        var together = FIND_PROVIDER + " and " + FIND_MODEL
                + " go together: send a value for both, or null for both to clear the setting.";
        assertRefused(400, "invalid_request", together, patch(change(FIND_PROVIDER, provider)));
        assertRefused(400, "invalid_request", together, patch(change(FIND_MODEL, "plain/m1:cloud")));

        store(FIND_PROVIDER, provider);
        store(FIND_MODEL, "plain/m1:cloud");
        assertRefused(400, "invalid_request", together, patch(change(FIND_MODEL, null)));
        assertRefused(400, "invalid_request", together, patch(change(FIND_PROVIDER, null)));
        assertEquals(List.of(provider, "plain/m1:cloud"), stored(FIND_PROVIDER, FIND_MODEL));
    }

    @Test
    void captionsTakeOnlyAProviderThatCaptionsWithAModelThatSeesOrOpenRoutersDefault() {
        withCaptionProviders(() -> {
            assertRefused(400, "invalid_request", "caption.provider takes openrouter or ollama-local: no other provider captions images.",
                    patch(change("caption.provider", provider, "caption.model", "sees")));
            assertRefused(400, "invalid_request", "caption.model needs a model marked supportsVision, and 'plain/m1:cloud' of provider "
                    + "'openrouter' is not. If it has that ability, mark it first with PUT /api/providers/openrouter/models/plain/m1:cloud.",
                    patch(change("caption.provider", "openrouter", "caption.model", "plain/m1:cloud")));
            assertRefused(400, "invalid_request", "caption.provider and caption.model go together: send a value for both, or null for "
                    + "both to clear the setting.", patch(change("caption.provider", "ollama-local", "caption.model", null)));
            assertEquals(Arrays.asList(null, null), stored("caption.provider", "caption.model"));

            for (var name : List.of("openrouter", "ollama-local")) {
                assertIsOk(patch(change("caption.provider", name, "caption.model", "sees")));
                assertEquals(List.of(name, "sees"), stored("caption.provider", "caption.model"));
            }
            assertIsOk(patch(change("caption.provider", "openrouter", "caption.model", null)));
            assertEquals(Arrays.asList("openrouter", null), stored("caption.provider", "caption.model"));
        });
    }

    @Test
    void speakerLabelsTakeAModelThatHearsOrTheLocalDiarizerWithNoModel() {
        assertRefused(400, "invalid_request", ("transcription.diarization.model needs a model marked supportsAudio, and 'sees' of "
                + "provider '%s' is not. If it has that ability, mark it first with PUT /api/providers/%s/models/sees.")
                .formatted(provider, provider), patch(change(DIARIZE_PROVIDER, provider, DIARIZE_MODEL, "sees")));
        assertEquals(Arrays.asList(null, null), stored(DIARIZE_PROVIDER, DIARIZE_MODEL));

        store(DIARIZE_PROVIDER, provider);
        store(DIARIZE_MODEL, "hears");
        assertRefused(400, "invalid_request", "The pyannote-local diarizer takes no model: send transcription.diarization.model as null with it.",
                patch(change(DIARIZE_PROVIDER, "pyannote-local")));
        assertEquals(List.of(provider, "hears"), stored(DIARIZE_PROVIDER, DIARIZE_MODEL));

        assertIsOk(patch(change(DIARIZE_PROVIDER, "pyannote-local", DIARIZE_MODEL, null)));
        assertEquals(Arrays.asList("pyannote-local", null), stored(DIARIZE_PROVIDER, DIARIZE_MODEL));
    }

    @Test
    void theLocalDiarizerIsNoProviderForAnotherSetting() {
        assertRefused(400, "invalid_request", "Provider 'pyannote-local' is not configured. GET /api/providers lists the ones that are.",
                patch(change(FIND_PROVIDER, "pyannote-local", FIND_MODEL, "m")));
    }

    // --- a token multiplier ---

    @Test
    void multipliersAreSetAndTheStaleOnesClearedInOneRequest() {
        var listed = MULTIPLIER + provider + ".plain/m1:cloud";
        var stale = MULTIPLIER + provider + ".deleted-1.5:cloud";
        var typo = MULTIPLIER + provider + ".never-there";
        store(stale, "1.62");

        var resp = patch("{\"%s\":1.45,\"%s\":\"1.3\",\"%s\":\"1.5\",\"%s\":null,\"%s\":null}"
                .formatted(listed, MULTIPLIER + provider, MULTIPLIER + "unmatched", stale, typo));

        assertReply("{\"set\":{\"%s\":\"1.45\",\"%s\":\"1.3\",\"%s\":\"1.5\"},\"cleared\":[\"%s\"],\"notSet\":[\"%s\"]}"
                .formatted(listed, MULTIPLIER + provider, MULTIPLIER + "unmatched", stale, typo), resp);
        assertEquals(Arrays.asList("1.45", "1.3", "1.5", null, null),
                stored(listed, MULTIPLIER + provider, MULTIPLIER + "unmatched", stale, typo));
    }

    @Test
    void aMultiplierOfAProviderNoLongerConfiguredIsClearedButNeverSet() {
        var key = MULTIPLIER + provider + "-gone.m";
        store(key, "1.2");

        assertRefused(400, "invalid_request", "Provider '%s-gone' is not configured. GET /api/providers lists the ones that are."
                .formatted(provider), patch(change(key, "1.3")));
        assertEquals(List.of("1.2"), stored(key));

        assertIsOk(patch(change(key, null)));
        assertEquals(Arrays.asList((String) null), stored(key));
    }

    @Test
    void aMultiplierForAModelTheProviderDoesNotListIsRefused() {
        var key = MULTIPLIER + provider + ".plain/m9";

        assertRefused(400, "invalid_request", "Provider '%s' lists no model 'plain/m9'. GET /api/providers/%s/models lists the ones it has."
                .formatted(provider, provider), patch(change(key, "1.3")));

        assertEquals(Arrays.asList((String) null), stored(key));
    }

    @Test
    void aMultiplierOutOfItsRangeIsRefused() {
        var key = MULTIPLIER + "unmatched";

        assertRefused(400, "invalid_request", key + " must be a number from 1.0 to 2.5, or empty for the default.",
                patch(change(key, "2.6")));

        assertEquals(Arrays.asList((String) null), stored(key));
    }

    // --- every other key ---

    @Test
    void aKeyOffTheListIsRefusedTheSameWayWhateverItIs() {
        for (var key : List.of("provider.openrouter.apiKey", "auth.admin.passwordHash", "alerts.delivery",
                "router.classifier.model", "subagent.acp.command", "agent.main.shell.bypassAllowlist",
                "channel.telegram.botToken", "logging.level.play", "chromeBridge.find.model ", "chromebridge.find.model",
                "jtokkit.safetyMultiplier.", "jtokkit.safetyMultiplier", "no.such.key")) {
            for (var value : Arrays.asList("x", null)) {
                assertRefused(403, "operator_only", "PATCH /api/config cannot write " + key + ", so nothing was saved. It writes only "
                        + OPEN_KEYS + ". Every other key is the operator's to change.", patch(change(key, value)));
            }
        }
    }

    @Test
    void oneKeyOffTheListRefusesTheWholeRequest() {
        assertRefused(403, "operator_only", "PATCH /api/config cannot write alerts.delivery, tasks.timezone, so nothing was saved. "
                + "It writes only " + OPEN_KEYS + ". Every other key is the operator's to change.",
                patch("{\"%s\":\"%s\",\"alerts.delivery\":true,\"%s\":\"plain/m1:cloud\",\"tasks.timezone\":\"UTC\"}"
                        .formatted(FIND_PROVIDER, provider, FIND_MODEL)));

        assertEquals(Arrays.asList(null, null, null), stored(FIND_PROVIDER, FIND_MODEL, "alerts.delivery"));
    }

    @Test
    void oneRefusedValueSavesNoneOfTheOthers() {
        assertEquals(400, patch(change(MULTIPLIER + "unmatched", "1.5", FIND_PROVIDER, provider, FIND_MODEL, "plain/m9")).status);

        assertEquals(Arrays.asList(null, null, null), stored(MULTIPLIER + "unmatched", FIND_PROVIDER, FIND_MODEL));
    }

    @Test
    void aBodyThatIsNoObjectOfValuesIsRefused() {
        for (var bad : List.of("{}", "[]", "nonsense", "\"" + FIND_MODEL + "\"")) {
            assertRefused(400, "invalid_request", "The body must be a JSON object of the keys to change, each with its new value, or null to "
                    + "clear it.", patch(bad));
        }
        for (var bad : List.of("true", "[\"m\"]", "{\"model\":\"m\"}")) {
            assertRefused(400, "invalid_request", FIND_MODEL + " must be a string or a number, or null to clear it.",
                    patch("{\"" + FIND_MODEL + "\":" + bad + "}"));
        }
        assertEquals(Arrays.asList((String) null), stored(FIND_MODEL));
    }

    // --- who may write ---

    @Test
    void aCustomAgentAndAnUnnamedOneAreRefusedAndNothingChanges() {
        store(FIND_PROVIDER, provider);
        store(FIND_MODEL, "never-listed");
        var body = change(FIND_PROVIDER, provider, FIND_MODEL, "plain/m1:cloud");

        for (var request : List.<Supplier<Http.Request>>of(() -> agentRequest(customAgentId), ApiConfigOpenKeysTest::bareBearerRequest)) {
            assertRefused(403, "agent_scope", "Only the operator or the main agent may change the configuration.",
                    asAgent(() -> PatchFixture.patch(request.get(), "/api/config", body)));
        }

        login();
        assertEquals(List.of(provider, "never-listed"), stored(FIND_PROVIDER, FIND_MODEL));
    }

    @Test
    void theWriteNeedsASignIn() {
        clearCookies();

        assertEquals(401, patch(change(MULTIPLIER + "unmatched", "1.5")).status);
    }

    // --- writes at once ---

    @Test
    void aModelCheckedAgainstOneProviderIsNeverSavedBesideAnother() throws Exception {
        var other = "ock-" + UUID.randomUUID().toString().substring(0, 8);
        Tx.run(() -> {
            seedProvider(other);
            ConfigService.set("provider." + other + ".models", "[{\"id\":\"other-m\",\"name\":\"O\",\"contextWindow\":1000}]");
        });
        ProviderRegistry.refreshNow();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var round = 0; round < 25; round++) {
                store(FIND_PROVIDER, provider);
                store(FIND_MODEL, "plain/m1:cloud");
                // Each model alone fits only the first provider: saved before the pair, or refused after it.
                pool.invokeAll(List.<Callable<MainConfigWrites.Outcome>>of(
                        () -> write(change(FIND_MODEL, "sees")),
                        () -> write(change(FIND_MODEL, "hears")),
                        () -> write(change(FIND_PROVIDER, other, FIND_MODEL, "other-m")),
                        () -> write(change(FIND_MODEL, "sees")),
                        () -> write(change(FIND_MODEL, "hears")))).forEach(ApiConfigOpenKeysTest::outcomeOf);
                assertEquals(List.of(other, "other-m"), stored(FIND_PROVIDER, FIND_MODEL));
            }
        } finally {
            Tx.run(() -> ConfigService.entriesUnder("provider." + other + ".").forEach(row -> ConfigService.delete(row.key())));
        }
    }

    // --- helpers ---

    /** Fails the test on a write that threw rather than answered. */
    private static MainConfigWrites.Outcome outcomeOf(Future<MainConfigWrites.Outcome> write) {
        assertEquals(Future.State.SUCCESS, write.state());
        return write.resultNow();
    }

    /** As a request holds it: inside the request's own transaction. */
    private static MainConfigWrites.Outcome write(String body) {
        return Tx.run(() -> MainConfigWrites.write(JsonParser.parseString(body).getAsJsonObject()));
    }

    /** The two providers captions run on, each with one model that sees and one that does not. */
    private void withCaptionProviders(Runnable body) {
        var names = List.of("openrouter", "ollama-local");
        var rows = new LinkedHashMap<String, String>();
        for (var name : names) {
            for (var suffix : List.of(".baseUrl", ".apiKey", ".models")) {
                rows.put("provider." + name + suffix, ConfigService.get("provider." + name + suffix));
            }
        }
        try {
            Tx.run(() -> names.forEach(ApiConfigOpenKeysTest::seedProvider));
            ProviderRegistry.refreshNow();
            body.run();
        } finally {
            Tx.run(() -> rows.forEach((key, value) -> {
                if (value == null) ConfigService.delete(key);
                else ConfigService.set(key, value);
            }));
        }
    }

    private static void seedProvider(String name) {
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models", """
                [{"id":"plain/m1:cloud","name":"M1","contextWindow":1000},
                 {"id":"sees","name":"Sees","contextWindow":1000,"supportsVision":true},
                 {"id":"hears","name":"Hears","contextWindow":1000,"supportsAudio":true}]""");
    }

    private void remember(String key) {
        before.put(key, ConfigService.get(key));
    }

    private static void store(String key, String value) {
        Tx.run(() -> ConfigService.set(key, value));
    }

    /** The committed rows' values, null for a key with no row. */
    private static List<String> stored(String... keys) {
        return Tx.run(() -> Arrays.stream(keys).map(key -> {
            var row = ConfigService.entry(key);
            return row == null ? null : row.value();
        }).toList());
    }

    /** A body of alternating keys and values; a null value clears its key. */
    private static String change(String... keysAndValues) {
        var body = new JsonObject();
        for (var i = 0; i < keysAndValues.length; i += 2) body.addProperty(keysAndValues[i], keysAndValues[i + 1]);
        return body.toString();
    }

    private static void assertReply(String expected, Http.Response resp) {
        assertIsOk(resp);
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(getContent(resp)));
    }

    private static void assertRefused(int status, String code, String message, Http.Response resp) {
        assertEquals(status, resp.status, getContent(resp));
        var body = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        assertEquals(List.of(code, message), List.of(body.get("code").getAsString(), body.get("message").getAsString()));
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"%s\"}".formatted(TEST_PASSWORD)));
    }

    private static Agent customAgent() {
        var agent = new Agent();
        agent.name = "jf1002-" + UUID.randomUUID().toString().substring(0, 8);
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private static Http.Response patch(String json) {
        return PatchFixture.patch(newRequest(), "/api/config", json);
    }

    private static Http.Request agentRequest(Long agentId) {
        var request = bareBearerRequest();
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
        return request;
    }

    private static Http.Request bareBearerRequest() {
        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        return request;
    }

    /** Without the operator's session cookie, which FunctionalTest folds into every request; the bearer's own
     *  agent cookie is dropped after, so it 403s no later request. */
    private Http.Response asAgent(Supplier<Http.Response> call) {
        clearCookies();
        try {
            return call.get();
        } finally {
            clearCookies();
        }
    }
}
