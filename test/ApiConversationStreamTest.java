import agents.AgentRunner;
import agents.TurnFrames;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationService;
import services.ConversationTurnStream;
import services.Tx;
import tools.SubagentSpawnTool;
import utils.CircuitBreakers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * JF-201: {@code GET /api/conversations/{id}/stream}. The operator's session gets the open comment at once, then
 * what it missed of the turn in progress after the last id it names, then every frame live, each event's id and data
 * in one chunk; anyone else is refused.
 */
class ApiConversationStreamTest extends FunctionalTest {

    private static final String OPEN = ": open\n\n";
    private static final String INIT = "{\"type\":\"init\",\"conversationId\":1}";
    private static final String COMPLETE = "{\"type\":\"complete\",\"content\":\"done\"}";
    private static final String RESYNC = "{\"type\":\"resync\"}";
    private static final String CAUGHT_UP = "data: {\"type\":\"caught_up\"}\n\n";

    private Map<String, Http.Cookie> session;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        session = null;
    }

    @Test
    void anAgentPrincipalIsRefused() {
        var conversation = seedConversation();
        var request = newRequest();
        request.headers.put("authorization",
                new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));

        assertStatus(403, GET(request, streamPath(conversation)));
        assertFalse(ConversationTurnStream.holdsState(conversation));
    }

    @Test
    void aRequestWithNoSessionIsRefused() {
        var conversation = seedConversation();

        assertStatus(401, GET(streamPath(conversation)));
    }

    @Test
    void aConversationThatDoesNotExistIsNotFound() {
        login();
        long missing = seedConversation() + 1_000;

        assertStatus(404, GET(streamPath(missing)));
        assertFalse(ConversationTurnStream.holdsState(missing));
    }

    @Test
    void anIdleConversationSendsTheOpenCommentAtOnceThenNothingUntilATurnStarts() {
        login();
        var conversation = seedConversation();
        var heard = new AtomicReference<List<String>>(List.of());
        var idle = new AtomicReference<Throwable>();
        var publisher = Thread.ofPlatform().start(() -> {
            try {
                awaitSubscribers(conversation, 1);
                AwaitFixture.await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5))
                        .untilAsserted(() -> assertEquals(List.of(OPEN), heard.get(),
                                "an idle stream sends its open comment, then nothing"));
            } catch (Throwable t) {
                idle.set(t);
            }
            var turn = ConversationTurnStream.begin(conversation, ConversationTurnStreamTest.generation());
            turn.publish(bytes(INIT));
            turn.end(bytes(COMPLETE));
        });

        var chunks = read(conversation, "", Map.of(), sent -> {
            heard.set(List.copyOf(sent));
            return sent.getLast().contains(COMPLETE);
        });

        assertEquals(3, chunks.size(), "the open comment, then the turn's two frames: " + chunks);
        assertEquals(OPEN, chunks.getFirst());
        var init = ConversationTurnStreamTest.parse(chunks.get(1));
        var complete = ConversationTurnStreamTest.parse(chunks.get(2));
        assertEquals(INIT, init.data());
        assertEquals("id: " + complete.id() + "\ndata: " + COMPLETE + "\n\n", chunks.get(2),
                "an event's id and its data come in one chunk");
        assertTrue(complete.id() > init.id());
        join(publisher);
        assertNull(idle.get(), "the stream stayed quiet until the turn began");
        awaitNoSubscriber(conversation);
    }

    @Test
    void theTurnInProgressIsReplayedAfterTheLastEventIdParameterThenStreamedLive() {
        login();
        var conversation = seedConversation();
        var ids = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribeIds = ConversationTurnStream.subscribe(conversation, null, ids);
        var turn = ConversationTurnStream.begin(conversation, ConversationTurnStreamTest.generation());
        try {
            turn.publish(bytes(INIT));
            turn.publish(bytes(token("a")));
            turn.publish(bytes(token("b")));
            var seen = ids.awaitData(token("b"));
            var publisher = Thread.ofPlatform().start(() -> {
                awaitSubscribers(conversation, 2);
                turn.publish(bytes(token("c")));
                turn.end(bytes(COMPLETE));
            });

            var chunks = read(conversation, "lastEventId=" + seen.getFirst().id(), Map.of(),
                    heard -> heard.getLast().contains(COMPLETE));

            var all = ids.awaitData(COMPLETE);
            assertEquals(List.of(OPEN, event(all.get(1)), event(all.get(2)), event(all.get(3)), event(all.get(4))),
                    chunks);
            join(publisher);
        } finally {
            turn.end(bytes(COMPLETE));
            unsubscribeIds.run();
        }
        awaitNoSubscriber(conversation);
    }

    @Test
    void caughtUpTrueMarksWhereTheReplayedTurnEndsAndTheLiveFramesBegin() {
        login();
        var conversation = seedConversation();
        var ids = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribeIds = ConversationTurnStream.subscribe(conversation, null, ids);
        var turn = ConversationTurnStream.begin(conversation, ConversationTurnStreamTest.generation());
        try {
            turn.publish(bytes(INIT));
            turn.publish(bytes(token("a")));
            ids.awaitData(token("a"));
            var publisher = Thread.ofPlatform().start(() -> {
                awaitSubscribers(conversation, 2);
                turn.publish(bytes(token("b")));
                turn.end(bytes(COMPLETE));
            });

            var chunks = read(conversation, "caughtUp=true", Map.of(), heard -> heard.getLast().contains(COMPLETE));

            var all = ids.awaitData(COMPLETE);
            assertEquals(List.of(OPEN, event(all.getFirst()), event(all.get(1)), CAUGHT_UP, event(all.get(2)), event(all.get(3))),
                    chunks);
            join(publisher);
        } finally {
            turn.end(bytes(COMPLETE));
            unsubscribeIds.run();
        }
        awaitNoSubscriber(conversation);
    }

    @Test
    void theLastEventIdHeaderWinsOverTheParameter() {
        login();
        var conversation = seedConversation();
        var ids = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribeIds = ConversationTurnStream.subscribe(conversation, null, ids);
        var turn = ConversationTurnStream.begin(conversation, ConversationTurnStreamTest.generation());
        try {
            turn.publish(bytes(INIT));
            turn.publish(bytes(token("a")));
            turn.publish(bytes(token("b")));
            var seen = ids.awaitData(token("b"));

            var chunks = read(conversation, "lastEventId=" + seen.getFirst().id(),
                    Map.of("last-event-id", String.valueOf(seen.get(1).id())),
                    heard -> heard.getLast().contains(token("b")));

            assertEquals(List.of(OPEN, event(seen.get(2))), chunks);
        } finally {
            turn.end(bytes(COMPLETE));
            unsubscribeIds.run();
        }
        awaitNoSubscriber(conversation);
    }

    @Test
    void aLastEventIdFromBeforeTheTurnGetsAResyncFirstAndOneThatIsNoNumberGetsTheWholeTurn() {
        login();
        var conversation = seedConversation();
        var ids = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribeIds = ConversationTurnStream.subscribe(conversation, null, ids);
        var turn = ConversationTurnStream.begin(conversation, ConversationTurnStreamTest.generation());
        try {
            turn.publish(bytes(INIT));
            turn.publish(bytes(token("a")));
            var seen = ids.awaitData(token("a"));

            var stale = read(conversation, "lastEventId=1", Map.of(), heard -> heard.getLast().contains(token("a")));
            var garbled = read(conversation, "lastEventId=abc", Map.of(), heard -> heard.getLast().contains(token("a")));

            assertEquals(4, stale.size(), "the open comment, a resync, then the turn's two frames: " + stale);
            assertEquals(RESYNC, ConversationTurnStreamTest.parse(stale.get(1)).data());
            assertEquals(List.of(event(seen.getFirst()), event(seen.get(1))), stale.subList(2, 4));
            assertEquals(List.of(OPEN, event(seen.getFirst()), event(seen.get(1))), garbled);
        } finally {
            turn.end(bytes(COMPLETE));
            unsubscribeIds.run();
        }
        awaitNoSubscriber(conversation);
    }

    @Test
    void aWebTurnsHarnessBridgeIsRegisteredWhileItStreamsAndClearedOnceItEnds() throws Exception {
        login();
        var provider = "stream-bridge-" + UUID.randomUUID().toString().substring(0, 8);
        var llm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llm.createContext("/chat/completions", exchange -> LlmReplyFixture.send(exchange, """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"It is now."},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}"""));
        llm.start();
        try {
            Tx.run(() -> {
                ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llm.getAddress().getPort());
                ConfigService.set("provider." + provider + ".apiKey", "sk-test");
                ConfigService.set("provider." + provider + ".models",
                        "[{\"id\":\"bridge-model\",\"name\":\"Bridge\",\"contextWindow\":100000,\"maxTokens\":4096}]");
                return null;
            });
            for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
            long agentId = Tx.run(() -> {
                var agent = new Agent();
                agent.name = "bridge-agent-" + UUID.randomUUID().toString().substring(0, 8);
                agent.modelProvider = provider;
                agent.modelId = "bridge-model";
                agent.enabled = true;
                agent.save();
                return agent.id;
            });
            var conversationId = new AtomicReference<Long>();
            var registeredWhileStreaming = new AtomicReference<Boolean>();
            var request = newRequest();
            request.method = "POST";
            request.path = "/api/chat/stream";
            request.url = request.path;
            request.querystring = "";
            request.contentType = "application/json";
            request.body = new ByteArrayInputStream(("{\"agentId\": " + agentId + ", \"message\": \"What time is it?\"}")
                    .getBytes(StandardCharsets.UTF_8));
            request.cookies = session;
            var response = new Http.Response();
            response.out = new ByteArrayOutputStream();
            var chunks = new CopyOnWriteArrayList<String>();
            response.onWriteChunk(chunk -> {
                var text = new String((byte[]) chunk, StandardCharsets.UTF_8);
                chunks.add(text);
                if (!text.startsWith("data: ")) return;
                var frame = JsonParser.parseString(text.substring("data: ".length()).strip()).getAsJsonObject();
                var type = frame.get("type").getAsString();
                if ("init".equals(type)) conversationId.set(frame.get("conversationId").getAsLong());
                if ("token".equals(type)) {
                    registeredWhileStreaming.compareAndSet(null,
                            SubagentSpawnTool.chatCallbacksForTest(conversationId.get()) != null);
                }
            });

            makeRequest(request, response);

            assertEquals(200, response.status.intValue());
            assertNotNull(conversationId.get(), "the turn opened: " + chunks);
            assertEquals(Boolean.TRUE, registeredWhileStreaming.get(), "the bridge is registered once init is out");
            assertNull(SubagentSpawnTool.chatCallbacksForTest(conversationId.get()), "and gone once the turn ends");
        } finally {
            llm.stop(0);
            Tx.run(() -> {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + provider + suffix);
                }
                return null;
            });
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    @Test
    void aViewerOpeningOnAStartedTurnMidWayGetsItsInitAndItsTextSoFarThenItLive() throws Exception {
        login();
        var watching = new ConversationTurnStreamTest.RecordingSink();
        Runnable unsubscribeWatching = () -> { };
        // Three deltas, then the rest once the viewer is open.
        try (var model = new HeldModel((held, exchange, _) -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                for (var piece : new String[] {"It", " is", " now"}) {
                    out.write(deltaChunk(piece));
                    out.flush();
                }
                held.awaitRelease();
                out.write(deltaChunk("."));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        })) {
            long[] ids = Tx.run(() -> {
                var agent = new Agent();
                agent.name = "started-agent-" + UUID.randomUUID().toString().substring(0, 8);
                agent.modelProvider = model.provider;
                agent.modelId = HeldModel.MODEL;
                agent.enabled = true;
                agent.save();
                var row = new Conversation();
                row.agent = agent;
                row.channelType = "web";
                row.peerId = "admin";
                row.save();
                return new long[] {agent.id, row.id};
            });
            long conversation = ids[1];
            // Watching from before the turn, so it hears each delta as it comes.
            unsubscribeWatching = ConversationTurnStream.subscribe(conversation, null, watching);
            var answer = JsonParser.parseString(getContent(POST("/api/chat/turn", "application/json",
                    "{\"agentId\": " + ids[0] + ", \"conversationId\": " + conversation
                            + ", \"message\": \"What time is it?\"}"))).getAsJsonObject();
            assertEquals("started", answer.get("status").getAsString(), answer.toString());
            watching.awaitData(token(" now"));
            var releasing = Thread.ofPlatform().start(() -> {
                awaitSubscribers(conversation, 2);
                model.release();
            });

            var chunks = read(conversation, "", Map.of(), heard -> heard.getLast().contains("\"complete\""));

            var live = watching.awaitUntil(events -> events.getLast().data().contains("\"complete\""), "heard the end");
            var init = JsonParser.parseString(live.getFirst().data()).getAsJsonObject();
            assertEquals("init", init.get("type").getAsString());
            assertDoesNotThrow(() -> Instant.parse(init.get("startedAt").getAsString()));
            assertEquals(token(" now"), live.get(3).data(), "test precondition: three deltas before the viewer opened");
            var expected = new ArrayList<String>();
            expected.add(OPEN);
            expected.add(event(live.getFirst()));
            expected.add(event(live.get(1)));
            expected.add("id: " + live.get(3).id() + "\ndata: " + token(" is now") + "\n\n");
            expected.addAll(live.subList(4, live.size()).stream().map(ApiConversationStreamTest::event).toList());
            assertEquals(expected, chunks);
            join(releasing);
        } finally {
            unsubscribeWatching.run();
        }
    }

    // --- a channel turn in a conversation open in Chat (JF-204) ---

    @Test
    void aTelegramTurnReachesTheChatViewOpenOnItsConversationAsItStreams() throws Exception {
        login();
        var sink = new ChannelTurnStopTest.RecordingSink();
        var watching = new ConversationTurnStreamTest.RecordingSink();
        Runnable unsubscribeWatching = () -> { };
        // The rest of the reply comes only once the view has shown its first token.
        try (var model = new HeldModel((held, exchange, _) -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write(deltaChunk("It"));
                out.flush();
                held.awaitRelease();
                out.write(deltaChunk(" is now."));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        })) {
            var peer = "telegram-open-" + UUID.randomUUID();
            Agent agent = Tx.run(() -> {
                var created = new Agent();
                created.name = "telegram-agent-" + UUID.randomUUID().toString().substring(0, 8);
                created.modelProvider = model.provider;
                created.modelId = HeldModel.MODEL;
                created.enabled = true;
                created.save();
                return created;
            });
            long conversation = Tx.run(() -> ConversationService.create(agent, "telegram", peer).id);
            unsubscribeWatching = ConversationTurnStream.subscribe(conversation, null, watching);
            var inbound = Thread.ofPlatform().start(() -> {
                awaitSubscribers(conversation, 2);
                AgentRunner.processInboundForAgentStreaming(agent, "telegram", peer, "What time is it?", _ -> sink);
            });

            var chunks = read(conversation, "", Map.of(), heard -> {
                if (heard.getLast().contains("\"token\"")) model.release();
                return heard.getLast().contains("\"complete\"");
            });

            join(inbound);
            sink.awaitEnd();
            assertEquals(List.of("update It", "update  is now.", "seal It is now."), sink.events());
            var live = watching.awaitData(new String(TurnFrames.json(TurnFrames.complete("It is now.")),
                    StandardCharsets.UTF_8));
            assertEquals(ChannelTurnBroadcastTest.expectedFrames(conversation, List.of("It", " is now.")),
                    ChannelTurnBroadcastTest.normalized(ConversationTurnStreamTest.data(live)));
            var expected = new ArrayList<String>();
            expected.add(OPEN);
            // The turn taking the conversation cues its queue before it begins (JF-208).
            expected.add("data: {\"type\":\"queue\"}\n\n");
            for (var frame : live) expected.add(event(frame));
            assertEquals(expected, chunks,
                    "the view got each frame of the turn, its first token before the model sent the rest");
        } finally {
            unsubscribeWatching.run();
        }
    }

    // --- the web turn's own stream, and deletes (JF-209) ---

    @Test
    void aWebTurnsChatStreamSendsTheVeryFramesItsConversationsWatchersGet() throws Exception {
        login();
        var watching = new ConversationTurnStreamTest.RecordingSink();
        Runnable unsubscribeWatching = () -> { };
        try (var model = HeldModel.answering()) {
            long[] ids = seedTurnConversation(model.provider);
            unsubscribeWatching = ConversationTurnStream.subscribe(ids[1], null, watching);

            var response = send("POST", "/api/chat/stream",
                    "{\"agentId\": " + ids[0] + ", \"conversationId\": " + ids[1] + ", \"message\": \"What time is it?\"}");

            assertEquals(200, response.status.intValue());
            var sent = new ArrayList<String>();
            for (var chunk : response.chunks) {
                assertTrue(chunk.startsWith("data: ") && chunk.indexOf('\n') == chunk.length() - 2
                        && chunk.endsWith("\n\n"), "one whole frame a chunk: " + chunk);
                sent.add(chunk.substring("data: ".length(), chunk.length() - 2));
            }
            var types = sent.stream().map(ApiConversationStreamTest::type).toList();
            assertTrue("init".equals(types.getFirst()) && types.contains("token") && "complete".equals(types.getLast()),
                    "test precondition: the stream carried the whole turn: " + types);
            assertEquals(sent, ConversationTurnStreamTest.data(watching.awaitData(sent.getLast())),
                    "the same bytes, the init's start and the first token's stamp included");
        } finally {
            unsubscribeWatching.run();
        }
    }

    @Test
    void deletingAConversationClosesItsOpenStreamsAndItsChildsAndForgetsBoth() {
        login();
        long[] ids = seedConversationWithChild();
        var parent = OpenStream.on(ids[1]);
        var child = OpenStream.on(ids[2]);

        assertEquals(200, send("DELETE", "/api/conversations/" + ids[1], "").status.intValue());

        parent.assertClosedAndForgotten();
        child.assertClosedAndForgotten();
    }

    @Test
    void deletingConversationsByIdClosesTheirOpenStreamsAndForgetsThem() {
        login();
        long first = seedConversation();
        long second = seedConversation();
        var firstStream = OpenStream.on(first);
        var secondStream = OpenStream.on(second);

        var response = send("DELETE", "/api/conversations", "{\"ids\": [" + first + ", " + second + "]}");

        assertEquals(200, response.status.intValue());
        assertEquals("{\"deleted\":2}", response.body());
        firstStream.assertClosedAndForgotten();
        secondStream.assertClosedAndForgotten();
    }

    @Test
    void deletingConversationsByFilterClosesTheirOpenStreamsAndForgetsThem() {
        login();
        long[] ids = seedConversationWithChild();
        var stream = OpenStream.on(ids[1]);
        var child = OpenStream.on(ids[2]);

        var response = send("DELETE", "/api/conversations", "{\"filter\": {\"agentId\": " + ids[0] + "}}");

        assertEquals(200, response.status.intValue());
        assertEquals("{\"deleted\":1}", response.body(), "the child goes with its parent, uncounted");
        stream.assertClosedAndForgotten();
        child.assertClosedAndForgotten();
    }

    @Test
    void deletingAnAgentClosesEachOfItsConversationsOpenStreamsAndForgetsThem() {
        login();
        long[] ids = seedConversationWithChild();
        var stream = OpenStream.on(ids[1]);
        var child = OpenStream.on(ids[2]);

        assertEquals(200, send("DELETE", "/api/agents/" + ids[0], "").status.intValue());

        stream.assertClosedAndForgotten();
        child.assertClosedAndForgotten();
    }

    @Test
    void deletingAnAgentClosesTheStreamOfItsConversationsHandOffChildThatAnotherAgentOwns() {
        login();
        long[] ids = seedConversationWithHandOffChild();
        var stream = OpenStream.on(ids[1]);
        var child = OpenStream.on(ids[2]);

        assertEquals(200, send("DELETE", "/api/agents/" + ids[0], "").status.intValue());

        assertNull(Tx.run(() -> ConversationService.findById(ids[2])), "test precondition: the child went with its parent");
        stream.assertClosedAndForgotten();
        child.assertClosedAndForgotten();
    }

    @Test
    void aStreamWhoseConversationIsDeletedBeforeItSubscribesClosesAtOnce() {
        login();
        long conversation = seedConversation();
        var deleted = new AtomicInteger(-1);

        // The open comment goes out before the stream subscribes, so a delete committed here has nothing to forget yet.
        var chunks = read(conversation, "", Map.of(), sent -> {
            if (sent.size() == 1) deleted.set(Tx.run(() -> ConversationService.deleteByIds(List.of(conversation))));
            return false;
        });

        assertEquals(1, deleted.get(), "test precondition: the conversation was deleted between the check and the subscribe");
        assertEquals(List.of(OPEN), chunks, "the stream closed with nothing after its open comment");
        awaitNoSubscriber(conversation);
    }

    @Test
    void aDeleteThatRollsBackLeavesTheConversationsStreamOpen() {
        long conversation = seedConversation();
        var stream = OpenStream.on(conversation);
        try {
            var failure = assertThrows(IllegalStateException.class,
                    () -> Tx.run(() -> deleteThenFail(conversation)));

            assertEquals("the transaction rolls back", failure.getMessage());
            assertNotNull(Tx.run(() -> ConversationService.findById(conversation)), "test precondition: rolled back");
            assertEquals(1, ConversationTurnStream.subscriberCount(conversation));
            assertTrue(stream.turn.isOpen());
            assertEquals(1, stream.sink.closed.getCount(), "the stream is still open");
        } finally {
            stream.turn.end(bytes(COMPLETE));
            stream.unsubscribe.run();
        }
        assertFalse(ConversationTurnStream.holdsState(conversation));
    }

    private static Integer deleteThenFail(long conversation) {
        assertEquals(1, ConversationService.deleteByIds(List.of(conversation)), "test precondition: it deleted");
        throw new IllegalStateException("the transaction rolls back");
    }

    /** A turn open in a conversation and a stream open on it, as a page watching it holds. */
    private record OpenStream(long conversation, ConversationTurnStreamTest.RecordingSink sink,
                              ConversationTurnStream.Turn turn, Runnable unsubscribe) {
        static OpenStream on(long conversation) {
            var sink = new ConversationTurnStreamTest.RecordingSink();
            var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
            var turn = ConversationTurnStream.begin(conversation, ConversationTurnStreamTest.generation());
            turn.publishInit(bytes(INIT));
            sink.awaitData(INIT);
            return new OpenStream(conversation, sink, turn, unsubscribe);
        }

        void assertClosedAndForgotten() {
            try {
                assertTrue(sink.closed.await(5, TimeUnit.SECONDS), "the stream on " + conversation + " closed");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            assertFalse(turn.isOpen(), "its turn ended");
            assertFalse(ConversationTurnStream.holdsState(conversation), "and the conversation holds no state");
            turn.publish(bytes(COMPLETE));
            assertEquals(List.of(INIT), ConversationTurnStreamTest.data(sink.awaitData(INIT)),
                    "nothing reached the stream after it");
            assertEquals(1, sink.raw().size());
        }
    }

    private record Sent(Integer status, List<String> chunks, String body) {}

    /** {@code method} on {@code path} with {@code json} in the operator's session; a stream's chunks come apart. */
    private Sent send(String method, String path, String json) {
        var request = newRequest();
        request.method = method;
        request.path = path;
        request.url = path;
        request.querystring = "";
        request.contentType = "application/json";
        request.body = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        request.cookies = session;
        var response = new Http.Response();
        response.out = new ByteArrayOutputStream();
        var chunks = new CopyOnWriteArrayList<String>();
        response.onWriteChunk(chunk -> chunks.add(new String((byte[]) chunk, StandardCharsets.UTF_8)));

        makeRequest(request, response);

        return new Sent(response.status, List.copyOf(chunks), response.out.toString());
    }

    private static String type(String frame) {
        return JsonParser.parseString(frame).getAsJsonObject().get("type").getAsString();
    }

    /** An agent on {@code provider}'s model and a web conversation of it, committed: {agent, conversation}. */
    private static long[] seedTurnConversation(String provider) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "tab-agent-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = provider;
            agent.modelId = HeldModel.MODEL;
            agent.enabled = true;
            agent.save();
            var row = new Conversation();
            row.agent = agent;
            row.channelType = "web";
            row.peerId = "admin";
            row.save();
            return new long[] {agent.id, row.id};
        });
    }

    /** An agent with a conversation and that conversation's subagent child, committed: {agent, parent, child}. */
    private static long[] seedConversationWithChild() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "deleted-agent-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var parent = new Conversation();
            parent.agent = agent;
            parent.channelType = "web";
            parent.peerId = "admin";
            parent.save();
            var child = new Conversation();
            child.agent = agent;
            child.channelType = "web";
            child.peerId = "admin";
            child.parentConversation = parent;
            child.save();
            return new long[] {agent.id, parent.id, child.id};
        });
    }

    /**
     * An agent with a conversation and that conversation's agent_spawn hand-off child, which another of the operator's
     * agents owns, as {@code SubagentChildBootstrap} makes it, committed: {agent, parent, child}.
     */
    private static long[] seedConversationWithHandOffChild() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "deleted-agent-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var callee = new Agent();
            callee.name = "hand-off-agent-" + UUID.randomUUID().toString().substring(0, 8);
            callee.modelProvider = "openrouter";
            callee.modelId = "gpt-4.1";
            callee.enabled = true;
            callee.save();
            var parent = new Conversation();
            parent.agent = agent;
            parent.channelType = "web";
            parent.peerId = "admin";
            parent.save();
            var child = new Conversation();
            child.agent = callee;
            child.channelType = "web";
            child.peerId = "admin";
            child.parentConversation = parent;
            child.save();
            return new long[] {agent.id, parent.id, child.id};
        });
    }

    private static byte[] deltaChunk(String content) {
        return ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + content + "\"}}]}\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    // --- helpers ---

    private void login() {
        var response = POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """);
        assertIsOk(response);
        session = response.cookies;
    }

    private static String streamPath(long conversationId) {
        return "/api/conversations/" + conversationId + "/stream";
    }

    /** The chunks the stream writes, until {@code done} holds for them; the handler's throw is the client leaving. */
    private List<String> read(long conversationId, String query, Map<String, String> headers,
                              Predicate<List<String>> done) {
        var request = newRequest();
        request.method = "GET";
        request.path = streamPath(conversationId);
        request.url = query.isEmpty() ? request.path : request.path + "?" + query;
        request.querystring = query;
        request.body = new ByteArrayInputStream(new byte[0]);
        request.cookies = session;
        headers.forEach((name, value) -> request.headers.put(name, new Http.Header(name, value)));
        var response = new Http.Response();
        response.out = new ByteArrayOutputStream();
        var chunks = new CopyOnWriteArrayList<String>();
        // A heartbeat comes every 15 s, so a stream that never sends what the test waits for still ends.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        response.onWriteChunk(chunk -> {
            chunks.add(new String((byte[]) chunk, StandardCharsets.UTF_8));
            if (done.test(chunks) || System.nanoTime() > deadline) {
                throw new IllegalStateException("client disconnected");
            }
        });

        makeRequest(request, response);

        assertEquals(200, response.status.intValue());
        return List.copyOf(chunks);
    }

    private static String event(ConversationTurnStreamTest.Event event) {
        return "id: " + event.id() + "\ndata: " + event.data() + "\n\n";
    }

    private static String token(String content) {
        return "{\"type\":\"token\",\"content\":\"" + content + "\"}";
    }

    private static byte[] bytes(String frame) {
        return frame.getBytes(StandardCharsets.UTF_8);
    }

    private static void awaitSubscribers(long conversationId, int count) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(count,
                ConversationTurnStream.subscriberCount(conversationId), "the stream's subscribers"));
    }

    /** The stream's close hook unsubscribes it on the request's thread, after the handler threw. */
    private static void awaitNoSubscriber(long conversationId) {
        AwaitFixture.await().untilAsserted(() -> assertFalse(ConversationTurnStream.holdsState(conversationId),
                "the closed stream left no state behind"));
    }

    private static void join(Thread thread) {
        try {
            thread.join(10_000);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** Committed, since the request reads it in a transaction of its own. */
    private static long seedConversation() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "stream-agent-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var conversation = new Conversation();
            conversation.agent = agent;
            conversation.channelType = "web";
            conversation.peerId = "admin";
            conversation.save();
            return conversation.id;
        });
    }
}
