import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.CurrentTimeInjector;
import agents.QueueDrainOrchestrator;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.PendingInbound;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.InboundRecoverySweep;
import services.Tx;
import tools.SubagentSpawnTool;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.LatencyStats;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * JF-679: a message drained from a conversation's queue, and one the boot sweep restores, runs on the streaming engine
 * with no reader attached. The conversation's views get the turn's tokens as the model sends them; the turn saves the
 * rows and usage a sync turn saves, plus its reasoning, its latency trace gains the first token and the tool rounds,
 * and its log lines take the streaming wording. The queue keeps its order, its stored rows and the reply's
 * destination, and the operator's Stop ends the turn under its stop marker.
 */
class DrainedTurnStreamingTest extends UnitTest {

    private static final String MODEL = "drained-model";
    private static final String NOOP = "jf679_noop";
    private static final String ASK = "Run the tool, then answer.";
    private static final String NEXT = "And after that?";
    private static final String ANNOUNCE = "[subagent result] the report is ready";
    private static final String THOUGHT = "The tool ran, so I can answer.";
    private static final String STREAM_CANCELED = "Stream canceled by client disconnect";
    private static final String PROVIDER_ERROR_REPLY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
    /** Before any row another class writes or backdates, so the boot sweep below restores this class's rows alone. */
    private static final Instant BEFORE_THE_RESTART = Instant.parse("2001-01-01T00:00:00Z");
    private static final Pattern CLOCK_MINUTE =
            Pattern.compile("(\\d{4}-\\d{2}-\\d{2}) (\\d{2}:\\d{2}) \\(([+-]\\d{2}:\\d{2})\\)");

