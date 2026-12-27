import com.google.gson.JsonParser;
import llm.LlmResilience;
import llm.ProviderLabels;
import llm.ProviderRegistry;
import llm.ToolCapabilityMemo;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import memory.MemoryReranker;
import memory.MemoryVectorSettings;
import models.Agent;
import models.Conversation;
import models.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import utils.CircuitBreakers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/** {@code DELETE /api/providers/{name}} (JF-1521): an added provider goes whole, or not at all. */
class ApiProvidersDeleteTest extends FunctionalTest {

    private static final String MULTIPLIER = "jtokkit.safetyMultiplier.";

    private final Map<String, String> before = new LinkedHashMap<>();
    private String provider;

    @BeforeEach
    void seed() {
        provider = "jf1521-" + UUID.randomUUID().toString().substring(0, 8);
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
        create();
    }

    @AfterEach
    void cleanUp() {
        clearCookies();
        AuthFixture.clearAdminPassword();
        Tx.run(() -> {
            Task.delete("modelProvider = ?1", provider);
            Stream.of("provider." + provider, MULTIPLIER + provider).flatMap(prefix -> ConfigService.entriesUnder(prefix).stream())
                    .forEach(row -> ConfigService.delete(row.key()));
            before.forEach((key, value) -> {
                if (value == null) ConfigService.delete(key);
                else ConfigService.set(key, value);
            });
        });
        ProviderRegistry.refreshNow();
    }

    private void create() {
        assertEquals(201, POST("/api/providers", "application/json", """
                {"name": "%s", "displayName": "Shown %s", "baseUrl": "http://127.0.0.1:1/v1", "apiKey": "k", "models": [{"id": "m"}]}
                """.formatted(provider, provider)).status.intValue());
    }

    private void set(String key, String value) {
        before.putIfAbsent(key, ConfigService.get(key));
        ConfigService.set(key, value);
    }

    private Http.Response delete() {
        return DELETE("/api/providers/" + provider);
    }

    /** {@code "<status> <code> <message>"}. */
    private static String refusal(Http.Response response) {
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        return response.status + " " + body.get("code").getAsString() + " " + body.get("message").getAsString();
    }

    private static List<String> keysUnder(String prefix) {
        return ConfigService.entriesUnder(prefix).stream().map(ConfigService.Entry::key).sorted().toList();
    }

    private static List<String> listedProviders() {
        return JsonParser.parseString(getContent(GET("/api/providers"))).getAsJsonArray().asList().stream()
                .map(p -> p.getAsJsonObject().get("name").getAsString()).toList();
    }

    @Test
    void everythingStoredForTheProviderGoesAndItLeavesTheListAtOnce() {
        ConfigService.set(MULTIPLIER + provider, "1.2");
        ConfigService.set(MULTIPLIER + provider + ".m", "1.3");
        assertTrue(listedProviders().contains(provider), "test precondition: the provider is listed");

        var response = delete();

        assertIsOk(response);
        assertEquals("{\"removed\":\"%s\",\"clearedChats\":[]}".formatted(provider), getContent(response));
        assertEquals(List.of(), keysUnder("provider." + provider));
        assertEquals(List.of(), keysUnder(MULTIPLIER + provider));
        assertFalse(listedProviders().contains(provider));
        assertEquals("404 not_found Provider '%s' is not configured".formatted(provider), refusal(delete()));
    }

    @Test
    void aProviderWhoseNameOnlyBeginsTheSameWayStays() {
        var others = List.of("provider." + provider + "-b.baseUrl", "provider." + provider + ".b.baseUrl",
                MULTIPLIER + provider + "-b.m");
        others.forEach(key -> ConfigService.set(key, key.startsWith(MULTIPLIER) ? "1.2" : "http://127.0.0.1:1/v1"));

        assertIsOk(delete());

        assertEquals(others, others.stream().filter(key -> ConfigService.get(key) != null).toList());
    }

    static Stream<String> builtIn() {
        return ProviderLabels.BUILT_IN.keySet().stream().sorted();
    }

