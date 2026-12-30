import agents.AgentRunner;
import agents.TurnFrames;
import channels.SlackStreamingSink;
import channels.TelegramChannel;
import channels.TelegramStreamingSink;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.Tx;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * JF-204: a Telegram, Slack, WhatsApp or voice turn publishes its frames to its conversation's watchers beside its own
 * delivery, so the conversation open in Chat streams live. A watcher that stalls holds up neither: the Telegram chat is
 * still edited as each token comes, and a voice turn still speaks each sentence as it comes.
 */
class ChannelTurnBroadcastTest extends UnitTest {

    private static final String ASK = ChannelTurnStopTest.ASK;
    private static final String PEER = "4242";
    private static final List<String> DELTAS = List.of("It", " is", " now.");
    private static final String REPLY = "It is now.";
    private static final byte[] DONE = "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8);

    private HeldModel model;
    private Long agentId;
    private volatile List<String> deltas = DELTAS;
    /**
     * The model waits on gate {@code i} before its delta {@code i + 1}, and on the last before it ends the reply; every
     * gate is open unless a test closes it.
     */
    private volatile List<CountDownLatch> gates = opened(DELTAS.size());

    @BeforeEach
    void setUp() throws Exception {
        model = new HeldModel((_, exchange, _) -> streamDeltas(exchange));
        agentId = Tx.run(() -> {
            var agent = AgentService.create("broadcast-" + UUID.randomUUID().toString().substring(0, 8),
                    model.provider, HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            return agent.id;
        });
    }

    @AfterEach
    void tearDown() throws ReflectiveOperationException {
        gates.forEach(CountDownLatch::countDown);
        model.close();
        ChannelTurnStopTest.RecordingOverlay.closeAll();
    }

    @ParameterizedTest
    @ValueSource(strings = {"telegram", "slack", "whatsapp"})
    void twoWatchersOfAChannelTurnGetEveryFrameWhileItsSinkGetsTheTokensAndTheReply(String channel) throws Exception {
        var peer = channel + "-watched-" + UUID.randomUUID();
        var conversation = conversation(channel, peer);
        var first = new ConversationTurnStreamTest.RecordingSink();
        var second = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribeFirst = ConversationTurnStream.subscribe(conversation.id, null, first);
        var unsubscribeSecond = ConversationTurnStream.subscribe(conversation.id, null, second);
        var sink = new ChannelTurnStopTest.RecordingSink();
        try {
            AgentRunner.processInboundForAgentStreaming(agent(), channel, peer, ASK, _ -> sink);
            sink.awaitEnd();

            assertEquals(List.of("update It", "update  is", "update  now.", "seal " + REPLY), sink.events());
            var heard = first.awaitData(json(TurnFrames.complete(REPLY)));
            assertEquals(expectedFrames(conversation.id, DELTAS),
                    normalized(ConversationTurnStreamTest.data(heard)));
            assertEquals(heard, second.awaitData(json(TurnFrames.complete(REPLY))));
        } finally {
            unsubscribeFirst.run();
            unsubscribeSecond.run();
        }
        AwaitFixture.awaitTurnEnded(conversation.id);
        assertFalse(ConversationTurnStream.holdsState(conversation.id),
                "the ended turn and its gone watchers leave nothing");
    }

    @Test
    void aStalledWatcherLeavesTheTelegramChatEditedAsEachTokenComes() throws Exception {
        gates = closed(DELTAS.size());
        var conversation = conversation("telegram", PEER);
        var release = new CountDownLatch(1);
        var stalled = new ConversationTurnStreamTest.StallingSink(release);
        var healthy = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribeStalled = ConversationTurnStream.subscribe(conversation.id, null, stalled);
        var unsubscribeHealthy = ConversationTurnStream.subscribe(conversation.id, null, healthy);
        var token = "broadcast-" + System.nanoTime();
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            // Never cleared: the turn's typing pulse runs on a thread nothing tracks and can come after the test, when a
            // cleared token would build the real client.
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            try {
                AgentRunner.processInboundForAgentStreaming(agent(), "telegram", PEER, ASK,
                        id -> new TelegramStreamingSink(token, PEER, agent(), id, "private"));
                assertTrue(stalled.stalled.await(30, TimeUnit.SECONDS),
                        "test precondition: the watcher stalls on the turn's first frame");

                // The model sends each delta only once the chat shows the one before it.
                awaitChat(telegram, List.of("sendmessage It"));
                gates.getFirst().countDown();
                awaitChat(telegram, List.of("sendmessage It", "editmessagetext It is"));
                gates.get(1).countDown();
                awaitChat(telegram, List.of("sendmessage It", "editmessagetext It is", "editmessagetext It is now."));
                gates.get(2).countDown();
                awaitChat(telegram, List.of("sendmessage It", "editmessagetext It is", "editmessagetext It is now.",
                        "editmessagetext It is now."));
                AwaitFixture.awaitTurnEnded(conversation.id);

                assertEquals(1, stalled.returned.getCount(),
                        "the turn ended with the watcher's first write still blocked");
                assertEquals(1, stalled.writes.get());
                assertEquals(expectedFrames(conversation.id, DELTAS), normalized(
                        ConversationTurnStreamTest.data(healthy.awaitData(json(TurnFrames.complete(REPLY))))));
            } finally {
                release.countDown();
            }
        } finally {
            unsubscribeStalled.run();
            unsubscribeHealthy.run();
        }
    }