    private interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    private final List<Responder> script = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.publishForTest(List.of(noopTool()));
        provider = "jf679-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A call held mid-stream must not hold up the next one.
        serverThreads = Executors.newCachedThreadPool();
        llmServer.setExecutor(serverThreads);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int call;
                synchronized (bodies) {
                    call = bodies.size();
                    bodies.add(body);
                }
                script.get(Math.min(call, script.size() - 1)).respond(exchange);
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Drained\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
    }

    @AfterEach
    void tearDown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            if (serverThreads != null) serverThreads.shutdownNow();
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
            ProviderRegistry.refresh();
            conversations.forEach(ConversationQueue::forgetForTest);
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- the watchers get each token as the model sends it ---

    @Test
    void aDrainedMessagesTokensReachTheConversationsWatchersWhileTheModelIsStillSendingItsReply() throws Exception {
        var convo = seedConversation("web");
        var heard = new CountDownLatch(1);
        script.add(streamedInTwo("Hel", "lo.", heard));
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            long held = hold(convo);
            queue(convo, ASK);
            assertEquals(List.of(ASK), pendingTexts(convo), "test precondition: the queued web message is stored");

            QueueDrainOrchestrator.runOwned(convo.id, held, ConversationQueue.drain(convo.id, held));
            try {
                sink.awaitUntil(events -> tokens(events).equals(List.of("Hel")),
                        "heard the first token while the model was still sending the reply");
            } finally {
                heard.countDown();
            }
            awaitIdle(convo, 2);

            var events = sink.awaitUntil(all -> types(all).contains("complete"), "heard the turn end");
            assertEquals(List.of("init", "token: Hel", "token: lo.", "status: {\"contextTokens\":120}",
                    "status: usage 120 + 4", "complete: Hello."), frames(events));
            assertEquals(List.of("user: " + ASK, "assistant: Hello."), rows(convo.id));
            assertEquals(List.of(), pendingTexts(convo), "the stored row went with the USER row");
            assertEquals(1, bodies.size());
        } finally {
            heard.countDown();
            unsubscribe.run();
        }
    }

    @Test
    void aMessageTheBootSweepRestoresStreamsItsTokensToTheConversationsWatchers() throws Exception {
        var convo = seedConversation("web");
        storeBeforeTheRestart(convo, ASK);
        var heard = new CountDownLatch(1);
        script.add(streamedInTwo("Hel", "lo.", heard));
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            var outcome = InboundRecoverySweep.run(BEFORE_THE_RESTART.plusMillis(1), null, Set.of(), null);
            try {
                sink.awaitUntil(events -> tokens(events).equals(List.of("Hel")),
                        "heard the first token while the model was still sending the reply");
            } finally {
                heard.countDown();
            }
            awaitIdle(convo, 2);

            assertEquals(new InboundRecoverySweep.Outcome(1, 0), outcome);
            var events = sink.awaitUntil(all -> types(all).contains("complete"), "heard the turn end");
            assertEquals(List.of("init", "token: Hel", "token: lo.", "status: {\"contextTokens\":120}",
                    "status: usage 120 + 4", "complete: Hello."), frames(events));
            assertEquals(List.of("user: " + ASK, "assistant: Hello."), rows(convo.id));
            assertEquals(List.of(), pendingTexts(convo), "the restored row went with the USER row");
        } finally {
            heard.countDown();
            unsubscribe.run();
        }
    }

    // --- what the turn saves, times and logs ---

    @Test
    void aDrainedTurnSavesTheRowsAndUsageASyncTurnSavesAndKeepsItsReasoning() throws Exception {
        script.addAll(List.of(json(toolCall()), json(thoughtReply("Done.", THOUGHT)), json(toolCall()),
                json(thoughtReply("Done.", THOUGHT))));
        var drained = seedConversation("web");
        var sync = seedConversation(drained.agent, "web");

        runDrained(drained, ASK);
        awaitIdle(drained, 4);
        // The agent-drain thread is outside AppClock's binding, so the drained prompt names the real minute: the sync
        // turn runs from the start of that minute, so the local estimates of the two prompts can match.
        var at = minuteNamedIn(bodies.getFirst());
        AppClock.runWith(Clock.offset(Clock.systemUTC(), Duration.between(AppClock.now(), at)),
                () -> AgentRunner.run(sync.agent, sync, ASK));

        var expected = List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: Done.");
        assertEquals(clockLine(bodies.getFirst()), clockLine(bodies.get(2)),
                "test precondition: both prompts carry the same clock line, so their local estimates can match");
        assertEquals(expected, rows(sync.id));
        assertEquals(expected, rows(drained.id));
        assertEquals(Arrays.asList(null, null, null, null), reasoning(sync.id), "the sync engine saves no reasoning");
        assertEquals(Arrays.asList(null, null, null, THOUGHT), reasoning(drained.id));
        assertEquals(usageWithoutTimings(sync.id), usageWithoutTimings(drained.id));
        var usage = usageWithoutTimings(drained.id).get(3);
        assertEquals(220, usage.get("prompt").getAsInt());
        assertEquals(9, usage.get("completion").getAsInt());
        assertEquals(229, usage.get("total").getAsInt());
        assertEquals(2, usage.get("calls").getAsInt());
    }

    @Test
    void aDrainedTurnsTraceTimesWhatASyncTurnTimedPlusItsFirstTokenAndToolRound() throws Exception {
        script.addAll(List.of(json(toolCall()), json(reply("Done.")), json(toolCall()), json(reply("Done."))));
        var suffix = Long.toString(System.nanoTime() % 10_000_000_000L);
        var syncChannel = "jf679-sync-" + suffix;
        var drainedChannel = "jf679-drained-" + suffix;
        var sync = seedConversation(syncChannel);
        var drained = seedConversation(sync.agent, drainedChannel);

        AgentRunner.run(sync.agent, sync, ASK);
        runDrained(drained, ASK);
        awaitIdle(drained, 4);

        var expected = List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: Done.");
        assertEquals(expected, rows(sync.id));
        assertEquals(expected, rows(drained.id));
        var syncSegments = segmentCounts(syncChannel);
        var drainedSegments = segmentCounts(drainedChannel);
        assertEquals(1L, syncSegments.get("total"));
        var shared = new TreeMap<>(drainedSegments);
        shared.keySet().retainAll(syncSegments.keySet());
        assertEquals(syncSegments, shared, "every segment the sync engine timed, timed as often");
        var added = new TreeMap<>(drainedSegments);
        added.keySet().removeAll(syncSegments.keySet());
        // The persist mark is timed only when the write takes 1 ms or more.
        added.remove("persist");
        assertEquals(Map.of("ttft", 1L, "ttft_first_signal", 1L, "stream_body", 1L, "tool_round_count", 1L,
                "tool_exec", 1L, "tool_gap", 1L), added, "the first-token and tool-round marks the spike expects");
    }

    @Test
    void aDrainedTurnLogsTheStreamingWording() {
        script.add(json(reply("Logged.")));
        var convo = seedConversation("web");

        var logged = EventLogger.captureMatchingForTest(
                e -> convo.agent.name.equals(e.agentId()) && "llm".equals(e.category()), _ -> {
                    try {
                        runDrained(convo, ASK);
                        awaitIdle(convo, 2);
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                });

        assertEquals(List.of("Streaming: assembling prompt for conversation id: " + convo.id,
                "Streaming: calling " + provider + " / " + MODEL, "Streaming complete"),
                logged.stream().map(e -> e.message().replaceFirst(" \\(.*", "")).toList());
    }

    // --- the queue ---

    @Test
    void messagesQueuedBehindATurnRunInTheOrderTheyWereSentEachStreamingToTheWatchers() throws Exception {
        script.addAll(List.of(json(reply("One.")), json(reply("Two."))));
        var convo = seedConversation("web");
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            long held = hold(convo);
            queue(convo, ASK);
            queue(convo, NEXT);

            QueueDrainOrchestrator.runOwned(convo.id, held, ConversationQueue.drain(convo.id, held));
            awaitIdle(convo, 4);

            assertEquals(List.of("user: " + ASK, "assistant: One.", "user: " + NEXT, "assistant: Two."),
                    rows(convo.id));
            assertEquals(List.of(ASK, NEXT), bodies.stream().map(DrainedTurnStreamingTest::newestUserLine).toList());
            assertEquals(List.of(), pendingTexts(convo), "each stored row went with its USER row");
            var events = sink.awaitUntil(all -> types(all).stream().filter("complete"::equals).count() == 2,
                    "heard both turns end");
            assertEquals(List.of("init", "token: One.", "status: {\"contextTokens\":120}", "status: usage 120 + 4",
                    "complete: One.", "init", "token: Two.", "status: {\"contextTokens\":120}",
                    "status: usage 120 + 4", "complete: Two."), frames(events));
        } finally {
            unsubscribe.run();
        }
    }

    @Test
    void aDrainedWakeWhoseNoticeWasWithdrawnAfterTheHandOverRunsNothingAndHandsTheConversationOn() throws Exception {
        script.add(json(reply("Next answered.")));
        var convo = seedConversation("web");
        long held = hold(convo);
        var notice = Tx.run(() -> BackgroundCompletion.post(Conversation.findById(convo.id), ANNOUNCE,
                SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE, "{}").id);
        BackgroundCompletion.wake(convo.agent, convo, notice, true);
        queue(convo, NEXT);
        var handed = ConversationQueue.drain(convo.id, held);
        assertEquals(List.of(notice), handed.stream().map(ConversationQueue.QueuedMessage::notice).toList(),
                "test precondition: the drain handed over the wake alone");
        // Its agent read the notice inline after the hand-over, before the drained turn could take it.
        assertTrue(BackgroundCompletion.withdraw(convo.id, notice), "test precondition: no turn took it");

        var inits = new CopyOnWriteArrayList<String>();
        BiConsumer<Long, byte[]> observer = (id, frame) -> {
            var json = new String(frame, StandardCharsets.UTF_8);
            if (convo.id.equals(id) && "init".equals(field(json, "type"))) inits.add(json);
        };
        var stopObserving = ConversationTurnStream.observeFramesForTest(observer);
        try {
            QueueDrainOrchestrator.runOwned(convo.id, held, handed);
            awaitIdle(convo, 3);
        } finally {
            stopObserving.run();
        }

        assertEquals(List.of("user: " + ANNOUNCE, "user: " + NEXT, "assistant: Next answered."), rows(convo.id));
        assertEquals(1, bodies.size(), "only the message behind the wake reached the model");
        assertEquals(NEXT, newestUserLine(bodies.getFirst()));
        assertEquals(1, inits.size(), "the wake opened no turn on the conversation's stream: " + inits);
    }

    // --- where the reply goes ---

    @Test
    void aWaitingSendersReplyIsSentWhileTheDrainedTurnStillHoldsTheConversation() throws Exception {
        script.add(json(reply("Spoken first.")));
        var convo = seedConversation("voice");

        var sent = drainWaiting(convo, ASK);

        assertEquals(List.of(new Sent("Spoken first.", true)), sent,
                "sent before a message waiting behind the turn can run");
        assertEquals(List.of("user: " + ASK, "assistant: Spoken first."), rows(convo.id));
    }

    @Test
    void aDrainedTurnRetriesAServerErrorBeforeAnyOutputAndSendsTheReply() throws Exception {
        script.addAll(List.of(status(500, "upstream down"), json(reply("Recovered."))));
        var convo = seedConversation("voice");

        var sent = drainWaiting(convo, ASK);

        assertEquals(List.of(new Sent("Recovered.", true)), sent);
        assertEquals(2, bodies.size(), "the 500 was retried");
        assertEquals(List.of("user: " + ASK, "assistant: Recovered."), rows(convo.id));
    }

    @Test
    void aDrainedTurnWhoseProviderRefusesSavesTheErrorReplyAndSendsIt() throws Exception {
        script.add(status(400, "refused"));
        var convo = seedConversation("voice");

        var sent = drainWaiting(convo, ASK);

        assertEquals(List.of(new Sent(PROVIDER_ERROR_REPLY, true)), sent);
        assertEquals(1, bodies.size(), "a refusal is not asked again");
        assertEquals(List.of("user: " + ASK, "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
    }

    @Test
    void aDrainedTurnWhoseAgentsProviderIsMissingSavesThatReplyAndSendsIt() throws Exception {
        var missing = provider + "-gone";
        var convo = seedConversation("voice", missing);

        var sent = drainWaiting(convo, ASK);

        var reply = ("No LLM provider configured: '%s' is not set up, and this agent has no configured fallback. "
                + "Add it in Settings, or give the agent another provider or a fallback.").formatted(missing);
        assertEquals(List.of(new Sent(reply, true)), sent);
        assertEquals(0, bodies.size());
        assertEquals(List.of("user: " + ASK, "assistant: " + reply), rows(convo.id));
    }

    // --- the operator's Stop ---

    @Test
    void anOperatorStopOfADrainedTurnBeforeItsFirstTokenEndsItUnderTheStopMarkerAndRunsTheNextMessage()
            throws Exception {
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        // A tool call, so a stopped turn that went on would ask the model for another round.
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("Next answered."))));
        var convo = seedConversation("web");
        try {
            long held = hold(convo);
            queue(convo, ASK);
            queue(convo, NEXT);

            EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()), seen -> {
                QueueDrainOrchestrator.runOwned(convo.id, held, ConversationQueue.drain(convo.id, held));
                try {
                    assertTrue(reached.await(30, TimeUnit.SECONDS),
                            "test precondition: the drained turn reached the model");
                    assertEquals(ConversationQueue.OperatorStop.STOPPED,
                            ConversationQueue.stopOperatorTurn(convo.id, "web"));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                } finally {
                    release.countDown();
                }
                // The stop hands the conversation to the next message before the stopped turn has ended.
                awaitLogged(seen, STREAM_CANCELED);
            });
            awaitIdle(convo, 4);

            assertEquals(List.of("user: " + ASK, "assistant: " + ConversationService.STOP_MARKER_CONTENT,
                    "user: " + NEXT, "assistant: Next answered."), rows(convo.id));
            assertEquals(2, bodies.size(), "the stopped turn asked the model nothing more");
            assertEquals(List.of(), pendingTexts(convo));
        } finally {
            release.countDown();
        }
    }

    @Test
    void anOperatorStopOfADrainedTurnMidStreamKeepsWhatItsWatchersSawUnderTheStopNote() throws Exception {
        var heard = new CountDownLatch(1);
        script.addAll(List.of(streamedInTwo("Hel", "lo.", heard), json(reply("Next answered."))));
        var convo = seedConversation("web");
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            long held = hold(convo);
            queue(convo, ASK);
            queue(convo, NEXT);

            QueueDrainOrchestrator.runOwned(convo.id, held, ConversationQueue.drain(convo.id, held));
            sink.awaitUntil(events -> tokens(events).equals(List.of("Hel")), "heard the first token");
            assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "web"));
            heard.countDown();
            awaitIdle(convo, 4);

            assertEquals(List.of("user: " + ASK, "assistant: Hel\n\n" + ConversationService.STOPPED_REPLY_NOTE,
                    "user: " + NEXT, "assistant: Next answered."), rows(convo.id));
            var events = sink.awaitUntil(all -> types(all).contains("complete"), "heard the next turn end");
            assertEquals(List.of("init", "token: Hel", "stopped", "init", "token: Next answered.",
                    "status: {\"contextTokens\":120}", "status: usage 120 + 4", "complete: Next answered."),
                    frames(events));
        } finally {
            heard.countDown();
            unsubscribe.run();
        }
    }

    // --- helpers ---

    private record Sent(String text, boolean whileHeld) {}

    /**
     * Queues {@code text} behind a turn holding {@code convo}, its sender waiting on the reply as the voice overlay
     * does, then runs it drained; returns what the sender was sent, and whether the turn still held the conversation.
     */
    private List<Sent> drainWaiting(Conversation convo, String text) throws InterruptedException {
        var sent = new CopyOnWriteArrayList<Sent>();
        var ended = new CountDownLatch(1);
        var waiter = new ConversationQueue.Waiter(new AtomicBoolean(),
                reply -> sent.add(new Sent(reply, ConversationQueue.isBusy(convo.id))), ended::countDown);
        long held = hold(convo);
        assertFalse(ConversationQueue.tryAcquire(convo.id, new ConversationQueue.QueuedMessage(text,
                convo.channelType, convo.peerId, convo.agent, false, List.of(), waiter)));

        QueueDrainOrchestrator.runOwned(convo.id, held, ConversationQueue.drain(convo.id, held));
        assertTrue(ended.await(30, TimeUnit.SECONDS), "the drained turn ended");
        awaitIdle(convo, 2);
        return List.copyOf(sent);
    }

    /** Runs {@code text} as the message queued behind a turn that then ended. */
    private void runDrained(Conversation convo, String text) {
        long held = hold(convo);
        queue(convo, text);
        QueueDrainOrchestrator.runOwned(convo.id, held, ConversationQueue.drain(convo.id, held));
    }

    /** Takes {@code convo} as a running turn holds it. */
    private static long hold(Conversation convo) {
        long generation = ConversationQueue.tryAcquireOwnership(convo.id, new ConversationQueue.QueuedMessage("held",
                convo.channelType, convo.peerId, convo.agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, generation, "test precondition: the conversation was free");
        return generation;
    }

    private static void queue(Conversation convo, String text) {
        assertFalse(ConversationQueue.tryAcquire(convo.id, new ConversationQueue.QueuedMessage(text,
                convo.channelType, convo.peerId, convo.agent)), "test precondition: the message queued");
    }

    /** Stores {@code text} behind a turn of a process that then stopped, as the boot sweep finds it. */
    private static void storeBeforeTheRestart(Conversation convo, String text) {
        hold(convo);
        queue(convo, text);
        ConversationQueue.forgetForTest(convo.id);
        Tx.run(() -> {
            JPA.em().createNativeQuery("UPDATE pending_inbound SET created_at = ?1 WHERE conversation_id = ?2")
                    .setParameter(1, BEFORE_THE_RESTART).setParameter(2, convo.id).executeUpdate();
        });
    }

    /** Waits until {@code convo} is free with {@code rows} rows saved. */
    private static void awaitIdle(Conversation convo, int rows) throws InterruptedException {
        await(() -> !ConversationQueue.isBusy(convo.id) && rows(convo.id).size() == rows,
                "the conversation is free with " + rows + " rows");
    }

    /** The start of the minute a request's clock line names, such as {@code - Now: Monday, 2026-12-14 19:48 (+08:00)}. */
    private static Instant minuteNamedIn(String body) {
        var line = clockLine(body);
        var named = CLOCK_MINUTE.matcher(line);
        assertTrue(named.find(), "the request names its minute: " + line);
        return OffsetDateTime.parse(named.group(1) + "T" + named.group(2) + named.group(3)).toInstant();
    }

    private static List<String> frames(List<ConversationTurnStreamTest.Event> events) {
        return events.stream().map(e -> {
            var type = field(e.data(), "type");
            var content = field(e.data(), "content");
            if (content.isEmpty()) return type;
            if (content.startsWith("{\"usage\"")) {
                var usage = JsonParser.parseString(content).getAsJsonObject().getAsJsonObject("usage");
                return type + ": usage " + usage.get("prompt").getAsInt() + " + " + usage.get("completion").getAsInt();
            }
            return type + ": " + content;
        }).toList();
    }

    private static List<String> types(List<ConversationTurnStreamTest.Event> events) {
        return events.stream().map(e -> field(e.data(), "type")).toList();
    }

    private static List<String> tokens(List<ConversationTurnStreamTest.Event> events) {
        return events.stream().filter(e -> "token".equals(field(e.data(), "type")))
                .map(e -> field(e.data(), "content")).toList();
    }

    private static String field(String json, String name) {
        var value = JsonParser.parseString(json).getAsJsonObject().get(name);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static Map<String, Long> segmentCounts(String channel) {
        var counts = new TreeMap<String, Long>();
        var byChannel = LatencyStats.snapshot().getAsJsonObject(channel);
        if (byChannel == null) return counts;
        for (var segment : byChannel.entrySet()) {
            counts.put(segment.getKey(), segment.getValue().getAsJsonObject().get("count").getAsLong());
        }
        return counts;
    }

    /** Each row's usage, less what times the turn, which each engine times its own way. */
    private static List<JsonObject> usageWithoutTimings(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var usage = new ArrayList<JsonObject>();
            for (var m : messages) {
                if (m.usageJson == null) {
                    usage.add(new JsonObject());
                    continue;
                }
                var json = JsonParser.parseString(m.usageJson).getAsJsonObject();
                for (var field : List.of("durationMs", "reasoningDurationMs", "streamBodyMs", "lastWriteMs")) {
                    json.remove(field);
                }
                usage.add(json);
            }
            return usage;
        });
    }

    /** The clock line {@link CurrentTimeInjector} puts in a request's prompt. */
    private static String clockLine(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        for (var message : messages) {
            var content = message.getAsJsonObject().get("content");
            if (content == null || !content.isJsonPrimitive()) continue;
            for (var line : content.getAsString().split("\n")) {
                if (line.startsWith("- Now: ")) return line;
            }
        }
        return "";
    }

    /** The newest user message a request carries, the clock line every turn adds aside. */
    private static String newestUserLine(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i).getAsJsonObject();
            if (!"user".equals(message.get("role").getAsString())) continue;
            var content = message.get("content").getAsString();
            if (!content.contains(CurrentTimeInjector.HEADING)) return content;
        }
        return "";
    }

    private static List<String> reasoning(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var saved = new ArrayList<String>();
            for (var m : messages) saved.add(m.reasoning);
            return saved;
        });
    }

    private static List<String> rows(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY createdAt ASC, id ASC",
                    conversationId).fetch();
            var rendered = new ArrayList<String>();
            for (var m : messages) rendered.add(m.role + ": " + (m.content == null ? "" : m.content));
            return rendered;
        });
    }

    private static List<String> pendingTexts(Conversation convo) {
        return Tx.run(() -> {
            List<PendingInbound> pending = PendingInbound.find("conversation.id = ?1 ORDER BY id", convo.id).fetch();
            return pending.stream().map(p -> p.text).toList();
        });
    }

    private static void awaitLogged(List<EventLogger.Captured> seen, String message) {
        try {
            await(() -> seen.stream().anyMatch(e -> e.message().equals(message)), "logged: " + message);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void await(BooleanSupplier done, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(done.getAsBoolean(), "never " + what);
    }

    private Conversation seedConversation(String channelType) {
        return seedConversation(channelType, provider);
    }

    private Conversation seedConversation(Agent agent, String channelType) {
        var convo = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), channelType,
                "jf679-" + UUID.randomUUID()));
        conversations.add(convo.id);
        return convo;
    }

    private Conversation seedConversation(String channelType, String agentProvider) {
        var peer = "jf679-" + UUID.randomUUID();
        var convo = Tx.run(() -> {
            var agent = AgentService.create("jf679-" + UUID.randomUUID().toString().substring(0, 8), agentProvider,
                    MODEL, null, null, false);
            return ConversationService.create(agent, channelType, peer);
        });
        conversations.add(convo.id);
        return convo;
    }

    private static ToolRegistry.Tool noopTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return NOOP; }
            @Override public String description() { return "Does nothing, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) { return "ok"; }
        };
    }

    private static Responder json(String completion) {
        return exchange -> LlmReplyFixture.send(exchange, completion);
    }

    /** Opens {@code reached} and answers {@code completion} once {@code release} opens, sending nothing before. */
    private static Responder heldThen(CountDownLatch reached, CountDownLatch release, String completion) {
        return exchange -> {
            reached.countDown();
            release.await(60, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, completion);
        };
    }

    private static Responder status(int code, String message) {
        return exchange -> {
            var bytes = ("{\"error\":{\"message\":\"" + message + "\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        };
    }

    /** A reply streamed as {@code first}, then, once {@code heard} opens, as {@code rest} and its end. */
    private static Responder streamedInTwo(String first, String rest, CountDownLatch heard) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var out = exchange.getResponseBody();
            out.write(contentChunk(first));
            out.flush();
            heard.await(60, TimeUnit.SECONDS);
            out.write(contentChunk(rest));
            out.write(("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":4,\"total_tokens\":124}}\n\n"
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            exchange.close();
        };
    }

    private static byte[] contentChunk(String delta) {
        return ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + delta + "\"}}]}\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    private static String thoughtReply(String content, String reasoning) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s","reasoning_content":"%s"},
                "finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content, reasoning);
    }

    private static String toolCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_noop","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(NOOP);
    }
}
