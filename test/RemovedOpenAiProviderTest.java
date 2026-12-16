import jobs.DefaultConfigJob;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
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

/**
 * JF-1205: OpenAI is no longer a built-in provider. Once per install, the upgrade deletes its rows, switches off an
 * agent left with no configured model, clears each chat's and each setting's pick of it, and records that it ran, so
 * a provider added later under the name stays.
 */
class RemovedOpenAiProviderTest extends UnitTest {

    private static final String MARKER = DefaultConfigJob.REMOVED_PROVIDER_DROPPED_KEY;
    /** Another provider, whose name starts like OpenAI's but whose rows the cleanup must leave. */
    private static final String ALT = "openai-removal-alt";
    private static final List<String> KEYS = List.of(
            "provider.openai.baseUrl", "provider.openai.apiKey", "provider.openai.models", "provider.openai.enabled",
            "provider.openai.paymentModality", "provider.openai.subscriptionMonthlyUsd", "imagegen.openai.model",
            "provider." + ALT + ".baseUrl", "provider." + ALT + ".apiKey", "provider." + ALT + ".models",
            "caption.provider", "caption.model", "transcription.provider", "transcription.model",
            "imagegen.provider", "subagent.modelProvider", "subagent.modelId",
            "skillsPromotion.provider", "skillsPromotion.model", MARKER);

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
        assertEquals(0L, (long) Tx.run(() -> models.Config.count("key like ?1", "provider.openai.%")));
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
        assertEquals(List.of("OpenAI is no longer a provider, so the upgrade cleared the OpenAI model pick of 1 conversations"),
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

        var events = EventLogger.captureForTest(DefaultConfigJob::dropRemovedProviderOnce);

        for (var key : List.of("caption.provider", "caption.model", "transcription.provider", "transcription.model",
                "imagegen.provider", "imagegen.openai.model", "subagent.modelProvider", "subagent.modelId")) {
            assertNull(ConfigService.get(key), key);
        }
        assertEquals(ALT, ConfigService.get("skillsPromotion.provider"));
        assertEquals("alt-model", ConfigService.get("skillsPromotion.model"));
        assertEquals(List.of(
                        "OpenAI is no longer a provider, so the upgrade deleted config row imagegen.openai.model",
                        "OpenAI is no longer a provider, so the upgrade cleared subagent.modelProvider and subagent.modelId, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared caption.provider and caption.model, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared transcription.provider and transcription.model, which picked it",
                        "OpenAI is no longer a provider, so the upgrade cleared imagegen.provider and imagegen.openai.model, which picked it"),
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
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "openai";
            agent.modelId = "gpt-x";
            agent.fallbackProvider = fallbackProvider;
            agent.fallbackModelId = fallbackModelId;
            agent.enabled = true;
            agent.save();
            return agent.id;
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
