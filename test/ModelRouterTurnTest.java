import agents.AgentRunner;
import agents.CurrentTimeInjector;
import agents.ToolRegistry;
import agents.TurnRouting;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import llm.routing.ReasoningEffort;
import llm.routing.RouteDecision.Target;
import llm.routing.RouterPolicy;
import llm.routing.SubscriptionUsage;
import llm.routing.TaskClass;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import slash.Commands;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JCLAW-1222 end to end: a conversation on {@code router/auto} streams through the model the router
 * picked, records the route beside the model that actually answered, fails over when that model
 * refuses before saying anything, and is accepted wherever a model is chosen.
 */
class ModelRouterTurnTest extends TransactionalUnitTest {

    private static final String SSE_REPLY = """
            data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"%s"},"finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":3,"total_tokens":15}}

            data: [DONE]

            """;

    private HttpServer llmServer;
    private String subscription;
    private String perToken;
    private final AtomicInteger subscriptionCalls = new AtomicInteger();
    private final AtomicInteger perTokenCalls = new AtomicInteger();
    private final List<String> subscriptionBodies = new CopyOnWriteArrayList<>();
    private final List<String> perTokenBodies = new CopyOnWriteArrayList<>();
    /** What each provider answers its next calls with, before the reply {@link #startServer} gave it. */
    private final Queue<Answer> subscriptionScript = new ConcurrentLinkedQueue<>();
    private final Queue<Answer> perTokenScript = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void setUp() {
        DecisionBreakers.reset();
        ToolRegistryFixture.publishForTest(List.of(lookupTool()));
        var id = UUID.randomUUID().toString().substring(0, 8);
        subscription = "rt-sub-" + id;
        perToken = "rt-pt-" + id;
    }

