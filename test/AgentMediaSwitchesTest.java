import agents.MediaAccess;
import agents.MediaAccess.Kind;
import agents.ModelResolver;
import llm.LlmProvider;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ToolDef;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * JF-1157: an agent's vision switch is applied where its model is resolved, so every reader of the resolved model
 * treats a model with vision as one without it.
 */
class AgentMediaSwitchesTest extends UnitTest {

    private static final List<String> FALLBACK_MODELS =
            List.of("caption.provider", "transcription.provider", "video.provider");

    private String provider;
    private final Map<String, String> priorFallbacks = new HashMap<>();

    @BeforeEach
    void setUp() {
        provider = "jf1157-" + UUID.randomUUID().toString().substring(0, 8);
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:9999/v1");
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"eyes\",\"contextWindow\":1000,\"supportsVision\":true,\"supportsAudio\":true},"
                        + "{\"id\":\"watcher\",\"contextWindow\":1000,\"supportsVideo\":true},"
                        + "{\"id\":\"blind\",\"contextWindow\":1000},"
                        + "{\"id\":\"mute\",\"contextWindow\":1000,\"supportsTools\":false}]");
        ProviderRegistry.refresh();
        for (var key : FALLBACK_MODELS) {
            priorFallbacks.put(key, ConfigService.get(key));
            ConfigService.set(key, "");
        }
    }

    @AfterEach
    void tearDown() {
        for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) ConfigService.delete("provider." + provider + key);
        ProviderRegistry.refresh();
        priorFallbacks.forEach((key, prior) -> {
            if (prior == null) ConfigService.delete(key);
            else ConfigService.set(key, prior);
        });
    }

    @Test
    void anAgentWithVisionOffResolvesItsModelWithoutVisionAndOtherwiseAsListed() {
        var listed = listed("eyes");

        var resolved = ModelResolver.resolveModelInfo(agent("eyes", false), new Conversation(), registered()).orElseThrow();

        assertEquals(new ModelInfo(listed.id(), listed.name(), listed.contextWindow(), listed.maxTokens(),
                listed.supportsThinking(), false, listed.supportsAudio(), listed.supportsVideo(), listed.supportsTools(),
                listed.promptPrice(), listed.completionPrice(), listed.cachedReadPrice(), listed.cacheWritePrice(),
                listed.thinkingLevels(), listed.alwaysThinks()), resolved);
        assertTrue(resolved.supportsAudio(), "only vision is taken away");
    }

    @Test
    void anAgentWithVisionOnResolvesItsModelAsListed() {
        assertEquals(listed("eyes"),
                ModelResolver.resolveModelInfo(agent("eyes", true), new Conversation(), registered()).orElseThrow());
    }

    @Test
    void aModelWithoutVisionResolvesAsListedWhateverTheSwitch() {
        assertEquals(listed("blind"),
                ModelResolver.resolveModelInfo(agent("blind", false), new Conversation(), registered()).orElseThrow());
        assertEquals(listed("blind"),
                ModelResolver.resolveModelInfo(agent("blind", true), new Conversation(), registered()).orElseThrow());
    }

    @Test
    void aModelLookupForAnAgentWithVisionOffHasNoVision() {
        assertFalse(ModelResolver.modelInfo(agent("eyes", false), registered(), "eyes").supportsVision());
        assertTrue(ModelResolver.modelInfo(agent("eyes", true), registered(), "eyes").supportsVision());
        assertTrue(ModelResolver.modelInfo(null, registered(), "eyes").supportsVision(),
                "no agent leaves every switch on");
        assertNull(ModelResolver.modelInfo(agent("eyes", false), registered(), "unlisted"));
    }

    @Test
    void anAgentWithAudioOffResolvesItsModelWithoutAudioAndOtherwiseAsListed() {
        var listed = listed("eyes");

        var resolved = ModelResolver.resolveModelInfo(audioOff(agent("eyes", true)), new Conversation(), registered())
                .orElseThrow();

        assertEquals(new ModelInfo(listed.id(), listed.name(), listed.contextWindow(), listed.maxTokens(),
                listed.supportsThinking(), true, false, listed.supportsVideo(), listed.supportsTools(),
                listed.promptPrice(), listed.completionPrice(), listed.cachedReadPrice(), listed.cacheWritePrice(),
                listed.thinkingLevels(), listed.alwaysThinks()), resolved);
        assertFalse(ModelResolver.modelInfo(audioOff(agent("eyes", true)), registered(), "eyes").supportsAudio());
    }

    @Test
    void anAgentWithVideoOffResolvesItsModelWithoutVideoAndOtherwiseAsListed() {
        var listed = listed("watcher");

        var resolved = ModelResolver.resolveModelInfo(videoOff(agent("watcher", true)), new Conversation(), registered())
                .orElseThrow();

        assertEquals(new ModelInfo(listed.id(), listed.name(), listed.contextWindow(), listed.maxTokens(),
                listed.supportsThinking(), listed.supportsVision(), listed.supportsAudio(), false, listed.supportsTools(),
                listed.promptPrice(), listed.completionPrice(), listed.cachedReadPrice(), listed.cacheWritePrice(),
                listed.thinkingLevels(), listed.alwaysThinks()), resolved);
        assertFalse(ModelResolver.modelInfo(videoOff(agent("watcher", true)), registered(), "watcher").supportsVideo());
        assertTrue(ModelResolver.modelInfo(agent("watcher", true), registered(), "watcher").supportsVideo());
    }

    // --- MediaAccess.canTake: whether an agent can take a kind of media at all ---

    @Test
    void anAgentTakesPicturesAsSuchWithVisionOnOrAsDescriptionsWithCaptionsOnAndACaptionModelSet() {
        assertTrue(MediaAccess.canTake(agent("eyes", true), Kind.PICTURE));
        assertFalse(MediaAccess.canTake(agent("eyes", false), Kind.PICTURE), "no caption model is set");
        assertFalse(MediaAccess.canTake(agent("blind", true), Kind.PICTURE), "no caption model is set");

        ConfigService.set("caption.provider", "openrouter");

        assertTrue(MediaAccess.canTake(agent("eyes", false), Kind.PICTURE));
        assertTrue(MediaAccess.canTake(agent("blind", true), Kind.PICTURE));
        assertFalse(MediaAccess.canTake(captionsOff(agent("eyes", false)), Kind.PICTURE));
        assertFalse(MediaAccess.canTake(captionsOff(agent("blind", true)), Kind.PICTURE));
        assertTrue(MediaAccess.canTake(captionsOff(agent("eyes", true)), Kind.PICTURE),
                "a model that views pictures needs no captions");
    }

    @Test
    void anAgentTakesAudioAsSuchWithAudioOnOrAsTranscriptsWithTranscriptionOnAndAnEngineSet() {
        assertTrue(MediaAccess.canTake(agent("eyes", true), Kind.AUDIO));
        assertFalse(MediaAccess.canTake(audioOff(agent("eyes", true)), Kind.AUDIO), "no transcription engine is set");
        assertFalse(MediaAccess.canTake(agent("blind", true), Kind.AUDIO), "no transcription engine is set");

        ConfigService.set("transcription.provider", "openrouter");

        assertTrue(MediaAccess.canTake(audioOff(agent("eyes", true)), Kind.AUDIO));
        assertTrue(MediaAccess.canTake(agent("blind", true), Kind.AUDIO));
        assertFalse(MediaAccess.canTake(transcriptionOff(audioOff(agent("eyes", true))), Kind.AUDIO));
        assertFalse(MediaAccess.canTake(transcriptionOff(agent("blind", true)), Kind.AUDIO));
        assertTrue(MediaAccess.canTake(transcriptionOff(agent("eyes", true)), Kind.AUDIO),
                "a model that hears audio needs no transcripts");
    }

    @Test
    void anAgentTakesVideoAsSuchWithVideoOnOrWithInterpretationOnAsFramesOrThroughAVideoOrCaptionModel() {
        assertTrue(MediaAccess.canTake(agent("watcher", true), Kind.VIDEO));
        assertTrue(MediaAccess.canTake(interpretationOff(agent("watcher", true)), Kind.VIDEO),
                "a model that watches video needs no interpretation");
        assertFalse(MediaAccess.canTake(videoOff(agent("watcher", true)), Kind.VIDEO), "nothing is set to interpret it");
        assertTrue(MediaAccess.canTake(agent("eyes", true), Kind.VIDEO), "its frames go to a model with vision");
        assertFalse(MediaAccess.canTake(interpretationOff(agent("eyes", true)), Kind.VIDEO), "frames are interpretation");
        assertFalse(MediaAccess.canTake(agent("eyes", false), Kind.VIDEO), "nor as frames with vision off");
        assertFalse(MediaAccess.canTake(agent("blind", true), Kind.VIDEO));

        ConfigService.set("video.provider", "openrouter");
        assertTrue(MediaAccess.canTake(agent("blind", true), Kind.VIDEO));
        assertTrue(MediaAccess.canTake(videoOff(agent("watcher", true)), Kind.VIDEO));
        assertFalse(MediaAccess.canTake(interpretationOff(agent("blind", true)), Kind.VIDEO));

        ConfigService.set("video.provider", "");
        ConfigService.set("caption.provider", "openrouter");
        assertTrue(MediaAccess.canTake(agent("blind", true), Kind.VIDEO), "a summary of its captioned frames");
        assertTrue(MediaAccess.canTake(captionsOff(agent("blind", true)), Kind.VIDEO),
                "the captions switch covers pictures only");
        assertFalse(MediaAccess.canTake(interpretationOff(agent("blind", true)), Kind.VIDEO));
    }

    @Test
    void aTurnOpensFilesOnlyWhenItOffersAToolThatOpensThemOnAModelThatCallsTools() {
        var filesystem = List.of(ToolDef.of("filesystem", "", Map.of()));
        assertEquals(List.of(true, false, true, false, false),
                List.of(MediaAccess.forTurn(agent("eyes", true), filesystem).filesOpenable(),
                        MediaAccess.forTurn(agent("mute", true), filesystem).filesOpenable(),
                        MediaAccess.forTurn(agent("unlisted", true), filesystem).filesOpenable(),
                        MediaAccess.forTurn(agent("eyes", true), List.of(ToolDef.of("web_search", "", Map.of())))
                                .filesOpenable(),
                        MediaAccess.forTurn(agent("eyes", true), null).filesOpenable()),
                "[offered filesystem, the same on a model that calls no tools, on one not listed, offered only"
                        + " web_search, offered none]");
    }

    @Test
    void whetherAFileOpensIsAskedOfTheTurnNotOfTheAgent() {
        var eyes = agent("eyes", true);
        assertThrows(IllegalArgumentException.class, () -> MediaAccess.canTake(eyes, Kind.FILE));
    }

    @Test
    void anAgentWhoseModelIsNotListedTakesOnlyWhatItsFallbacksGive() {
        var unlisted = agent("unlisted", true);
        assertEquals(List.of(false, false, false), List.of(MediaAccess.canTake(unlisted, Kind.PICTURE),
                MediaAccess.canTake(unlisted, Kind.AUDIO), MediaAccess.canTake(unlisted, Kind.VIDEO)));

        ConfigService.set("caption.provider", "openrouter");
        ConfigService.set("transcription.provider", "openrouter");

        assertEquals(List.of(true, true, true), List.of(MediaAccess.canTake(unlisted, Kind.PICTURE),
                MediaAccess.canTake(unlisted, Kind.AUDIO), MediaAccess.canTake(unlisted, Kind.VIDEO)));
    }

    private static Agent audioOff(Agent agent) {
        agent.audioEnabled = false;
        return agent;
    }

    private static Agent transcriptionOff(Agent agent) {
        agent.transcriptionEnabled = false;
        return agent;
    }

    private static Agent videoOff(Agent agent) {
        agent.videoEnabled = false;
        return agent;
    }

    private static Agent interpretationOff(Agent agent) {
        agent.videoInterpretationEnabled = false;
        return agent;
    }

    private static Agent captionsOff(Agent agent) {
        agent.captionsEnabled = false;
        return agent;
    }

    private LlmProvider registered() {
        return ProviderRegistry.get(provider);
    }

    private ModelInfo listed(String modelId) {
        return registered().config().models().stream().filter(m -> m.id().equals(modelId)).findFirst().orElseThrow();
    }

    private Agent agent(String modelId, boolean vision) {
        var agent = new Agent();
        agent.modelProvider = provider;
        agent.modelId = modelId;
        agent.visionEnabled = vision;
        return agent;
    }
}
