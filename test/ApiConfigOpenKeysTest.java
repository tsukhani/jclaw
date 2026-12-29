import agents.DangerousActionGate;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import llm.LlmTypes.ProviderConfig;
import llm.OllamaNativeWire;
import llm.OllamaProvider;
import llm.ProviderRegistry;
import models.Agent;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AcpCapabilityCatalog;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import services.MainConfigWrites;
import services.Tx;
import tools.JClawApiTool;
import utils.HttpFactories;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * {@code PATCH /api/config}: the one config write open to an agent, and to no agent but {@code main} (JF-1002). What it
 * takes and refuses is the same for both callers it allows, so most tests here send it as the operator.
 */
class ApiConfigOpenKeysTest extends FunctionalTest {

    private static final String TEST_PASSWORD = "testpass-123";
    private static final String FIND_PROVIDER = "chromeBridge.find.provider";
    private static final String FIND_MODEL = "chromeBridge.find.model";
    private static final String DIARIZE_PROVIDER = "transcription.diarization.provider";
    private static final String DIARIZE_MODEL = "transcription.diarization.model";
    private static final String CODING_PROVIDER = "subagent.acp.modelProvider";
    private static final String CODING_MODEL = "subagent.acp.modelId";
    private static final String HARNESS = "subagent.acp.harness";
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
        pairs.put(CODING_PROVIDER, CODING_MODEL);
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
        remember(HARNESS);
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
        AcpCapabilityCatalog.clearLaunchCommandsForTest();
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
        store(HARNESS, "claude");
        for (var pair : List.of("subagent.modelProvider", CODING_PROVIDER, "skillsPromotion.provider",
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
    void aHarnessThatCanBePointedAtAProviderTakesAModelOnThatProvidersListAndNeverTheModelAlone() {
        for (var harness : List.of("claude", "codex")) {
            store(HARNESS, harness);
            store(CODING_PROVIDER, provider);
            store(CODING_MODEL, "never-listed");

            assertIsOk(patch(change(CODING_MODEL, "plain/m1:cloud")));
            assertEquals(List.of(provider, "plain/m1:cloud"), stored(CODING_PROVIDER, CODING_MODEL));

            assertRefused(400, "invalid_request", "Provider '%s' lists no model 'plain/m9'. GET /api/providers/%s/models lists the ones it has."
                    .formatted(provider, provider), patch(change(CODING_MODEL, "plain/m9")));
            assertRefused(400, "invalid_request", ("With the %s harness, send subagent.acp.modelProvider and subagent.acp.modelId "
                    + "together, since a model is checked against its provider's list, or null for both to clear the setting.")
                    .formatted(harness), patch(change(CODING_PROVIDER, null)));
            assertRefused(400, "invalid_request", "subagent.acp.modelProvider and subagent.acp.modelId go together: send a value for "
                    + "both, or null for both to clear the setting.", patch(change(CODING_MODEL, null)));
            assertEquals(List.of(provider, "plain/m1:cloud"), stored(CODING_PROVIDER, CODING_MODEL));
        }
    }

    @Test
    void aHarnessWithItsOwnProvidersTakesTheModelAloneAndNoProvider() {
        for (var harness : List.of("pi", "gemini")) {
            var noProvider = ("harness '%s' resolves providers from its own registry, so JClaw cannot point it at provider '%s'. "
                    + "Override the model only, or use the claude or codex harness. Here, send subagent.acp.modelProvider as null "
                    + "with the model.").formatted(harness, provider);
            store(HARNESS, harness);
            store(CODING_PROVIDER, provider);
            store(CODING_MODEL, "old-model");

            assertRefused(400, "invalid_request", noProvider, patch(change(CODING_MODEL, "z-ai/glm-5.3-flash")));
            assertRefused(400, "invalid_request", noProvider, patch(change(CODING_PROVIDER, provider, CODING_MODEL, "plain/m1:cloud")));
            assertEquals(List.of(provider, "old-model"), stored(CODING_PROVIDER, CODING_MODEL));

            assertIsOk(patch(change(CODING_PROVIDER, null, CODING_MODEL, "z-ai/glm-5.3-flash")));
            assertEquals(Arrays.asList(null, "z-ai/glm-5.3-flash"), stored(CODING_PROVIDER, CODING_MODEL));

            assertIsOk(patch(change(CODING_MODEL, "deepseek-v4.1-flash:1214")));
            assertEquals(Arrays.asList(null, "deepseek-v4.1-flash:1214"), stored(CODING_PROVIDER, CODING_MODEL));

            assertIsOk(patch(change(CODING_MODEL, null)));
            assertEquals(Arrays.asList(null, null), stored(CODING_PROVIDER, CODING_MODEL));
        }
    }

    @Test
    void aCodingModelTheHarnessCouldReadAsAnOptionIsRefusedWithAProviderOrWithout() {
        store("provider." + provider + ".models", "[{\"id\":\"--version\",\"name\":\"V\",\"contextWindow\":1000}]");
        for (var harness : List.of("pi", "gemini", "claude", "codex")) {
            store(HARNESS, harness);
            var endpoint = List.of("claude", "codex").contains(harness) ? provider : null;
            for (var id : List.of("--version", "a b", "a\nb")) {
                assertRefused(400, "invalid_request", "'" + id + "' cannot be a model id: a coding harness could read one that starts "
                        + "with '-' as an option, and none holds a space or a control character.",
                        patch(change(CODING_PROVIDER, endpoint, CODING_MODEL, id)));
            }
            assertEquals(Arrays.asList(null, null), stored(CODING_PROVIDER, CODING_MODEL), harness);
        }
    }

    @Test
    void aHarnessThatPicksItsOwnModelTakesNeitherAndAStaleSettingIsCleared() {
        for (var harness : Arrays.asList(null, "generic", "antigravity")) {
            var noModel = noModelOverride(harness == null ? "generic" : harness);
            if (harness != null) store(HARNESS, harness);
            store(CODING_PROVIDER, provider);
            store(CODING_MODEL, "old-model");

            assertRefused(400, "invalid_request", noModel, patch(change(CODING_PROVIDER, provider, CODING_MODEL, "plain/m1:cloud")));
            assertRefused(400, "invalid_request", noModel, patch(change(CODING_PROVIDER, null, CODING_MODEL, "plain/m1:cloud")));
            assertRefused(400, "invalid_request", noModel, patch(change(CODING_MODEL, null)));
            assertEquals(List.of(provider, "old-model"), stored(CODING_PROVIDER, CODING_MODEL));

            assertIsOk(patch(change(CODING_PROVIDER, null, CODING_MODEL, null)));
            assertEquals(Arrays.asList(null, null), stored(CODING_PROVIDER, CODING_MODEL));
        }
    }

    @Test
    void opencodeOnTheWrapperKeepsTheExistingConfigRefusal() {
        AcpCapabilityCatalog.setLaunchCommandForTest("opencode", "");
        store(HARNESS, "opencode");
        store(CODING_PROVIDER, provider);
        store(CODING_MODEL, "old-model");
        var noModel = noModelOverride("opencode");

        assertRefused(400, "invalid_request", noModel, patch(change(CODING_PROVIDER, provider, CODING_MODEL, "plain/m1:cloud")));
        assertRefused(400, "invalid_request", noModel, patch(change(CODING_PROVIDER, null, CODING_MODEL, "plain/m1:cloud")));
        assertRefused(400, "invalid_request", noModel, patch(change(CODING_MODEL, null)));
        assertEquals(List.of(provider, "old-model"), stored(CODING_PROVIDER, CODING_MODEL));

        assertIsOk(patch(change(CODING_PROVIDER, null, CODING_MODEL, null)));
        assertEquals(Arrays.asList(null, null), stored(CODING_PROVIDER, CODING_MODEL));
    }

    @Test
    void opencodeOverAcpAcceptsAModelOnlySettingAndRefusesAProvider() {
        AcpCapabilityCatalog.setLaunchCommandForTest("opencode", "opencode acp");
        store(HARNESS, "opencode");

        assertIsOk(patch(change(CODING_PROVIDER, null, CODING_MODEL, "claude-haiku-4-5")));
        assertEquals(Arrays.asList(null, "claude-haiku-4-5"), stored(CODING_PROVIDER, CODING_MODEL));
        var refusal = "harness 'opencode' resolves providers from its own configuration, so JClaw cannot point it at "
                + "provider '" + provider + "'. Override the model only. Here, send subagent.acp.modelProvider as null "
                + "with the model.";
        assertRefused(400, "invalid_request", refusal,
                patch(change(CODING_PROVIDER, provider, CODING_MODEL, "claude-haiku-4-5")));
        assertEquals(Arrays.asList(null, "claude-haiku-4-5"), stored(CODING_PROVIDER, CODING_MODEL));
    }

    private static String noModelOverride(String harness) {
        return "harness '" + harness + "' takes no model override from JClaw; set its model in the harness's own "
                + "configuration. Here, only null for both subagent.acp.modelProvider and subagent.acp.modelId is "
                + "accepted, which clears the setting.";
    }

    @Test
    void captionsTakeOnlyAProviderThatCaptionsWithAModelThatSeesOrOpenRoutersDefault() {
        withCaptionProviders(ApiConfigOpenKeysTest::seedProvider, () -> {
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
    void openRoutersDefaultCaptionModelNeedsOpenRouterConfigured() {
        withCaptionProviders(name -> ConfigService.delete("provider." + name + ".baseUrl"), () -> {
            assertRefused(400, "invalid_request", "Provider 'openrouter' is not configured. GET /api/providers lists the ones that are.",
                    patch(change("caption.provider", "openrouter", "caption.model", null)));

            assertEquals(Arrays.asList(null, null), stored("caption.provider", "caption.model"));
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
    void speakerLabelsTakeNoProviderOfTheAnthropicType() {
        store("provider." + provider + ".type", "anthropic-compatible");
        ProviderRegistry.refreshNow();

        assertRefused(400, "invalid_request", ("transcription.diarization.provider takes no provider of type anthropic-compatible, as '%s' "
                + "is: the recording is sent as an OpenAI-compatible chat request.").formatted(provider),
                patch(change(DIARIZE_PROVIDER, provider, DIARIZE_MODEL, "hears")));
        assertEquals(Arrays.asList(null, null), stored(DIARIZE_PROVIDER, DIARIZE_MODEL));

        assertIsOk(patch(change(FIND_PROVIDER, provider, FIND_MODEL, "hears")));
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
    void aWriteTheDatabaseRefusesPartWaySavesNoneOfTheKeysBeforeIt() {
        store(MULTIPLIER + "unmatched", "1.2");
        store(FIND_PROVIDER, "jf1002-old");
        store(FIND_MODEL, "never-listed");

        var body = "{\"%s\":null,\"%s\":\"%s\",\"%s\":\"plain/m1:cloud\"}"
                .formatted(MULTIPLIER + "unmatched", FIND_PROVIDER, provider, FIND_MODEL);
        ConfigService.failWritesForTest(FIND_MODEL);
        try {
            assertEquals(List.of(), configEvents(() -> {
                var failure = assertThrows(RuntimeException.class, () -> patch(body));
                assertTrue(Stream.iterate((Throwable) failure, Objects::nonNull, Throwable::getCause)
                        .anyMatch(cause -> Objects.toString(cause.getMessage()).contains("CONFIG_UNWRITABLE_IN_TEST")), failure::toString);
            }));
        } finally {
            ConfigService.failWritesForTest(null);
        }

        var unchanged = List.of("1.2", "jf1002-old", "never-listed");
        assertEquals(unchanged, stored(MULTIPLIER + "unmatched", FIND_PROVIDER, FIND_MODEL));
        assertEquals(unchanged, Stream.of(MULTIPLIER + "unmatched", FIND_PROVIDER, FIND_MODEL).map(ConfigService::get).toList(),
                "what a reader gets, through the cache");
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
    void mainCorrectsAStaleModelAndClearsAMultiplierInItsOwnNameAndIsRefusedAKeyOffTheList() {
        var stale = MULTIPLIER + provider + ".deleted-1.5:cloud";
        store(FIND_PROVIDER, provider);
        store(FIND_MODEL, "never-listed");
        store(stale, "1.62");
        var main = mainAgentId();

        var logged = configEvents(() -> {
            assertReply("{\"set\":{\"%s\":\"plain/m1:cloud\"},\"cleared\":[\"%s\"],\"notSet\":[]}".formatted(FIND_MODEL, stale),
                    asAgent(() -> PatchFixture.patch(agentRequest(main), "/api/config", change(FIND_MODEL, "plain/m1:cloud", stale, null))));
            assertRefused(403, "operator_only", "PATCH /api/config cannot write alerts.delivery, so nothing was saved. It writes only "
                    + OPEN_KEYS + ". Every other key is the operator's to change.",
                    asAgent(() -> PatchFixture.patch(agentRequest(main), "/api/config", change("alerts.delivery", "x"))));
        });

        assertEquals(Arrays.asList(provider, "plain/m1:cloud", null, null), stored(FIND_PROVIDER, FIND_MODEL, stale, "alerts.delivery"));
        assertEquals(List.of(logLine("main", stale + " cleared")), logged, "ModelChoiceLogTest covers the model's own line");
    }

    /** From the model's reply to the row: every step between them can lose a null. */
    @Test
    void aKeyMainsModelClearsWithNullOverOllamasNativeApiIsGone() {
        var stale = MULTIPLIER + provider + ".deleted-1.5:cloud";
        store(stale, "1.62");
        var reply = """
                {"model":"m","message":{"role":"assistant","content":"","tool_calls":[{"id":"c1","function":{"name":"jclaw_api",\
                "arguments":{"method":"PATCH","path":"/api/config","body":{"%s":null}}}}]},"done":true,"done_reason":"stop"}
                """.formatted(stale);
        var wire = new OllamaNativeWire(new OllamaProvider(new ProviderConfig(provider, "http://127.0.0.1:1/v1", "key", List.of())));
        var call = wire.parseResponse(reply, null).choices().getFirst().message().toolCalls().getFirst().function();
        var main = mainAgentId();
        Agent agent = Tx.run(() -> Agent.findById(main));

        var result = HttpFactories.callWith(servedByTheRoute(main), () -> DangerousActionGate.withFireOrigin("web",
                () -> new JClawApiTool().execute(call.arguments(), agent)));

        assertEquals("HTTP 200\n{\"set\":{},\"cleared\":[\"" + stale + "\"],\"notSet\":[]}", result);
        assertEquals(Arrays.asList((String) null), stored(stale));
    }

    /** Hands {@code jclaw_api}'s request to the route in this JVM: the tool's own address is a running JClaw's. */
    private OkHttpClient servedByTheRoute(long agentId) {
        Interceptor route = chain -> {
            var request = chain.request();
            var sent = new Buffer();
            Objects.requireNonNull(request.body()).writeTo(sent);
            var response = asAgent(() -> PatchFixture.patch(agentRequest(agentId), request.url().encodedPath(), sent.readUtf8()));
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(response.status).message("status")
                    .body(ResponseBody.create(getContent(response), null)).build();
        };
        return new OkHttpClient.Builder().addInterceptor(route).build();
    }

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

    // --- the record of a write ---

    @Test
    void aSavedChangeLogsEachMultiplierClearedHoweverManyAndNeverAValue() {
        var stale = IntStream.range(0, 13).mapToObj(i -> MULTIPLIER + provider + ".gone-" + i).toList();
        stale.forEach(key -> store(key, "1.62"));
        var body = new JsonObject();
        stale.forEach(key -> body.add(key, JsonNull.INSTANCE));
        body.add(MULTIPLIER + provider + ".never-there", JsonNull.INSTANCE);
        body.addProperty(FIND_PROVIDER, provider);
        body.addProperty(FIND_MODEL, "plain/m1:cloud");

        var logged = configEvents(() -> assertIsOk(patch(body.toString())));

        assertEquals(stale.stream().map(key -> logLine(null, key + " cleared")).toList(), logged,
                "ModelChoiceLogTest covers the model's own line");
    }

    @Test
    void aRefusedChangeAndOneThatChangesNothingLogNoKey() {
        assertEquals(List.of(), configEvents(() -> {
            assertEquals(400, patch(change(MULTIPLIER + "unmatched", "1.5", FIND_PROVIDER, provider, FIND_MODEL, "plain/m9")).status);
            assertEquals(403, patch(change("alerts.delivery", "x")).status);
            assertIsOk(patch(change(MULTIPLIER + provider + ".never-there", null)));
        }));
    }

    // --- writes at once ---

    @Test
    void theRowsAreCommittedBeforeTheRequestsOwnTransactionEnds() {
        var seenElsewhere = Tx.run(() -> {
            MainConfigWrites.write(JsonParser.parseString(change(FIND_PROVIDER, provider, FIND_MODEL, "plain/m1:cloud")).getAsJsonObject());
            return SeparateTx.run(() -> stored(FIND_PROVIDER, FIND_MODEL));
        });

        assertEquals(List.of(provider, "plain/m1:cloud"), seenElsewhere);
    }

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

    /** What a write to the route logged about config keys, in order. */
    private static List<EventLogger.Captured> configEvents(Runnable requests) {
        return EventLogger.captureMatchingForTest(e -> e.category().equals("config") && e.message().endsWith("PATCH /api/config"),
                _ -> requests.run());
    }

    /** The line a write logs for one key, {@code agent} being null for the operator's. */
    private static EventLogger.Captured logLine(String agent, String what) {
        return new EventLogger.Captured("INFO", "config", agent, null, what + " by PATCH /api/config", null);
    }

    /** Runs {@code body} with the rows of the two providers captions run on as {@code setUp} leaves them. */
    private static void withCaptionProviders(Consumer<String> setUp, Runnable body) {
        var names = List.of("openrouter", "ollama-local");
        var rows = new LinkedHashMap<String, String>();
        for (var name : names) {
            for (var suffix : List.of(".baseUrl", ".apiKey", ".models")) {
                rows.put("provider." + name + suffix, ConfigService.get("provider." + name + suffix));
            }
        }
        try {
            Tx.run(() -> names.forEach(setUp));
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

    /** An earlier class's {@code Fixtures.deleteDatabase} takes the provisioned main with it, so it may be made here. */
    private static long mainAgentId() {
        return Tx.run(() -> {
            var found = Agent.findByName(Agent.MAIN_AGENT_NAME);
            return found != null ? found.id : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1").id;
        });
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