    @Test
    void aStalledWatcherLeavesAVoiceTurnSpeakingEachSentenceAsItComes() throws Exception {
        deltas = List.of("It is now. ", "Bye.");
        gates = List.of(new CountDownLatch(1), new CountDownLatch(0));
        var conversation = conversation("voice", "voice-" + UUID.randomUUID());
        var release = new CountDownLatch(1);
        var stalled = new ConversationTurnStreamTest.StallingSink(release);
        var healthy = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribeStalled = ConversationTurnStream.subscribe(conversation.id, null, stalled);
        var unsubscribeHealthy = ConversationTurnStream.subscribe(conversation.id, null, healthy);
        var cancel = new AtomicBoolean();
        var overlay = new ChannelTurnStopTest.RecordingOverlay();
        try {
            var turn = ChannelTurnStopTest.startVoiceTurn(conversation, cancel, new AtomicReference<>(cancel), overlay);
            overlay.awaitFrames(3);
            assertEquals(ChannelTurnStopTest.wire(ChannelTurnStopTest.heard(ASK), reply("It is now."), audio(0)),
                    overlay.frames(), "the first sentence is spoken while the model holds the next");
            assertTrue(stalled.stalled.await(30, TimeUnit.SECONDS), "test precondition: the watcher stalls");
            gates.getFirst().countDown();
            turn.awaitEnd();
            AwaitFixture.awaitTurnEnded(conversation.id);

            assertEquals(1, stalled.returned.getCount(), "the turn ended with the watcher's first write still blocked");
            assertEquals(ChannelTurnStopTest.wire(ChannelTurnStopTest.heard(ASK), reply("It is now."), audio(0),
                    reply("It is now. Bye."), audio(1),
                    Map.of("type", "turn_complete", "turn", ChannelTurnStopTest.VOICE_TURN)), overlay.frames());
            assertEquals(expectedFrames(conversation.id, deltas), normalized(
                    ConversationTurnStreamTest.data(healthy.awaitData(json(TurnFrames.complete("It is now. Bye."))))));
        } finally {
            release.countDown();
            unsubscribeStalled.run();
            unsubscribeHealthy.run();
        }
    }

    // --- helpers ---

    /**
     * JF-1388: nothing isolates the sink's tool-progress callback, so a Slack draft post that throws in it would skip the
     * tool round's later frames and fail the turn. It is logged instead: the watchers still get the round's second call,
     * and the reply goes out once.
     */
    @Test
    void aSlackToolProgressPostThatThrowsLeavesTheWatchersTheRoundsOtherCallAndTheReplyPostedOnce() throws Exception {
        try (var toolModel = new HeldModel((m, exchange, _) -> LlmReplyFixture.send(exchange,
                m.calls.get() == 1 ? ChannelTurnStopTest.twoNoops() : HeldModel.replyCompletion()))) {
            var agent = Tx.run(() -> {
                var created = AgentService.create("tool-round-" + UUID.randomUUID().toString().substring(0, 8),
                        toolModel.provider, HeldModel.MODEL);
                created.enabled = true;
                created.save();
                return created;
            });
            var peer = "slack-tool-round-" + UUID.randomUUID();
            var conversation = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "slack", peer));
            var slack = new SlackStreamingSinkTest.FakeSlacker();
            slack.postFailure = new IllegalStateException("unreadable response");
            var watcher = new ConversationTurnStreamTest.RecordingSink();
            var heard = new AtomicReference<List<String>>();
            ToolRegistryFixture.withTools(List.of(ChannelTurnStopTest.noop("noop_a"), ChannelTurnStopTest.noop("noop_b")),
                    () -> {
                        var unsubscribe = ConversationTurnStream.subscribe(conversation.id, null, watcher);
                        try {
                            var warnings = EventLogger.captureMatchingForTest(
                                    e -> agent.name.equals(e.agentId()) && "WARN".equals(e.level()), _ -> {
                                        AgentRunner.processInboundForAgentStreaming(agent, "slack", peer, ASK,
                                                _ -> new SlackStreamingSink("C-round", null, "U1", slack, 0L, agent.name));
                                        heard.set(ConversationTurnStreamTest.data(
                                                watcher.awaitData(json(TurnFrames.complete(REPLY)))));
                                        AwaitFixture.awaitTurnEnded(conversation.id);
                                    });
                            assertEquals(List.of("Slack draft postMessage or editMessage failed: "
                                    + "java.lang.IllegalStateException: unreadable response"),
                                    warnings.stream().map(EventLogger.Captured::message).toList());
                        } finally {
                            unsubscribe.run();
                        }
                    });