    @AfterEach
    void tearDown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            for (var c : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(c));
            for (var name : List.of(subscription, perToken)) {
                SubscriptionUsage.clearForTest(name);
                CircuitBreakers.remove(LlmResilience.breakerName(name));
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models", ".paymentModality"}) {
                    ConfigService.delete("provider." + name + suffix);
                }
            }
        } finally {
            DecisionBreakers.reset();
            ToolRegistryFixture.release();
        }
    }

    @Test
    void aRoutedTurnStreamsFromTheChosenModelAndRecordsItsRoute() throws Exception {
        startServer(200, 200);
        configure();
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-routed");
        commit();

        var harness = streamAndAwait(agent, convo, "hello there");

        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("from the subscription", harness.completed.get());
        assertEquals(1, subscriptionCalls.get());
        assertEquals(0, perTokenCalls.get(), "the per-token model is only the fallback");
        assertTrue(harness.statuses.stream().anyMatch(s -> s.startsWith("{\"route\":") && s.contains(subscription)
                        && s.contains("\"thinkingMode\":\"low\"")),
                "the chosen model, and the low effort a chat prompt gets, precede the reply: " + harness.statuses);

        var usage = lastAssistantUsage(convo);
        assertEquals(subscription, usage.get("modelProvider").getAsString());
        assertEquals("test-model", usage.get("modelId").getAsString());
        var route = usage.getAsJsonObject("route");
        assertEquals("chat", route.get("class").getAsString());
        assertFalse(route.has("failover"));
        assertEquals("low", route.get("thinkingMode").getAsString(), "a reload shows the effort the reply ran at");

        var prior = TurnRouting.readPriorTurn(convo.id, null);
        assertEquals(TaskClass.CHAT, prior.taskClass(), "the next turn reads the route back for stickiness");
        assertEquals(ReasoningEffort.LOW, prior.effort(), "and the effort, which a call it starts early runs at");
        assertEquals(new Target(subscription, "test-model"), prior.target());
        assertEquals(12, prior.promptTokens());
    }

    @Test
    void aRoutedSyncTurnRecordsItsRouteForTheNextTurn() throws Exception {
        startServer(200, 200);
        configure();
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-sync-routed");
        commit();

        assertEquals("from the subscription", runSync(agent, convo, "hello there"));

        var usage = lastAssistantUsage(convo);
        assertEquals(12, usage.get("prompt").getAsInt());
        assertEquals(3, usage.get("completion").getAsInt());
        assertEquals(15, usage.get("total").getAsInt());
        assertEquals(subscription, usage.get("modelProvider").getAsString());
        assertEquals("test-model", usage.get("modelId").getAsString());
        var route = usage.getAsJsonObject("route");
        assertEquals("chat", route.get("class").getAsString());
        assertEquals("low", route.get("thinkingMode").getAsString());

        var prior = TurnRouting.readPriorTurn(convo.id, null);
        assertEquals(TaskClass.CHAT, prior.taskClass());
        assertEquals(new Target(subscription, "test-model"), prior.target());
        assertEquals(12, prior.promptTokens());
    }

    @Test
    void aSyncTurnSavesTheUsageRecordAStreamedTurnSaves() throws Exception {
        startServer(200, 200);
        configure();
        var agent = persistAgent();
        var streamedConvo = ConversationService.create(agent, "web", "u-same-streamed");
        var syncConvo = ConversationService.create(agent, "web", "u-same-sync");
        commit();

        assertNull(streamAndAwait(agent, streamedConvo, "hello there").error.get());
        assertEquals("from the subscription", runSync(agent, syncConvo, "hello there"));

        var streamed = lastAssistantUsage(streamedConvo);
        var sync = lastAssistantUsage(syncConvo);
        // Timings differ run to run, and only a stream has a body to time.
        for (var timing : List.of("durationMs", "reasoningDurationMs", "streamBodyMs", "lastWriteMs")) {
            streamed.remove(timing);
            sync.remove(timing);
        }
        assertEquals(streamed, sync);
    }

    @Test
    void aModelThatRefusesBeforeAnyTokenHandsTheTurnToTheFallback() throws Exception {
        startServer(402, 200);
        configure();
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-failover");
        commit();

        var harness = streamAndAwait(agent, convo, "hello there");

        assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
        assertEquals("from per-token", harness.completed.get());
        assertEquals(1, subscriptionCalls.get());
        assertEquals(1, perTokenCalls.get());
        assertTrue(harness.statuses.stream().anyMatch(s -> s.contains("\"failover\":true") && s.contains(perToken)
                        && s.contains("\"thinkingMode\":\"low\"")),
                "the switch is announced so the badge can say so: " + harness.statuses);

        var usage = lastAssistantUsage(convo);
        assertEquals(perToken, usage.get("modelProvider").getAsString(),
                "cost is attributed to the model that answered, not the one that refused");
        assertTrue(usage.getAsJsonObject("route").get("failover").getAsBoolean());
        assertTrue(SubscriptionUsage.isMarkedUnavailable(subscription, "test-model"),
                "a 402 benches the provider so the next turn does not try it first again");
    }

    @Test
    void aPromotedFallbackRecordsItsCallAsTheRepliesOwnWithNoFailoverPart() throws Exception {
        startServer(402, 200);
        configure();
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-promoted-usage");
        commit();

        var harness = streamAndAwait(agent, convo, "hello there");

        assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
        var usage = lastAssistantUsage(convo);
        assertEquals(perToken, usage.get("modelProvider").getAsString(), usage::toString);
        assertEquals(List.of(1, 12, 3), List.of(usage.get("calls").getAsInt(), usage.get("prompt").getAsInt(),
                usage.get("completion").getAsInt()), usage::toString);
        assertFalse(usage.has("failover"), "the promoted model is the one the reply is recorded under: " + usage);
    }

    @Test
    void aFallbackWithoutVisionThatTakesOverTheTurnGetsAnUploadsCaptionInPlaceOfItsPixels() throws Exception {
        startServer(402, 200);
        configure(",\"supportsVision\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-picture");
        var picture = seedPicture(agent, convo);
        commit();
        try {
            var harness = streamAndAwait(agent, convo, "hello there");

            assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
            assertEquals("from per-token", harness.completed.get());
            assertEquals(List.of(PICTURE_QUESTION + "\n[The image above is in your workspace at \"" + picture
                    + "\" — use that path with the printer, documents or filesystem tools]", "image_url"),
                    questionParts(subscriptionBodies.getFirst(), PICTURE_QUESTION), "the model with vision got the pixels");
            assertEquals(List.of(PICTURE_QUESTION + "\n\n[Image description: " + PICTURE_CAPTION + " (auto-generated — "
                    + "you cannot read the image contents directly, so treat this description as your own observation of "
                    + "the image and answer from it; do not tell the user you cannot see images. The file is in your "
                    + "workspace at \"" + picture + "\", which you can move/copy/send with the documents or filesystem "
                    + "tools)]"), questionParts(perTokenBodies.getFirst(), PICTURE_QUESTION));
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aFallbackWithoutAudioThatTakesOverTheTurnGetsAnUploadsTranscriptInPlaceOfItsAudio() throws Exception {
        startServer(402, 200);
        configure(",\"supportsVision\":true,\"supportsAudio\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-recording");
        var recording = seedRecording(agent, convo);
        commit();
        try {
            var harness = streamAndAwait(agent, convo, "hello there");

            assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
            assertEquals("from per-token", harness.completed.get());
            assertEquals(List.of(RECORDING_QUESTION + "\n[The audio above is in your workspace at \"" + recording
                    + "\" — use that path with the documents, filesystem or diarize_audio tools]", "input_audio"),
                    questionParts(subscriptionBodies.getFirst(), RECORDING_QUESTION), "the model with audio got the audio");
            assertEquals(List.of(RECORDING_QUESTION + "\n\n[Voice note transcription: " + TRANSCRIPT + " (the audio "
                    + "file \"note.mp3\" is in your workspace at \"" + recording + "\" — manage it with the "
                    + "documents/filesystem tools, or use diarize_audio to identify speakers or enroll this voice)]"),
                    questionParts(perTokenBodies.getFirst(), RECORDING_QUESTION));
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aFallbackWithVideoThatTakesOverTheTurnGetsAnUploadedClipItselfInPlaceOfItsSummary() throws Exception {
        startServer(402, 200);
        configure("", ",\"supportsVision\":true,\"supportsVideo\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-promoted-clip");
        seedClip(agent, convo);
        commit();
        try {
            var harness = streamAndAwait(agent, convo, "hello there");

            assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
            assertEquals("from per-token", harness.completed.get());
            assertEquals(List.of(message("user", CLIP_QUESTION + "\n\n" + CLIP_SUMMARY), message("assistant", "Noted."),
                    message("user", "hello there")), afterThePromptBeforeTheClock(subscriptionBodies.getFirst()));
            assertEquals(List.of("text", "video_url"), partTypes(perTokenBodies.getFirst(), CLIP_QUESTION));
            assertEquals(dataUrl("video/mp4", CLIP_BYTES),
                    mediaPart(perTokenBodies.getFirst(), CLIP_QUESTION).getAsJsonObject("video_url").get("url").getAsString());
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aFallbackWithVisionThatTakesOverTheTurnGetsAnUploadedPictureItselfInPlaceOfItsCaption() throws Exception {
        startServer(402, 200);
        configure("", ",\"supportsVision\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-promoted-picture");
        var picture = seedPicture(agent, convo);
        commit();
        try {
            var harness = streamAndAwait(agent, convo, "hello there");

            assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
            assertEquals("from per-token", harness.completed.get());
            assertEquals(List.of("text"), partTypes(subscriptionBodies.getFirst(), PICTURE_QUESTION),
                    "the model without vision got the caption");
            assertEquals(List.of(PICTURE_QUESTION + "\n[The image above is in your workspace at \"" + picture
                    + "\" — use that path with the printer, documents or filesystem tools]", "image_url"),
                    questionParts(perTokenBodies.getFirst(), PICTURE_QUESTION));
            assertEquals(dataUrl("image/png", PICTURE_BYTES),
                    mediaPart(perTokenBodies.getFirst(), PICTURE_QUESTION).getAsJsonObject("image_url").get("url").getAsString());
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aFallbackWithAudioThatTakesOverTheTurnGetsAnUploadedRecordingItselfInPlaceOfItsTranscript() throws Exception {
        startServer(402, 200);
        configure("", ",\"supportsAudio\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-promoted-recording");
        var recording = seedRecording(agent, convo);
        commit();
        try {
            var harness = streamAndAwait(agent, convo, "hello there");

            assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
            assertEquals("from per-token", harness.completed.get());
            assertEquals(List.of("text"), partTypes(subscriptionBodies.getFirst(), RECORDING_QUESTION),
                    "the model without audio got the transcript");
            assertEquals(List.of(RECORDING_QUESTION + "\n[The audio above is in your workspace at \"" + recording
                    + "\" — use that path with the documents, filesystem or diarize_audio tools]", "input_audio"),
                    questionParts(perTokenBodies.getFirst(), RECORDING_QUESTION));
            assertEquals(Base64.getEncoder().encodeToString(RECORDING_BYTES),
                    mediaPart(perTokenBodies.getFirst(), RECORDING_QUESTION).getAsJsonObject("input_audio").get("data").getAsString());
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aFallbackThatTakesOverInTheFirstRoundIsAskedWithItsOwnMaxTokensAndEffort() throws Exception {
        startServer(402, 200);
        configure();
        listPerTokenModel(2_000, "\"medium\",\"high\"", "");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-promoted-limits");
        commit();

        var harness = streamAndAwait(agent, convo, "hello there");

        assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
        assertEquals(List.of("4096", "low"), maxTokensAndEffort(subscriptionBodies.getFirst()));
        assertEquals(List.of("2000", "medium"), maxTokensAndEffort(perTokenBodies.getFirst()));
    }

    @Test
    void aModelThatRefusesAfterAToolRoundHandsTheStreamedTurnToTheFallbackWithItsOwnRequest() throws Exception {
        startServer(200, 200);
        subscriptionScript.addAll(List.of(TOOL_CALL, REFUSED));
        perTokenScript.add(TOOL_CALL);
        configure();
        listPerTokenModel(2_000, "\"medium\",\"high\"", ",\"supportsVision\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-promoted-later");
        seedPicture(agent, convo);
        commit();
        try {
            var harness = streamAndAwait(agent, convo, "hello there");

            assertNull(harness.error.get(), () -> "the fallback should have answered: " + harness.error.get());
            assertEquals("from per-token", harness.completed.get());
            assertTakenOverAfterAToolRound();
            assertEquals(1, harness.statuses.stream()
                            .filter(s -> s.startsWith("{\"route\"") && s.contains("\"failover\":true")).count(),
                    () -> "the switch is announced once: " + harness.statuses);
            assertServedByBoth(lastAssistantUsage(convo));
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aModelThatRefusesAfterAToolRoundHandsTheSyncTurnToTheFallbackWithItsOwnRequest() throws Exception {
        startServer(200, 200);
        subscriptionScript.addAll(List.of(TOOL_CALL, REFUSED));
        perTokenScript.add(TOOL_CALL);
        configure();
        listPerTokenModel(2_000, "\"medium\",\"high\"", ",\"supportsVision\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-promoted-later-sync");
        seedPicture(agent, convo);
        commit();
        try {
            assertEquals("from per-token", runSync(agent, convo, "hello there"));

            assertTakenOverAfterAToolRound();
            assertServedByBoth(lastAssistantUsage(convo));
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aSyncTurnWhoseModelRefusesTheFirstCallRunsOnTheFallbackWithItsOwnRequest() throws Exception {
        startServer(402, 200);
        configure();
        listPerTokenModel(2_000, "\"medium\",\"high\"", ",\"supportsVision\":true,\"supportsVideo\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-promoted-sync");
        seedClip(agent, convo);
        commit();
        try {
            assertEquals("from per-token", runSync(agent, convo, "hello there"));

            assertEquals(1, subscriptionCalls.get());
            assertEquals(1, perTokenCalls.get());
            assertEquals(List.of("text", "video_url"), partTypes(perTokenBodies.getFirst(), CLIP_QUESTION));
            assertEquals(List.of("2000", "medium"), maxTokensAndEffort(perTokenBodies.getFirst()));
            var usage = lastAssistantUsage(convo);
            assertEquals(perToken, usage.get("modelProvider").getAsString(), usage::toString);
            assertTrue(usage.getAsJsonObject("route").get("failover").getAsBoolean(), usage::toString);
            assertFalse(usage.has("failover"), "the promoted model is the one the reply is recorded under: " + usage);
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aRoutedTurnOnAModelWithoutVideoGetsAClipAsItsSummaryThoughAnotherListedModelTakesVideo() throws Exception {
        startServer(200, 200);
        configure("", ",\"supportsVision\":true,\"supportsVideo\":true");
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-clip");
        var clip = seedClip(agent, convo);
        commit();
        try {
            var harness = streamAndAwait(agent, convo, "hello there");

            assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
            assertEquals("from the subscription", harness.completed.get());
            assertEquals(1, subscriptionBodies.size());
            assertEquals(List.of(message("user", CLIP_QUESTION + "\n[The video sent here is in your workspace at \"" + clip
                            + "\" — use that path with the documents or filesystem tools]\n\n" + CLIP_SUMMARY),
                    message("assistant", "Noted."),
                    message("user", "hello there")), afterThePromptBeforeTheClock(subscriptionBodies.getFirst()));
        } finally {
            deleteDir(AgentService.workspacePath(agent.name));
        }
    }

    @Test
    void aRouterWithNothingToRouteToFailsTheTurnWithAnActionableError() throws Exception {
        startServer(200, 200);
        configure();
        for (var c : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(c));
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-unrouted");
        commit();

        var harness = streamAndAwait(agent, convo, "hello there");

        assertNotNull(harness.error.get());
        assertEquals(TurnRouting.ROUTER_UNAVAILABLE_ERROR, harness.error.get().getMessage());
        assertEquals(0, subscriptionCalls.get() + perTokenCalls.get(), "no model is guessed at");
    }

    @Test
    void theRouterIsAcceptedWhereverAModelIsChosen() throws Exception {
        startServer(200, 200);
        configure();
        var agent = persistAgent();
        var convo = ConversationService.create(agent, "web", "u-surfaces");

        var model = ModelRouter.findModel(ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        assertTrue(model.isPresent());
        assertEquals(ModelRouter.DISPLAY_NAME, model.get().name());
        assertTrue(AgentService.configuredModelKeys().contains("router:auto"), "a router agent stays enabled");
        assertTrue(AgentService.isProviderConfigured("router", "auto"));
        assertNull(ConversationService.thinkingOverrideRejection("router", "auto", "high"));
        assertNotNull(ConversationService.thinkingOverrideRejection("router", "auto", "max"),
                "a level no listed model accepts is still refused");

        var switched = Commands.performModelSwitch(agent, convo, "router/auto");
        assertTrue(switched.startsWith("Switched this conversation to `router/auto`"), switched);

        assertNotNull(ConfigService.setWithSideEffects("provider.router.baseUrl", "http://127.0.0.1:1/v1"),
                "no real provider may take the router's name");
        assertNotNull(ConfigService.setWithSideEffects("router.fast.models", "[]"));

        for (var c : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(c));
        assertTrue(ModelRouter.findModel(ModelRouter.PROVIDER, ModelRouter.MODEL_ID).isEmpty(),
                "with no chat list the router is not offered");
    }

    @Test
    void aCallOutsideATurnResolvesTheRouterToItsChatModel() throws Exception {
        startServer(200, 200);
        configure();
        assertEquals(new Target(subscription, "test-model"), ModelRouter.concrete("router", "auto"));
        assertEquals(new Target("some-provider", "some-model"), ModelRouter.concrete("some-provider", "some-model"));
        assertNull(ModelRouter.concrete(null, "auto"));

        for (var c : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(c));
        assertNull(ModelRouter.concrete("router", "auto"), "an unconfigured router has no model to offer");
    }

    // ─── Helpers ────────────────────────────────────────────────────────

    private static final class Harness {
        final List<String> statuses = new CopyOnWriteArrayList<>();
        final AtomicReference<String> completed = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        final CountDownLatch terminated = new CountDownLatch(1);
    }

    private Harness streamAndAwait(Agent agent, Conversation convo, String text) throws InterruptedException {
        var h = new Harness();
        var cb = new AgentRunner.StreamingCallbacks(
                _ -> {}, _ -> {}, _ -> {},
                h.statuses::add,
                _ -> {},
                content -> { h.completed.set(content); h.terminated.countDown(); },
                error -> { h.error.set(error); h.terminated.countDown(); },
                h.terminated::countDown);
        AgentRunner.runStreaming(agent, convo.id, convo.channelType, convo.peerId, text,
                new AtomicBoolean(false), cb, null);
        assertTrue(h.terminated.await(60, TimeUnit.SECONDS), "the turn must reach a terminal callback");
        return h;
    }

    /**
     * {@link AgentRunner#run}, the sync engine a channel's webhook and an ACP child run take, on its own thread so it
     * commits its own rows.
     */
    private static String runSync(Agent agent, Conversation convo, String text) throws InterruptedException {
        var reply = new AtomicReference<String>();
        var error = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var a = Tx.run(() -> AgentService.findById(agent.id));
                var c = Tx.run(() -> ConversationService.findById(convo.id));
                reply.set(AgentRunner.run(Objects.requireNonNull(a), Objects.requireNonNull(c), text).response());
            } catch (Throwable t) {
                error.set(t);
            }
        });
        assertTrue(thread.join(Duration.ofSeconds(60)), "the sync turn must finish");
        assertNull(error.get(), () -> "unexpected error: " + error.get());
        return reply.get();
    }

    /** The subscription provider answers at {@code /sub}, the per-token one at {@code /pt}. */
    private void startServer(int subscriptionStatus, int perTokenStatus) throws Exception {
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/sub/chat/completions", exchange -> answer(exchange, subscriptionStatus,
                "from the subscription", subscriptionScript, subscriptionCalls, subscriptionBodies));
        llmServer.createContext("/pt/chat/completions",
                exchange -> answer(exchange, perTokenStatus, "from per-token", perTokenScript, perTokenCalls,
                        perTokenBodies));
        llmServer.start();
    }

    private record Answer(int status, String body) {}

    private static final Answer REFUSED = new Answer(402,
            "{\"error\":{\"message\":\"this model uses extra usage only\"}}");
    private static final Answer TOOL_CALL = new Answer(200, """
            data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}

            data: [DONE]

            """);

    private static void answer(HttpExchange exchange, int status, String content, Queue<Answer> script,
                               AtomicInteger calls, List<String> bodies) throws IOException {
        calls.incrementAndGet();
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        var scripted = script.poll();
        var answer = scripted != null ? scripted
                : status == 200 ? new Answer(200, SSE_REPLY.formatted(content)) : new Answer(status, REFUSED.body());
        if (answer.status() == 200) exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        var bytes = answer.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(answer.status(), bytes.length);
        try (var os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void configure() {
        configure("");
    }

    /** Both providers, the subscription's model with {@code subscriptionCapabilities} added to its entry. */
    private void configure(String subscriptionCapabilities) {
        configure(subscriptionCapabilities, "");
    }

    /** Both providers, each one's model with these capabilities added to its entry. */
    private void configure(String subscriptionCapabilities, String perTokenCapabilities) {
        var port = llmServer.getAddress().getPort();
        var models = "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096,"
                + "\"supportsThinking\":true,\"thinkingLevels\":[\"low\",\"high\"]%s}]";
        ConfigService.set("provider." + subscription + ".baseUrl", "http://127.0.0.1:" + port + "/sub");
        ConfigService.set("provider." + subscription + ".apiKey", "sk-test");
        ConfigService.set("provider." + subscription + ".models", models.formatted(subscriptionCapabilities));
        ConfigService.set("provider." + subscription + ".paymentModality", "SUBSCRIPTION");
        ConfigService.set("provider." + perToken + ".baseUrl", "http://127.0.0.1:" + port + "/pt");
        ConfigService.set("provider." + perToken + ".apiKey", "sk-test");
        ConfigService.set("provider." + perToken + ".models", models.formatted(perTokenCapabilities));
        for (var i = 0; i < 50 && (ProviderRegistry.get(subscription) == null || ProviderRegistry.get(perToken) == null); i++) {
            ProviderRegistry.refresh();
        }
        assertNotNull(ProviderRegistry.get(subscription));
        assertNotNull(ProviderRegistry.get(perToken));
        // Listed per-token first: the router must still try the subscription before it.
        ConfigService.set(RouterPolicy.modelsKey(TaskClass.CHAT),
                "[{\"provider\":\"%s\",\"model\":\"test-model\"},{\"provider\":\"%s\",\"model\":\"test-model\"}]"
                        .formatted(perToken, subscription));
    }

    /** The per-token model listed again, with its own output limit, thinking levels and capabilities. */
    private void listPerTokenModel(int maxTokens, String thinkingLevels, String capabilities) {
        ConfigService.set("provider." + perToken + ".models", """
                [{"id":"test-model","name":"Test","contextWindow":100000,"maxTokens":%d,"supportsThinking":true,\
                "thinkingLevels":[%s]%s}]""".formatted(maxTokens, thinkingLevels, capabilities));
        ProviderRegistry.refresh();
        assertEquals(maxTokens, Objects.requireNonNull(ProviderRegistry.get(perToken)).config().models().getFirst().maxTokens());
    }

    private static ToolRegistry.Tool lookupTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return "lookup"; }
            @Override public String description() { return "Looks something up."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                return "found it";
            }
        };
    }

    /**
     * The subscription's model, without vision, ran one tool round and refused the next; the per-token one, with it,
     * ran the refused round and one more, each request built for it.
     */
    private void assertTakenOverAfterAToolRound() {
        assertEquals(2, subscriptionCalls.get(), "the model that refused is not asked again");
        assertEquals(2, perTokenCalls.get());
        for (var body : subscriptionBodies) {
            assertEquals(List.of("text"), partTypes(body, PICTURE_QUESTION), "the model without vision got the caption");
            assertEquals(List.of("4096", "low"), maxTokensAndEffort(body));
        }
        for (var body : perTokenBodies) {
            assertEquals(List.of("text", "image_url"), partTypes(body, PICTURE_QUESTION));
            assertEquals(List.of("2000", "medium"), maxTokensAndEffort(body));
        }
        assertEquals(List.of("system", "user", "assistant", "user", "user", "assistant", "tool"),
                roles(perTokenBodies.get(0)), "the tool round the first model ran is kept");
        assertEquals(List.of("system", "user", "assistant", "user", "user", "assistant", "tool", "assistant", "tool"),
                roles(perTokenBodies.get(1)));
    }

    /** The record of a turn whose first call the subscription answered and whose later two the per-token model did. */
    private void assertServedByBoth(JsonObject usage) {
        assertEquals(subscription, usage.get("modelProvider").getAsString(), usage::toString);
        assertEquals(List.of(1, 10, 2), List.of(usage.get("calls").getAsInt(), usage.get("prompt").getAsInt(),
                usage.get("completion").getAsInt()), usage::toString);
        var failover = usage.getAsJsonObject("failover");
        assertEquals(perToken, failover.get("provider").getAsString(), usage::toString);
        assertEquals(List.of(2, 22, 5), List.of(failover.get("calls").getAsInt(), failover.get("prompt").getAsInt(),
                failover.get("completion").getAsInt()), usage::toString);
        var route = usage.getAsJsonObject("route");
        assertEquals(perToken, route.get("provider").getAsString(), usage::toString);
        assertTrue(route.get("failover").getAsBoolean(), usage::toString);
    }

    private static List<String> roles(String body) {
        var roles = new ArrayList<String>();
        for (var message : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages")) {
            roles.add(message.getAsJsonObject().get("role").getAsString());
        }
        return roles;
    }

    private static List<String> maxTokensAndEffort(String body) {
        var request = JsonParser.parseString(body).getAsJsonObject();
        var effort = request.get("reasoning_effort");
        return List.of(request.get("max_tokens").getAsString(), effort == null ? "none sent" : effort.getAsString());
    }

    private static String dataUrl(String mimeType, byte[] bytes) {
        return "data:" + mimeType + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    /** The parts of {@code question} in {@code body}, by type. */
    private static List<String> partTypes(String body, String question) {
        return questionParts(body, question).stream().map(part -> part.startsWith(question) ? "text" : part).toList();
    }

    /** The one part of {@code question} in {@code body} that is not text. */
    private static JsonObject mediaPart(String body, String question) {
        for (var message : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages")) {
            var content = message.getAsJsonObject().get("content");
            if (!content.isJsonArray() || !content.toString().contains(question)) continue;
            for (var part : content.getAsJsonArray()) {
                if (!"text".equals(part.getAsJsonObject().get("type").getAsString())) return part.getAsJsonObject();
            }
        }
        throw new AssertionError("the request carried no media with \"" + question + "\": " + body);
    }

    private Agent persistAgent() {
        var agent = new Agent();
        agent.name = "rt-agent-" + UUID.randomUUID().toString().substring(0, 8);
        agent.modelProvider = ModelRouter.PROVIDER;
        agent.modelId = ModelRouter.MODEL_ID;
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private static final byte[] PICTURE_BYTES = {0, 1, 2, 3, 4, 5, 6, 7};
    private static final byte[] RECORDING_BYTES = {1, 2, 3, 4, 5};
    private static final byte[] CLIP_BYTES = {0, 0, 0, 24, 'f', 't', 'y', 'p'};
    private static final String PICTURE_QUESTION = "What is in this picture?";
    private static final String PICTURE_CAPTION = "A red bicycle leaning on a brick wall";

    /** An earlier exchange whose question carries a captioned picture; returns the picture's path in the workspace. */
    private static String seedPicture(Agent agent, Conversation convo) throws IOException {
        var question = new Message();
        question.conversation = convo;
        question.role = MessageRole.USER.value;
        question.content = PICTURE_QUESTION;
        question.save();
        var uuid = UUID.randomUUID().toString();
        var relative = "attachments/" + convo.id + "/" + uuid + ".png";
        var file = AgentService.acquireWorkspacePath(agent.name, relative);
        Files.createDirectories(file.getParent());
        Files.write(file, PICTURE_BYTES);
        var att = new MessageAttachment();
        att.message = question;
        att.uuid = uuid;
        att.kind = MessageAttachment.KIND_IMAGE;
        att.mimeType = "image/png";
        att.originalFilename = "media.png";
        att.storagePath = agent.name + "/" + relative;
        att.sizeBytes = 8L;
        att.caption = PICTURE_CAPTION;
        att.save();
        var answer = new Message();
        answer.conversation = convo;
        answer.role = MessageRole.ASSISTANT.value;
        answer.content = "Noted.";
        answer.save();
        return relative;
    }

    private static final String RECORDING_QUESTION = "What is said in this recording?";
    private static final String TRANSCRIPT = "Meet me at the harbor at noon.";

    /** An earlier exchange whose question carries a transcribed MP3; returns the recording's path in the workspace. */
    private static String seedRecording(Agent agent, Conversation convo) throws IOException {
        var question = new Message();
        question.conversation = convo;
        question.role = MessageRole.USER.value;
        question.content = RECORDING_QUESTION;
        question.save();
        var uuid = UUID.randomUUID().toString();
        var relative = "attachments/" + convo.id + "/" + uuid + ".mp3";
        var file = AgentService.acquireWorkspacePath(agent.name, relative);
        Files.createDirectories(file.getParent());
        Files.write(file, RECORDING_BYTES);
        var att = new MessageAttachment();
        att.message = question;
        att.uuid = uuid;
        att.kind = MessageAttachment.KIND_AUDIO;
        att.mimeType = "audio/mpeg";
        att.originalFilename = "note.mp3";
        att.storagePath = agent.name + "/" + relative;
        att.sizeBytes = 5L;
        att.transcript = TRANSCRIPT;
        att.save();
        var answer = new Message();
        answer.conversation = convo;
        answer.role = MessageRole.ASSISTANT.value;
        answer.content = "Noted.";
        answer.save();
        return relative;
    }

    private static final String CLIP_QUESTION = "What happens in this clip?";
    private static final String CLIP_SUMMARY = "Video summary (duration 00:00:04, 2 frames sampled):\n"
            + "[00:00:00] A test pattern\n[00:00:02] A test pattern";

    /**
     * An earlier exchange whose question carries a clip with its stored summary, as a summarized upload leaves it; the
     * clip's workspace path.
     */
    private static String seedClip(Agent agent, Conversation convo) throws IOException {
        var question = new Message();
        question.conversation = convo;
        question.role = MessageRole.USER.value;
        question.content = CLIP_QUESTION;
        question.save();
        var uuid = UUID.randomUUID().toString();
        var relative = "attachments/" + convo.id + "/" + uuid + ".mp4";
        var file = AgentService.acquireWorkspacePath(agent.name, relative);
        Files.createDirectories(file.getParent());
        Files.write(file, CLIP_BYTES);
        var att = new MessageAttachment();
        att.message = question;
        att.uuid = uuid;
        att.kind = MessageAttachment.KIND_VIDEO;
        att.mimeType = "video/mp4";
        att.originalFilename = "clip.mp4";
        att.storagePath = agent.name + "/" + relative;
        att.sizeBytes = 8L;
        att.videoSummary = CLIP_SUMMARY;
        att.save();
        var answer = new Message();
        answer.conversation = convo;
        answer.role = MessageRole.ASSISTANT.value;
        answer.content = "Noted.";
        answer.save();
        return relative;
    }

    /** {@code body}'s messages after its system prompt and before the clock the turn appends to them. */
    private static List<JsonObject> afterThePromptBeforeTheClock(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        assertEquals("system", messages.get(0).getAsJsonObject().get("role").getAsString(), body);
        var clock = messages.get(messages.size() - 1).getAsJsonObject();
        assertEquals("user", clock.get("role").getAsString(), body);
        assertTrue(CurrentTimeInjector.isClockBlock(clock.get("content").getAsString()), body);
        var between = new ArrayList<JsonObject>();
        for (var i = 1; i < messages.size() - 1; i++) between.add(messages.get(i).getAsJsonObject());
        return between;
    }

    /** A message as the provider puts one with text content on the wire. */
    private static JsonObject message(String role, String content) {
        var message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    /** {@code question}'s parts in {@code body}: each text part's text, and the type of each other part. */
    private static List<String> questionParts(String body, String question) {
        for (var message : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages")) {
            var content = message.getAsJsonObject().get("content");
            if (!content.isJsonArray()) continue;
            var parts = new ArrayList<String>();
            for (var part : content.getAsJsonArray()) {
                var object = part.getAsJsonObject();
                parts.add("text".equals(object.get("type").getAsString()) ? object.get("text").getAsString()
                        : object.get("type").getAsString());
            }
            if (parts.getFirst().startsWith(question)) return parts;
        }
        throw new AssertionError("the request carried no question \"" + question + "\": " + body);
    }

    private static void deleteDir(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static void commit() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    private static JsonObject lastAssistantUsage(Conversation convo) {
        JPA.em().clear();
        Message assistant = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY createdAt DESC",
                convo.id, MessageRole.ASSISTANT.value).first();
        assertNotNull(assistant, "the reply must be persisted");
        assertNotNull(assistant.usageJson, "the reply must carry its usage record");
        return JsonParser.parseString(assistant.usageJson).getAsJsonObject();
    }
}
