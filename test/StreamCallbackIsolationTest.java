import channels.SlackStreamingSink;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import llm.OpenAiProvider;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import utils.CircuitBreakers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * JF-1270: a caller's token or reasoning callback that throws (Slack's streaming sink on an SDK error) cannot cut a
 * chunk's reasoning, tool calls or finish reason out of the saved reply, while a failure in JClaw's own handling of a
 * chunk ends the stream instead of being skipped as a malformed frame.
 */
class StreamCallbackIsolationTest extends UnitTest {

    private static void throwing(String unusedToken) {
        throw new IllegalStateException("the channel could not send");
    }

    private static void ignoring(String unusedToken) {
        // Stands in for a channel that takes each streamed token and sends nothing.
    }

    private final List<String> providerNames = new ArrayList<>();

    @AfterEach
    void forgetBreakers() {
        for (var name : providerNames) CircuitBreakers.remove(LlmResilience.breakerName(name));
    }

    @Test
    void aTokenCallbackThatThrowsLeavesTheChunksToolCallAndFinishReasonInTheReply() throws Exception {
        var acc = streamed(frame("{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                + "\"content\":\"Looking it up.\",\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}")
                + "data: [DONE]\n\n", StreamCallbackIsolationTest::throwing, StreamCallbackIsolationTest::ignoring);

        assertNull(acc.error(), () -> "stream failed: " + acc.error());
        assertEquals("Looking it up.", acc.content());
        assertEquals("tool_calls", acc.finishReason());
        assertEquals(1, acc.toolCalls().size());
        assertEquals("call_1", acc.toolCalls().getFirst().id());
        assertEquals("lookup", acc.toolCalls().getFirst().function().name());
    }