    @ParameterizedTest
    @MethodSource("builtIn")
    void aBuiltInProviderIsRefusedAndKeepsItsRows(String name) {
        set("provider." + name + ".baseUrl", "http://127.0.0.1:1/v1");
        var rows = keysUnder("provider." + name + ".");

        assertEquals(("403 forbidden '%s' is built into JClaw and cannot be deleted; switch it off in Settings > LLM "
                + "Providers instead").formatted(name), refusal(DELETE("/api/providers/" + name)));
        assertEquals(rows, keysUnder("provider." + name + "."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"bfl", "replicate", "loadtest-mock"})
    void aReservedNameIsRefused(String name) {
        assertEquals("403 forbidden '%s' is reserved for a provider JClaw runs itself".formatted(name),
                refusal(DELETE("/api/providers/" + name)));
    }

    @Test
    void aProviderInUseIsKeptAndEachUseIsListed() {
        var rows = keysUnder("provider." + provider + ".");
        var name = "jf1521-user-" + provider;
        var ids = Tx.run(() -> {
            var agent = AgentService.create(name, provider, "m");
            agent.fallbackProvider = provider;
            agent.fallbackModelId = "gone-from-the-list";
            agent.compactionProvider = provider;
            agent.compactionModel = "m";
            agent.memoryAutocaptureProvider = provider;
            agent.memoryAutocaptureModel = "m";
            agent.save();
            return List.of(agent.id, task(agent, name, Task.Status.PENDING), task(agent, name, Task.Status.COMPLETED));
        });
        set("caption.provider", provider);
        set("caption.model", "m");
        set(RouterPolicy.modelsKey(TaskClass.CODING), "[{\"provider\":\"other\",\"model\":\"x\"},{\"provider\":\"%s\",\"model\":\"m\"}]".formatted(provider));
        set(RouterPolicy.CLASSIFIER_PROVIDER, provider);
        set(RouterPolicy.CLASSIFIER_MODEL, "m");
        set(ProviderRegistry.PRIMARY_PROVIDER_KEY, provider);
        set(MemoryVectorSettings.KEY_ENABLED, "true");
        set(MemoryVectorSettings.KEY_PROVIDER, provider);
        set(MemoryVectorSettings.KEY_MODEL, "m");
        set(MemoryReranker.KEY_ENABLED, "true");
        set(MemoryReranker.KEY_PROVIDER, provider);

        var response = delete();

        assertEquals(("409 provider_in_use Provider '%s' is still in use: point each reference at another provider, then "
                + "delete it").formatted(provider), refusal(response));
        var listed = JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("references").asList().stream()
                .map(r -> r.getAsJsonObject()).map(r -> r.get("kind").getAsString() + " " + r.get("id").getAsString()
                        + (r.get("field").isJsonNull() ? "" : " " + r.get("field").getAsString())).toList();
        assertEquals(List.of("agent " + ids.getFirst() + " modelId", "agent " + ids.getFirst() + " fallbackModelId",
                "agent " + ids.getFirst() + " compactionModel", "agent " + ids.getFirst() + " memoryAutocaptureModel",
                "task " + ids.get(1) + " modelId", "setting caption.model", "setting router.classifier.model",
                "setting router.coding.models", "setting llm.primaryProvider", "setting memory.jpa.vector.provider",
                "setting memory.rerank.provider"), listed);
        assertEquals(rows, keysUnder("provider." + provider + "."));
    }

    @Test
    void aMemorySettingThatIsOffDoesNotKeepTheProvider() {
        set(MemoryVectorSettings.KEY_ENABLED, "false");
        set(MemoryVectorSettings.KEY_PROVIDER, provider);
        set(MemoryVectorSettings.KEY_MODEL, "m");
        set(MemoryReranker.KEY_ENABLED, "false");
        set(MemoryReranker.KEY_PROVIDER, provider);

        assertIsOk(delete());
    }

    @Test
    void aChatThatPickedTheProviderGoesBackToItsAgentsModelAndIsListed() {
        var chats = Tx.run(() -> {
            var agent = AgentService.create("jf1521-chats-" + provider, "other", "x");
            return List.of(chat(agent, provider, "m"), chat(agent, provider, "another"), chat(agent, "other", "m"));
        });

        var response = delete();

        assertIsOk(response);
        assertEquals("{\"removed\":\"%s\",\"clearedChats\":[%d,%d]}".formatted(provider, chats.getFirst(), chats.get(1)),
                getContent(response));
        assertEquals(List.of("none", "none", "other/m"), Tx.run(() -> chats.stream().map(id -> {
            Conversation chat = Conversation.findById(id);
            return chat.modelProviderOverride == null && chat.modelIdOverride == null ? "none"
                    : chat.modelProviderOverride + "/" + chat.modelIdOverride;
        }).toList()));
    }

    @Test
    void aProviderCreatedAgainUnderTheNameInheritsNothingLearnedAboutTheOldOne() {
        ToolCapabilityMemo.record(provider, "m");
        LlmResilience.breakerFor(provider).trip();

        assertIsOk(delete());
        create();

        assertFalse(ToolCapabilityMemo.isKnownIncapable(provider, "m"));
        assertEquals(Optional.empty(), CircuitBreakers.find(LlmResilience.breakerName(provider)));
        assertTrue(listedProviders().contains(provider));
    }

    private Long task(Agent agent, String name, Task.Status status) {
        var task = new Task();
        task.agent = agent;
        task.name = name + status;
        task.description = "a prompt";
        task.type = Task.Type.IMMEDIATE;
        task.status = status;
        task.modelProvider = provider;
        task.modelId = "m";
        task.save();
        return task.id;
    }

    private static Long chat(Agent agent, String chatProvider, String modelId) {
        var chat = ConversationService.create(agent, "web", null);
        ConversationService.setModelOverride(chat, chatProvider, modelId);
        return chat.id;
    }
}
