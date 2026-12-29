import jobs.DefaultConfigJob;
import llm.ProviderRegistry;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import memory.MemoryStoreFactory;
import memory.MemoryVectorSettings;
import models.Agent;
import models.Config;
import models.Conversation;
import models.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.Tx;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * JF-1205: OpenAI is no longer a built-in provider. Once per install, the upgrade deletes its rows and clears every pick
 * of it (a chat's, a setting's, a router list's entries, an agent's fallback, memory capture and compaction model, a
 * task's model pin), switches off an agent left with no configured model, and records that it ran, so a provider added
 * later under the name stays.
 */
class RemovedOpenAiProviderTest extends UnitTest {

    private static final String MARKER = DefaultConfigJob.REMOVED_PROVIDER_DROPPED_KEY;
    /** Another provider, whose name starts like OpenAI's but whose rows the cleanup must leave. */
    private static final String ALT = "openai-removal-alt";
    private static final List<String> KEYS = Stream.concat(Stream.of(
            "provider.openai.baseUrl", "provider.openai.apiKey", "provider.openai.models", "provider.openai.enabled",
            "provider.openai.paymentModality", "provider.openai.subscriptionMonthlyUsd", "imagegen.openai.model",
            "provider." + ALT + ".baseUrl", "provider." + ALT + ".apiKey", "provider." + ALT + ".models",
            "caption.provider", "caption.model", "transcription.provider", "transcription.model",
            "imagegen.provider", "subagent.modelProvider", "subagent.modelId",
            "skillsPromotion.provider", "skillsPromotion.model", RouterPolicy.CLASSIFIER_PROVIDER,
            RouterPolicy.CLASSIFIER_MODEL, MemoryVectorSettings.KEY_ENABLED, MemoryVectorSettings.KEY_PROVIDER,
            MemoryVectorSettings.KEY_MODEL, ProviderRegistry.PRIMARY_PROVIDER_KEY, MARKER),
            Arrays.stream(TaskClass.values()).map(RouterPolicy::modelsKey)).toList();

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    @AfterEach
    void tearDown() {
        KEYS.forEach(ConfigService::delete);
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        MemoryStoreFactory.reset();
    }

    @Test
    void everyOpenAiRowIsDeletedKeyedOrNotAndOtherProvidersStay() {
        seedOpenAi();
        ConfigService.set("provider.openai.enabled", "true");
        ConfigService.set("provider.openai.paymentModality", "SUBSCRIPTION");
        ConfigService.set("provider.openai.subscriptionMonthlyUsd", "20");
        ConfigService.set("imagegen.openai.model", "gpt-image-1");
        seedAlt();

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        for (var key : List.of("provider.openai.baseUrl", "provider.openai.apiKey", "provider.openai.models",
                "provider.openai.enabled", "provider.openai.paymentModality", "provider.openai.subscriptionMonthlyUsd",
                "imagegen.openai.model")) {
            assertNull(ConfigService.get(key), key);
        }
        assertEquals(0L, (long) Tx.run(() -> Config.count("key like ?1", "provider.openai.%")));
        assertEquals("https://alt.invalid/v1", ConfigService.get("provider." + ALT + ".baseUrl"));
        assertEquals("true", ConfigService.get(MARKER));
        assertEquals(List.of(
                        "OpenAI is no longer a provider, so the upgrade deleted config row imagegen.openai.model",
                        "OpenAI is no longer a provider, so the upgrade deleted config row provider.openai.apiKey",
                        "OpenAI is no longer a provider, so the upgrade deleted config row provider.openai.baseUrl",
                        "OpenAI is no longer a provider, so the upgrade deleted config row provider.openai.enabled",
                        "OpenAI is no longer a provider, so the upgrade deleted config row provider.openai.models",
                        "OpenAI is no longer a provider, so the upgrade deleted config row provider.openai.paymentModality",
                        "OpenAI is no longer a provider, so the upgrade deleted config row provider.openai.subscriptionMonthlyUsd"),
                events.stream().map(EventLogger.Captured::message).sorted().toList());
    }

    @Test
    void anAgentLeftWithNoConfiguredModelIsSwitchedOffAndOneWithAFallbackStaysOn() {
        seedOpenAi();
        seedAlt();
        var onlyOpenAi = seedAgent("openai-removal-only", null, null);
        var withFallback = seedAgent("openai-removal-fallback", ALT, "alt-model");

        DefaultConfigJob.dropRemovedProviderOnce();

        assertFalse(enabled(onlyOpenAi), "an agent with no configured model left is switched off, as Settings does");
        assertTrue(enabled(withFallback), "an agent whose fallback is configured keeps running on it");
    }

    @Test
    void aChatsOpenAiPickIsClearedAndAnotherProvidersPickStays() {
        var agent = seedAgent("openai-removal-chats", null, null);
        var onOpenAi = seedConversation(agent, "openai", "gpt-x");
        var onAlt = seedConversation(agent, ALT, "alt-model");

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        assertEquals(Arrays.asList(null, null), override(onOpenAi));
        assertEquals(List.of(ALT, "alt-model"), override(onAlt));
        assertEquals(List.of("OpenAI is no longer a provider, so the upgrade cleared the OpenAI model pick of 1 conversation"),
                events.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void severalChatPicksAreCountedInThePlural() {
        var agent = seedAgent("openai-removal-plural", null, null);
        seedConversation(agent, "openai", "gpt-x");
        seedConversation(agent, "openai", "gpt-y");

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        assertEquals(List.of("OpenAI is no longer a provider, so the upgrade cleared the OpenAI model pick of 2 conversations"),
                events.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void aSettingThatPickedOpenAiIsClearedWithItsModelAndAnotherPickStays() {
        ConfigService.set("caption.provider", "openai");
        ConfigService.set("caption.model", "gpt-4o-mini");
        ConfigService.set("transcription.provider", "openai");
        ConfigService.set("transcription.model", "whisper-1");
        ConfigService.set("imagegen.provider", "openai");
        ConfigService.set("imagegen.openai.model", "gpt-image-1");
        ConfigService.set("subagent.modelProvider", "openai");
        ConfigService.set("subagent.modelId", "gpt-x");
        ConfigService.set("skillsPromotion.provider", ALT);
        ConfigService.set("skillsPromotion.model", "alt-model");
        ConfigService.set(RouterPolicy.CLASSIFIER_PROVIDER, "openai");
        ConfigService.set(RouterPolicy.CLASSIFIER_MODEL, "gpt-x");
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "true");
        ConfigService.set(MemoryVectorSettings.KEY_PROVIDER, "openai");
        ConfigService.set(MemoryVectorSettings.KEY_MODEL, "text-embedding-3-small");
        ConfigService.set(ProviderRegistry.PRIMARY_PROVIDER_KEY, "openai");

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        for (var key : List.of("caption.provider", "caption.model", "transcription.provider", "transcription.model",
                "imagegen.provider", "imagegen.openai.model", "subagent.modelProvider", "subagent.modelId",
                RouterPolicy.CLASSIFIER_PROVIDER, RouterPolicy.CLASSIFIER_MODEL, MemoryVectorSettings.KEY_PROVIDER,
                MemoryVectorSettings.KEY_MODEL, ProviderRegistry.PRIMARY_PROVIDER_KEY)) {
            assertNull(ConfigService.get(key), key);
        }
        assertEquals("", MemoryVectorSettings.provider(), "the memory store reads the cleared embedding provider");
        assertFalse(MemoryVectorSettings.enabled(), "with its model cleared, vector memory waits for the operator's pick");
        assertEquals(ALT, ConfigService.get("skillsPromotion.provider"));
        assertEquals("alt-model", ConfigService.get("skillsPromotion.model"));
        assertEquals(List.of(
                        "OpenAI is no longer a provider, so the upgrade deleted config row imagegen.openai.model",
                        "OpenAI is no longer a provider, so the upgrade cleared subagent.modelProvider and subagent.modelId, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared caption.provider and caption.model, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared transcription.provider and transcription.model, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared imagegen.provider and imagegen.openai.model, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared router.classifier.provider and router.classifier.model, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared memory.jpa.vector.provider and memory.jpa.vector.model, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared llm.primaryProvider, which picked it"),
                events.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void aRouterListLosesItsOpenAiEntriesAndOneLeftEmptyIsDeleted() {
        var chat = RouterPolicy.modelsKey(TaskClass.CHAT);
        var summarize = RouterPolicy.modelsKey(TaskClass.SUMMARIZE);
        var agentic = RouterPolicy.modelsKey(TaskClass.AGENTIC);
        var reasoning = RouterPolicy.modelsKey(TaskClass.REASONING);
        ConfigService.set(chat, "[{\"provider\":\"openai\",\"model\":\"gpt-x\"},{\"provider\":\"" + ALT
                + "\",\"model\":\"alt-model\"}]");
        ConfigService.set(summarize, "[{\"provider\":\"" + ALT + "\",\"model\":\"alt-model\"}]");
        ConfigService.set(agentic, "not a list");
        ConfigService.set(reasoning, "[{\"provider\":\"openai\",\"model\":\"gpt-x\"},{\"provider\":\" openai \",\"model\":\"gpt-y\"}]");

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        assertEquals("[{\"provider\":\"" + ALT + "\",\"model\":\"alt-model\"}]", ConfigService.get(chat));
        assertEquals("[{\"provider\":\"" + ALT + "\",\"model\":\"alt-model\"}]", ConfigService.get(summarize));
        assertEquals("not a list", ConfigService.get(agentic));
        assertNull(ConfigService.get(reasoning), "a list left with no entry is deleted, as a new install has none");
        assertEquals(List.of(
                        "OpenAI is no longer a provider, so the upgrade removed it from " + chat,
                        "OpenAI is no longer a provider, so the upgrade removed it from " + reasoning),
                events.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void anAgentsFallbackMemoryCaptureAndCompactionPicksOfOpenAiAreClearedAndOthersStay() {
        seedOpenAi();
        seedAlt();
        var allOnOpenAi = seedAgentOn("openai-removal-all", ALT, "alt-model", agent -> {
            agent.fallbackProvider = "openai";
            agent.fallbackModelId = "gpt-x";
            agent.memoryAutocaptureProvider = "openai";
            agent.memoryAutocaptureModel = "gpt-x";
            agent.compactionProvider = "openai";
            agent.compactionModel = "gpt-x";
        });
        var allOnAlt = seedAgentOn("openai-removal-none", ALT, "alt-model", agent -> {
            agent.fallbackProvider = ALT;
            agent.fallbackModelId = "alt-model";
            agent.memoryAutocaptureProvider = ALT;
            agent.memoryAutocaptureModel = "alt-model";
            agent.compactionProvider = ALT;
            agent.compactionModel = "alt-model";
        });
        var bothOnOpenAi = seedAgent("openai-removal-both", "openai", "gpt-x");

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        assertEquals(Arrays.asList(null, null, null, null, null, null, true), picks(allOnOpenAi));
        assertEquals(List.of(ALT, "alt-model", ALT, "alt-model", ALT, "alt-model", true), picks(allOnAlt));
        assertEquals(Arrays.asList(null, null, null, null, null, null, false), picks(bothOnOpenAi),
                "an agent whose model and fallback were both on OpenAI is left with neither, and switched off");
        assertEquals(List.of(
                        "OpenAI is no longer a provider, so the upgrade cleared the OpenAI fallback model, memory capture model "
                                + "and compaction model of agent openai-removal-all",
                        "OpenAI is no longer a provider, so the upgrade cleared the OpenAI fallback model of agent openai-removal-both"),
                events.stream().map(EventLogger.Captured::message).filter(m -> m.contains(" of agent ")).toList());
    }

    @Test
    void aTasksOpenAiModelPinIsClearedSoItFollowsItsAgent() {
        var agent = seedAgent("openai-removal-tasks", null, null);
        var onOpenAi = seedTask(agent, "openai-removal-task-openai", "openai", "gpt-x");
        var onAlt = seedTask(agent, "openai-removal-task-alt", ALT, "alt-model");
        var unpinned = seedTask(agent, "openai-removal-task-unpinned", null, null);

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        assertEquals(Arrays.asList(null, null), taskModel(onOpenAi));
        assertEquals(List.of(ALT, "alt-model"), taskModel(onAlt));
        assertEquals(Arrays.asList(null, null), taskModel(unpinned));
        assertEquals(List.of("OpenAI is no longer a provider, so the upgrade cleared the OpenAI model pin of 1 task, so each "
                        + "follows its agent"),
                events.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void itRunsOnceSoAProviderAddedLaterUnderTheNameStays() {
        DefaultConfigJob.dropRemovedProviderOnce();
        seedOpenAi();
        ConfigService.set("caption.provider", "openai");

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        assertEquals("https://openai.invalid/v1", ConfigService.get("provider.openai.baseUrl"));
        assertEquals("openai", ConfigService.get("caption.provider"));
        assertEquals(List.of(), events);
    }

    @Test
    void anInstallWithNothingOnOpenAiOnlyRecordsThatItRan() {
        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        assertEquals(List.of(), events);
        assertEquals("true", ConfigService.get(MARKER));
    }

    private static void seedOpenAi() {
        ConfigService.set("provider.openai.baseUrl", "https://openai.invalid/v1");
        ConfigService.set("provider.openai.apiKey", "test-key");
        ConfigService.set("provider.openai.models", "[{\"id\":\"gpt-x\",\"name\":\"GPT X\"}]");
    }

    private static void seedAlt() {
        ConfigService.set("provider." + ALT + ".baseUrl", "https://alt.invalid/v1");
        ConfigService.set("provider." + ALT + ".apiKey", "test-key");
        ConfigService.set("provider." + ALT + ".models", "[{\"id\":\"alt-model\",\"name\":\"Alt\"}]");
    }

    /** An enabled agent on OpenAI's {@code gpt-x}, with the given fallback. */
    private static Long seedAgent(String name, String fallbackProvider, String fallbackModelId) {
        return seedAgentOn(name, "openai", "gpt-x", agent -> {
            agent.fallbackProvider = fallbackProvider;
            agent.fallbackModelId = fallbackModelId;
        });
    }

    private static Long seedAgentOn(String name, String provider, String modelId, Consumer<Agent> rest) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = provider;
            agent.modelId = modelId;
            agent.enabled = true;
            rest.accept(agent);
            agent.save();
            return agent.id;
        });
    }

    private static Long seedTask(Long agentId, String name, String provider, String modelId) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agentId);
            task.name = name;
            task.description = "the prompt of " + name;
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.modelProvider = provider;
            task.modelId = modelId;
            task.save();
            return task.id;
        });
    }

    /** The agent's fallback, memory capture and compaction pairs, then whether it is enabled. */
    private static List<Object> picks(Long agentId) {
        return Tx.run(() -> {
            Agent a = Agent.findById(agentId);
            return Arrays.asList(a.fallbackProvider, a.fallbackModelId, a.memoryAutocaptureProvider,
                    a.memoryAutocaptureModel, a.compactionProvider, a.compactionModel, a.enabled);
        });
    }

    private static List<String> taskModel(Long taskId) {
        return Tx.run(() -> {
            Task t = Task.findById(taskId);
            return Arrays.asList(t.modelProvider, t.modelId);
        });
    }

    private static Long seedConversation(Long agentId, String provider, String modelId) {
        return Tx.run(() -> {
            var conversation = new Conversation();
            conversation.agent = Agent.findById(agentId);
            conversation.channelType = "web";
            conversation.peerId = "local";
            conversation.modelProviderOverride = provider;
            conversation.modelIdOverride = modelId;
            conversation.save();
            return conversation.id;
        });
    }

    private static boolean enabled(Long agentId) {
        return Tx.run(() -> Agent.<Agent>findById(agentId).enabled);
    }

    private static List<String> override(Long conversationId) {
        return Tx.run(() -> {
            Conversation c = Conversation.findById(conversationId);
            return Arrays.asList(c.modelProviderOverride, c.modelIdOverride);
        });
    }
}
