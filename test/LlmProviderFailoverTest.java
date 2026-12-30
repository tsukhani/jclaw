import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ChatResponse;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.OllamaProvider;
import llm.OpenAiProvider;
import llm.ReportedWindows;
import llm.StreamAccumulator;
import llm.routing.SubscriptionUsage;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.QueueDispatcher;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import play.Play;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import utils.CircuitBreakers;
import utils.HttpFactories;
import utils.LlmErrorTemplates.Failure;
import utils.LlmErrorTemplates.Remedy;

import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * JCLAW-300: pin {@link LlmProvider#chatWithFailover} — the primary→
 * secondary fallback path the JCLAW-299 AgentRunner extraction carved
 * out as deferred work. The ticket described this as "streaming"; the
 * sync loop ({@link agents.ToolCallLoopRunner#callWithToolLoop}) calls its
 * streamed twin, {@code chatStreamedWithFailover}, and the streaming path got its own, narrower entry in
 * JCLAW-1182 — see {@code LlmStreamFailoverTest}. Tests target the
 * static utility directly so its three branches are exercised without
 * standing up the loop scaffolding.
 *
 * <p>Three branches in {@code chatWithFailover}:
 * <ol>
 *   <li>primary succeeds → return primary's response, no log emitted</li>
 *   <li>primary throws {@link LlmProvider.LlmException} + secondary
 *       non-null → log warn, return secondary's response</li>
 *   <li>primary throws {@code LlmException} + secondary null →
 *       rethrow (no failover available)</li>
 * </ol>
 *
 * <p>The fourth conceptual branch — "primary throws non-LlmException
 * propagates" — is not tested here because LlmProvider is a sealed
 * class with no test seam to force a non-LlmException out of the chat
 * path; the catch block is narrow ({@code catch (LlmException)}) so
 * the branch is structurally trivial.
 *
 * <p>LlmProvider is sealed to the four concrete providers (final
 * subclasses), so the stub pattern is "real OpenAiProvider pointed at
 * a MockWebServer" — same pattern
 * {@code ToolCallLoopRunnerStreamingTest} uses.
 *
 * <p>A streamed call's timeout rule is pinned in both engines ({@link Engine}) and on both wires ({@link Wire}): a stub
 * server that answers too slowly, and a transport bound around the call whose first reads from it time out at once
 * ({@link ReadTimeoutFixture#firstReadsTimingOutFrom}), stand in for a provider silent past the streaming tier's 180 s.
 */
class LlmProviderFailoverTest extends UnitTest {

    /** The {@code useNativeApi} keys {@link Wire#OLLAMA_NATIVE} set, which teardown deletes. */
    private static final List<String> NATIVE_API_KEYS = new CopyOnWriteArrayList<>();

    private static final String BACKOFF_PERCENT = "llm.retry.backoff-percent";

    private MockWebServer primaryServer;
    private MockWebServer secondaryServer;

    @AfterEach
    void teardown() {
        NATIVE_API_KEYS.forEach(ConfigService::delete);
        NATIVE_API_KEYS.clear();
        if (primaryServer != null) {
            primaryServer.close();
            primaryServer = null;
        }
        if (secondaryServer != null) {
            secondaryServer.close();
            secondaryServer = null;
        }
    }

    @Test
    void primarySucceedsReturnsPrimaryResponseAndDoesNotCallSecondary() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        primaryServer.enqueue(jsonResponse(200, completionBody("from-primary", "ok")));

        secondaryServer = new MockWebServer();
        secondaryServer.start();
        // No secondary response enqueued — if the code calls it the test fails
        // because MockWebServer returns a default 404 / connection error.

        var primary = openAiPointingAt(primaryServer, "primary");
        var secondary = openAiPointingAt(secondaryServer, "secondary");

        ChatResponse result = LlmProvider.chatWithFailover(
                primary, new LlmProvider.Fallback(secondary, "fallback-model"),
                "test-model", List.of(), List.of(), null, null, "web");

        assertEquals("from-primary", result.id(),
                "happy path must return the primary's response");
        assertEquals(1, primaryServer.getRequestCount(), "primary called exactly once");
        assertEquals(0, secondaryServer.getRequestCount(),
                "secondary must not be called when primary succeeds");
    }

    @Test
    void primaryThrowsLlmExceptionAndSecondarySucceedsReturnsSecondaryResponse() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        // 5xx triggers the retry inside executeWithRetry; after retries
        // exhaust, the call exits with an LlmException (RuntimeException
        // subclass) which is what chatWithFailover catches.
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic\"}"));
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic\"}"));
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic\"}"));
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic\"}"));

        secondaryServer = new MockWebServer();
        secondaryServer.start();
        secondaryServer.enqueue(jsonResponse(200, completionBody("from-secondary", "ok")));

        var primary = openAiPointingAt(primaryServer, "primary");
        var secondary = openAiPointingAt(secondaryServer, "secondary");

        ChatResponse result = LlmProvider.chatWithFailover(
                primary, new LlmProvider.Fallback(secondary, "fallback-model"),
                "test-model", List.of(), List.of(), null, null, "web");

        assertEquals("from-secondary", result.id(),
                "failover must return the secondary's response on LlmException");
        assertTrue(primaryServer.getRequestCount() >= 1,
                "primary contacted at least once before failover");
        assertEquals(1, secondaryServer.getRequestCount(),
                "secondary called exactly once on failover");
        // JCLAW-1190: the fallback is asked for its own model, not the primary's — the live
        // drill that motivated this sent a model id the fallback had never heard of.
        var sent = secondaryServer.takeRequest().getBody().utf8();
        assertTrue(sent.contains("\"model\":\"fallback-model\""), () -> "fallback request: " + sent);
    }

    @Test
    void aFallbackThatResolvesToThePrimaryIsNoFallback() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        IntStream.range(0, 4)
                .forEach(_ -> primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic\"}")));
        var primary = openAiPointingAt(primaryServer, "primary");
        // A conversation-level provider override can make the effective primary the agent's own
        // fallback provider; covering for itself would just fail the same way twice.
        var self = new LlmProvider.Fallback(openAiPointingAt(primaryServer, "primary"), "other-model");

        assertThrows(LlmProvider.LlmException.class, () -> LlmProvider.chatWithFailover(
                primary, self, "test-model", List.of(), List.of(), null, null, "web"));
        assertEquals(4, primaryServer.getRequestCount(), "one retry loop, no second pass on the same provider");
    }

    @Test
    void primaryThrowsLlmExceptionAndSecondaryIsNullRethrowsLlmException() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic and no secondary\"}"));
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic and no secondary\"}"));
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic and no secondary\"}"));
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic and no secondary\"}"));

        var primary = openAiPointingAt(primaryServer, "primary");

        assertThrows(LlmProvider.LlmException.class, () ->
                LlmProvider.chatWithFailover(
                        primary, null, "test-model", List.of(), List.of(), null, null, "web"),
                "chatWithFailover must rethrow LlmException when secondary is null");
        assertTrue(primaryServer.getRequestCount() >= 1, "primary contacted before rethrow");
    }

    @Test
    void aTimeoutOnThePrimaryFailsOverAtOnceInsteadOfRetrying() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        secondaryServer = new MockWebServer();
        secondaryServer.start();
        secondaryServer.enqueue(jsonResponse(200, completionBody("from-secondary", "ok")));
        var primaryName = "timeout-primary-" + System.nanoTime();
        var secondaryName = "timeout-secondary-" + System.nanoTime();
        var primary = openAiPointingAt(primaryServer, primaryName);
        var secondary = openAiPointingAt(secondaryServer, secondaryName);
        var attempts = new AtomicInteger();
        try {
            var result = HttpFactories.callWith(timingOut(primaryServer.getPort(), attempts),
                    () -> LlmProvider.chatWithFailover(primary, new LlmProvider.Fallback(secondary, "fallback-model"),
                            "test-model", List.of(), List.of(), null, null, "web"));

            assertEquals("from-secondary", result.id());
            assertEquals(1, attempts.get(), "a timeout is not retried on a provider a fallback covers");
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @Test
    void aTimeoutWithNoFallbackIsStillRetried() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        var primaryName = "timeout-alone-" + System.nanoTime();
        var primary = openAiPointingAt(primaryServer, primaryName);
        var attempts = new AtomicInteger();
        try {
            assertThrows(LlmProvider.LlmException.class, () -> HttpFactories.callWith(
                    timingOut(primaryServer.getPort(), attempts),
                    () -> LlmProvider.chatWithFailover(primary, null, "test-model", List.of(), List.of(), null, null, "web")));
            assertEquals(4, attempts.get(), "with nowhere to fail over to, the retries are the only recourse");
        } finally {
            forgetBreakers(primaryName);
        }
    }

    @Test
    void aStreamedCallAssemblesTheReplyWithItsToolCalls() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        primaryServer.enqueue(sseResponse(LlmReplyFixture.sse("""
                {"choices":[{"index":0,"message":{"role":"assistant","content":"",
                "tool_calls":[{"id":"t1","type":"function","function":{"name":"datetime","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}]}""")));
        var name = "streamed-" + System.nanoTime();
        try {
            var result = LlmProvider.chatStreamedWithFailover(openAiPointingAt(primaryServer, name), null,
                    "test-model", List.of(), List.of(), null, null, "web");

            var choice = result.choices().getFirst();
            assertEquals("tool_calls", choice.finishReason());
            assertNull(choice.message().content(), "a tool-call reply without text carries no content, as a sync one does");
            assertEquals("datetime", choice.message().toolCalls().getFirst().function().name());
        } finally {
            forgetBreakers(name);
        }
    }

    @Test
    void aStreamedCallRetriesAServerErrorAndThenAnswers() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        primaryServer.enqueue(jsonResponse(500, "{\"error\":\"primary synthetic\"}"));
        primaryServer.enqueue(sseResponse(LlmReplyFixture.sse(completionBody("second-try", "answered"))));
        var name = "streamed-retry-" + System.nanoTime();
        try {
            var result = LlmProvider.chatStreamedWithFailover(openAiPointingAt(primaryServer, name), null,
                    "test-model", List.of(), List.of(), null, null, "web");

            assertEquals("answered", result.choices().getFirst().message().content());
            assertEquals(2, primaryServer.getRequestCount());
        } finally {
            forgetBreakers(name);
        }
    }

    @Test
    void aBrokenStreamIsRetriedAndThenFailsOver() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        for (var i = 0; i < 4; i++) {
            primaryServer.enqueue(new MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/event-stream")
                    .body(": keepalive\n\n".repeat(2000))
                    .onResponseBody(new SocketEffect.CloseSocket())
                    .build());
        }
        secondaryServer = new MockWebServer();
        secondaryServer.start();
        secondaryServer.enqueue(sseResponse(LlmReplyFixture.sse(completionBody("from-secondary", "fallback answer"))));
        var primaryName = "streamed-broken-" + System.nanoTime();
        var secondaryName = "streamed-fallback-" + System.nanoTime();
        try {
            var result = LlmProvider.chatStreamedWithFailover(openAiPointingAt(primaryServer, primaryName),
                    new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model"),
                    "test-model", List.of(), List.of(), null, null, "web");

            assertEquals("fallback answer", result.choices().getFirst().message().content());
            assertEquals(4, primaryServer.getRequestCount(), "a broken stream is retried like a failed sync call");
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @Test
    void aStreamThatCarriedNoChoiceReadsAsNoResponse() throws Exception {
        primaryServer = new MockWebServer();
        primaryServer.start();
        primaryServer.enqueue(sseResponse(LlmReplyFixture.sse("{\"choices\":[]}")));
        var name = "streamed-empty-" + System.nanoTime();
        try {
            var result = LlmProvider.chatStreamedWithFailover(openAiPointingAt(primaryServer, name), null,
                    "test-model", List.of(), List.of(), null, null, "web");

            assertTrue(result.choices().isEmpty(), "the sync loop reports this as no response: " + result);
        } finally {
            forgetBreakers(name);
        }
    }

    @Test
    void aBoundTransportAnswersTheRequestAStreamedCallMakesOnItsOwnThread() {
        var name = "streamed-bound-" + System.nanoTime();
        var canned = new OkHttpClient.Builder().addInterceptor(chain -> new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("canned")
                .body(ResponseBody.create(LlmReplyFixture.sse(completionBody("canned", "From the bound transport.")),
                        MediaType.get("text/event-stream")))
                .build()).build();
        try {
            // A host that never resolves, so an attempt the binding missed fails rather than reaching anything.
            var provider = new OpenAiProvider(new ProviderConfig(name, "http://streamed-transport.invalid/v1", "sk-test",
                    List.of(new ModelInfo("test-model", "Test", 100000, 4096, false))));

            assertEquals("From the bound transport.", HttpFactories.callWith(canned,
                    () -> Engine.SYNC.ask(provider, null)));
        } finally {
            forgetBreakers(name);
        }
    }

    // === A streamed call's timeout rule, in both engines and on both wires ===

    @ParameterizedTest(name = "{displayName} [{0}, {1}]")
    @MethodSource("enginesOnEachWire")
    void aTimedOutAttemptFailsOverAtOnceWhenAFallbackCoversThePrimary(Engine engine, Wire wire) throws Exception {
        primaryServer = started(tooSlow(wire));
        secondaryServer = started(sseResponse(LlmReplyFixture.sse(completionBody("from-secondary", "From the fallback."))));
        var primaryName = "streamed-timeout-primary-" + System.nanoTime();
        var secondaryName = "streamed-timeout-secondary-" + System.nanoTime();
        var attempts = new AtomicInteger();
        try {
            var transport = ReadTimeoutFixture.firstReadsTimingOutFrom(1, attempts::incrementAndGet,
                    primaryServer.getPort());
            var answer = HttpFactories.callWith(transport,
                    () -> engine.ask(wire.pointingAt(primaryServer, primaryName),
                            new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model")));

            assertEquals("From the fallback.", answer);
            assertEquals(1, attempts.get(), "a timeout is not retried on a provider a fallback covers");
            assertPaths(List.of(wire.path), primaryServer);
            assertEquals(1, secondaryServer.getRequestCount());
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}, {1}]")
    @MethodSource("enginesOnEachWire")
    void aTimedOutAttemptWithNoFallbackIsRetriedAndTheFourthAttemptAnswers(Engine engine, Wire wire) throws Exception {
        primaryServer = started(tooSlow(wire), tooSlow(wire), tooSlow(wire),
                wire.answering("Answered on the fourth attempt.").build());
        var name = "streamed-timeout-alone-" + System.nanoTime();
        var attempts = new AtomicInteger();
        try {
            var transport = ReadTimeoutFixture.firstReadsTimingOutFrom(3, attempts::incrementAndGet,
                    primaryServer.getPort());
            var answer = HttpFactories.callWith(transport,
                    () -> engine.ask(wire.pointingAt(primaryServer, name), null));

            assertEquals("Answered on the fourth attempt.", answer);
            assertEquals(4, attempts.get(), "with nowhere to fail over to, a timeout is retried as a 5xx is");
            assertPaths(Collections.nCopies(4, wire.path), primaryServer);
        } finally {
            forgetBreakers(name);
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}, {1}]")
    @MethodSource("enginesOnEachWire")
    void aCallWhoseEveryAttemptTimesOutWithNoFallbackFailsAfterTheFourth(Engine engine, Wire wire) throws Exception {
        primaryServer = started(tooSlow(wire), tooSlow(wire), tooSlow(wire), tooSlow(wire),
                wire.answering("Never asked for.").build());
        var name = "streamed-timeout-exhausted-" + System.nanoTime();
        var attempts = new AtomicInteger();
        try {
            var transport = ReadTimeoutFixture.firstReadsTimingOutFrom(4, attempts::incrementAndGet,
                    primaryServer.getPort());
            var answer = HttpFactories.callWith(transport,
                    () -> engine.ask(wire.pointingAt(primaryServer, name), null));

            assertEquals("Transport: All retries exhausted for " + name, answer);
            assertEquals(4, attempts.get());
            assertPaths(Collections.nCopies(4, wire.path), primaryServer);
        } finally {
            forgetBreakers(name);
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}, {1}]")
    @MethodSource("enginesOnEachWire")
    void aTimedOutAttemptIsRetriedWhenTheFallbackIsThePrimaryItself(Engine engine, Wire wire) throws Exception {
        primaryServer = started(tooSlow(wire), tooSlow(wire), tooSlow(wire),
                wire.answering("Answered on the fourth attempt.").build());
        var name = "streamed-timeout-self-" + System.nanoTime();
        var attempts = new AtomicInteger();
        try {
            // A conversation-level provider override can make the agent's fallback the effective primary.
            var self = new LlmProvider.Fallback(wire.pointingAt(primaryServer, name), "other-model");
            var transport = ReadTimeoutFixture.firstReadsTimingOutFrom(3, attempts::incrementAndGet,
                    primaryServer.getPort());
            var answer = HttpFactories.callWith(transport,
                    () -> engine.ask(wire.pointingAt(primaryServer, name), self));

            assertEquals("Answered on the fourth attempt.", answer);
            assertEquals(4, attempts.get(), "a fallback that is the primary cannot take the call, so the retries stay");
            assertPaths(Collections.nCopies(4, wire.path), primaryServer);
        } finally {
            forgetBreakers(name);
        }
    }

    // === a fallback whose request is reshaped (JF-838) ===

    @Test
    void aFailoverSendsTheFallbackTheRequestItReshapesAndThePrimaryItsOwn() throws Exception {
        primaryServer = started(jsonResponse(400, "{\"error\":\"refused\"}"));
        secondaryServer = started(jsonResponse(200, completionBody("from-secondary", "ok")));
        var primaryName = "jf838-sync-primary-" + System.nanoTime();
        var secondaryName = "jf838-sync-secondary-" + System.nanoTime();
        try {
            var fallback = new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model")
                    .sending(messages -> List.of(ChatMessage.user("reshaped from " + messages.size())));

            var result = LlmProvider.chatWithFailover(openAiPointingAt(primaryServer, primaryName), fallback,
                    "test-model", List.of(ChatMessage.user("hi")), List.of(), null, null, "web");

            assertEquals("from-secondary", result.id());
            assertEquals(List.of("hi"), contents(primaryServer));
            assertEquals(List.of("reshaped from 1"), contents(secondaryServer));
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aStreamedFailoverSendsTheFallbackTheRequestItReshapes(Engine engine) throws Exception {
        primaryServer = started(jsonResponse(400, "{\"error\":\"refused\"}"));
        secondaryServer = started(sseResponse(LlmReplyFixture.sse(completionBody("from-secondary", "Reshaped."))));
        var primaryName = "jf838-streamed-primary-" + System.nanoTime();
        var secondaryName = "jf838-streamed-secondary-" + System.nanoTime();
        try {
            var fallback = new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model")
                    .sending(messages -> List.of(ChatMessage.user("reshaped from " + messages.size())));

            assertEquals("Reshaped.", engine.ask(openAiPointingAt(primaryServer, primaryName), fallback));
            assertEquals(List.of(), contents(primaryServer));
            assertEquals(List.of("reshaped from 0"), contents(secondaryServer));
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    // === a fallback sent a request of its own (JF-946) ===

    @Test
    void aFailoverSendsTheFallbackTheMessagesOutputLimitAndEffortBuiltForItAndThePrimaryItsOwn() throws Exception {
        primaryServer = started(jsonResponse(400, "{\"error\":\"refused\"}"));
        secondaryServer = started(jsonResponse(200, completionBody("from-secondary", "ok")));
        var primaryName = "jf946-sync-primary-" + System.nanoTime();
        var secondaryName = "jf946-sync-secondary-" + System.nanoTime();
        try {
            var builds = new AtomicInteger();
            var fallback = builtForTheFallback(secondaryServer, secondaryName, builds);

            var result = LlmProvider.chatWithFailover(openAiPointingAt(primaryServer, primaryName), fallback,
                    "test-model", List.of(ChatMessage.user("hi")), List.of(), 4096, "low", "web");

            assertEquals("from-secondary", result.id());
            assertEquals(1, builds.get());
            assertEquals("hi 4096 low", contentLimitAndEffort(primaryServer));
            assertEquals("built for it 2000 high", contentLimitAndEffort(secondaryServer));
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aStreamedFailoverSendsTheFallbackTheMessagesOutputLimitAndEffortBuiltForIt(Engine engine) throws Exception {
        primaryServer = started(jsonResponse(400, "{\"error\":\"refused\"}"));
        secondaryServer = started(sseResponse(LlmReplyFixture.sse(completionBody("from-secondary", "Built."))));
        var primaryName = "jf946-streamed-primary-" + System.nanoTime();
        var secondaryName = "jf946-streamed-secondary-" + System.nanoTime();
        try {
            var builds = new AtomicInteger();

            assertEquals("Built.", engine.ask(openAiPointingAt(primaryServer, primaryName),
                    builtForTheFallback(secondaryServer, secondaryName, builds)));
            assertEquals(1, builds.get());
            assertEquals("built for it 2000 high", contentLimitAndEffort(secondaryServer));
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aPrimaryThatAnswersBuildsNoRequestForTheFallback(Engine engine) throws Exception {
        primaryServer = started(sseResponse(LlmReplyFixture.sse(completionBody("from-primary", "Answered."))));
        secondaryServer = started();
        var primaryName = "jf946-answers-primary-" + System.nanoTime();
        var secondaryName = "jf946-answers-secondary-" + System.nanoTime();
        try {
            var builds = new AtomicInteger();

            assertEquals("Answered.", engine.ask(openAiPointingAt(primaryServer, primaryName),
                    builtForTheFallback(secondaryServer, secondaryName, builds)));
            assertEquals(0, builds.get());
            assertEquals(0, secondaryServer.getRequestCount());
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @Test
    void aSyncCallWhoseFallbacksOwnRequestCannotBeBuiltThrowsThePrimarysFailureAndTakesNoAdmission() throws Exception {
        primaryServer = started(jsonResponse(400, "{\"error\":\"refused\"}"));
        secondaryServer = started(jsonResponse(200, completionBody("from-secondary", "ok")));
        var primaryName = "jf946-unbuilt-sync-primary-" + System.nanoTime();
        var secondaryName = "jf946-unbuilt-sync-secondary-" + System.nanoTime();
        try {
            var fallback = unbuildable(secondaryServer, secondaryName);
            var thrown = new AtomicReference<LlmProvider.LlmException>();

            var events = EventLogger.captureForTest(() -> thrown.set(assertThrows(LlmProvider.LlmException.class,
                    () -> LlmProvider.chatWithFailover(openAiPointingAt(primaryServer, primaryName), fallback,
                            "test-model", List.of(ChatMessage.user("hi")), List.of(), null, null, "web"))));

            assertEquals("HTTP 400 from " + primaryName + ": {\"error\":\"refused\"}", thrown.get().getMessage());
            assertEquals(0, secondaryServer.getRequestCount());
            assertEquals(List.of("The request for " + secondaryName
                    + " / fallback-model could not be built, so it is not asked: no history"), events.stream()
                    .map(EventLogger.Captured::message).filter(m -> m.startsWith("The request for ")).toList());
            assertEquals(0, LlmResilience.breakerFor(secondaryName).stats().samples(),
                    "a fallback never asked is not counted against its breaker");
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aStreamedCallWhoseFallbacksOwnRequestCannotBeBuiltEndsInThePrimarysFailure(Engine engine) throws Exception {
        var refused = jsonResponse(400, "{\"error\":\"refused\"}");
        primaryServer = started(refused, refused);
        secondaryServer = started(sseResponse(LlmReplyFixture.sse(completionBody("from-secondary", "Built."))));
        var primaryName = "jf946-unbuilt-streamed-primary-" + System.nanoTime();
        var secondaryName = "jf946-unbuilt-streamed-secondary-" + System.nanoTime();
        try {
            var primary = openAiPointingAt(primaryServer, primaryName);
            var alone = engine.ask(primary, null);

            assertEquals(alone, engine.ask(primary, unbuildable(secondaryServer, secondaryName)));
            assertNotEquals("Built.", alone, "test precondition: the primary fails on its own");
            assertEquals(0, secondaryServer.getRequestCount());
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    /** A fallback sent one message, an output limit and an effort of its own, each build of them counted. */
    private static LlmProvider.Fallback builtForTheFallback(MockWebServer server, String name, AtomicInteger builds) {
        var model = new ModelInfo("fallback-model", "Fallback", 100000, 2000, true);
        var provider = new OpenAiProvider(new ProviderConfig(name, baseUrl(server), "sk-test", List.of(model)));
        return new LlmProvider.Fallback(provider, model.id()).building(() -> {
            builds.incrementAndGet();
            return new LlmProvider.Fallback.Request(List.of(ChatMessage.user("built for it")), 2000, "high");
        });
    }

    private static LlmProvider.Fallback unbuildable(MockWebServer server, String name) {
        return new LlmProvider.Fallback(openAiPointingAt(server, name), "fallback-model").building(() -> {
            throw new IllegalStateException("no history");
        });
    }

    /** The one request {@code server} took: its only message, its output limit and its reasoning effort. */
    private static String contentLimitAndEffort(MockWebServer server) throws InterruptedException {
        var body = JsonParser.parseString(server.takeRequest().getBody().utf8()).getAsJsonObject();
        assertEquals(1, body.getAsJsonArray("messages").size(), body::toString);
        return body.getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString() + " "
                + body.get("max_tokens") + " " + body.get("reasoning_effort").getAsString();
    }

    @Test
    void aSyncCallWhoseFallbackCannotBeSentItsRequestThrowsThePrimarysFailureAndAsksNoFallback() throws Exception {
        var refused = jsonResponse(400, "{\"error\":\"refused\"}");
        primaryServer = started(refused, refused);
        secondaryServer = started(jsonResponse(200, completionBody("from-secondary", "ok")));
        var primaryName = "jf838-unbuilt-sync-primary-" + System.nanoTime();
        var secondaryName = "jf838-unbuilt-sync-secondary-" + System.nanoTime();
        try {
            var primary = openAiPointingAt(primaryServer, primaryName);
            var alone = assertThrows(LlmProvider.LlmException.class, () -> LlmProvider.chatWithFailover(primary, null,
                    "test-model", List.of(ChatMessage.user("hi")), List.of(), null, null, "web"));
            var fallback = new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model")
                    .sending(_ -> {
                        throw new IllegalStateException("no captions");
                    });
            var failedOver = new AtomicBoolean();
            var thrown = new AtomicReference<LlmProvider.LlmException>();

            var events = EventLogger.captureForTest(() -> thrown.set(assertThrows(LlmProvider.LlmException.class,
                    () -> LlmProvider.chatWithFailover(primary, fallback, "test-model", List.of(ChatMessage.user("hi")),
                            List.of(), null, null, "web", () -> failedOver.set(true)))));

            assertEquals(alone.getClass(), thrown.get().getClass());
            assertEquals(alone.getMessage(), thrown.get().getMessage());
            assertFalse(failedOver.get(), "the caller is not told the fallback took the call");
            assertEquals(0, secondaryServer.getRequestCount());
            assertEquals(List.of(new EventLogger.Captured("WARN", "llm", null, null, "The request for " + secondaryName
                    + " / fallback-model could not be built, so it is not asked: no captions", null)),
                    events.stream().filter(e -> e.message().startsWith("The request for ")).toList());
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aStreamedCallWhoseFallbackCannotBeSentItsRequestEndsInThePrimarysFailure(Engine engine) throws Exception {
        var refused = jsonResponse(400, "{\"error\":\"refused\"}");
        primaryServer = started(refused, refused);
        secondaryServer = started(sseResponse(LlmReplyFixture.sse(completionBody("from-secondary", "Reshaped."))));
        var primaryName = "jf838-unbuilt-streamed-primary-" + System.nanoTime();
        var secondaryName = "jf838-unbuilt-streamed-secondary-" + System.nanoTime();
        try {
            var primary = openAiPointingAt(primaryServer, primaryName);
            var alone = engine.ask(primary, null);
            var fallback = new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model")
                    .sending(_ -> {
                        throw new IllegalStateException("no captions");
                    });

            assertEquals(alone, engine.ask(primary, fallback));
            assertNotEquals("Reshaped.", alone, "test precondition: the primary fails on its own");
            assertEquals(0, secondaryServer.getRequestCount());
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aFallbackThatFailsTooEndsTheCallInItsFailureWithThePrimarysKeptInIt(Engine engine) throws Exception {
        primaryServer = started(jsonResponse(400, """
                {"error":{"code":400,"message":"request (7000 tokens) exceeds the available context size \
                (6144 tokens), try increasing it","type":"exceed_context_size_error","n_prompt_tokens":7000,\
                "n_ctx":6144}}"""));
        secondaryServer = started(jsonResponse(400, "{\"error\":\"refused\"}"));
        var primaryName = "jf1271-primary-" + System.nanoTime();
        var secondaryName = "jf1271-secondary-" + System.nanoTime();
        try {
            var fallback = new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model");

            var thrown = engine.thrown(openAiPointingAt(primaryServer, primaryName), fallback);

            assertEquals(new Failure(Remedy.UNCLASSIFIED, secondaryName, "fallback-model", null, null),
                    ((LlmProvider.LlmException) thrown).failure());
            assertEquals(List.of(new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, primaryName, "test-model", null, 100_000,
                    6144, 7000)), Arrays.stream(thrown.getSuppressed())
                    .map(t -> ((LlmProvider.LlmException) t).failure()).toList(),
                    "the window the primary reported stays readable for a resend to it");
        } finally {
            forgetBreakers(primaryName, secondaryName);
            ReportedWindows.forget(primaryName);
        }
    }

    @Test
    void aFallbackWithNoRequestOfItsOwnIsSentThePrimarysItself() {
        var provider = new OpenAiProvider(new ProviderConfig("jf838-plain", "http://127.0.0.1:9", "sk-test", List.of()));
        var request = new LlmProvider.Fallback.Request(List.of(ChatMessage.user("hi")), 4096, "low");

        assertSame(request, new LlmProvider.Fallback(provider, "m").requestInPlaceOf(request));
    }

    @Test
    void aFallbacksModelIsTheEntryItsProviderListsForItAndNoneWhenItIsNotListed() {
        var seeing = new ModelInfo("seeing", "Seeing", 100000, 4096, false, true, false, false, true, -1, -1, -1, -1,
                null, false);
        var blind = new ModelInfo("blind", "Blind", 100000, 4096, false);
        var provider = new OpenAiProvider(new ProviderConfig("jf838-vision", "http://127.0.0.1:9", "sk-test",
                List.of(seeing, blind)));

        assertEquals(seeing, new LlmProvider.Fallback(provider, "seeing").model());
        assertEquals(blind, new LlmProvider.Fallback(provider, "blind").model());
        assertNull(new LlmProvider.Fallback(provider, "unlisted").model(), "an unlisted model is not assumed");
    }

    /** The streamed call each engine makes: a sync turn's, and a streamed turn's with no reader attached (JF-203). */
    enum Engine {
        SYNC {
            @Override
            String ask(LlmProvider primary, LlmProvider.@Nullable Fallback fallback) {
                try {
                    return String.valueOf(LlmProvider.chatStreamedWithFailover(primary, fallback, "test-model",
                            List.of(), List.of(), null, null, "web").choices().getFirst().message().content());
                } catch (LlmProvider.LlmException e) {
                    return failure(e);
                }
            }

            @Override
            @Nullable Exception thrown(LlmProvider primary, LlmProvider.@Nullable Fallback fallback) {
                try {
                    LlmProvider.chatStreamedWithFailover(primary, fallback, "test-model", List.of(), List.of(), null,
                            null, "web");
                    return null;
                } catch (LlmProvider.LlmException e) {
                    return e;
                }
            }
        },
        NO_READER {
            @Override
            String ask(LlmProvider primary, LlmProvider.@Nullable Fallback fallback) {
                var call = call(primary, fallback);
                var error = call.error();
                return error == null ? call.content() : failure(error);
            }

            @Override
            @Nullable Exception thrown(LlmProvider primary, LlmProvider.@Nullable Fallback fallback) {
                return call(primary, fallback).error();
            }

            private static StreamAccumulator call(LlmProvider primary,
                                                              LlmProvider.@Nullable Fallback fallback) {
                return LlmProvider.chatStreamAccumulateUnread(primary, fallback, "test-model", List.of(),
                        List.of(), _ -> { }, _ -> { }, null, null, "web", () -> false, new LlmProvider.CallStop(() -> false));
            }
        };

        /** The reply's text, or the call's failure as its class and message. */
        abstract String ask(LlmProvider primary, LlmProvider.@Nullable Fallback fallback);

        /** The call's failure, or null when it answered. */
        abstract @Nullable Exception thrown(LlmProvider primary, LlmProvider.@Nullable Fallback fallback);

        private static String failure(Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /**
     * The wire a primary's streamed call travels by: OpenAI-compatible SSE, or Ollama's native NDJSON
     * ({@link llm.OllamaNativeWire}), which gets its client from the same call through {@code ChatWire.stream}.
     */
    enum Wire {
        OPENAI_SSE("/chat/completions") {
            @Override
            LlmProvider pointingAt(MockWebServer server, String name) {
                return openAiPointingAt(server, name);
            }

            @Override
            MockResponse.Builder answering(String content) {
                return new MockResponse.Builder()
                        .code(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .body(LlmReplyFixture.sse(completionBody("streamed", content)));
            }
        },
        OLLAMA_NATIVE("/api/chat") {
            @Override
            LlmProvider pointingAt(MockWebServer server, String name) {
                var key = "provider." + name + OllamaProvider.USE_NATIVE_API_SUFFIX;
                NATIVE_API_KEYS.add(key);
                ConfigService.set(key, "true");
                return new OllamaProvider(new ProviderConfig(name, baseUrl(server) + "/v1", "ollama-key",
                        List.of(new ModelInfo("test-model", "Test", 100000, 4096, false))));
            }

            @Override
            MockResponse.Builder answering(String content) {
                return new MockResponse.Builder()
                        .code(200)
                        .addHeader("Content-Type", "application/x-ndjson")
                        .body("""
                                {"model":"test-model","message":{"role":"assistant","content":%s},"done":false}
                                {"model":"test-model","message":{"role":"assistant","content":""},"done":true,\
                                "done_reason":"stop","prompt_eval_count":1,"eval_count":1}
                                """.formatted(new JsonPrimitive(content)));
            }
        };

        /** The path each request on this wire is posted to. */
        final String path;

        Wire(String path) {
            this.path = path;
        }

        /** A provider named {@code name} whose calls go to {@code server} on this wire. */
        abstract LlmProvider pointingAt(MockWebServer server, String name);

        /** A reply carrying {@code content}, in this wire's stream format. */
        abstract MockResponse.Builder answering(String content);
    }

    static Stream<Arguments> enginesOnEachWire() {
        return Arrays.stream(Wire.values())
                .flatMap(wire -> Arrays.stream(Engine.values()).map(engine -> Arguments.of(engine, wire)));
    }

    // === A refusal that clears by waiting: a 429, or OpenRouter's in-flight 402 (JF-1752) ===

    @ParameterizedTest(name = "{displayName} [{0}, {1}]")
    @MethodSource("enginesOnEachWire")
    void aRefusalThatClearsByWaitingIsRetriedAfterTheWaitItsReplyAsksFor(Engine engine, Wire wire) throws Exception {
        for (var status : List.of(402, 429)) {
            var name = "asked-wait-%d-%d".formatted(status, System.nanoTime());
            try (var server = started(refusal(status, "0"), wire.answering("Answered after the wait.").build())) {
                assertEquals(List.of("Rate limited by %s, retry 1/3 after 0ms".formatted(name)),
                        withBackoffPercent(100, () -> eventsNaming(name, () -> assertEquals("Answered after the wait.",
                                engine.ask(wire.pointingAt(server, name), null)))));
                assertPaths(List.of(wire.path, wire.path), server);
            } finally {
                forgetBreakers(name);
            }
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}, {1}]")
    @MethodSource("enginesOnEachWire")
    void aRefusalThatAsksForNoWaitIsRetriedAfterTheFixedOne(Engine engine, Wire wire) throws Exception {
        for (var status : List.of(402, 429)) {
            var name = "fixed-wait-%d-%d".formatted(status, System.nanoTime());
            try (var server = started(refusal(status, null), wire.answering("Answered after the wait.").build())) {
                assertEquals(List.of("Rate limited by %s, retry 1/3 after 10ms".formatted(name)),
                        withBackoffPercent(1, () -> eventsNaming(name, () -> assertEquals("Answered after the wait.",
                                engine.ask(wire.pointingAt(server, name), null)))));
            } finally {
                forgetBreakers(name);
            }
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}, {1}]")
    @MethodSource("enginesOnEachWire")
    void anInFlight402OnEveryAttemptFailsAsBusyAndLeavesTheProviderAvailable(Engine engine, Wire wire) throws Exception {
        var name = "in-flight-exhausted-" + System.nanoTime();
        try (var server = started(refusal(402, "0"), refusal(402, "0"), refusal(402, "0"), refusal(402, "0"),
                wire.answering("Never asked for.").build())) {
            var thrown = assertInstanceOf(LlmProvider.LlmException.RateLimited.class,
                    engine.thrown(wire.pointingAt(server, name), null));

            assertEquals("All retries exhausted for " + name, thrown.getMessage());
            assertEquals(new Failure(Remedy.IN_FLIGHT_BUDGET, name, "test-model", 0L, 100000), thrown.failure());
            assertPaths(Collections.nCopies(4, wire.path), server);
            SubscriptionUsage.noteFailure(thrown);
            assertFalse(SubscriptionUsage.isMarkedUnavailable(name, "test-model"));
        } finally {
            forgetBreakers(name);
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}, {1}]")
    @MethodSource("enginesOnEachWire")
    void a402ThatNoWaitClearsIsNotRetriedAndMarksTheProviderUnavailable(Engine engine, Wire wire) throws Exception {
        for (var body : List.of(OpenRouterRefusals.OVER_THE_WHOLE_BUDGET, OpenRouterRefusals.OUT_OF_CREDIT,
                OpenRouterRefusals.KEY_LIMIT)) {
            var name = "out-of-credit-" + System.nanoTime();
            try (var server = started(jsonResponse(402, body), wire.answering("Never asked for.").build())) {
                var thrown = assertInstanceOf(LlmProvider.LlmException.ClientError.class,
                        engine.thrown(wire.pointingAt(server, name), null), body);

                assertEquals(new Failure(Remedy.QUOTA_EXHAUSTED, name, "test-model", null, 100000), thrown.failure());
                assertPaths(List.of(wire.path), server);
                SubscriptionUsage.noteFailure(thrown);
                assertTrue(SubscriptionUsage.isMarkedUnavailable(name, "test-model"), body);
            } finally {
                forgetBreakers(name);
                SubscriptionUsage.clearForTest(name);
            }
        }
    }

    @ParameterizedTest(name = "a Retry-After of {0} s")
    @CsvSource({"60, false", "61, true"})
    void anAskedWaitIsHeldToSixtySeconds(int asked, boolean clamped) throws Exception {
        var name = "asked-wait-clamp-" + System.nanoTime();
        primaryServer = started(refusal(429, String.valueOf(asked)));
        try {
            var wait = "Rate limited by %s, retry 1/3 after 60000ms".formatted(name);
            assertEquals(clamped ? List.of("Retry-After from %s clamped 61s → 60s".formatted(name), wait) : List.of(wait),
                    eventsUpToAStopInTheFirstWait(openAiPointingAt(primaryServer, name), null, name));
            assertEquals(1, primaryServer.getRequestCount(), "the stop also keeps the retry from starting");
        } finally {
            forgetBreakers(name);
        }
    }

    /** The fixed waits before a failover add up to 7 s: 1, 2 and 4. */
    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Engine.class)
    void anAskedWaitLongerThanTheFixedWaitsTogetherFailsOverAtOnce(Engine engine) throws Exception {
        for (var status : List.of(402, 429)) {
            var primaryName = "long-wait-primary-" + System.nanoTime();
            var secondaryName = "long-wait-secondary-" + System.nanoTime();
            try (var primary = started(refusal(status, "8"), Wire.OPENAI_SSE.answering("Never asked for.").build());
                 var secondary = started(Wire.OPENAI_SSE.answering("From the fallback.").build())) {
                var fallback = new LlmProvider.Fallback(openAiPointingAt(secondary, secondaryName), "fallback-model");

                assertEquals("From the fallback.", withBackoffPercent(100,
                        () -> engine.ask(openAiPointingAt(primary, primaryName), fallback)));
                assertEquals(1, primary.getRequestCount());
            } finally {
                forgetBreakers(primaryName, secondaryName);
            }
        }
    }

    @Test
    void anAskedWaitNoLongerThanTheFixedWaitsTogetherIsWaitedOutBeforeAFailover() throws Exception {
        var primaryName = "short-wait-primary-" + System.nanoTime();
        var secondaryName = "short-wait-secondary-" + System.nanoTime();
        primaryServer = started(refusal(429, "7"));
        secondaryServer = started(Wire.OPENAI_SSE.answering("Never asked for.").build());
        try {
            var fallback = new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model");

            assertEquals(List.of("Rate limited by %s, retry 1/3 after 7000ms".formatted(primaryName)),
                    withBackoffPercent(100, () -> eventsUpToAStopInTheFirstWait(
                            openAiPointingAt(primaryServer, primaryName), fallback, primaryName)));
            assertEquals(0, secondaryServer.getRequestCount());
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @Test
    void aSingleShotCallToldToWaitLongerThanTheFixedWaitsTogetherFailsOverAtOnce() throws Exception {
        var primaryName = "single-shot-primary-" + System.nanoTime();
        var secondaryName = "single-shot-secondary-" + System.nanoTime();
        primaryServer = started(refusal(402, "8"), jsonResponse(200, completionBody("primary", "Never asked for.")));
        secondaryServer = started(jsonResponse(200, completionBody("secondary", "From the fallback.")));
        try {
            var fallback = new LlmProvider.Fallback(openAiPointingAt(secondaryServer, secondaryName), "fallback-model");

            var answer = withBackoffPercent(100, () -> LlmProvider.chatWithFailover(
                    openAiPointingAt(primaryServer, primaryName), fallback, "test-model", List.of(), List.of(), null, null,
                    "web"));

            assertEquals("From the fallback.", answer.choices().getFirst().message().content());
            assertEquals(1, primaryServer.getRequestCount());
        } finally {
            forgetBreakers(primaryName, secondaryName);
        }
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void aStreamedCallsRefusalSaysTheWaitItsReplyAsksFor(Wire wire) throws Exception {
        var name = "streamed-asked-wait-" + System.nanoTime();
        primaryServer = started(refusal(402, "42"));
        try {
            // The web chat's first call, which is not retried.
            var call = wire.pointingAt(primaryServer, name).chatStreamAccumulate("test-model", List.of(), List.of(),
                    _ -> { }, _ -> { }, null, null, "web");
            call.awaitCompletion();

            var error = assertInstanceOf(LlmProvider.LlmException.RateLimited.class, call.error());
            assertEquals(new Failure(Remedy.IN_FLIGHT_BUDGET, name, "test-model", 42L, 100000), error.failure());
        } finally {
            forgetBreakers(name);
        }
    }

    // === Helpers ===

    /** OpenRouter's in-flight refusal for a 402, or a rate limit for a 429, asking for {@code retryAfter} when set. */
    private static MockResponse refusal(int status, @Nullable String retryAfter) {
        var reply = jsonResponse(status, status == 402 ? OpenRouterRefusals.IN_FLIGHT
                : "{\"error\":{\"code\":\"rate_limit_exceeded\"}}").newBuilder();
        if (retryAfter != null) reply.setHeader("Retry-After", retryAfter);
        return reply.build();
    }

    /** {@code body} under {@code percent} of the fixed waits, which {@code %test} sets to 0. */
    private static <T> T withBackoffPercent(int percent, Supplier<T> body) {
        var previous = Play.configuration.getProperty(BACKOFF_PERCENT);
        Play.configuration.setProperty(BACKOFF_PERCENT, String.valueOf(percent));
        try {
            return body.get();
        } finally {
            if (previous == null) Play.configuration.remove(BACKOFF_PERCENT);
            else Play.configuration.setProperty(BACKOFF_PERCENT, previous);
        }
    }

    private static List<String> eventsNaming(String provider, Runnable call) {
        var logged = new ArrayList<String>();
        EventLogger.captureMatchingForTest(e -> e.message().contains(provider), seen -> {
            call.run();
            seen.forEach(e -> logged.add(e.message()));
        });
        return logged;
    }

    /** What a call to {@code primary} logs until its first wait before a retry, which a stop then ends. */
    private static List<String> eventsUpToAStopInTheFirstWait(LlmProvider primary, LlmProvider.@Nullable Fallback fallback,
                                                              String name) {
        var logged = new ArrayList<String>();
        EventLogger.captureMatchingForTest(e -> e.message().contains(name), seen -> {
            var stop = new LlmProvider.CallStop(() -> false);
            var ended = new CountDownLatch(1);
            Thread.startVirtualThread(() -> {
                LlmProvider.chatStreamAccumulateUnread(primary, fallback, "test-model", List.of(), List.of(), _ -> { },
                        _ -> { }, null, null, "web", () -> false, stop);
                ended.countDown();
            });
            AwaitFixture.await().untilAsserted(() -> assertTrue(
                    seen.stream().anyMatch(e -> e.message().contains("retry 1/3")), seen.toString()));
            stop.stop();
            AwaitFixture.await().untilAsserted(() -> assertEquals(0, ended.getCount(), "the stop ends the wait"));
            seen.forEach(e -> logged.add(e.message()));
        });
        return logged;
    }

    private static OpenAiProvider openAiPointingAt(MockWebServer server, String name) {
        var config = new ProviderConfig(name, baseUrl(server), "sk-test",
                List.of(new ModelInfo("test-model", "Test", 100000, 4096, false)));
        return new OpenAiProvider(config);
    }

    private static String baseUrl(MockWebServer server) {
        var baseUrl = server.url("/").toString();
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    /** A transport whose calls to {@code port} time out at once, counting each attempt; other ports pass through. */
    private static OkHttpClient timingOut(int port, AtomicInteger attempts) {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            if (chain.request().url().port() != port) return chain.proceed(chain.request());
            attempts.incrementAndGet();
            throw new SocketTimeoutException("timeout");
        }).build();
    }

    /**
     * A reply on {@code wire} that sends nothing for 10 s, far longer than a read the fixture times out waits. An
     * attempt still waiting when it comes, as one on the tier's own timeout would be, reads "Too late." rather than
     * holding the test for 180 s.
     */
    private static MockResponse tooSlow(Wire wire) {
        return wire.answering("Too late.").headersDelay(10, TimeUnit.SECONDS).build();
    }

    /** A server giving a request the reply at its {@link ReadTimeoutFixture#ATTEMPT_HEADER}, or else the next one. */
    private static MockWebServer started(MockResponse... replies) throws Exception {
        var server = new MockWebServer();
        server.setDispatcher(new QueueDispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                var attempt = request.getHeaders().get(ReadTimeoutFixture.ATTEMPT_HEADER);
                return attempt == null ? super.dispatch(request) : replies[Integer.parseInt(attempt)];
            }
        });
        server.start();
        for (var reply : replies) server.enqueue(reply);
        return server;
    }

    /**
     * Asserts that {@code server} took exactly the requests {@code expected} lists, on those paths in order. It waits
     * for each: the server records a request on its own thread, which under load can reach a timed-out attempt only
     * after the client has given up on it and the call has returned.
     */
    private static void assertPaths(List<String> expected, MockWebServer server) throws InterruptedException {
        var paths = new ArrayList<String>();
        for (var i = 0; i < expected.size(); i++) {
            var request = server.takeRequest(5, TimeUnit.SECONDS);
            if (request == null) break;
            paths.add(request.getUrl().encodedPath());
        }
        assertEquals(expected, paths);
        assertEquals(expected.size(), server.getRequestCount(), "no request beyond the expected ones");
    }

    /** The text of each message in the one request {@code server} took. */
    private static List<String> contents(MockWebServer server) throws InterruptedException {
        var body = JsonParser.parseString(server.takeRequest().getBody().utf8()).getAsJsonObject();
        return body.getAsJsonArray("messages").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .map(m -> m.get("content").getAsString())
                .toList();
    }

    private static void forgetBreakers(String... providers) {
        for (var provider : providers) CircuitBreakers.remove(LlmResilience.breakerName(provider));
    }

    private static MockResponse sseResponse(String body) {
        return new MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(body)
                .build();
    }

    private static MockResponse jsonResponse(int code, String body) {
        return new MockResponse.Builder()
                .code(code)
                .addHeader("Content-Type", "application/json")
                .body(body)
                .build();
    }

    /**
     * Minimal valid OpenAI-format chat completion JSON. The {@code id} field
     * carries the marker tag the test asserts on; the rest is just enough
     * structure to deserialize into {@link ChatResponse} without NPE.
     */
    private static String completionBody(String idTag, String content) {
        return ("{"
                + "\"id\":\"" + idTag + "\","
                + "\"model\":\"test-model\","
                + "\"choices\":[{"
                + "\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":\"" + content + "\"},"
                + "\"finish_reason\":\"stop\""
                + "}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}"
                + "}");
    }
}