    @Test
    void aReasoningCallbackThatThrowsLeavesTheChunksContentAndFinishReasonInTheReply() throws Exception {
        var acc = streamed(frame("{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                + "\"reasoning_content\":\"Thinking.\"}}]}")
                + frame("{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\" Done.\","
                + "\"content\":\"Hi\"},\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n", StreamCallbackIsolationTest::ignoring, StreamCallbackIsolationTest::throwing);

        assertNull(acc.error(), () -> "stream failed: " + acc.error());
        assertEquals("Hi", acc.content());
        assertEquals("stop", acc.finishReason());
        assertEquals("Thinking. Done.", acc.reasoningText());
    }

    @Test
    void aFailureHandlingAParsedChunkEndsTheStreamWithThatFailure() throws Exception {
        var broken = new IllegalStateException("the chunk could not be handled");
        var errors = new CopyOnWriteArrayList<Exception>();
        var completed = new AtomicBoolean();
        var settled = new CountDownLatch(1);
        try (var server = sseServer(frame(contentChunk("Hi")) + frame(contentChunk(" there")) + "data: [DONE]\n\n")) {
            provider(server).chatStream("m", List.of(ChatMessage.user("hi")), null,
                    _ -> { throw broken; },
                    () -> { completed.set(true); settled.countDown(); },
                    e -> { errors.add(e); settled.countDown(); },
                    null, null, "web");
            assertTrue(settled.await(10, TimeUnit.SECONDS), "the stream settled");
        }

        assertEquals(List.of(broken), errors, "a failure of ours is not a malformed frame to skip");
        assertFalse(completed.get());
    }

    @Test
    void aChoiceCarryingOnlyItsFinishReasonIsReadNotFailedOrLost() throws Exception {
        var acc = streamed(frame(contentChunk("Hi"))
                + frame("{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"finish_reason\":\"stop\"}]}")
                + "data: [DONE]\n\n", StreamCallbackIsolationTest::ignoring, StreamCallbackIsolationTest::ignoring);

        assertNull(acc.error(), () -> "stream failed: " + acc.error());
        assertEquals("Hi", acc.content());
        assertEquals("stop", acc.finishReason());
    }

    @Test
    void aReaderThatKeepsFailingIsLoggedOnceForTheStream() {
        var name = "jf1270-" + UUID.randomUUID().toString().substring(0, 8);
        var captured = EventLogger.captureMatchingForTest(
                c -> "llm".equals(c.category()) && c.message().contains(name), _ -> {
                    try {
                        var acc = streamed(name, frame(contentChunk("One")) + frame(contentChunk(" two"))
                                + frame(contentChunk(" three")) + "data: [DONE]\n\n",
                                StreamCallbackIsolationTest::throwing, StreamCallbackIsolationTest::ignoring);
                        assertEquals("One two three", acc.content());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                });

        assertEquals(List.of("A reader of a stream from " + name + " failed, so what it shows may be incomplete; the "
                + "reply is kept whole: java.lang.IllegalStateException: the channel could not send"),
                captured.stream().map(EventLogger.Captured::message).toList());
    }

    /**
     * JF-1272: the reader a turn hands the stream also publishes each token to the turn's watchers, so a stream that
     * stopped calling it after one failure would silence an open chat tab, and a native Slack stream would close
     * without the rest of the reply.
     */
    @Test
    void aReaderThatFailsOnceIsStillHandedEveryLaterToken() throws Exception {
        var seen = new CopyOnWriteArrayList<String>();
        var failed = new AtomicBoolean();
        Consumer<String> recovers = token -> {
            if (failed.compareAndSet(false, true)) throw new IllegalStateException("the channel could not send");
            seen.add(token);
        };

        var acc = streamed(frame(contentChunk("One")) + frame(contentChunk(" two")) + frame(contentChunk(" three"))
                + "data: [DONE]\n\n", recovers, StreamCallbackIsolationTest::ignoring);

        assertEquals("One two three", acc.content());
        assertEquals(List.of(" two", " three"), seen);
    }

    /** JF-1272: a Slack draft whose post throws costs the model stream's thread one call, not one per token. */
    @Test
    void aSlackDraftWhosePostThrowsIsPostedOnceForTheWholeStream() throws Exception {
        var slack = new SlackStreamingSinkTest.FakeSlacker();
        slack.postFailure = new IllegalStateException("unreadable response");
        var sink = new SlackStreamingSink("C1", null, "U1", slack, 0L);

        var acc = streamed(frame(contentChunk("One")) + frame(contentChunk(" two")) + frame(contentChunk(" three"))
                + "data: [DONE]\n\n", sink::update, StreamCallbackIsolationTest::ignoring);

        assertEquals("One two three", acc.content());
        assertEquals(List.of("postMessage One"), slack.calls);
    }

    @Test
    void aUsageOnlyFrameWithoutChoicesKeepsItsUsageAndTheStreamCompletes() throws Exception {
        var acc = streamed(frame(contentChunk("Hi"))
                + frame("{\"id\":\"c1\",\"model\":\"m\",\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,"
                + "\"total_tokens\":15}}")
                + "data: [DONE]\n\n", StreamCallbackIsolationTest::ignoring, StreamCallbackIsolationTest::ignoring);

        assertNull(acc.error(), () -> "stream failed: " + acc.error());
        assertEquals("Hi", acc.content());
        assertEquals(12, acc.usage().promptTokens());
        assertEquals(3, acc.usage().completionTokens());
    }

    private static String contentChunk(String text) {
        return "{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\""
                + text + "\"}}]}";
    }

    private static String frame(String json) {
        return "data: " + json + "\n\n";
    }

    private LlmProvider.StreamAccumulator streamed(String sse, Consumer<String> onToken, Consumer<String> onReasoning)
            throws Exception {
        return streamed("jf1270-" + UUID.randomUUID().toString().substring(0, 8), sse, onToken, onReasoning);
    }

    /** One streamed call to a provider of its own, so no test shares a breaker with another. */
    private LlmProvider.StreamAccumulator streamed(String name, String sse, Consumer<String> onToken,
                                                  Consumer<String> onReasoning) throws Exception {
        try (var server = sseServer(sse)) {
            var acc = provider(name, server).chatStreamAccumulate("m", List.of(ChatMessage.user("hi")), null, onToken,
                    onReasoning, null, null, "web");
            assertTrue(acc.awaitCompletion(10_000), "the stream settled");
            return acc;
        }
    }

    private static MockWebServer sseServer(String sse) throws Exception {
        var server = new MockWebServer();
        server.start();
        server.enqueue(new MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(sse)
                .build());
        return server;
    }

    private OpenAiProvider provider(MockWebServer server) {
        return provider("jf1270-" + UUID.randomUUID().toString().substring(0, 8), server);
    }

    private OpenAiProvider provider(String name, MockWebServer server) {
        providerNames.add(name);
        return new OpenAiProvider(new ProviderConfig(name, server.url("/v1").toString(), "jf1270-key", List.of()));
    }
}
