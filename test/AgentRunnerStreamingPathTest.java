import agents.AgentRunner;
import agents.ToolRegistry;
import llm.LlmResilience;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import utils.CircuitBreakers;

import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * JCLAW-318: residual coverage for {@link AgentRunner#runStreaming} —
 * the SPA / Telegram-streaming entrypoint that the rest of the
 * AgentRunner test suite leaves mostly bare. Existing
 * {@code ToolCallLoopRunnerStreamingTest} hits the tool-continuation
 * branches by reflectively invoking {@code handleToolCallsStreaming},
 * but the prologue of {@code streamLlmLoop} (provider resolve,
 * conversation queue acquire, audio-bearer empty path, round-1
 * accumulator wiring) only runs through {@code runStreaming}.
 *
 * <p>Each test drives a complete {@code runStreaming} call against an
 * embedded {@code HttpServer} mocking the LLM and awaits the
 * terminal callback ({@code onComplete} / {@code onError}) via a
 * {@link CountDownLatch}, mirroring the existing
 * {@code ChatStreamSseTest} contract.
 */
class AgentRunnerStreamingPathTest extends TransactionalUnitTest {

    private com.sun.net.httpserver.HttpServer llmServer;
    private int port;

    @BeforeEach
    void setup() throws Exception {
        // 200ms settle — same pattern as AgentRunnerCoreTest.
        Thread.sleep(200);
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        llm.ProviderRegistry.refresh();
    }

    @AfterEach
    void teardown() {
        if (llmServer != null) {
            llmServer.stop(0);
            llmServer = null;
        }
    }

    // ─── No-provider envelope on streaming path ─────────────────────────

    @Test
    void runStreamingEmitsErrorWhenNoProviderConfigured() throws Exception {
        // streamLlmLoop's "primary == null" guard at the provider-resolve
        // boundary must surface a normal-shaped onError, not bubble an
        // exception out of the virtual thread (which would leak to the
        // VT's default uncaught handler and never reach the SSE caller).
        var agent = persistAgent("stream-no-provider", "missing", "model");
        var convo = persistConversation(agent, "web", "u-no-provider");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var harness = streamAndAwait(agent, convo, "hi");

        assertTrue(harness.terminated.await(30, TimeUnit.SECONDS),
                "runStreaming must reach a terminal callback within 30s");
        assertNotNull(harness.error.get(),
                "no-provider on the streaming path must invoke onError");
        assertTrue(harness.error.get().getMessage().contains("No LLM provider"),
                "error message must surface the 'No LLM provider' diagnostic, got: "
                        + harness.error.get().getMessage());
    }

    // ─── Conversation-not-found error envelope ──────────────────────────

    @Test
    void runStreamingEmitsErrorWhenConversationIdDoesNotExist() throws Exception {
        // resolveConversationAndAcquireQueue's findById returns null for a
        // stale conversation id (UI tab open for hours, conversation
        // deleted server-side). Contract: onError fires with a "Conversation
        // not found" payload — no LLM call, no queue acquire, no user
        // message persisted.
        var agent = persistAgent("stream-stale-conv", "missing", "model");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var harness = streamAndAwait(agent, /* conversationId */ 99999L,
                "web", "u-stale", "hi");

        assertTrue(harness.terminated.await(30, TimeUnit.SECONDS),
                "runStreaming must terminate within 30s on stale-conv path");
        assertNotNull(harness.error.get(),
                "stale conversation id must surface as onError");
        assertTrue(harness.error.get().getMessage().contains("Conversation not found"),
                "onError payload must explain the stale-conv condition, got: "
                        + harness.error.get().getMessage());
        // Critical: no init callback fires when the conversation is missing —
        // resolveConversationAndAcquireQueue bails before cb.onInit.
        assertNull(harness.initConvo.get(),
                "onInit must NOT fire when the conversation cannot be resolved");
    }

    // ─── Queue-busy canned response ─────────────────────────────────────

    @Test
    void runStreamingEmitsQueuedCannedResponseWhenQueueIsBusy() throws Exception {
        // The streaming entry's tryAcquire short-circuit (line 664 of
        // AgentRunner) fires when another turn already owns the
        // conversation queue. Contract: onInit fires with the resolved
        // conversation (so the SPA can render the assistant placeholder
        // for the queued message), then onComplete fires with the canned
        // "queued" string — no LLM call is issued.
        var agent = persistAgent("stream-queue-busy", "missing", "model");
        var convo = persistConversation(agent, "web", "u-queue-busy");

        // Manually grab the queue with a sentinel inbound — mimics a real
        // in-flight turn holding the lock.
        var blocker = new services.ConversationQueue.QueuedMessage(
                "blocker", "web", "u-queue-busy", agent);
        assertTrue(services.ConversationQueue.tryAcquire(convo.id, blocker),
                "test precondition: queue must be acquirable");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        try {
            var harness = streamAndAwait(agent, convo, "second message");

            assertTrue(harness.terminated.await(30, TimeUnit.SECONDS),
                    "runStreaming must terminate within 30s on queue-busy path");
            assertNotNull(harness.completed.get(),
                    "queue-busy path must reach onComplete with the canned response");
            assertTrue(harness.completed.get().contains("queued"),
                    "queue-busy onComplete payload must contain 'queued', got: "
                            + harness.completed.get());
            assertNotNull(harness.initConvo.get(),
                    "onInit must fire with the resolved conversation even on queue-busy");
            assertTrue(services.ConversationQueue.isBusy(convo.id),
                    "a turn that never acquired must not release the holder's ownership");
        } finally {
            // Defensive: release so subsequent tests in the suite don't
            // see a stuck queue.
            services.ConversationQueue.releaseOwnership(convo.id);
        }
    }

    // ─── JCLAW-1386: a failure after the acquire still releases ─────────

    @Test
    void aUserMessageSaveThatThrowsAfterTheAcquireReleasesTheConversation() throws Exception {
        var agent = persistAgent("jclaw1386-stale-att", "missing", "model");
        var convo = persistConversation(agent, "web", "u-1386");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        try {
            var stale = new services.AttachmentService.Input(
                    "no-such-staged-upload-" + UUID.randomUUID(), "a.png", "image/png", 1, MessageAttachment.KIND_IMAGE);
            var h = new Harness();
            var cb = new AgentRunner.StreamingCallbacks(
                    h.initConvo::set, h.tokens::add, h.reasoning::add, _ -> {}, _ -> {},
                    content -> { h.completed.set(content); h.terminated.countDown(); },
                    error -> { h.error.set(error); h.terminated.countDown(); },
                    () -> { h.cancelled.set(true); h.terminated.countDown(); });
            AgentRunner.runStreaming(agent, convo.id, "web", convo.peerId, "with a stale attachment",
                    new AtomicBoolean(false), cb, null, List.of(stale));

            assertTrue(h.terminated.await(30, TimeUnit.SECONDS), "the failed turn reaches a terminal callback");
            assertNotNull(h.error.get(), "the stale attachment surfaces as onError");
            assertNull(h.initConvo.get(), "the save threw before onInit");
            assertFalse(services.ConversationQueue.isBusy(convo.id), "the failed turn released the conversation");
            assertNotEquals(services.ConversationQueue.NOT_ACQUIRED, services.ConversationQueue.tryAcquireOwnership(
                    convo.id, new services.ConversationQueue.QueuedMessage("next", "web", convo.peerId, agent), null),
                    "the next message acquires instead of being queued");
        } finally {
            services.ConversationQueue.releaseOwnership(convo.id);
        }
    }

    // ─── JF-189: an Error in the turn still ends it with onError ────────

    @Test
    void anErrorInTheTurnEndsItWithOnErrorAndAnEventLogRow() {
        var agent = persistAgent("jf189-turn-error", "missing", "model");
        var convo = persistConversation(agent, "web", "u-jf189");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        try {
            var h = new Harness();
            var cb = new AgentRunner.StreamingCallbacks(
                    _ -> { throw new StackOverflowError(); }, h.tokens::add, h.reasoning::add, _ -> {}, _ -> {},
                    content -> { h.completed.set(content); h.terminated.countDown(); },
                    error -> { h.error.set(error); h.terminated.countDown(); },
                    () -> { h.cancelled.set(true); h.terminated.countDown(); });

            var events = services.EventLogger.captureMatchingForTest(
                    e -> agent.name.equals(e.agentId()) && e.level().equals("ERROR"), _ -> {
                        AgentRunner.runStreaming(agent, convo.id, "web", convo.peerId, "hello",
                                new AtomicBoolean(false), cb, null, List.of());
                        try {
                            assertTrue(h.terminated.await(15, TimeUnit.SECONDS), "the turn reaches a terminal callback");
                        } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                    });

            assertEquals("java.lang.StackOverflowError", h.error.get().getMessage());
            assertInstanceOf(StackOverflowError.class, h.error.get().getCause());
            assertEquals(List.of("Streaming error: java.lang.StackOverflowError"),
                    events.stream().map(services.EventLogger.Captured::message).toList());
            assertFalse(services.ConversationQueue.isBusy(convo.id), "the failed turn released the conversation");
        } finally {
            services.ConversationQueue.releaseOwnership(convo.id);
        }
    }

    // ─── GH-12: operator stop releases the queue for the next send ──────

    @Test
    void aSendRightAfterStopStreamsAFreshRunAndTheStoppedTurnCannotReleaseIt() throws Exception {
        var firstArrived = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondArrived = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var requests = new AtomicInteger();
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        llmServer.createContext("/chat/completions", exchange -> {
            boolean first = requests.getAndIncrement() == 0;
            try {
                (first ? firstArrived : secondArrived).countDown();
                (first ? releaseFirst : releaseSecond).await(60, TimeUnit.SECONDS);
                var body = """
                        data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"%s"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """.formatted(first ? "stale" : "fresh");
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                var bytes = body.getBytes();
                exchange.sendResponseHeaders(200, bytes.length);
                try (var os = exchange.getResponseBody()) { os.write(bytes); }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException _) {
                // The stopped turn may have hung up already.
            }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
        var provider = "gh12-stop-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("gh12-stop-agent", provider, "test-model");
        var convo = persistConversation(agent, "web", "u-gh12");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var stoppedFlag = new AtomicBoolean(false);
        try {
            var stopped = streamAndAwait(agent, convo.id, "web", convo.peerId, "long task", stoppedFlag);
            assertTrue(firstArrived.await(30, TimeUnit.SECONDS), "the first turn reached the model");
            assertTrue(services.ConversationQueue.isBusy(convo.id));

            assertTrue(stopLikeTheEndpoint(convo.id));
            assertTrue(stoppedFlag.get(), "stop flips the running turn's own cancel flag");
            assertFalse(services.ConversationQueue.isBusy(convo.id), "stop releases the conversation at once");

            var fresh = streamAndAwait(agent, convo.id, "web", convo.peerId, "follow-up", new AtomicBoolean(false));
            assertTrue(secondArrived.await(30, TimeUnit.SECONDS),
                    "the follow-up acquired and reached the model instead of being queued");

            releaseFirst.countDown();
            assertTrue(stopped.terminated.await(60, TimeUnit.SECONDS), "the stopped turn terminates");
            assertTrue(services.ConversationQueue.isBusy(convo.id),
                    "the stopped turn's late release leaves the new turn's ownership intact");

            releaseSecond.countDown();
            assertTrue(fresh.terminated.await(60, TimeUnit.SECONDS));
            assertEquals("fresh", fresh.completed.get());
            assertFalse(services.ConversationQueue.isBusy(convo.id), "the new turn released on completion");
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            services.ConversationQueue.releaseOwnership(convo.id);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    // ─── JCLAW-1385: a stopped turn writes nothing after the stop ───────

    private static final String HOLD_TOOL = "gh1385_hold";

    private static final String HOLD_TOOL_CALL_SSE = """
            data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_hold","type":"function","function":{"name":"gh1385_hold","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]

            """;

    @Test
    void aToolThatFinishesAfterStopWritesNothingAndTheFollowUpOwnsEveryLaterRow() throws Exception {
        var toolEntered = new CountDownLatch(1);
        var releaseTool = new CountDownLatch(1);
        var secondArrived = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var requests = new AtomicInteger();
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        llmServer.createContext("/chat/completions", exchange -> {
            boolean first = requests.getAndIncrement() == 0;
            try {
                String body;
                if (first) {
                    body = HOLD_TOOL_CALL_SSE;
                } else {
                    secondArrived.countDown();
                    releaseSecond.await(60, TimeUnit.SECONDS);
                    body = contentSse("fresh");
                }
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                var bytes = body.getBytes();
                exchange.sendResponseHeaders(200, bytes.length);
                try (var os = exchange.getResponseBody()) { os.write(bytes); }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException _) {
                // A turn may have hung up already.
            }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
        var provider = "gh1385-stop-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("gh1385-stop-" + UUID.randomUUID(), provider, "test-model");
        var convo = persistConversation(agent, "web", "u-gh1385");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        ToolRegistryFixture.withTools(List.of(holdTool(toolEntered, releaseTool)), () -> {
            var stoppedFlag = new AtomicBoolean(false);
            try {
                captureEvents(droppedRows(agent), live -> {
                    var stopped = streamAndAwait(agent, convo.id, "web", convo.peerId, "long task", stoppedFlag);
                    assertTrue(toolEntered.await(30, TimeUnit.SECONDS), "the stopped turn's tool is running");

                    assertTrue(stopLikeTheEndpoint(convo.id));
                    long maxIdAtStop = messages(convo.id).stream().mapToLong(m -> m.id).max().orElse(0);

                    var fresh = streamAndAwait(agent, convo.id, "web", convo.peerId, "follow-up", new AtomicBoolean(false));
                    assertTrue(secondArrived.await(30, TimeUnit.SECONDS), "the follow-up owns the conversation");

                    releaseTool.countDown();
                    assertTrue(stopped.terminated.await(60, TimeUnit.SECONDS), "the stopped turn terminates");
                    assertTrue(services.ConversationQueue.isBusy(convo.id),
                            "the stopped turn's late release leaves the new turn's ownership intact");
                    // The drop line is written in the stopped turn's finally, after its terminal callback and any capture.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (live.isEmpty() && System.nanoTime() < deadline) Thread.sleep(50);
                    var drops = List.copyOf(live);
                    assertEquals(1, drops.size(), "one drop line per stopped turn");
                    assertTrue(drops.getFirst().message().contains("Dropped 2 message rows")
                                    && drops.getFirst().message().contains("conversation " + convo.id),
                            drops.getFirst().message());
                    assertFalse(memory.MemoryAutoCapture.captureRequestedForTest(convo.id),
                            "the stopped exchange is never captured");

                    releaseSecond.countDown();
                    assertTrue(fresh.terminated.await(60, TimeUnit.SECONDS));
                    assertEquals("fresh", fresh.completed.get());
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (services.ConversationQueue.isBusy(convo.id) && System.nanoTime() < deadline) {
                        Thread.sleep(50);
                    }
                    assertFalse(services.ConversationQueue.isBusy(convo.id), "the new turn released on completion");

                    var all = messages(convo.id);
                    var after = all.stream().filter(m -> m.id > maxIdAtStop).toList();
                    assertEquals(List.of("user:follow-up", "assistant:fresh"),
                            after.stream().map(m -> m.role + ":" + m.content).toList(),
                            "every row after the stop is the follow-up's");
                    assertTrue(all.stream().noneMatch(m -> MessageRole.TOOL.value.equals(m.role) || m.toolCalls != null),
                            "no tool-call or tool-result row from the stopped turn");
                });
            } finally {
                releaseTool.countDown();
                releaseSecond.countDown();
                services.ConversationQueue.releaseOwnership(convo.id);
                CircuitBreakers.remove(LlmResilience.breakerName(provider));
            }
        });
    }

    @Test
    void anUnstoppedToolRoundPersistsItsRowsAndIsCaptured() throws Exception {
        var requests = new AtomicInteger();
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            var body = requests.getAndIncrement() == 0 ? HOLD_TOOL_CALL_SSE : contentSse("done");
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            var bytes = body.getBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) { os.write(bytes); }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
        var provider = "gh1385-ok-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("gh1385-ok-" + UUID.randomUUID(), provider, "test-model");
        var convo = persistConversation(agent, "web", "u-gh1385-ok");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var released = new CountDownLatch(0);
        ToolRegistryFixture.withTools(List.of(holdTool(new CountDownLatch(1), released)), () -> {
            try {
                var drops = captureEvents(droppedRows(agent), live -> {
                    var h = streamAndAwait(agent, convo.id, "web", convo.peerId, "run it", new AtomicBoolean(false));
                    assertTrue(h.terminated.await(60, TimeUnit.SECONDS));
                    assertEquals("done", h.completed.get());
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (services.ConversationQueue.isBusy(convo.id) && System.nanoTime() < deadline) {
                        Thread.sleep(50);
                    }
                    assertFalse(services.ConversationQueue.isBusy(convo.id));

                    var rows = messages(convo.id);
                    assertTrue(rows.stream().anyMatch(m -> m.toolCalls != null && m.toolCalls.contains(HOLD_TOOL)),
                            "the tool-call row persists");
                    assertTrue(rows.stream().anyMatch(m -> MessageRole.TOOL.value.equals(m.role)),
                            "the tool-result row persists");
                    // The early release precedes onComplete, and capture follows finalize: wait for it too.
                    while (!memory.MemoryAutoCapture.captureRequestedForTest(convo.id) && System.nanoTime() < deadline) {
                        Thread.sleep(50);
                    }
                    assertTrue(memory.MemoryAutoCapture.captureRequestedForTest(convo.id),
                            "the test can see a capture request");
                });
                assertEquals(0, drops.size(), "an unstopped turn drops nothing");
            } finally {
                services.ConversationQueue.releaseOwnership(convo.id);
                CircuitBreakers.remove(LlmResilience.breakerName(provider));
            }
        });
    }

    @Test
    void aReplyTheFenceDropsIsNotCaptured() throws Exception {
        var arrived = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                arrived.countDown();
                release.await(60, TimeUnit.SECONDS);
                var bytes = contentSse("late reply").getBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var os = exchange.getResponseBody()) { os.write(bytes); }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
        var provider = "gh1385-gate-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("gh1385-gate-" + UUID.randomUUID(), provider, "test-model");
        var convo = persistConversation(agent, "web", "u-gh1385-gate");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        try {
            var dropped = captureEvents(droppedRows(agent), live -> {
                var h = streamAndAwait(agent, convo.id, "web", convo.peerId, "question", new AtomicBoolean(false));
                assertTrue(arrived.await(30, TimeUnit.SECONDS));
                // Ownership leaves the turn with its flag unset, so only the fence stands between it and a save.
                services.ConversationQueue.releaseOwnership(convo.id);
                assertNotEquals(services.ConversationQueue.NOT_ACQUIRED, services.ConversationQueue.tryAcquireOwnership(
                        convo.id, new services.ConversationQueue.QueuedMessage("other", "web", convo.peerId, agent), null));
                release.countDown();
                assertTrue(h.terminated.await(60, TimeUnit.SECONDS));

                // The dropped-rows line follows the capture decision, so the turn has decided once it appears.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (live.isEmpty() && System.nanoTime() < deadline) Thread.sleep(50);
            });
            assertFalse(dropped.isEmpty(), "the reply was dropped by the fence");
            assertTrue(messages(convo.id).stream().noneMatch(m -> "late reply".equals(m.content)));
            assertFalse(memory.MemoryAutoCapture.captureRequestedForTest(convo.id),
                    "a reply the fence dropped is not captured");
        } finally {
            release.countDown();
            services.ConversationQueue.releaseOwnership(convo.id);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    // ─── JF-76: the capture cites the turn's own request ───

    /**
     * Streams {@code request} into {@code convo}, whose onComplete first saves {@code queued} as a USER row, as the drain
     * of a message waiting behind the turn does once the turn releases the conversation.
     */
    private Harness startWithAMessageQueuedBehind(Agent agent, Conversation convo, String request, String queued) {
        var h = new Harness();
        var cb = new AgentRunner.StreamingCallbacks(h.initConvo::set, h.tokens::add, h.reasoning::add, _ -> {}, _ -> {},
                content -> {
                    services.Tx.run(() -> ConversationService.appendUserMessage(
                            ConversationService.findById(convo.id), queued));
                    h.completed.set(content);
                    h.terminated.countDown();
                },
                error -> { h.error.set(error); h.terminated.countDown(); },
                () -> { h.cancelled.set(true); h.terminated.countDown(); });
        AgentRunner.runStreaming(agent, convo.id, convo.channelType, convo.peerId, request, new AtomicBoolean(false),
                cb, null);
        return h;
    }

    /** Waits for {@code h}'s turn to end and request its capture, which runs on the stream thread after onComplete. */
    private static void awaitCapture(Harness h, Conversation convo, String request, String queued)
            throws InterruptedException {
        assertTrue(h.terminated.await(60, TimeUnit.SECONDS), "the turn reaches its terminal callback");
        assertEquals("Noted.", h.completed.get());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!memory.MemoryAutoCapture.captureRequestedForTest(convo.id) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(memory.MemoryAutoCapture.captureRequestedForTest(convo.id), "the turn requested a capture");
        assertEquals(List.of(request, queued), messages(convo.id).stream()
                        .filter(m -> MessageRole.USER.value.equals(m.role)).map(m -> m.content).toList(),
                "test precondition: the queued message is saved after the turn's own request");
    }

    private static Long userRowId(Long conversationId, String content) {
        return messages(conversationId).stream()
                .filter(m -> MessageRole.USER.value.equals(m.role) && content.equals(m.content))
                .findFirst().orElseThrow().id;
    }

    @Test
    void aMessageQueuedBehindTheTurnIsNotCitedAsTheCaptureSource() throws Exception {
        startSseServer(contentSse("Noted."));
        var provider = "jf76-queued-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("jf76-queued-" + UUID.randomUUID(), provider, "test-model");
        var convo = persistConversation(agent, "web", "u-jf76-queued");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        try {
            var request = "I moved to Porto last month.";
            var queued = "What is the weather there?";
            awaitCapture(startWithAMessageQueuedBehind(agent, convo, request, queued), convo, request, queued);

            var source = memory.MemoryAutoCapture.captureSourceForTest(convo.id);
            assertNotNull(source, "the turn requested a capture");
            var provenance = source.apply("m1");
            assertEquals(convo.id, provenance.sourceConversationId());
            assertEquals(userRowId(convo.id, request), provenance.sourceMessageId());
            assertEquals(models.MemoryAuthorType.HUMAN_TURN, provenance.authorType());
        } finally {
            services.ConversationQueue.releaseOwnership(convo.id);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    @Test
    void aGuestTurnsCaptureIsTheGuestsAndAnOwnersIsTheOperators() throws Exception {
        startSseServer(contentSse("Noted."));
        var provider = "jf76-guest-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("jf76-guest-" + UUID.randomUUID(), provider, "test-model");
        var guestChat = persistConversation(agent, "telegram", "-100761");
        var ownerChat = persistConversation(agent, "telegram", "761");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        try {
            var guestTurn = agents.DangerousActionGate.withOwnerInitiated(false, guestChat.channelType, guestChat.peerId,
                    () -> startWithAMessageQueuedBehind(agent, guestChat, "I keep a kayak by the lake.", "And a canoe."));
            awaitCapture(guestTurn, guestChat, "I keep a kayak by the lake.", "And a canoe.");
            var ownerTurn = agents.DangerousActionGate.withOwnerInitiated(true, ownerChat.channelType, ownerChat.peerId,
                    () -> startWithAMessageQueuedBehind(agent, ownerChat, "I keep the NAS in the basement.", "And the router?"));
            awaitCapture(ownerTurn, ownerChat, "I keep the NAS in the basement.", "And the router?");

            var guest = java.util.Objects.requireNonNull(
                    memory.MemoryAutoCapture.captureSourceForTest(guestChat.id)).apply("m1");
            var owner = java.util.Objects.requireNonNull(
                    memory.MemoryAutoCapture.captureSourceForTest(ownerChat.id)).apply("m1");
            assertEquals(List.of(models.MemoryAuthorType.GUEST_TURN, userRowId(guestChat.id, "I keep a kayak by the lake.")),
                    List.of(guest.authorType(), guest.sourceMessageId()));
            assertEquals(List.of(models.MemoryAuthorType.HUMAN_TURN,
                            userRowId(ownerChat.id, "I keep the NAS in the basement.")),
                    List.of(owner.authorType(), owner.sourceMessageId()));
        } finally {
            services.ConversationQueue.releaseOwnership(guestChat.id);
            services.ConversationQueue.releaseOwnership(ownerChat.id);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    // ─── JCLAW-1388: a stopped turn leaves a stop marker under its request ───

    private static final String STOP_MARKER = ConversationService.MESSAGE_KIND_STOP_MARKER;

    /** Request {@code i} counts down {@code arrived[i]}, waits on {@code release[i]}, then answers {@code replies[i]}. */
    private void startHeldServer(CountDownLatch[] arrived, CountDownLatch[] release, String... replies) throws Exception {
        var requests = new AtomicInteger();
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        llmServer.createContext("/chat/completions", exchange -> {
            int i = Math.min(requests.getAndIncrement(), replies.length - 1);
            try {
                arrived[i].countDown();
                release[i].await(60, TimeUnit.SECONDS);
                var bytes = contentSse(replies[i]).getBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var os = exchange.getResponseBody()) { os.write(bytes); }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException _) {
                // A stopped turn may have hung up already.
            }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
    }

    /** Stop as the {@code @NoTransaction} endpoint does: with no ambient transaction for the marker to join. */
    private static boolean stopLikeTheEndpoint(Long conversationId) {
        return withNoTransaction(() -> services.ConversationQueue.stop(conversationId));
    }

    /** A one-to-one Telegram chat's {@code /stop}, which the channel's dispatcher runs with no ambient transaction. */
    private static services.ConversationQueue.OperatorStop slashStopOnTelegram(Long conversationId) {
        return withNoTransaction(() -> services.ConversationQueue.stopOperatorTurn(conversationId, "telegram", false));
    }

    private static <T> T withNoTransaction(Supplier<T> stop) {
        var stopped = new java.util.concurrent.CompletableFuture<T>();
        Thread.ofPlatform().start(() -> {
            try {
                stopped.complete(stop.get());
            } catch (Throwable t) {
                stopped.completeExceptionally(t);
            }
        });
        try {
            return stopped.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> transcript(Long conversationId) {
        return messages(conversationId).stream()
                .map(m -> (STOP_MARKER.equals(m.messageKind) ? "marker" : m.role) + ":" + m.content)
                .toList();
    }

    private static long markerCount(Long conversationId) {
        return messages(conversationId).stream().filter(m -> STOP_MARKER.equals(m.messageKind)).count();
    }

    private static void awaitIdle(Long conversationId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (services.ConversationQueue.isBusy(conversationId) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertFalse(services.ConversationQueue.isBusy(conversationId), "the turn released the conversation");
    }

    @Test
    void anOperatorStopMarksTheRequestBeforeTheFollowUpAndTheTurnAddsNoSecondMarker() throws Exception {
        var arrived = new CountDownLatch[]{new CountDownLatch(1), new CountDownLatch(1)};
        var release = new CountDownLatch[]{new CountDownLatch(1), new CountDownLatch(1)};
        startHeldServer(arrived, release, "stale", "fresh");
        var provider = "jclaw1388-stop-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("jclaw1388-stop-" + UUID.randomUUID(), provider, "test-model");
        var convo = persistConversation(agent, "web", "u-1388-stop");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        try {
            var stopped = streamAndAwait(agent, convo.id, "web", convo.peerId, "long task", new AtomicBoolean(false));
            assertTrue(arrived[0].await(30, TimeUnit.SECONDS), "the first turn reached the model");

            // The follow-up waits on a latch and sends the moment the stop has released the conversation.
            var go = new CountDownLatch(1);
            var followUp = new AtomicReference<Harness>();
            var sent = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> {
                try {
                    go.await(30, TimeUnit.SECONDS);
                    while (services.ConversationQueue.isBusy(convo.id)) Thread.onSpinWait();
                    followUp.set(streamAndAwait(agent, convo.id, "web", convo.peerId, "follow-up",
                            new AtomicBoolean(false)));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } finally {
                    sent.countDown();
                }
            });
            go.countDown();
            assertTrue(stopLikeTheEndpoint(convo.id));
            assertTrue(sent.await(30, TimeUnit.SECONDS));
            assertTrue(arrived[1].await(30, TimeUnit.SECONDS), "the follow-up acquired and reached the model");

            release[0].countDown();
            assertTrue(stopped.terminated.await(60, TimeUnit.SECONDS), "the stopped turn terminates");
            release[1].countDown();
            assertTrue(followUp.get().terminated.await(60, TimeUnit.SECONDS));
            assertEquals("fresh", followUp.get().completed.get());
            awaitIdle(convo.id);

            assertEquals(List.of("user:long task", "marker:" + ConversationService.STOP_MARKER_CONTENT,
                            "user:follow-up", "assistant:fresh"), transcript(convo.id),
                    "the marker sits between the stopped request and the follow-up, once");

            var marker = messages(convo.id).get(1);
            assertEquals(MessageRole.ASSISTANT.value, marker.role);
            JPA.em().clear();
            Conversation fresh = Conversation.findById(convo.id);
            var history = ConversationService.loadRecentMessages(fresh).stream()
                    .map(m -> (STOP_MARKER.equals(m.messageKind) ? "marker" : m.role) + ":" + m.content).toList();
            int request = history.indexOf("user:long task");
            assertTrue(request >= 0, history.toString());
            assertEquals("marker:" + ConversationService.STOP_MARKER_CONTENT, history.get(request + 1),
                    "the next turn's history carries the marker right after the stopped request");
        } finally {
            release[0].countDown();
            release[1].countDown();
            services.ConversationQueue.releaseOwnership(convo.id);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    @Test
    void aSlashStopOnAChannelTurnLeavesOneMarkerAndNothingIsCaptured() throws Exception {
        var arrived = new CountDownLatch[]{new CountDownLatch(1)};
        var release = new CountDownLatch[]{new CountDownLatch(1)};
        startHeldServer(arrived, release, "late");
        var provider = "jclaw1388-tg-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("jclaw1388-tg-" + UUID.randomUUID(), provider, "test-model");
        var convo = persistConversation(agent, "telegram", "tg-1388");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        // A channel turn reads the conversation's flag before it acquires, so the queue state must exist.
        services.ConversationQueue.drain(convo.id, services.ConversationQueue.tryAcquireOwnership(convo.id,
                new services.ConversationQueue.QueuedMessage("earlier", "telegram", convo.peerId, agent), null));
        try {
            var h = streamAndAwait(agent, convo.id, "telegram", convo.peerId, "long task",
                    services.ConversationQueue.cancellationFlag(convo.id));
            assertTrue(arrived[0].await(30, TimeUnit.SECONDS));

            assertEquals(services.ConversationQueue.OperatorStop.STOPPED, slashStopOnTelegram(convo.id));
            release[0].countDown();
            assertTrue(h.terminated.await(60, TimeUnit.SECONDS));
            awaitIdle(convo.id);

            assertEquals(List.of("user:long task", "marker:" + ConversationService.STOP_MARKER_CONTENT),
                    transcript(convo.id));
            assertFalse(memory.MemoryAutoCapture.captureRequestedForTest(convo.id),
                    "a stopped request and its marker are never captured");
            assertEquals(0, models.Memory.count("sourceConversationId = ?1", convo.id));
        } finally {
            release[0].countDown();
            services.ConversationQueue.releaseOwnership(convo.id);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    @Test
    void anSseDisconnectLeavesOneMarker() throws Exception {
        var arrived = new CountDownLatch[]{new CountDownLatch(1)};
        var release = new CountDownLatch[]{new CountDownLatch(1)};
        startHeldServer(arrived, release, "late");
        var provider = "jclaw1388-sse-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("jclaw1388-sse-" + UUID.randomUUID(), provider, "test-model");
        var convo = persistConversation(agent, "web", "u-1388-sse");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        try {
            var cancelled = new AtomicBoolean(false);
            var h = streamAndAwait(agent, convo.id, "web", convo.peerId, "long task", cancelled);
            assertTrue(arrived[0].await(30, TimeUnit.SECONDS));

            agents.TurnCancellation.cancel(cancelled);
            release[0].countDown();
            assertTrue(h.terminated.await(60, TimeUnit.SECONDS));
            awaitIdle(convo.id);

            assertEquals(1, markerCount(convo.id));
            assertEquals(List.of("user:long task", "marker:" + ConversationService.STOP_MARKER_CONTENT),
                    transcript(convo.id));
        } finally {
            release[0].countDown();
            services.ConversationQueue.releaseOwnership(convo.id);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    @Test
    void aCancelThatLandsAfterTheFinalCheckMarksTheRequestThroughOnComplete() throws Exception {
        var arrived = new CountDownLatch[]{new CountDownLatch(1)};
        var release = new CountDownLatch[]{new CountDownLatch(1)};
        startHeldServer(arrived, release, "late reply");
        var provider = "jclaw1388-late-" + UUID.randomUUID();
        configureProvider(provider);
        var agent = persistAgent("jclaw1388-late-" + UUID.randomUUID(), provider, "test-model");
        var convo = persistConversation(agent, "web", "u-1388-late");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var cancelled = new AtomicBoolean(false);
        var turnThread = new AtomicReference<Thread>();
        var h = new Harness();
        var cb = new AgentRunner.StreamingCallbacks(
                c -> { turnThread.set(Thread.currentThread()); h.initConvo.set(c); },
                h.tokens::add, h.reasoning::add, _ -> {}, _ -> {},
                content -> { h.completed.set(content); h.terminated.countDown(); },
                error -> { h.error.set(error); h.terminated.countDown(); },
                () -> { h.cancelled.set(true); h.terminated.countDown(); });
        var held = new CountDownLatch(1);
        var flipped = new java.util.concurrent.CompletableFuture<Boolean>();
        try {
            AgentRunner.runStreaming(agent, convo.id, "web", convo.peerId, "long task", cancelled, cb, null);
            assertTrue(arrived[0].await(30, TimeUnit.SECONDS));
            long gen = services.ConversationQueue.currentGeneration(convo.id);

            // Hold the queue lock so the turn passes its last cancel check and parks on the reply's
            // commit; flip its flag only once it is parked there.
            Thread.ofPlatform().start(() -> flipped.complete(
                    services.ConversationQueue.commitIfOwner(convo.id, gen, null, () -> {
                        held.countDown();
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                        while (turnThread.get().getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                            Thread.onSpinWait();
                        }
                        cancelled.set(turnThread.get().getState() == Thread.State.BLOCKED);
                    })));
            assertTrue(held.await(30, TimeUnit.SECONDS));
            release[0].countDown();
            assertTrue(flipped.get(30, TimeUnit.SECONDS));
            assertTrue(cancelled.get(), "the turn parked on the commit and the flag flipped there");

            assertTrue(h.terminated.await(60, TimeUnit.SECONDS));
            assertFalse(h.cancelled.get(), "the turn ended through onComplete, not onCancel");
            assertEquals("late reply", h.completed.get());
            awaitIdle(convo.id);

            assertEquals(List.of("user:long task", "marker:late reply\n\n" + ConversationService.STOPPED_REPLY_NOTE),
                    transcript(convo.id), "one marker, holding the refused reply the stream showed, cut off");
        } finally {
            release[0].countDown();
            services.ConversationQueue.releaseOwnership(convo.id);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    private static ToolRegistry.Tool holdTool(CountDownLatch entered, CountDownLatch release) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return HOLD_TOOL; }
            @Override public String description() { return "Blocks until the test releases it"; }
            @Override public java.util.Map<String, Object> parameters() {
                return java.util.Map.of("type", "object", "properties", java.util.Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                entered.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return "held";
            }
        };
    }

    private static String contentSse(String content) {
        return """
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"%s"},"finish_reason":"stop"}]}

                data: [DONE]

                """.formatted(content);
    }

    private static List<Message> messages(Long conversationId) {
        JPA.em().clear();
        List<Message> rows = new java.util.ArrayList<>();
        for (Object o : Message.find("conversation.id = ?1 order by id", conversationId).fetch()) {
            rows.add((Message) o);
        }
        return rows;
    }

    // ─── Happy streaming path ───────────────────────────────────────────

    @Test
    void runStreamingDeliversTokensAndPersistsAssistantMessageOnHappyPath() throws Exception {
        // The headline streamLlmLoop happy path: a single-chunk SSE
        // response is forwarded to onToken, the round folds into the
        // turn-level usage, onComplete fires with the full content, and
        // the assistant message is persisted to the conversation.
        startSseServer("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"Hello "}}]}

                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"world!"},"finish_reason":"stop"}]}

                data: [DONE]

                """);
        configureProvider();
        var agent = persistAgent("stream-happy", "test-provider", "test-model");
        var convo = persistConversation(agent, "web", "u-happy");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var harness = streamAndAwait(agent, convo, "say hi");

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS),
                "runStreaming must terminate within 60s on the streaming happy path");
        assertNull(harness.error.get(),
                "happy path must not invoke onError; got error: "
                        + (harness.error.get() != null ? harness.error.get().getMessage() : "(none)"));
        assertNotNull(harness.completed.get(),
                "happy path must reach onComplete");
        assertEquals("Hello world!", harness.completed.get(),
                "onComplete payload must equal the concatenated SSE deltas");
        // onToken must have fired at least once per content chunk.
        assertTrue(harness.tokens.size() >= 2,
                "streaming must emit one onToken per content delta, got: " + harness.tokens);

        // Persistence side: the assistant reply must be in the DB by the
        // time onComplete settles (see the JCLAW-100 ordering comment in
        // streamLlmLoop). Reload through ConversationService to dodge any
        // stale-EM snapshot.
        JPA.em().clear();
        var rows = ConversationService.loadRecentMessages(
                ConversationService.findById(convo.id));
        assertTrue(rows.size() >= 2,
                "expected user + assistant rows on happy path, got " + rows.size());
        Message lastAssistant = null;
        for (var m : rows) {
            if (MessageRole.ASSISTANT.value.equals(m.role)) lastAssistant = m;
        }
        assertNotNull(lastAssistant,
                "assistant row must be persisted by the time onComplete returns");
        assertEquals("Hello world!", lastAssistant.content,
                "persisted assistant content must match the streamed payload");
    }

    @Test
    void onCompleteRunsOnTheTurnsThreadOnlyAfterTheReplysSaveHasReturned() throws Exception {
        // The chat page merges the saved rows on the terminal frame, which this callback publishes (JF-202). What this
        // pins is the order on the turn's own thread: no transaction is open there when onComplete runs, so the reply's
        // save, a Tx.run of its own, has returned, and the row is there. CommittedBeforeTerminalFrameTest reads each
        // engine's rows through a committed-only view as the frame is published (JF-216).
        startSseServer("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"Hello "}}]}

                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"world!"},"finish_reason":"stop"}]}

                data: [DONE]

                """);
        configureProvider();
        var agent = persistAgent("stream-commit-first", "test-provider", "test-model");
        var convo = persistConversation(agent, "web", "u-commit-first");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var terminal = new AtomicReference<String>();
        var seenAtComplete = new AtomicReference<String>();
        var insideATransaction = new AtomicBoolean(true);
        var done = new CountDownLatch(1);
        var cb = new AgentRunner.StreamingCallbacks(
                _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                _ -> {
                    terminal.set("complete");
                    insideATransaction.set(JPA.isInsideTransaction());
                    seenAtComplete.set(services.Tx.run(() -> {
                        List<Message> rows = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id DESC",
                                convo.id, MessageRole.ASSISTANT.value).fetch(1);
                        return rows.isEmpty() ? null : rows.getFirst().content;
                    }));
                    done.countDown();
                },
                error -> {
                    terminal.set("error: " + error.getMessage());
                    done.countDown();
                },
                () -> {
                    terminal.set("cancel");
                    done.countDown();
                });
        AgentRunner.runStreaming(agent, convo.id, "web", "u-commit-first", "say hi", new AtomicBoolean(false), cb, null);

        assertTrue(done.await(60, TimeUnit.SECONDS), "the turn must reach a terminal callback");
        assertEquals("complete", terminal.get());
        assertFalse(insideATransaction.get(), "no transaction is open on the turn's thread when onComplete runs");
        assertEquals("Hello world!", seenAtComplete.get());
    }

    // ─── JCLAW-1188: a breaker's refusal is not a transient 5xx ─────────

    @Test
    void runStreamingRetriesOnceOnATransient5xx() throws Exception {
        // The positive control for the case below: the retry rule and its log line are real.
        var calls = new AtomicInteger();
        startStatusServer(500, calls);
        configureProvider("jclaw1188-flaky");
        var agent = persistAgent("jclaw1188-flaky-agent", "jclaw1188-flaky", "test-model");
        var convo = persistConversation(agent, "web", "u-1188-flaky");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        try {
            var retries = retryLogLines(agent, () -> {
                var harness = streamAndAwait(agent, convo, "say hi");
                assertTrue(harness.terminated.await(60, TimeUnit.SECONDS));
            });
            assertEquals(2, calls.get(), "one attempt and one retry reach the wire");
            assertEquals(1, retries, "and the retry is announced once");
        } finally {
            CircuitBreakers.remove(LlmResilience.breakerName("jclaw1188-flaky"));
        }
    }

    @Test
    void runStreamingDoesNotRetryIntoAnOpenBreaker() throws Exception {
        var calls = new AtomicInteger();
        startStatusServer(500, calls);
        configureProvider("jclaw1188-open");
        var agent = persistAgent("jclaw1188-open-agent", "jclaw1188-open", "test-model");
        var convo = persistConversation(agent, "web", "u-1188-open");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        try {
            LlmResilience.breakerFor("jclaw1188-open").trip();
            var retries = retryLogLines(agent, () -> {
                var harness = streamAndAwait(agent, convo, "say hi");
                assertTrue(harness.terminated.await(60, TimeUnit.SECONDS));
            });
            assertEquals(0, calls.get(), "refused before the wire");
            assertEquals(0, retries,
                    "a refusal is not a transient error: no second refusal, no misleading log line");
        } finally {
            CircuitBreakers.remove(LlmResilience.breakerName("jclaw1188-open"));
        }
    }

    /**
     * Retry lines logged for {@code agent} while {@code turn} runs. The runner logs on its stream thread
     * after the terminal callback, so the line can trail the harness returning; poll briefly.
     */
    private static long retryLogLines(Agent agent, ToolRegistryFixture.ThrowingBody turn) throws Exception {
        return captureEvents(e -> agent.name.equals(e.agentId()) && e.message().startsWith("Retrying streaming"),
                live -> {
                    turn.run();
                    var deadline = System.nanoTime() + 5_000_000_000L;
                    while (live.isEmpty() && System.nanoTime() < deadline) Thread.sleep(100);
                }).size();
    }

    private static Predicate<EventLogger.Captured> droppedRows(Agent agent) {
        return e -> "queue".equals(e.category()) && agent.name.equals(e.agentId())
                && e.message().startsWith("Dropped");
    }

    private interface LiveBody {
        void run(List<EventLogger.Captured> live) throws Exception;
    }

    /** {@link EventLogger#captureMatchingForTest} for a body that throws checked exceptions. */
    private static List<EventLogger.Captured> captureEvents(Predicate<EventLogger.Captured> match, LiveBody body)
            throws Exception {
        var failure = new AtomicReference<Exception>();
        var events = EventLogger.captureMatchingForTest(match, live -> {
            try {
                body.run(live);
            } catch (Exception e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) throw failure.get();
        return events;
    }

    // ─── Audio-format-rejection → transcript re-stream recovery ─────────

    @Test
    void runStreamingRecoversFromAudioFormatRejectionViaTranscript() throws Exception {
        // A supportsAudio model rejects the audio FORMAT (Xiaomi: mp3/flac/m4a/wav/ogg only) on the
        // round-1 passthrough, BEFORE any tokens stream. streamRound1SettlingMedia, through
        // StreamedMediaRetry, must await the Whisper transcript, rewrite audio→text, and re-stream —
        // recovering the turn instead of surfacing the 400 as onError (the old behavior, which
        // interactive voice notes always hit).
        var requestBodies = new CopyOnWriteArrayList<String>();
        var calls = new AtomicInteger(0);
        startAudioRejectThenSucceedServer(requestBodies, calls);
        configureAudioProvider();

        var agent = persistAgent("stream-audio-retry", "test-provider", "test-model");
        var convo = persistConversation(agent, "web", "u-audio-retry");
        seedAudioMessage(agent, convo, "The spoken words were: meet me at noon.");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var harness = streamAndAwait(agent, convo, "and then what?");
        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS),
                "runStreaming must terminate within 60s on the audio-retry path");

        assertNull(harness.error.get(),
                "audio-format rejection must be recovered, not surfaced as onError; got: "
                        + (harness.error.get() != null ? harness.error.get().getMessage() : "(none)"));
        assertNotNull(harness.completed.get(), "the transcript re-stream must reach onComplete");
        assertEquals("Recovered reply", harness.completed.get());
        assertEquals(2, calls.get(),
                "exactly two LLM calls: the rejected passthrough + the transcript retry");
        assertTrue(requestBodies.get(0).contains("input_audio"),
                "round 1 must carry native audio: " + requestBodies.get(0));
        assertTrue(requestBodies.get(1).contains("meet me at noon"),
                "round 2 must carry the Whisper transcript text: " + requestBodies.get(1));
        assertFalse(requestBodies.get(1).contains("input_audio"),
                "round 2 must NOT re-send native audio");
    }

    // ─── Truncated reply (finish_reason=length, no tool calls) ──────────

    @Test
    void runStreamingFlagsTruncatedWhenFinishReasonIsLengthAndNoToolCallsArePresent() throws Exception {
        // JCLAW-291: empty-toolCalls + finish_reason=length is the silent
        // truncation path. streamLlmLoop must set replyTruncated and pass
        // it through to the persisted assistant row so the UI can render
        // the "truncated" marker.
        startSseServer("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"The reply gets cut off here"},"finish_reason":"length"}]}

                data: [DONE]

                """);
        configureProvider();
        var agent = persistAgent("stream-trunc-empty", "test-provider", "test-model");
        var convo = persistConversation(agent, "web", "u-trunc-empty");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var harness = streamAndAwait(agent, convo, "write a long answer");

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS),
                "runStreaming must terminate within 60s on the truncated-reply path");
        assertNotNull(harness.completed.get(),
                "truncated reply must still reach onComplete (with the partial content)");
        assertTrue(harness.completed.get().contains("cut off"),
                "onComplete payload must contain the partial content, got: "
                        + harness.completed.get());

        JPA.em().clear();
        var rows = ConversationService.loadRecentMessages(
                ConversationService.findById(convo.id));
        assertFalse(rows.isEmpty(),
                "assistant row must be persisted even on truncated reply");
        Message lastAssistant = null;
        for (var m : rows) {
            if (MessageRole.ASSISTANT.value.equals(m.role)) lastAssistant = m;
        }
        assertNotNull(lastAssistant,
                "assistant row must be persisted by the time onComplete returns");
        // The persisted assistant message must carry truncated=true so
        // the UI can render a marker without re-introspecting the
        // provider response.
        assertTrue(lastAssistant.truncated,
                "persisted assistant Message must carry truncated=true on length finish_reason");
    }

    // JCLAW-1203: a first call cut off while still reasoning is retried with reasoning off.
    private static final String REASONING_ONLY_LENGTH = """
            data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"reasoning_content":"Planning the answer, but then ("},"finish_reason":null}]}

            data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":""},"finish_reason":"length"}]}

            data: [DONE]

            """;

    @Test
    void runStreamingRecoversAFirstReplyThatStoppedWhileReasoning() throws Exception {
        var bodies = new CopyOnWriteArrayList<String>();
        startSseSequenceServer(bodies, REASONING_ONLY_LENGTH, """
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"Answer as content."},"finish_reason":"stop"}]}

                data: [DONE]

                """);
        configureThinkingProvider();
        var agent = persistAgent("stream-reason-cut", "test-provider", "test-model");
        agent.thinkingMode = "high";
        agent.save();
        var convo = persistConversation(agent, "web", "u-reason-cut");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var harness = streamAndAwait(agent, convo, "write a long answer");
        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "must terminate");
        assertNotNull(harness.completed.get());
        assertTrue(harness.completed.get().contains("Answer as content."),
                "the reasoning-off retry's content is the reply, got: " + harness.completed.get());
        assertEquals(2, bodies.size(), "first call + one retry");
        assertTrue(bodies.get(0).contains("\"reasoning_effort\":\"high\""), "the first call carried the agent's level");
        assertTrue(bodies.get(1).contains("\"reasoning_effort\":\"none\""),
                "the retry sends the explicit off-signal for a thinking-capable model, got: " + bodies.get(1));
        assertTrue(bodies.get(1).contains("Write the full answer now"), "the retry carries the answer nudge");

        JPA.em().clear();
        Message lastAssistant = null;
        for (var m : ConversationService.loadRecentMessages(ConversationService.findById(convo.id))) {
            if (MessageRole.ASSISTANT.value.equals(m.role)) lastAssistant = m;
        }
        assertNotNull(lastAssistant);
        assertEquals("Answer as content.", lastAssistant.content);
        assertFalse(lastAssistant.truncated, "a recovered reply is not marked truncated");
    }

    @Test
    void runStreamingReportsTheReasoningTailWhenEveryRetryIsEmpty() throws Exception {
        var bodies = new CopyOnWriteArrayList<String>();
        startSseSequenceServer(bodies, REASONING_ONLY_LENGTH, REASONING_ONLY_LENGTH);
        configureThinkingProvider();
        var agent = persistAgent("stream-reason-cut-twice", "test-provider", "test-model");
        var convo = persistConversation(agent, "web", "u-reason-cut-twice");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var harness = streamAndAwait(agent, convo, "write a long answer");
        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "must terminate");
        assertEquals(2, bodies.size(), "first call + one retry; no fallback configured");
        var reply = harness.completed.get();
        assertNotNull(reply);
        assertTrue(reply.contains("stopped before writing an answer") && reply.contains("but then ("),
                "the diagnostic quotes the reasoning tail, got: " + reply);

        JPA.em().clear();
        Message lastAssistant = null;
        for (var m : ConversationService.loadRecentMessages(ConversationService.findById(convo.id))) {
            if (MessageRole.ASSISTANT.value.equals(m.role)) lastAssistant = m;
        }
        assertNotNull(lastAssistant);
        assertTrue(lastAssistant.truncated, "still marked truncated when nothing recovered");
    }

    // ─── runStreaming on web conversation with conversationId=null ──────

    @Test
    void runStreamingCreatesNewWebConversationWhenConversationIdIsNull() throws Exception {
        // The web channel branch at line 650-651 of AgentRunner forks
        // ConversationService.create vs findOrCreate based on the
        // channelType. A null conversationId on a "web" channel triggers
        // the create path — pin that branch via runStreaming directly.
        startSseServer("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"fresh"},"finish_reason":"stop"}]}

                data: [DONE]

                """);
        configureProvider();
        var agent = persistAgent("stream-fresh-conv", "test-provider", "test-model");

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var harness = streamAndAwait(agent, /* conversationId */ null,
                "web", "u-fresh", "hello");

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS),
                "runStreaming must terminate within 60s on the fresh-conv path");
        assertNull(harness.error.get(),
                "fresh-conv create must not error; got: "
                        + (harness.error.get() != null ? harness.error.get().getMessage() : "(none)"));
        assertNotNull(harness.initConvo.get(),
                "onInit must surface the freshly-created conversation");
        assertNotNull(harness.initConvo.get().id,
                "freshly-created conversation must be persisted with a non-null id");
    }

    // ─── Helpers ────────────────────────────────────────────────────────

    /** Container for the streaming-callback observations. */
    private static class Harness {
        final List<String> tokens = new CopyOnWriteArrayList<>();
        final List<String> reasoning = new CopyOnWriteArrayList<>();
        final AtomicReference<Conversation> initConvo = new AtomicReference<>();
        final AtomicReference<String> completed = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final CountDownLatch terminated = new CountDownLatch(1);
    }

    private Harness streamAndAwait(Agent agent, Conversation convo, String text) {
        return streamAndAwait(agent, convo != null ? convo.id : null,
                convo != null ? convo.channelType : "web",
                convo != null ? convo.peerId : "u-default",
                text);
    }

    private Harness streamAndAwait(Agent agent, Long conversationId,
                                    String channelType, String peerId, String text) {
        return streamAndAwait(agent, conversationId, channelType, peerId, text, new AtomicBoolean(false));
    }

    private Harness streamAndAwait(Agent agent, Long conversationId, String channelType, String peerId,
                                   String text, AtomicBoolean isCancelled) {
        var h = new Harness();
        var cb = new AgentRunner.StreamingCallbacks(
                h.initConvo::set,
                h.tokens::add,
                h.reasoning::add,
                _ -> {},
                _ -> {},
                content -> { h.completed.set(content); h.terminated.countDown(); },
                error -> { h.error.set(error); h.terminated.countDown(); },
                () -> { h.cancelled.set(true); h.terminated.countDown(); }
        );
        AgentRunner.runStreaming(agent, conversationId, channelType, peerId, text,
                isCancelled, cb, null);
        return h;
    }

    private Agent persistAgent(String name, String provider, String model) {
        var agent = new Agent();
        agent.name = name;
        agent.modelProvider = provider;
        agent.modelId = model;
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private Conversation persistConversation(Agent agent, String channelType, String peerId) {
        return ConversationService.create(agent, channelType, peerId);
    }

    private void startSseServer(String sseBody) throws Exception {
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            var bytes = sseBody.getBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
    }

    /** Answers successive chat completions with successive SSE bodies and records each request body. */
    private void startSseSequenceServer(List<String> requestBodies, String... sseBodies) throws Exception {
        var next = new AtomicInteger(0);
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes()));
            var body = sseBodies[Math.min(next.getAndIncrement(), sseBodies.length - 1)];
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            var bytes = body.getBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
    }

    /** As configureProvider, with a model that advertises reasoning so the level reaches the wire. */
    private void configureThinkingProvider() {
        ConfigService.set("provider.test-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.test-provider.apiKey", "sk-test");
        ConfigService.set("provider.test-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096,\"supportsThinking\":true}]");
        llm.ProviderRegistry.refresh();
    }

    private void configureProvider() {
        configureProvider("test-provider");
    }

    private void configureProvider(String name) {
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        llm.ProviderRegistry.refresh();
    }

    /** Answers every chat completion with {@code status} and counts them. */
    private void startStatusServer(int status, AtomicInteger calls) throws Exception {
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            var bytes = "{\"error\":{\"message\":\"boom\"}}".getBytes();
            exchange.sendResponseHeaders(status, bytes.length);
            try (var os = exchange.getResponseBody()) { os.write(bytes); }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
    }

    private void configureAudioProvider() {
        ConfigService.set("provider.test-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.test-provider.apiKey", "sk-test");
        ConfigService.set("provider.test-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096,\"supportsAudio\":true}]");
        llm.ProviderRegistry.refresh();
    }

    /** First /chat/completions → 400 audio-format rejection; subsequent → 200 SSE success. Records bodies. */
    private void startAudioRejectThenSucceedServer(List<String> bodies, AtomicInteger calls) throws Exception {
        llmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes()));
            if (calls.incrementAndGet() == 1) {
                var err = "{\"error\":{\"message\":\"invalid audio format, only mp3/flac/m4a/wav/ogg are supported\"}}";
                var bytes = err.getBytes();
                exchange.sendResponseHeaders(400, bytes.length);
                try (var os = exchange.getResponseBody()) { os.write(bytes); }
            } else {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                var sse = """
                        data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"Recovered reply"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """;
                var bytes = sse.getBytes();
                exchange.sendResponseHeaders(200, bytes.length);
                try (var os = exchange.getResponseBody()) { os.write(bytes); }
            }
        });
        llmServer.start();
        port = llmServer.getAddress().getPort();
    }

    /** Persist a prior USER turn carrying a voice note (staged file + a known transcript). */
    private void seedAudioMessage(Agent agent, Conversation convo, String transcript) throws Exception {
        var uuid = UUID.randomUUID().toString();
        var dir = services.AgentService.acquireWorkspacePath(agent.name, "attachments/" + convo.id);
        Files.createDirectories(dir);
        Files.write(dir.resolve(uuid + ".mp3"), new byte[]{0, 1, 2, 3, 4, 5, 6, 7});
        var msg = new Message();
        msg.conversation = convo;
        msg.role = MessageRole.USER.value;
        msg.content = "(voice note)";
        msg.save();
        var att = new MessageAttachment();
        att.message = msg;
        att.uuid = uuid;
        att.kind = MessageAttachment.KIND_AUDIO;
        att.mimeType = "audio/mp3";
        att.originalFilename = "voice.mp3";
        att.storagePath = agent.name + "/attachments/" + convo.id + "/" + uuid + ".mp3";
        att.sizeBytes = 8;
        att.transcript = transcript;
        att.save();
    }
}
