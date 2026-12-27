import controllers.RequestPrincipal;
import llm.ProviderRegistry;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Logs names the provider and model every change picked, and who made it (JF-1516). */
class ModelChoiceLogTest extends FunctionalTest {

    private static final String FIND_PROVIDER = "chromeBridge.find.provider";
    private static final String FIND_MODEL = "chromeBridge.find.model";
    private static final String CHAT_LIST = RouterPolicy.modelsKey(TaskClass.CHAT);

    private final Map<String, String> before = new LinkedHashMap<>();
    private final List<String> providers = new ArrayList<>();
    private String provider;
    private String agentName;
    private Long agentId;

    @BeforeEach
    void seed() {
        provider = mint("mcl");
        agentName = "mcl-agent-" + UUID.randomUUID().toString().substring(0, 8);
        for (var key : List.of(FIND_PROVIDER, FIND_MODEL, CHAT_LIST)) before.put(key, ConfigService.get(key));
        agentId = Tx.run(() -> {
            before.keySet().forEach(ConfigService::delete);
            ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:1/v1");
            ConfigService.set("provider." + provider + ".apiKey", "k");
            ConfigService.set("provider." + provider + ".models", "[" + IntStream.rangeClosed(1, 8)
                    .mapToObj(i -> "{\"id\":\"m%d\",\"name\":\"M%d\",\"contextWindow\":1000}".formatted(i, i))
                    .collect(Collectors.joining(",")) + "]");
            return AgentService.create(agentName, provider, "m1").id;
        });
        ProviderRegistry.refreshNow();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the provider must register");
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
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
            for (var name : providers) {
                ConfigService.entriesUnder("provider." + name + ".").forEach(row -> ConfigService.delete(row.key()));
            }
        });
        ProviderRegistry.refreshNow();
    }

    // --- providers ---

    @Test
    void anAddedProviderIsLoggedWithItsHostAndModelsButNoOtherPartOfItsAddress() {
        var name = mint("mcl-new");

        assertLogged(null, "Provider '%s' added by the operator: anthropic-compatible at llm.example.test:8443, models a, b".formatted(name),
                () -> POST("/api/providers", "application/json", """
                        {"name": "%s", "type": "anthropic-compatible", "apiKey": "never-in-logs", "models": [{"id": "a"}, {"id": "b"}],
                         "baseUrl": "https://someone:never-in-logs@llm.example.test:8443/v1?key=never-in-logs"}""".formatted(name)));
    }

    @Test
    void anAddedProviderWithNoAddressOrModelSaysSo() {
        var name = mint("mcl-bare");

        assertLogged(null, "Provider '%s' added by the operator: openai-compatible with no address, no models".formatted(name),
                () -> POST("/api/providers", "application/json", "{\"name\": \"%s\"}".formatted(name)));
    }

    @Test
    void aDeletedProviderIsLoggedInTheDeletersName() {
        var name = mint("mcl-gone");
        assertEquals(201, POST("/api/providers", "application/json", "{\"name\": \"%s\"}".formatted(name)).status.intValue());
        var main = mainAgentId();

        assertLogged("main", "Provider '%s' deleted by agent 'main'".formatted(name),
                () -> asAgent(() -> DELETE(agentRequest(main), "/api/providers/" + name)));
    }

    @Test
    void aDeletedProviderSaysHowManyChatsItsDeletionMoved() {
        var name = mint("mcl-gone");
        assertEquals(201, POST("/api/providers", "application/json", "{\"name\": \"%s\"}".formatted(name)).status.intValue());
        Tx.run(() -> ConversationService.setModelOverride(
                ConversationService.create(Agent.findById(agentId), "web", null), name, "m"));

        assertLogged(null, ("Provider '%s' deleted by the operator; chats that had picked it and are now on their agent's "
                + "model: 1").formatted(name), () -> DELETE("/api/providers/" + name));
    }

    @Test
    void aModelAddedToAProviderIsLogged() {
        assertLogged(null, "Model 'extra' added to provider '%s' by the operator".formatted(provider),
                () -> POST("/api/providers/" + provider + "/models", "application/json", "{\"id\": \"extra\"}"));
    }

    // --- agents ---

    @Test
    void mainMovingAnAgentToAnotherModelIsLoggedInItsNameWithTheModelBefore() {
        var main = mainAgentId();

        assertLogged("main", "Agent '%s' model changed by agent 'main' to %s / m2 (was %s / m1)".formatted(agentName, provider, provider),
                () -> asAgent(() -> PUT(agentRequest(main), "/api/agents/" + agentId, "application/json", "{\"modelId\":\"m2\"}")));
    }

    @Test
    void eachModelOfAnAgentIsLoggedWhenSetAndWhenCleared() {
        var slots = Map.of("compaction model", List.of("compactionProvider", "compactionModel"),
                "memory model", List.of("memoryAutocaptureProvider", "memoryAutocaptureModel"));
        slots.forEach((slot, fields) -> {
            assertLogged(null, "Agent '%s' %s set by the operator to %s / m3".formatted(agentName, slot, provider),
                    () -> updateAgent("{\"%s\":\"%s\",\"%s\":\"m3\"}".formatted(fields.getFirst(), provider, fields.get(1))));
            assertLogged(null, "Agent '%s' %s cleared by the operator (was %s / m3)".formatted(agentName, slot, provider),
                    () -> updateAgent("{\"%s\":null,\"%s\":null}".formatted(fields.getFirst(), fields.get(1))));
        });
    }

    @Test
    void aFallbackModelIsLogged() {
        var other = mint("mcl-other");
        Tx.run(() -> {
            ConfigService.set("provider." + other + ".baseUrl", "http://127.0.0.1:1/v1");
            ConfigService.set("provider." + other + ".apiKey", "k");
            ConfigService.set("provider." + other + ".models", "[{\"id\":\"f1\",\"name\":\"F\",\"contextWindow\":1000}]");
        });
        ProviderRegistry.refreshNow();

        assertLogged(null, "Agent '%s' fallback model set by the operator to %s / f1".formatted(agentName, other),
                () -> updateAgent("{\"fallbackProvider\":\"%s\",\"fallbackModelId\":\"f1\"}".formatted(other)));
    }

    @Test
    void aCreatedAgentsModelIsLoggedWithWhoCreatedIt() {
        var name = agentName + "-b";

        assertLogged(null, "Agent '%s' model set by the operator to %s / m4".formatted(name, provider),
                () -> POST("/api/agents", "application/json",
                        "{\"name\":\"%s\",\"modelProvider\":\"%s\",\"modelId\":\"m4\"}".formatted(name, provider)));
    }

    @Test
    void anAgentSavedWithTheSameModelsOrRefusedAnUnknownOneLogsNoModel() {
        assertEquals(List.of(), logged(() -> {
            assertIsOk(updateAgent("{\"modelProvider\":\"%s\",\"modelId\":\"m1\",\"description\":\"new\"}".formatted(provider)));
            assertStatus(400, updateAgent("{\"compactionProvider\":\"%s\",\"compactionModel\":\"never-listed\"}".formatted(provider)));
        }));
    }

    // --- settings and the router ---

    @Test
    void aSettingMainChangesIsLoggedOnceWithItsProviderAndModel() {
        store(FIND_PROVIDER, "gone");
        store(FIND_MODEL, "old");
        var main = mainAgentId();
        var body = "{\"%s\":\"%s\",\"%s\":\"m2\"}".formatted(FIND_PROVIDER, provider, FIND_MODEL);

        assertLogged("main", "Setting 'chromeBridge.find' changed by agent 'main' to %s / m2 (was gone / old)".formatted(provider),
                () -> asAgent(() -> PatchFixture.patch(agentRequest(main), "/api/config", body)));
    }

    @Test
    void aSettingTheOperatorSavesOrDeletesInSettingsIsLogged() {
        store(FIND_PROVIDER, provider);
        store(FIND_MODEL, "m1");

        assertLogged(null, "Setting 'chromeBridge.find' changed by the operator to %s / m5 (was %s / m1)".formatted(provider, provider),
                () -> POST("/api/config", "application/json", "{\"key\":\"%s\",\"value\":\"m5\"}".formatted(FIND_MODEL)));
        assertLogged(null, "Setting 'chromeBridge.find' changed by the operator to %s (was %s / m5)".formatted(provider, provider),
                () -> DELETE("/api/config/" + FIND_MODEL));
        assertEquals(List.of(), logged(() -> assertIsOk(POST("/api/config", "application/json",
                "{\"key\":\"%s\",\"value\":\"%s\"}".formatted(FIND_PROVIDER, provider)))));
    }

    @Test
    void aRouterListIsLoggedUpToSixModelsAndWhenCleared() {
        var six = models(6);
        assertLogged(null, "Setting '%s' set by the operator to %s".formatted(CHAT_LIST, six), () -> putChatList(6));
        assertLogged(null, "Setting '%s' changed by the operator to %s, +1 more (was %s)".formatted(CHAT_LIST, six, six),
                () -> putChatList(7));
        assertLogged(null, "Setting '%s' cleared by the operator (was %s, +1 more)".formatted(CHAT_LIST, six), () -> putChatList(0));
    }

    // --- conversations ---

    @Test
    void aConversationsModelIsLoggedWhenSetAndWhenCleared() {
        Long id = Tx.run(() -> {
            var conversation = new Conversation();
            conversation.agent = Agent.findById(agentId);
            conversation.channelType = "web";
            conversation.peerId = "jf1516";
            conversation.save();
            return conversation.id;
        });
        var path = "/api/conversations/" + id + "/model-override";

        assertLogged(null, "Conversation %d of agent '%s' model set by the operator to %s / m2".formatted(id, agentName, provider),
                () -> PUT(path, "application/json", "{\"modelProvider\":\"%s\",\"modelId\":\"m2\"}".formatted(provider)));
        assertLogged(null, "Conversation %d of agent '%s' model cleared by the operator (was %s / m2)".formatted(id, agentName, provider),
                () -> DELETE(path));
    }

    // --- helpers ---

    private String mint(String stem) {
        var name = stem + "-" + UUID.randomUUID().toString().substring(0, 8);
        providers.add(name);
        return name;
    }

    private static void store(String key, String value) {
        Tx.run(() -> ConfigService.set(key, value));
    }

    private Http.Response updateAgent(String body) {
        return PUT("/api/agents/" + agentId, "application/json", body);
    }

    private Http.Response putChatList(int size) {
        var entries = IntStream.rangeClosed(1, size).mapToObj(i -> "{\"provider\":\"%s\",\"model\":\"m%d\"}".formatted(provider, i));
        return PUT("/api/router/models/chat", "application/json", "{\"models\":[" + entries.collect(Collectors.joining(",")) + "]}");
    }

    private String models(int size) {
        return IntStream.rangeClosed(1, size).mapToObj(i -> provider + " / m" + i).collect(Collectors.joining(", "));
    }

    private static Long mainAgentId() {
        return Tx.run(() -> {
            var main = Agent.findByName(Agent.MAIN_AGENT_NAME);
            return (main != null ? main : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1")).id;
        });
    }

    /** The request succeeds and logs {@code message} alone, {@code agent} being null for the operator's. */
    private static void assertLogged(String agent, String message, Supplier<Http.Response> request) {
        assertEquals(List.of(new EventLogger.Captured("INFO", "model_choice", agent, null, message, null)), logged(() -> {
            var response = request.get();
            assertTrue(Stream.of(200, 201).anyMatch(response.status::equals), () -> response.status + " " + getContent(response));
        }));
    }

    private static List<EventLogger.Captured> logged(Runnable requests) {
        return EventLogger.captureMatchingForTest(e -> e.category().equals("model_choice"), _ -> requests.run());
    }

    private static Http.Request agentRequest(Long id) {
        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(id)));
        return request;
    }

    /** Without the operator's session cookie, which FunctionalTest folds into every request. */
    private Http.Response asAgent(Supplier<Http.Response> request) {
        clearCookies();
        try {
            return request.get();
        } finally {
            clearCookies();
        }
    }
}
