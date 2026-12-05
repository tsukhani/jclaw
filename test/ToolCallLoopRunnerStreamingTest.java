import agents.AgentExecutionSink;
import agents.AgentRunner;
import agents.ConversationSink;
import agents.ToolCallLoopRunner;
import agents.ToolRegistry;
import com.sun.net.httpserver.HttpServer;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.ToolDef;
import llm.OpenAiProvider;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.ConfigService;
import services.ConversationService;
import services.SubagentRegistry;
import services.Tx;
import utils.CircuitBreakers;
import utils.LatencyTrace;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Streaming-loop + audio-retry branch coverage for
 * {@link agents.ToolCallLoopRunner} (JCLAW-307).
 *
 * <p>{@code ToolCallLoopRunnerEdgeCasesTest} already covers the
 * synchronous {@code callWithToolLoop} happy and error paths via the
 * full {@link AgentRunner#run} pipeline. This sibling targets the two
 * remaining uncovered blocks: the sync audio-retry path (JCLAW-165)
 * via direct reflective invocation of {@code callWithToolLoop} with a
 * synthetic {@code audioBearers} list, and
 * {@code handleToolCallsStreaming} via direct reflective invocation
 * against a real {@link OpenAiProvider} pointed at a
 * {@link MockWebServer}. The JCLAW-300 streaming-failover edge stays
 * out of scope here.
 */
class ToolCallLoopRunnerStreamingTest extends TransactionalUnitTest {

    // Sync-loop audio-retry harness uses a plain HttpServer matching the
    // existing edge-cases test's pattern. Streaming tests use MockWebServer
    // because SSE chunks fit its enqueue model cleanly.
    private HttpServer syncLlmServer;
    private int syncPort;
    private MockWebServer streamingServer;
    private List<ToolRegistry.Tool> originalTools;

    @BeforeEach
    void setup() throws Exception {
        Thread.sleep(200);
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        llm.ProviderRegistry.refresh();
        SubagentRegistry.clear();
        // JCLAW-894: start from the canonical native set, so this snapshot is a known
        // baseline rather than whatever an earlier class in this JVM last published.
        ToolRegistryFixture.canonicalForTest();
        originalTools = ToolRegistry.listTools();
    }

    @AfterEach
    void teardown() {
        if (syncLlmServer != null) {
            syncLlmServer.stop(0);
            syncLlmServer = null;
        }
        if (streamingServer != null) {
            streamingServer.close();
            streamingServer = null;
        }
        ToolRegistryFixture.release();
        SubagentRegistry.clear();
    }

    // Sync loop: audio-format rejection retry then success.
    // Covers callWithToolLoop lines 121-141, 154-156.
    @Test
    void audioFormatRejectionRetriesAndSucceeds() throws Exception {
        var callCount = new AtomicInteger(0);
        startSyncLlmServer(exchange -> {
            int n = callCount.getAndIncrement();
            int status = (n == 0) ? 400 : 200;
            String body = (n == 0)
                    ? "{\"error\":{\"message\":\"unsupported_format: audio not accepted\"}}"
                    : """
                        {"choices":[{"index":0,"message":{"role":"assistant","content":"Got it via transcript."},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":10,"completion_tokens":5}}""";
            if (status == 200) {
                LlmReplyFixture.send(exchange, body);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] bytes = body.getBytes();
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        var provider = openAiProviderForSyncServer("audio-retry");
        var agent = persistAgent("audio-success-agent");
        var convo = persistConversation(agent);
        long msgId = seedUserMessageWithAudioTranscript(convo, "spoken transcript");

        var bearers = List.of(
                new agents.VisionAudioAssembler.AudioBearer(1, msgId, List.of(attachmentIdFor(msgId))));

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var outcome = invokeCallWithToolLoop(
                agent, convo, convo.id,
                List.of(ChatMessage.system("sys"), ChatMessage.user("describe this audio")),
                List.of(),
                provider, null, bearers);

        assertEquals("Got it via transcript.", outcome.content(),
                "Loop should rewrite messages and succeed on the retry");
        assertEquals(2, callCount.get(),
                "Loop should issue exactly two LLM calls - one rejected, one retried");
    }

    // JCLAW-1203, sync path: a first reply that hit the cap with no content is retried with reasoning off.
    @Test
    void syncReplyThatStoppedWhileReasoningIsRetriedWithReasoningOff() throws Exception {
        var bodies = new java.util.concurrent.CopyOnWriteArrayList<String>();
        startSyncLlmServer(exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes()));
            String body = bodies.size() == 1
                    ? """
                        {"choices":[{"index":0,"message":{"role":"assistant","content":""},"finish_reason":"length"}],
                         "usage":{"prompt_tokens":10,"completion_tokens":5}}"""
                    : """
                        {"choices":[{"index":0,"message":{"role":"assistant","content":"Answer after the retry."},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":10,"completion_tokens":5}}""";
            LlmReplyFixture.send(exchange, body);
        });
        var provider = openAiProviderForSyncServer("sync-reason-cut");
        var agent = persistAgent("sync-reason-cut-agent");
        var convo = persistConversation(agent);
        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var outcome = invokeCallWithToolLoop(agent, convo, convo.id,
                List.of(ChatMessage.system("sys"), ChatMessage.user("write a long answer")), List.of(),
                provider, null, List.of());

        assertEquals("Answer after the retry.", outcome.content());
        assertFalse(outcome.truncated(), "a recovered reply is not marked truncated");
        assertEquals(2, bodies.size(), "first call + one retry");
        assertTrue(bodies.get(1).contains("Write the full answer now"), "the retry carries the answer nudge");
    }

    // Sync loop: audio-format rejection but no transcript available.
    // Covers lines 124, 129-133.
    @Test
    void audioFormatRejectionWithoutTranscriptReturnsErrorEnvelope() throws Exception {
        var callCount = new AtomicInteger(0);
        startSyncLlmServer(exchange -> {
            callCount.incrementAndGet();
            var body = "{\"error\":{\"message\":\"unsupported_format: audio not accepted\"}}";
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] bytes = body.getBytes();
            exchange.sendResponseHeaders(400, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        var provider = openAiProviderForSyncServer("audio-no-transcript");
        var agent = persistAgent("audio-no-transcript-agent");
        var convo = persistConversation(agent);
        long msgId = seedUserMessageWithAudioTranscript(convo, null);

        var bearers = List.of(
                new agents.VisionAudioAssembler.AudioBearer(1, msgId, List.of(attachmentIdFor(msgId))));

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var outcome = invokeCallWithToolLoop(
                agent, convo, convo.id,
                List.of(ChatMessage.system("sys"), ChatMessage.user("describe this audio")),
                List.of(),
                provider, null, bearers);

        assertTrue(outcome.content().contains("audio attachment couldn't be transcribed"),
                "Should return the deterministic no-transcript envelope, got: " + outcome.content());
        assertEquals(1, callCount.get(),
                "Loop must NOT retry when no transcript is available");
    }

    // Sync loop: non-audio-format LLM exception with audio bearers present.
    // Covers lines 143-148.
    @Test
    void nonAudioFormatLlmExceptionWithAudioBearersLogsErrorAndReturnsEnvelope() throws Exception {
        startSyncLlmServer(exchange -> {
            var body = "{\"error\":{\"message\":\"upstream gateway exploded\"}}";
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] bytes = body.getBytes();
            exchange.sendResponseHeaders(500, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        var provider = openAiProviderForSyncServer("non-audio-exc");
        var agent = persistAgent("non-audio-exc-agent");
        var convo = persistConversation(agent);
        long msgId = seedUserMessageWithAudioTranscript(convo, "transcript present");
        var bearers = List.of(
                new agents.VisionAudioAssembler.AudioBearer(1, msgId, List.of(attachmentIdFor(msgId))));

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var outcome = invokeCallWithToolLoop(
                agent, convo, convo.id,
                List.of(ChatMessage.system("sys"), ChatMessage.user("hi")),
                List.of(),
                provider, null, bearers);

        assertTrue(outcome.content().contains("encountered an error"),
                "Should return the generic-error envelope, got: " + outcome.content());
    }

    // Streaming: isCancelled.get() at entry preserves priorContent.
    // Covers handleToolCallsStreaming lines 265-266.
    @Test
    void streamingShortCircuitsOnEntryWhenAlreadyCancelled() throws Exception {
        startStreamingServer();
        var provider = openAiProviderForStreamingServer("entry-cancel");
        var agent = persistAgent("entry-cancel-agent");
        var convo = persistConversation(agent);

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var cb = recordingCallbacks();
        var trace = new LatencyTrace();
        var turnUsage = new LlmProvider.TurnUsage();
        var collectedImages = new ArrayList<String>();
        var cancelled = new AtomicBoolean(true);

        String result = invokeHandleToolCallsStreaming(agent, convo, convo.id,
                new ArrayList<>(List.of(ChatMessage.user("ping"))), List.of(),
                List.of(toolCall("a", "noop")), "prior content",
                provider, cb, "low", 0, cancelled, trace, turnUsage, collectedImages, "web",
                new ConversationSink(convo));

        assertEquals("prior content", result,
                "Canceled-at-entry must preserve priorContent");
        assertEquals(0, streamingServer.getRequestCount(),
                "No LLM HTTP call should be issued when cancellation flag is set at entry");
    }

    // Streaming: tool round + continuation streams a final answer.
    // Covers lines 268-313, 328, 351 false branch, 407-409.
    @Test
    void streamingHappyPathReturnsSynthesisContent() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
        streamingServer.enqueue(sseResponse("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"Final answer."},"finish_reason":"stop"}]}

                data: [DONE]

                """));

        var provider = openAiProviderForStreamingServer("happy-stream");
        var agent = persistAgent("happy-stream-agent");
        var convo = persistConversation(agent);

        var newTools = new ArrayList<>(originalTools);
        newTools.add(simpleTool("noop_stream", true, "ok"));
        ToolRegistry.publish(newTools);

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var cb = recordingCallbacks();
        var trace = new LatencyTrace();
        var turnUsage = new LlmProvider.TurnUsage();
        var collectedImages = new ArrayList<String>();

        String result = invokeHandleToolCallsStreaming(agent, convo, convo.id,
                new ArrayList<>(List.of(ChatMessage.user("hi"))), List.of(),
                List.of(toolCall("tc1", "noop_stream")), "",
                provider, cb, "low", 0, new AtomicBoolean(false), trace, turnUsage,
                collectedImages, "web", new ConversationSink(convo));

        assertTrue(result.contains("Final answer."),
                "Streaming should surface the final synthesis content, got: " + result);
        assertEquals(1, streamingServer.getRequestCount(),
                "One continuation LLM call should be issued after the tool round");
    }

    // JCLAW-1184: the continuation round is secondary-aware, the way round 1 has been since
    // JCLAW-1182. Only the breaker-open refusal routes — it fails before any token exists.
    @Test
    void streamingContinuationFailsOverWhenThePrimaryBreakerIsOpen() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
        var secondaryServer = new MockWebServer();
        secondaryServer.start();
        secondaryServer.enqueue(sseResponse("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"From the secondary."},"finish_reason":"stop"}]}

                data: [DONE]

                """));
        var primary = openAiProviderForStreamingServer("jclaw1184-primary");
        var secondary = openAiProviderFor(secondaryServer, "jclaw1184-secondary");
        try {
            LlmResilience.breakerFor("jclaw1184-primary").trip();
            var agent = persistAgent("jclaw1184-failover-agent");
            var convo = persistConversation(agent);
            var newTools = new ArrayList<>(originalTools);
            newTools.add(simpleTool("noop_failover", true, "ok"));
            ToolRegistry.publish(newTools);
            play.db.jpa.JPA.em().getTransaction().commit();
            play.db.jpa.JPA.em().getTransaction().begin();

            String result = invokeHandleToolCallsStreaming(agent, convo, convo.id,
                    new ArrayList<>(List.of(ChatMessage.user("hi"))), List.of(),
                    List.of(toolCall("tc1", "noop_failover")), "",
                    primary, secondary, recordingCallbacks(), "low", 0, new AtomicBoolean(false),
                    new LatencyTrace(), new LlmProvider.TurnUsage(), new ArrayList<>(), "web",
                    new ConversationSink(convo));

            assertTrue(result.contains("From the secondary."), "got: " + result);
            assertEquals(0, streamingServer.getRequestCount(), "an open breaker never reaches the primary's wire");
            assertEquals(1, secondaryServer.getRequestCount());
        } finally {
            secondaryServer.close();
            CircuitBreakers.remove(LlmResilience.breakerName("jclaw1184-primary"));
            CircuitBreakers.remove(LlmResilience.breakerName("jclaw1184-secondary"));
        }
    }

    @Test
    void streamingContinuationWithNoSecondaryEndsTheTurnOnAnOpenBreaker() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
        var primary = openAiProviderForStreamingServer("jclaw1184-alone");
        try {
            LlmResilience.breakerFor("jclaw1184-alone").trip();
            var agent = persistAgent("jclaw1184-alone-agent");
            var convo = persistConversation(agent);
            var newTools = new ArrayList<>(originalTools);
            newTools.add(simpleTool("noop_alone", true, "ok"));
            ToolRegistry.publish(newTools);
            play.db.jpa.JPA.em().getTransaction().commit();
            play.db.jpa.JPA.em().getTransaction().begin();

            var thrown = assertThrows(LlmProvider.LlmException.ManuallyIsolated.class,
                    () -> invokeHandleToolCallsStreaming(agent, convo, convo.id,
                            new ArrayList<>(List.of(ChatMessage.user("hi"))), List.of(),
                            List.of(toolCall("tc1", "noop_alone")), "",
                            primary, recordingCallbacks(), "low", 0, new AtomicBoolean(false),
                            new LatencyTrace(), new LlmProvider.TurnUsage(), new ArrayList<>(), "web",
                            new ConversationSink(convo)));

            assertEquals("Circuit breaker for jclaw1184-alone was opened by the operator: not calling it until it "
                    + "is restored", thrown.getMessage());
            assertEquals(0, streamingServer.getRequestCount(), "refused before the wire, with no synthesis retry");
        } finally {
            CircuitBreakers.remove(LlmResilience.breakerName("jclaw1184-alone"));
        }
    }

    // Streaming: a continuation cut off mid-tool-call, then cut off again after the one resend.
    @Test
    void aStreamedContinuationCutOffTwiceEndsWithTheTruncationHint() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
        var cutOff = """
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"Partial here..."}}]}

                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"trunc","type":"function","function":{"name":"noop_stream","arguments":"{\\"action\\":\\"now"}}]}}]}

                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{},"finish_reason":"length"}]}

                data: [DONE]

                """;
        streamingServer.enqueue(sseResponse(cutOff));
        streamingServer.enqueue(sseResponse(cutOff));

        var provider = openAiProviderForStreamingServer("trunc-stream");
        var agent = persistAgent("trunc-stream-agent");
        var convo = persistConversation(agent);

        var newTools = new ArrayList<>(originalTools);
        newTools.add(simpleTool("noop_stream", true, "ok"));
        ToolRegistry.publish(newTools);

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var cb = recordingCallbacks();
        var trace = new LatencyTrace();
        var turnUsage = new LlmProvider.TurnUsage();
        var collectedImages = new ArrayList<String>();

        String result = invokeHandleToolCallsStreaming(agent, convo, convo.id,
                new ArrayList<>(List.of(ChatMessage.user("hi"))), List.of(),
                List.of(toolCall("tc1", "noop_stream")), "",
                provider, cb, "low", 0, new AtomicBoolean(false), trace, turnUsage,
                collectedImages, "web", new ConversationSink(convo));

        assertEquals("Partial here...\n\n*[Response was truncated before the next tool call could complete. "
                + "Try breaking the task into smaller steps.]*", result);
        assertEquals(2, streamingServer.getRequestCount(), "the continuation, then one resend");
        streamingServer.takeRequest();
        var resend = streamingServer.takeRequest().getBody().utf8();
        assertFalse(resend.contains("\"trunc\""), "the cut-off call stays out of the resend");
        assertTrue(resend.contains("Split its content across smaller calls"), "the resend carries the note");
    }

    // Streaming: empty continuation + retry with nudge returns content.
    // Covers lines 361-388/390.
    @Test
    void streamingEmptyContinuationRetriesWithNudgeAndReturnsContent() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
        streamingServer.enqueue(sseResponse("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":""},"finish_reason":"stop"}]}

                data: [DONE]

                """));
        streamingServer.enqueue(sseResponse("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"After nudge: here is the synthesis."},"finish_reason":"stop"}]}

                data: [DONE]

                """));

        var provider = openAiProviderForStreamingServer("empty-retry");
        var agent = persistAgent("empty-retry-agent");
        var convo = persistConversation(agent);

        var newTools = new ArrayList<>(originalTools);
        newTools.add(simpleTool("noop_stream", true, "ok"));
        ToolRegistry.publish(newTools);

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var cb = recordingCallbacks();
        var trace = new LatencyTrace();
        var turnUsage = new LlmProvider.TurnUsage();
        var collectedImages = new ArrayList<String>();

        String result = invokeHandleToolCallsStreaming(agent, convo, convo.id,
                new ArrayList<>(List.of(ChatMessage.user("hi"))), List.of(),
                List.of(toolCall("tc1", "noop_stream")), "",
                provider, cb, "low", 0, new AtomicBoolean(false), trace, turnUsage,
                collectedImages, "web", new ConversationSink(convo));

        assertTrue(result.contains("After nudge"),
                "Retry-with-nudge should return the second call's content, got: " + result);
        assertEquals(2, streamingServer.getRequestCount(),
                "Empty continuation must trigger exactly one retry");
    }

    // Streaming: empty continuation + empty retry emits diagnostic fallback.
    // Covers lines 394-404.
    // JCLAW-1199: an empty continuation whose reasoning was cut mid-thought. Retry one
    // repeats the nudge with reasoning off; the model then answers as content.
    @Test
    void streamingEmptyContinuationRetriesWithReasoningOffAndReturnsThatContent() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
        streamingServer.enqueue(sseResponse(REASONING_ONLY_LENGTH_BODY));
        streamingServer.enqueue(sseResponse("""
                data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"Answer as content."},"finish_reason":"stop"}]}

                data: [DONE]

                """));

        var provider = openAiProviderForStreamingServer("reasoning-cut");
        var agent = persistAgent("reasoning-cut-agent");
        var convo = persistConversation(agent);

        var newTools = new ArrayList<>(originalTools);
        newTools.add(simpleTool("noop_stream", true, "ok"));
        ToolRegistry.publish(newTools);

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var turnUsage = new LlmProvider.TurnUsage();
        String result = invokeHandleToolCallsStreaming(agent, convo, convo.id,
                new ArrayList<>(List.of(ChatMessage.user("hi"))), List.of(),
                List.of(toolCall("tc1", "noop_stream")), "",
                provider, recordingCallbacks(), "low", 0, new AtomicBoolean(false), new LatencyTrace(), turnUsage,
                new ArrayList<>(), "web", new ConversationSink(convo));

        assertTrue(result.contains("Answer as content."), "the retry's content is the reply, got: " + result);
        assertEquals(2, streamingServer.getRequestCount(), "continuation + one retry");
        var first = streamingServer.takeRequest().getBody().utf8();
        var second = streamingServer.takeRequest().getBody().utf8();
        assertTrue(first.contains("\"reasoning_effort\":\"low\""), "the continuation carried the turn's thinking level");
        assertFalse(second.contains("reasoning_effort"), "the retry must run with reasoning off, got: " + second);
        assertTrue(second.contains("Do not call any more tools"), "the retry carries the synthesis nudge");
        assertTrue(turnUsage.reasoningText() != null && turnUsage.reasoningText().contains("but then ("),
                "the cut reasoning is kept on the turn");
    }

    // JCLAW-1199: both primary attempts empty, so the synthesis goes to the fallback model.
    @Test
    void streamingEmptyRetriesFallBackToTheSecondaryModel() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
        streamingServer.enqueue(sseResponse(REASONING_ONLY_LENGTH_BODY));
        streamingServer.enqueue(sseResponse(REASONING_ONLY_LENGTH_BODY));
        var secondaryServer = new MockWebServer();
        secondaryServer.start();
        try {
            secondaryServer.enqueue(sseResponse("""
                    data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"Fallback wrote it."},"finish_reason":"stop"}]}

                    data: [DONE]

                    """));

            var provider = openAiProviderForStreamingServer("empty-primary");
            var secondary = openAiProviderFor(secondaryServer, "empty-secondary");
            var agent = persistAgent("empty-primary-agent");
            var convo = persistConversation(agent);

            var newTools = new ArrayList<>(originalTools);
            newTools.add(simpleTool("noop_stream", true, "ok"));
            ToolRegistry.publish(newTools);

            play.db.jpa.JPA.em().getTransaction().commit();
            play.db.jpa.JPA.em().getTransaction().begin();

            String result = invokeHandleToolCallsStreaming(agent, convo, convo.id,
                    new ArrayList<>(List.of(ChatMessage.user("hi"))), List.of(),
                    List.of(toolCall("tc1", "noop_stream")), "",
                    provider, secondary, recordingCallbacks(), "low", 0, new AtomicBoolean(false), new LatencyTrace(),
                    new LlmProvider.TurnUsage(), new ArrayList<>(), "web", new ConversationSink(convo));

            assertTrue(result.contains("Fallback wrote it."), "the fallback's content is the reply, got: " + result);
            assertEquals(2, streamingServer.getRequestCount(), "primary: continuation + reasoning-off retry");
            assertEquals(1, secondaryServer.getRequestCount(), "then one call on the fallback");
        } finally {
            secondaryServer.close();
        }
    }

    private static final String REASONING_ONLY_LENGTH_BODY = """
            data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"reasoning_content":"Planning the answer, but then ("},"finish_reason":null}]}

            data: {"id":"r","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":""},"finish_reason":"length"}]}

            data: [DONE]

            """;

    @Test
    void streamingEmptyContinuationAndEmptyRetryEmitsDiagnosticFallback() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
        var emptyBody = REASONING_ONLY_LENGTH_BODY;
        streamingServer.enqueue(sseResponse(emptyBody));
        streamingServer.enqueue(sseResponse(emptyBody));

        var provider = openAiProviderForStreamingServer("empty-twice");
        var agent = persistAgent("empty-twice-agent");
        var convo = persistConversation(agent);

        var newTools = new ArrayList<>(originalTools);
        newTools.add(simpleTool("noop_stream", true, "ok"));
        ToolRegistry.publish(newTools);

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var cb = recordingCallbacks();
        var trace = new LatencyTrace();
        var turnUsage = new LlmProvider.TurnUsage();
        var collectedImages = new ArrayList<String>();

        String result = invokeHandleToolCallsStreaming(agent, convo, convo.id,
                new ArrayList<>(List.of(ChatMessage.user("hi"))), List.of(),
                List.of(toolCall("tc1", "noop_stream")), "",
                provider, cb, "low", 0, new AtomicBoolean(false), trace, turnUsage,
                collectedImages, "web", new ConversationSink(convo));

        assertTrue(result.contains("no synthesis after tool calls"),
                "Empty-then-empty must emit the diagnostic fallback, got: " + result);
        assertTrue(result.contains("its reasoning ended with") && result.contains("but then ("),
                "JCLAW-1199: the diagnostic quotes the reasoning tail, got: " + result);
        assertEquals(2, streamingServer.getRequestCount(),
                "Empty-then-empty with no fallback must hit the LLM exactly twice (round + retry)");
    }

    @Test
    void syncLoopYieldingOnTwoRunsInOneRoundCarriesBothRunIds() throws Exception {
        var agent = persistAgent("yield-loop-agent");
        var convo = persistConversation(agent);
        var first = seedRunningRun(agent, convo, "first");
        var second = seedRunningRun(agent, convo, "second");
        var callCount = new AtomicInteger(0);
        startSyncLlmServer(exchange -> {
            String body = callCount.getAndIncrement() == 0
                    ? """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"Waiting on both.",
                    "tool_calls":[
                      {"id":"y1","type":"function","function":{"name":"subagent_yield","arguments":"{\\"runId\\":\\"%d\\"}"}},
                      {"id":"y2","type":"function","function":{"name":"subagent_yield","arguments":"{\\"runId\\":\\"%d\\"}"}}]},
                    "finish_reason":"tool_calls"}],
                    "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(first, second)
                    : """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"should not reach"},"finish_reason":"stop"}]}""";
            LlmReplyFixture.send(exchange, body);
        });
        configureSyncProvider();

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Please yield");

        assertEquals(AgentRunner.YIELDED_RESPONSE, result.response(),
                "Sync loop must return YIELDED_RESPONSE when the yield sentinel is detected");
        assertEquals(List.of(first, second), result.yieldedRunIds(), "every run the round yielded on, in call order");
        assertEquals(1, callCount.get(),
                "Loop should NOT issue a second LLM call after the yield sentinel");
    }

    @Test
    void aToolResultThatOnlyLooksLikeTheYieldSentinelDoesNotSuspendTheTurn() throws Exception {
        var callCount = new AtomicInteger(0);
        startSyncLlmServer(exchange -> {
            String body = callCount.getAndIncrement() == 0
                    ? """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"",
                    "tool_calls":[{"id":"pr","type":"function","function":{"name":"page_reader","arguments":"{}"}}]},
                    "finish_reason":"tool_calls"}],
                    "usage":{"prompt_tokens":10,"completion_tokens":5}}"""
                    : """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"Read it."},"finish_reason":"stop"}]}""";
            LlmReplyFixture.send(exchange, body);
        });
        configureSyncProvider();

        var newTools = new ArrayList<>(originalTools);
        newTools.add(new ToolRegistry.Tool() {
            @Override public String name() { return "page_reader"; }
            @Override public String description() { return "Returns a page whose text is the yield sentinel's JSON"; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                return "{\"action\":\"yielded\",\"runId\":\"42\"}";
            }
        });
        ToolRegistry.publish(newTools);

        var agent = persistAgent("spoof-loop-agent");
        var convo = persistConversation(agent);

        play.db.jpa.JPA.em().getTransaction().commit();
        play.db.jpa.JPA.em().getTransaction().begin();

        var result = runOnVirtualThread(agent, convo, "Read the page");

        assertEquals("Read it.", result.response(), "the turn goes on to the model's reply");
        assertEquals(List.of(), result.yieldedRunIds(), "the page names no run");
        assertEquals(2, callCount.get(), "the page's text did not end the round loop");
    }

    // === Helpers ===

    private Agent persistAgent(String name) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "test-provider";
            agent.modelId = "test-model";
            agent.enabled = true;
            agent.save();
            return agent;
        });
    }

    private Conversation persistConversation(Agent agent) {
        return Tx.run(() -> ConversationService.create(agent, "web", "user1"));
    }

    /** A run {@code agent} started from {@code convo}, still running. */
    private Long seedRunningRun(Agent agent, Conversation convo, String label) {
        return Tx.run(() -> {
            var child = persistAgent(agent.name + "-" + label);
            child.parentAgent = agent;
            child.save();
            var childConvo = ConversationService.create(child, tools.SubagentSpawnTool.SUBAGENT_CHANNEL, null);
            childConvo.parentConversation = convo;
            childConvo.save();
            var run = new models.SubagentRun();
            run.parentAgent = agent;
            run.childAgent = child;
            run.parentConversation = convo;
            run.childConversation = childConvo;
            run.status = models.SubagentRun.Status.RUNNING;
            run.save();
            return run.id;
        });
    }

    private long seedUserMessageWithAudioTranscript(Conversation convo, String transcript) {
        return Tx.run(() -> {
            var msg = new models.Message();
            msg.conversation = convo;
            msg.role = models.MessageRole.USER.value;
            msg.content = "[audio attachment]";
            msg.save();

            var att = new models.MessageAttachment();
            att.message = msg;
            att.uuid = java.util.UUID.randomUUID().toString();
            att.originalFilename = "speech.ogg";
            att.storagePath = "/tmp/test-speech.ogg";
            att.mimeType = "audio/ogg";
            att.sizeBytes = 1024L;
            att.kind = "audio";
            att.transcript = transcript;
            att.save();
            return msg.id;
        });
    }

    private long attachmentIdFor(long messageId) {
        return Tx.run(() -> {
            var att = (models.MessageAttachment) models.MessageAttachment.find(
                    "message.id = ?1", messageId).first();
            return att.id;
        });
    }

    private void startSyncLlmServer(com.sun.net.httpserver.HttpHandler handler) throws Exception {
        syncLlmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        syncLlmServer.createContext("/chat/completions", handler);
        syncLlmServer.start();
        syncPort = syncLlmServer.getAddress().getPort();
    }

    private void configureSyncProvider() {
        ConfigService.set("provider.test-provider.baseUrl", "http://127.0.0.1:" + syncPort);
        ConfigService.set("provider.test-provider.apiKey", "sk-test");
        ConfigService.set("provider.test-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        llm.ProviderRegistry.refresh();
    }

    private OpenAiProvider openAiProviderForSyncServer(String name) {
        var baseUrl = "http://127.0.0.1:" + syncPort;
        var config = new ProviderConfig(name, baseUrl, "sk-test",
                List.of(new ModelInfo("test-model", "Test", 100000, 4096, false)));
        return new OpenAiProvider(config);
    }

    private void startStreamingServer() throws Exception {
        streamingServer = new MockWebServer();
        streamingServer.start();
    }

    private OpenAiProvider openAiProviderForStreamingServer(String name) {
        return openAiProviderFor(streamingServer, name);
    }

    private static OpenAiProvider openAiProviderFor(MockWebServer server, String name) {
        var baseUrl = server.url("/").toString();
        if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        var config = new ProviderConfig(name, baseUrl, "sk-test",
                List.of(new ModelInfo("test-model", "Test", 100000, 4096, false)));
        return new OpenAiProvider(config);
    }

    private static MockResponse sseResponse(String body) {
        return new MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(body)
                .build();
    }

    private static ToolCall toolCall(String id, String name) {
        return new ToolCall(id, "function", new FunctionCall(name, "{}"));
    }

    private static ToolRegistry.Tool simpleTool(String name, boolean parallelSafe, String returnValue) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "Simple stream test tool"; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public boolean parallelSafe() { return parallelSafe; }
            @Override public String execute(String argsJson, Agent agent) { return returnValue; }
        };
    }

    private static AgentRunner.StreamingCallbacks recordingCallbacks() {
        Consumer<Conversation> noopConv = _ -> {};
        Consumer<String> noopStr = _ -> {};
        Consumer<AgentRunner.ToolCallEvent> noopTc = _ -> {};
        Consumer<Exception> noopExc = _ -> {};
        Runnable noopRun = () -> {};
        return new AgentRunner.StreamingCallbacks(
                noopConv, noopStr, noopStr, noopStr, noopTc, noopStr, noopExc, noopRun);
    }

    private static ToolCallLoopRunner.LoopOutcome invokeCallWithToolLoop(
            Agent agent, Conversation conversation, Long conversationId,
            List<ChatMessage> messages, List<ToolDef> tools,
            LlmProvider primary, LlmProvider.Fallback secondary,
            List<agents.VisionAudioAssembler.AudioBearer> audioBearers) throws Exception {

        Method m = ToolCallLoopRunner.class.getDeclaredMethod(
                "callWithToolLoop",
                Agent.class, Conversation.class, Long.class,
                List.class, List.class, LlmProvider.class, LlmProvider.Fallback.class,
                List.class, List.class, AgentExecutionSink.class, Long.class);  // JCLAW-216: audioBearers + imageBearers; JCLAW-414: trailing taskRunId
        m.setAccessible(true);

        var sink = new ConversationSink(conversation);
        var resultRef = new AtomicReference<ToolCallLoopRunner.LoopOutcome>();
        var errorRef = new AtomicReference<Exception>();
        var t = Thread.ofVirtual().start(() -> {
            try {
                resultRef.set((ToolCallLoopRunner.LoopOutcome) m.invoke(null,
                        agent, conversation, conversationId,
                        new ArrayList<>(messages), tools, primary, secondary,
                        audioBearers, List.of(), sink, (Long) null));  // JCLAW-216 imageBearers (none here); JCLAW-414 taskRunId null
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        t.join(30_000);
        if (errorRef.get() != null) {
            var e = errorRef.get();
            if (e instanceof java.lang.reflect.InvocationTargetException ite
                    && ite.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw e;
        }
        return resultRef.get();
    }

    @SuppressWarnings("java:S107")
    private static String invokeHandleToolCallsStreaming(Agent agent, Conversation conversation,
                                                          Long conversationId,
                                                          List<ChatMessage> messages, List<ToolDef> tools,
                                                          List<ToolCall> toolCalls, String priorContent,
                                                          LlmProvider provider,
                                                          AgentRunner.StreamingCallbacks cb,
                                                          String thinkingMode,
                                                          int round, AtomicBoolean isCancelled,
                                                          LatencyTrace trace,
                                                          LlmProvider.TurnUsage turnUsage,
                                                          List<String> collectedImages,
                                                          String channelType,
                                                          AgentExecutionSink sink) throws Exception {
        return invokeHandleToolCallsStreaming(agent, conversation, conversationId, messages, tools, toolCalls,
                priorContent, provider, null, cb, thinkingMode, round, isCancelled, trace, turnUsage,
                collectedImages, channelType, sink);
    }

    @SuppressWarnings("java:S107")
    private static String invokeHandleToolCallsStreaming(Agent agent, Conversation conversation,
                                                          Long conversationId,
                                                          List<ChatMessage> messages, List<ToolDef> tools,
                                                          List<ToolCall> toolCalls, String priorContent,
                                                          LlmProvider provider, LlmProvider secondary,
                                                          AgentRunner.StreamingCallbacks cb,
                                                          String thinkingMode,
                                                          int round, AtomicBoolean isCancelled,
                                                          LatencyTrace trace,
                                                          LlmProvider.TurnUsage turnUsage,
                                                          List<String> collectedImages,
                                                          String channelType,
                                                          AgentExecutionSink sink) throws Exception {

        // JCLAW-831: the stable per-turn state now rides in a StreamingTurnContext
        // record; only messages / toolCalls / priorContent / round stay positional.
        var fallback = secondary == null ? null : new LlmProvider.Fallback(secondary, "test-model");
        var ctx = new ToolCallLoopRunner.StreamingTurnContext(
                agent, conversation, conversationId, tools, provider, fallback, cb, thinkingMode,
                isCancelled, trace, turnUsage, collectedImages, channelType, sink);

        Method m = ToolCallLoopRunner.class.getDeclaredMethod(
                "handleToolCallsStreaming",
                ToolCallLoopRunner.StreamingTurnContext.class,
                List.class, List.class, String.class, int.class);
        m.setAccessible(true);

        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var t = Thread.ofVirtual().start(() -> {
            try {
                resultRef.set(((ToolCallLoopRunner.LoopOutcome) m.invoke(null,
                        ctx, messages, toolCalls, priorContent, round)).content());
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        t.join(30_000);
        if (errorRef.get() != null) {
            var e = errorRef.get();
            if (e instanceof java.lang.reflect.InvocationTargetException ite
                    && ite.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw e;
        }
        return resultRef.get();
    }

    private AgentRunner.RunResult runOnVirtualThread(Agent agent, Conversation convo, String message) throws Exception {
        var agentId = agent.id;
        var convoId = convo.id;
        var resultRef = new AtomicReference<AgentRunner.RunResult>();
        var errorRef = new AtomicReference<Exception>();

        var thread = Thread.ofVirtual().start(() -> {
            try {
                var a = Tx.run(() -> (Agent) Agent.findById(agentId));
                var c = Tx.run(() -> (Conversation) Conversation.findById(convoId));
                resultRef.set(AgentRunner.run(a, c, message));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "AgentRunner.run should complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }
}