            assertEquals(List.of("noop_a", "noop_b"), heard.get().stream()
                    .map(data -> JsonParser.parseString(data).getAsJsonObject())
                    .filter(frame -> "tool_call".equals(frame.get("type").getAsString()))
                    .map(frame -> frame.get("name").getAsString())
                    .toList());
            assertEquals(List.of("postMessage Working…\n• noop_a", "postFallback " + REPLY + " in null"), slack.calls);
        }
    }

    private void streamDeltas(HttpExchange exchange) throws IOException, InterruptedException {
        var reply = deltas;
        var held = gates;
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (var out = exchange.getResponseBody()) {
            for (int i = 0; i < reply.size(); i++) {
                if (i > 0) held.get(i - 1).await(30, TimeUnit.SECONDS);
                out.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + reply.get(i) + "\"}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            held.getLast().await(30, TimeUnit.SECONDS);
            out.write(DONE);
        }
    }

    /**
     * What a watcher of conversation {@code conversationId} gets of a streamed turn whose reply came as {@code tokens},
     * as {@link #normalized} has it: the turn's start, its tokens, its context and usage, then its reply.
     */
    static List<JsonElement> expectedFrames(long conversationId, List<String> tokens) {
        var frames = new ArrayList<String>();
        frames.add("{\"type\":\"init\",\"conversationId\":" + conversationId + "}");
        frames.add(json(TurnFrames.firstToken(tokens.getFirst())));
        frames.addAll(tokens.subList(1, tokens.size()).stream()
                .map(token -> new String(TurnFrames.chunk(TurnFrames.Chunk.TOKEN, token), StandardCharsets.UTF_8))
                .toList());
        frames.add(json(TurnFrames.status("{\"contextTokens\":0}")));
        frames.add(json(TurnFrames.status("{\"usage\":{}}")));
        frames.add(json(TurnFrames.complete(String.join("", tokens).strip())));
        return normalized(frames);
    }

    /**
     * {@code frames} as {@link StreamingAgentRunnerTurnStreamTest#normalized} has them, a status frame's content cut to
     * its keys: the token counts in it are estimates of the system prompt, and its timings vary run to run.
     */
    static List<JsonElement> normalized(List<String> frames) {
        var trees = StreamingAgentRunnerTurnStreamTest.normalized(frames);
        for (var tree : trees) {
            var frame = tree.getAsJsonObject();
            if (!"status".equals(frame.get("type").getAsString())) continue;
            var content = JsonParser.parseString(frame.get("content").getAsString()).getAsJsonObject();
            frame.addProperty("content", String.join(",", content.keySet()));
        }
        return trees;
    }

    /** Waits until the chat's sent and edited texts number as many as {@code expected}, then checks they are those. */
    private static void awaitChat(MockTelegramServer telegram, List<String> expected) {
        AwaitFixture.await().until(() -> chat(telegram).size() >= expected.size());
        assertEquals(expected, chat(telegram));
    }

    /** The sends and edits Telegram answered, each as its method and text; the typing cue and reactions left out. */
    private static List<String> chat(MockTelegramServer telegram) {
        return telegram.answered().stream()
                .filter(r -> List.of("sendmessage", "editmessagetext").contains(r.method().toLowerCase()))
                .map(r -> r.method().toLowerCase() + " "
                        + JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                .toList();
    }

    private static Map<String, Object> reply(String text) {
        return Map.of("type", "reply", "turn", ChannelTurnStopTest.VOICE_TURN, "text", text);
    }

    /** The stub TTS's audio for the {@code index}-th sentence, as {@code ChannelTurnStopTest} speaks every one. */
    private static Map<String, Object> audio(int index) {
        return Map.of("type", "audio", "turn", ChannelTurnStopTest.VOICE_TURN, "index", index, "audio", "AQID",
                "engine", "sidecar", "degraded", false);
    }

    private static List<CountDownLatch> opened(int count) {
        return Stream.generate(() -> new CountDownLatch(0)).limit(count).toList();
    }

    private static List<CountDownLatch> closed(int count) {
        return Stream.generate(() -> new CountDownLatch(1)).limit(count).toList();
    }

    private static String json(Map<String, Object> frame) {
        return new String(TurnFrames.json(frame), StandardCharsets.UTF_8);
    }

    private Agent agent() {
        return Tx.run(() -> Agent.findById(agentId));
    }

    private Conversation conversation(String channel, String peer) {
        return Tx.run(() -> ConversationService.create(Agent.findById(agentId), channel, peer));
    }
}
