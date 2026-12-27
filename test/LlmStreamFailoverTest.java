import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmProvider;
import llm.LlmProvider.LlmException;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import llm.OpenAiProvider;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import utils.CircuitBreaker;
import utils.CircuitBreakers;

import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * JCLAW-1182: the fourth link of the streaming chain — an open breaker on the primary starts the
 * stream on the secondary instead of surfacing an error, which is what the synchronous path has
 * done since JCLAW-300.
 *
 * <p>A stream fails over while nothing it produced can have reached the reader: when the breaker
 * refuses it, and, since JF-801, when an admitted stream fails before its first delta. A stream
 * that already sent a delta owns its outcome however it ends, because re-answering from the top
 * would duplicate what the user already saw; so does one its caller stopped.
 *
 * <p>Each test mints its own provider names so the breakers are its own registry entries, which no
 * earlier test's outcomes reach, and removes them afterwards.
 */
class LlmStreamFailoverTest extends UnitTest {

    /** Enough failures to blow the default 50% rate over the default 20-call minimum. */
    private static final int FAILURES_TO_OPEN = 20;

    private final List<MockWebServer> servers = new ArrayList<>();
    private final List<String> names = new ArrayList<>();

    @AfterEach
    void teardown() {
        servers.forEach(MockWebServer::close);
        names.forEach(name -> CircuitBreakers.remove(LlmResilience.breakerName(name)));
    }

    @Test
    void anOpenPrimaryStartsTheStreamOnTheSecondary() throws Exception {
        var primary = streamingProvider("jclaw1182-open-primary", "from-primary");
        var secondary = streamingProvider("jclaw1182-open-secondary", "from-secondary");
        openByFailures("jclaw1182-open-primary");

        var accumulator = stream(primary, secondary);

        assertNull(accumulator.error(), "the user sees no error when a secondary is configured");
        assertEquals("from-secondary", accumulator.content());
        assertEquals(0, server(primary).getRequestCount(), "an open primary is never dialed");
        assertEquals(1, server(secondary).getRequestCount());
    }

    @Test
    void anOperatorTripOfThePrimaryReachesTheSecondary() throws Exception {
        var primary = streamingProvider("jclaw1182-trip-primary", "from-primary");
        var secondary = streamingProvider("jclaw1182-trip-secondary", "from-secondary");
        // A trip raises ManuallyIsolated rather than a plain ServerError, and that has to route
        // too — it is what makes trip/reset a live failover drill (JCLAW-1170).
        LlmResilience.breakerFor("jclaw1182-trip-primary").trip();

        var accumulator = stream(primary, secondary);

        assertNull(accumulator.error());
        assertEquals("from-secondary", accumulator.content());
        assertEquals(0, server(primary).getRequestCount());
        // JCLAW-1190: the fallback streams its own model, not the primary's.
        var sent = server(secondary).takeRequest().getBody().utf8();
        assertTrue(sent.contains("\"model\":\"x-fallback\""), () -> "fallback request: " + sent);
    }

    @Test
    void anOpenPrimaryWithNoSecondaryStillFailsFast() throws Exception {
        var primary = streamingProvider("jclaw1182-alone", "from-primary");
        LlmResilience.breakerFor("jclaw1182-alone").trip();

        var accumulator = stream(primary, null);

        assertInstanceOf(LlmException.ManuallyIsolated.class, accumulator.error());
        assertEquals(0, server(primary).getRequestCount(), "nothing reached the wire");
    }

    @Test
    void anOpenSecondaryIsHonoredRatherThanLoopedInto() throws Exception {
        var primary = streamingProvider("jclaw1182-both-primary", "from-primary");
        var secondary = streamingProvider("jclaw1182-both-secondary", "from-secondary");
        openByFailures("jclaw1182-both-primary");
        openByFailures("jclaw1182-both-secondary");

        var accumulator = stream(primary, secondary);

        // JCLAW-1188: a refusal has its own class, so a retry-on-5xx rule can leave it alone.
        var error = assertInstanceOf(LlmException.BreakerOpen.class, accumulator.error());
        assertTrue(error.getMessage().contains("jclaw1182-both-secondary"),
                "the failure the user sees is the secondary's, so the hop happened exactly once");
        assertEquals(0, server(primary).getRequestCount());
        assertEquals(0, server(secondary).getRequestCount());
    }

    @Test
    void aHealthyPrimaryKeepsTheStreamAndLeavesTheSecondaryAlone() throws Exception {
        var primary = streamingProvider("jclaw1182-healthy-primary", "from-primary");
        var secondary = streamingProvider("jclaw1182-healthy-secondary", "from-secondary");

        var accumulator = stream(primary, secondary);

        assertNull(accumulator.error());
        assertEquals("from-primary", accumulator.content(), "no switch, so no duplicated output");
        assertEquals(1, server(primary).getRequestCount());
        assertEquals(0, server(secondary).getRequestCount());
    }

    @Test
    void anAdmittedStreamThatFailsBeforeAnyDeltaIsAnsweredByTheSecondary() throws Exception {
        var primary = provider("jf801-broken-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());
        var secondary = streamingProvider("jf801-broken-secondary", "from-secondary");

        var accumulator = new AtomicReference<LlmProvider.StreamAccumulator>();
        var events = EventLogger.captureMatchingForTest(failoverFrom("jf801-broken-primary"),
                _ -> accumulator.set(streamOrFail(primary, secondary)));

        assertNull(accumulator.get().error(), "nothing reached the reader, so the secondary may answer");
        assertEquals("from-secondary", accumulator.get().content());
        assertEquals(1, server(primary).getRequestCount());
        assertEquals(1, server(secondary).getRequestCount());
        assertEquals(List.of(new EventLogger.Captured("WARN", "llm", null, null,
                "Failing over from jf801-broken-primary to jf801-broken-secondary / x-fallback: "
                        + "HTTP 500: upstream is unwell", null)), events);
        var sent = server(secondary).takeRequest().getBody().utf8();
        assertTrue(sent.contains("\"model\":\"x-fallback\""), () -> "fallback request: " + sent);
    }

    @Test
    void aRefusedConnectionToThePrimaryIsAnsweredByTheSecondary() throws Exception {
        var primary = refusingProvider("jf801-refused-primary");
        var secondary = streamingProvider("jf801-refused-secondary", "from-secondary");

        var accumulator = stream(primary, secondary);

        assertNull(accumulator.error());
        assertEquals("from-secondary", accumulator.content());
        assertEquals(1, server(secondary).getRequestCount());
    }

    @Test
    void aHalfOpenPrimarysFailedTrialCallIsAnsweredByTheSecondaryAndOpensItsBreakerAgain() throws Exception {
        var primary = provider("jf801-probe-primary",
                new MockResponse.Builder().code(500).body("still unwell").build());
        var secondary = streamingProvider("jf801-probe-secondary", "from-secondary");
        var breaker = halfOpenOnNextCall("jf801-probe-primary");

        var accumulator = stream(primary, secondary);

        assertNull(accumulator.error());
        assertEquals("from-secondary", accumulator.content());
        assertEquals(1, server(primary).getRequestCount(), "the trial call went to the primary");
        assertEquals(CircuitBreaker.State.OPEN, breaker.state(), "the failed trial call opens the breaker again");
    }

    @Test
    void anAdmittedFailureWhoseSecondaryAlsoFailsEndsInTheSecondarysError() throws Exception {
        var primary = provider("jf801-twice-primary",
                new MockResponse.Builder().code(500).body("primary down").build());
        var secondary = provider("jf801-twice-secondary",
                new MockResponse.Builder().code(500).body("secondary down").build());

        var accumulator = stream(primary, secondary);

        var error = assertInstanceOf(LlmException.ServerError.class, accumulator.error());
        assertEquals("HTTP 500: secondary down", error.getMessage(), "the hop happened exactly once");
        assertEquals(1, server(primary).getRequestCount());
        assertEquals(1, server(secondary).getRequestCount());
    }

    @Test
    void anAdmittedFailureWithNoSecondaryEndsInItsError() throws Exception {
        var primary = provider("jf801-alone-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());

        var accumulator = stream(primary, null);

        var error = assertInstanceOf(LlmException.ServerError.class, accumulator.error());
        assertEquals("HTTP 500: upstream is unwell", error.getMessage());
    }

    @Test
    void aStreamStoppedBeforeThePrimaryAnswersAsksNoSecondary() throws Exception {
        var primary = provider("jf801-stopped-primary", new MockResponse.Builder()
                .headersDelay(2, TimeUnit.SECONDS)
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(sse("from-primary"))
                .build());
        var secondary = streamingProvider("jf801-stopped-secondary", "from-secondary");

        var accumulator = LlmProvider.chatStreamAccumulateWithFailover(primary,
                new LlmProvider.Fallback(secondary, "x-fallback"), "x", List.of(ChatMessage.user("hi")), null,
                _ -> { }, _ -> { }, null, null, null);
        accumulator.cancel();

        assertTrue(accumulator.awaitCompletion(10_000), "a stop settles the stream at once");
        var error = assertInstanceOf(LlmException.class, accumulator.error());
        assertEquals("Stream canceled before it was read", error.getMessage());
        assertEquals(0, server(secondary).getRequestCount(), "a stopped turn asks nobody else");
    }

    // ─── a fallback whose request is reshaped (JF-838) ───────────────────

    @Test
    void anAdmittedFailureSendsTheSecondaryTheRequestItsFallbackReshapesOffTheStreamsThread() throws Exception {
        var primary = provider("jf838-admitted-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());
        var secondary = streamingProvider("jf838-admitted-secondary", "from-secondary");
        var reshapedOn = new AtomicReference<String>();
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(messages -> {
            reshapedOn.set(Thread.currentThread().getName());
            return List.of(ChatMessage.user("reshaped from " + messages.size()));
        });

        var accumulator = streamVia(primary, fallback);

        assertNull(accumulator.error());
        assertEquals("from-secondary", accumulator.content());
        assertEquals(sentMessages(ChatMessage.user("hi")), messages(server(primary)));
        assertEquals(sentMessages(ChatMessage.user("reshaped from 1")), messages(server(secondary)));
        assertEquals("llm-failover", reshapedOn.get(), "a reshape may wait on a model, so it gets a thread of its own");
    }

    @Test
    void anOpenPrimarySendsTheSecondaryTheRequestItsFallbackReshapesOffTheCallersThread() throws Exception {
        var primary = streamingProvider("jf838-open-primary", "from-primary");
        var secondary = streamingProvider("jf838-open-secondary", "from-secondary");
        LlmResilience.breakerFor("jf838-open-primary").trip();
        var reshapedOn = new AtomicReference<String>();
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(messages -> {
            reshapedOn.set(Thread.currentThread().getName());
            return List.of(ChatMessage.user("reshaped from " + messages.size()));
        });

        var accumulator = streamVia(primary, fallback);

        assertNull(accumulator.error());
        assertEquals("from-secondary", accumulator.content());
        assertEquals(0, server(primary).getRequestCount());
        assertEquals(sentMessages(ChatMessage.user("reshaped from 1")), messages(server(secondary)));
        assertEquals("llm-failover", reshapedOn.get(), "a reshape may wait on a model, so it gets a thread of its own");
    }

    @Test
    void anAdmittedFailureBuildsTheSecondarysOwnRequestOffTheStreamsThread() throws Exception {
        var primary = provider("jf946-admitted-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());
        assertBuiltOffTheCallersThread(primary, streamingProvider("jf946-admitted-secondary", "from-secondary"));
    }

    @Test
    void anOpenPrimaryBuildsTheSecondarysOwnRequestOffTheCallersThread() throws Exception {
        var primary = streamingProvider("jf946-open-primary", "from-primary");
        LlmResilience.breakerFor("jf946-open-primary").trip();
        assertBuiltOffTheCallersThread(primary, streamingProvider("jf946-open-secondary", "from-secondary"));
        assertEquals(0, server(primary).getRequestCount());
    }

    private void assertBuiltOffTheCallersThread(LlmProvider primary, LlmProvider secondary) throws Exception {
        var builtOn = new AtomicReference<String>();
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").building(() -> {
            builtOn.set(Thread.currentThread().getName());
            return new LlmProvider.Fallback.Request(List.of(ChatMessage.user("built for it")), null, null);
        });

        var accumulator = streamVia(primary, fallback);

        assertNull(accumulator.error());
        assertEquals("from-secondary", accumulator.content());
        assertEquals(sentMessages(ChatMessage.user("built for it")), messages(server(secondary)));
        assertEquals("llm-failover", builtOn.get(), "a build may wait on a model, so it gets a thread of its own");
    }

    @Test
    void anOpenPrimarysStreamStoppedWhileItsFallbackRequestIsBuiltEndsAtTheStopInTheRefusalAndAsksNoSecondary()
            throws Exception {
        var primary = streamingProvider("jf1022-stopped-primary", "from-primary");
        var secondary = streamingProvider("jf1022-stopped-secondary", "from-secondary");
        LlmResilience.breakerFor("jf1022-stopped-primary").trip();
        // Its next admission is its one trial call, which a canceled stream hands back as a success that closes it.
        var secondaryBreaker = halfOpenOnNextCall("jf1022-stopped-secondary");
        var reshaping = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var failingOver = new AtomicReference<Thread>();
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(messages -> {
            failingOver.set(Thread.currentThread());
            reshaping.countDown();
            awaitOrFail(stopped);
            return messages;
        });

        LlmProvider.StreamAccumulator accumulator;
        try {
            accumulator = startedWithin(Duration.ofSeconds(1), primary, fallback);
            assertTrue(reshaping.await(10, TimeUnit.SECONDS), "the reshape began");
            accumulator.cancel();
            assertTrue(accumulator.awaitCompletion(1_000), "the stop ended the call while its fallback's request was built");
        } finally {
            stopped.countDown();
        }

        assertTrue(failingOver.get().join(Duration.ofSeconds(10)), "the failover gave up once the reshape returned");
        var error = assertInstanceOf(LlmException.ManuallyIsolated.class, accumulator.error());
        assertEquals("Circuit breaker for jf1022-stopped-primary was opened by the operator: not calling it until it is "
                + "restored", error.getMessage());
        assertEquals(0, server(primary).getRequestCount());
        assertEquals(0, server(secondary).getRequestCount(), "a call stopped during the reshape asks nobody else");
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.OPEN, 0, 0, 0, CircuitBreaker.Reason.MANUAL_TRIP),
                secondaryBreaker.stats(), "a call stopped during the reshape takes no admission from the secondary");
    }

    @Test
    void anOpenPrimarysFailoverThatBreaksBeforeItsStreamStartsEndsInTheRefusalRatherThanHoldingTheCall()
            throws Exception {
        var primary = streamingProvider("jf1022-broken-primary", "from-primary");
        var secondary = streamingProvider("jf1022-broken-secondary", "from-secondary");
        LlmResilience.breakerFor("jf1022-broken-primary").trip();
        // Costing a request with a missing message throws on the failover's own thread, before any stream exists.
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback")
                .sending(_ -> Collections.singletonList((ChatMessage) null));

        var accumulator = new AtomicReference<LlmProvider.StreamAccumulator>();
        var events = EventLogger.captureMatchingForTest(
                event -> event.message().startsWith("Failing over to jf1022-broken-secondary "),
                _ -> accumulator.set(streamViaOrFail(primary, fallback)));

        var error = assertInstanceOf(LlmException.ManuallyIsolated.class, accumulator.get().error());
        assertEquals("Circuit breaker for jf1022-broken-primary was opened by the operator: not calling it until it is "
                + "restored", error.getMessage());
        assertEquals(0, server(primary).getRequestCount());
        assertEquals(0, server(secondary).getRequestCount());
        assertEquals(1, events.size(), "the break is logged: " + events);
        assertTrue(events.getFirst().message().startsWith(
                "Failing over to jf1022-broken-secondary / x-fallback broke off: java.lang.NullPointerException"),
                events.getFirst().message());
    }

    @Test
    void anOpenPrimarysFailoverWhoseReshapeThrowsAnErrorEndsInTheRefusalRatherThanHoldingTheCall() throws Exception {
        var primary = streamingProvider("jf1022-error-primary", "from-primary");
        var secondary = streamingProvider("jf1022-error-secondary", "from-secondary");
        LlmResilience.breakerFor("jf1022-error-primary").trip();
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(_ -> {
            throw new LinkageError("no image codec");
        });

        var accumulator = new AtomicReference<LlmProvider.StreamAccumulator>();
        var events = EventLogger.captureMatchingForTest(
                event -> event.message().startsWith("Failing over to jf1022-error-secondary "),
                _ -> accumulator.set(streamViaOrFail(primary, fallback)));

        var error = assertInstanceOf(LlmException.ManuallyIsolated.class, accumulator.get().error());
        assertEquals("Circuit breaker for jf1022-error-primary was opened by the operator: not calling it until it is "
                + "restored", error.getMessage());
        assertEquals(0, server(primary).getRequestCount());
        assertEquals(0, server(secondary).getRequestCount());
        assertEquals(List.of(new EventLogger.Captured("WARN", "llm", null, null,
                "Failing over to jf1022-error-secondary / x-fallback broke off: java.lang.LinkageError: no image codec",
                null)), events);
    }

    @Test
    void anErrorThrownWhileAnOpenPrimarysFallbackIsAskedInlineStillReachesTheCaller() throws Exception {
        var primary = streamingProvider("jf1022-inline-primary", "from-primary");
        var secondary = streamingProvider("jf1022-inline-secondary", "from-secondary");
        LlmResilience.breakerFor("jf1022-inline-primary").trip();
        var thrown = new LinkageError("no image codec");
        var unreadable = new AbstractList<ChatMessage>() {
            @Override
            public ChatMessage get(int index) {
                throw thrown;
            }

            @Override
            public int size() {
                return 1;
            }
        };

        var fallback = new LlmProvider.Fallback(secondary, "x-fallback");
        assertSame(thrown, assertThrows(LinkageError.class, () -> LlmProvider.chatStreamAccumulateWithFailover(primary,
                fallback, "x", unreadable, null, _ -> { }, _ -> { }, null, null, null)));
        assertEquals(0, server(primary).getRequestCount());
        assertEquals(0, server(secondary).getRequestCount());
    }

    @Test
    void aReshapeThatFailsEndsTheCallInThePrimarysErrorAndAsksNoSecondary() throws Exception {
        var primary = provider("jf838-unbuilt-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());
        var secondary = streamingProvider("jf838-unbuilt-secondary", "from-secondary");
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(_ -> {
            throw new IllegalStateException("no captions");
        });

        var accumulator = new AtomicReference<LlmProvider.StreamAccumulator>();
        var events = EventLogger.captureMatchingForTest(
                event -> event.message().startsWith("The request for jf838-unbuilt-secondary "),
                _ -> accumulator.set(streamViaOrFail(primary, fallback)));

        var error = assertInstanceOf(LlmException.ServerError.class, accumulator.get().error());
        assertEquals("HTTP 500: upstream is unwell", error.getMessage());
        assertEquals(0, server(secondary).getRequestCount());
        assertEquals(List.of(new EventLogger.Captured("WARN", "llm", null, null,
                "The request for jf838-unbuilt-secondary / x-fallback could not be built, so it is not asked: no captions",
                null)), events);
    }

    @Test
    void anOpenPrimaryWhoseFallbackCannotBeSentItsRequestEndsInTheOpenBreakersFailure() throws Exception {
        var primary = streamingProvider("jf838-unbuilt-open-primary", "from-primary");
        var secondary = streamingProvider("jf838-unbuilt-open-secondary", "from-secondary");
        LlmResilience.breakerFor("jf838-unbuilt-open-primary").trip();
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(_ -> {
            throw new IllegalStateException("no captions");
        });

        var accumulator = new AtomicReference<LlmProvider.StreamAccumulator>();
        var events = EventLogger.captureMatchingForTest(
                event -> event.message().startsWith("The request for jf838-unbuilt-open-secondary "),
                _ -> accumulator.set(streamViaOrFail(primary, fallback)));

        var error = assertInstanceOf(LlmException.ManuallyIsolated.class, accumulator.get().error());
        assertEquals("Circuit breaker for jf838-unbuilt-open-primary was opened by the operator: not calling it until "
                + "it is restored", error.getMessage());
        assertEquals(0, server(primary).getRequestCount());
        assertEquals(0, server(secondary).getRequestCount());
        assertEquals(List.of(new EventLogger.Captured("WARN", "llm", null, null,
                "The request for jf838-unbuilt-open-secondary / x-fallback could not be built, so it is not asked: "
                        + "no captions", null)), events);
    }

    @Test
    void aStreamStoppedWhileItsFallbackRequestIsBuiltEndsAtTheStopInThePrimarysErrorAndAsksNoSecondary()
            throws Exception {
        var primary = provider("jf838-stopped-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());
        var secondary = streamingProvider("jf838-stopped-secondary", "from-secondary");
        var reshaping = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var failingOver = new AtomicReference<Thread>();
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(messages -> {
            failingOver.set(Thread.currentThread());
            reshaping.countDown();
            awaitOrFail(stopped);
            return messages;
        });

        var accumulator = LlmProvider.chatStreamAccumulateWithFailover(primary, fallback, "x",
                List.of(ChatMessage.user("hi")), null, _ -> { }, _ -> { }, null, null, null);
        assertTrue(reshaping.await(10, TimeUnit.SECONDS), "the primary failed and the reshape began");
        accumulator.cancel();
        try {
            assertTrue(accumulator.awaitCompletion(1_000), "the stop ended the call while its fallback's request was built");
        } finally {
            stopped.countDown();
        }

        assertTrue(failingOver.get().join(Duration.ofSeconds(10)), "the failover gave up once the reshape returned");
        var error = assertInstanceOf(LlmException.ServerError.class, accumulator.error());
        assertEquals("HTTP 500: upstream is unwell", error.getMessage());
        assertEquals(0, server(secondary).getRequestCount(), "a turn stopped during the reshape asks nobody else");
    }

    @Test
    void aStopLandingAfterTheFailoversStopCheckEndsTheCallInThePrimarysErrorWhichTheFallbacksCancelDoesNotReplace()
            throws Exception {
        var primary = provider("jf894-late-stop-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());
        var secondary = streamingProvider("jf894-late-stop-secondary", "from-secondary");
        var costing = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var failingOver = new AtomicReference<Thread>();
        // The fallback's stream costs its request before it registers its own cancel, so a request whose reading
        // waits holds the failover past its stop check while the call's cancel is still the one the failover set.
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(messages -> {
            failingOver.set(Thread.currentThread());
            return new AbstractList<>() {
                @Override
                public Iterator<ChatMessage> iterator() {
                    costing.countDown();
                    awaitOrFail(stopped);
                    return messages.iterator();
                }

                @Override
                public ChatMessage get(int index) {
                    return messages.get(index);
                }

                @Override
                public int size() {
                    return messages.size();
                }
            };
        });

        var accumulator = LlmProvider.chatStreamAccumulateWithFailover(primary, fallback, "x",
                List.of(ChatMessage.user("hi")), null, _ -> { }, _ -> { }, null, null, null);
        assertTrue(costing.await(10, TimeUnit.SECONDS), "the failover passed its stop check and began the fallback");
        accumulator.cancel();
        try {
            assertTrue(accumulator.awaitCompletion(1_000), "the stop ended the call before the fallback's stream began");
        } finally {
            stopped.countDown();
        }

        assertTrue(failingOver.get().join(Duration.ofSeconds(10)), "the fallback's stream began, already stopped");
        var error = assertInstanceOf(LlmException.ServerError.class, accumulator.error());
        assertEquals("HTTP 500: upstream is unwell", error.getMessage());
    }

    @Test
    void aFailoverThatBreaksBeforeItsStreamStartsEndsInThePrimarysErrorRatherThanHoldingTheCall() throws Exception {
        var primary = provider("jf838-broken-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());
        var secondary = streamingProvider("jf838-broken-secondary", "from-secondary");
        // Costing a request with a missing message throws on the failover's own thread, before any stream exists.
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback")
                .sending(_ -> Collections.singletonList((ChatMessage) null));

        var accumulator = new AtomicReference<LlmProvider.StreamAccumulator>();
        var events = EventLogger.captureMatchingForTest(
                event -> event.message().startsWith("Failing over to jf838-broken-secondary "),
                _ -> accumulator.set(streamViaOrFail(primary, fallback)));

        var error = assertInstanceOf(LlmException.ServerError.class, accumulator.get().error());
        assertEquals("HTTP 500: upstream is unwell", error.getMessage());
        assertEquals(0, server(secondary).getRequestCount());
        assertEquals(1, events.size(), "the break is logged: " + events);
        assertTrue(events.getFirst().message().startsWith(
                "Failing over to jf838-broken-secondary / x-fallback broke off: java.lang.NullPointerException"),
                events.getFirst().message());
    }

    @Test
    void anAdmittedFailureWhoseReshapeThrowsAnErrorEndsInThePrimarysErrorRatherThanHoldingTheCall() throws Exception {
        var primary = provider("jf1314-error-primary",
                new MockResponse.Builder().code(500).body("upstream is unwell").build());
        var secondary = streamingProvider("jf1314-error-secondary", "from-secondary");
        var fallback = new LlmProvider.Fallback(secondary, "x-fallback").sending(_ -> {
            throw new LinkageError("no image codec");
        });

        var accumulator = new AtomicReference<LlmProvider.StreamAccumulator>();
        var events = EventLogger.captureMatchingForTest(
                event -> event.message().startsWith("Failing over to jf1314-error-secondary "),
                _ -> accumulator.set(streamViaOrFail(primary, fallback)));

        var error = assertInstanceOf(LlmException.ServerError.class, accumulator.get().error());
        assertEquals("HTTP 500: upstream is unwell", error.getMessage());
        assertEquals(1, server(primary).getRequestCount());
        assertEquals(0, server(secondary).getRequestCount());
        assertEquals(List.of(new EventLogger.Captured("WARN", "llm", null, null,
                "Failing over to jf1314-error-secondary / x-fallback broke off: java.lang.LinkageError: no image codec",
                null)), events);
    }

    // ─── Helpers ─────────────────────────────────────────────────────────

    private static void awaitOrFail(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private LlmProvider.StreamAccumulator stream(LlmProvider primary, @Nullable LlmProvider secondary)
            throws InterruptedException {
        return streamVia(primary, secondary == null ? null : new LlmProvider.Fallback(secondary, "x-fallback"));
    }

    private LlmProvider.StreamAccumulator streamVia(LlmProvider primary, LlmProvider.@Nullable Fallback fallback)
            throws InterruptedException {
        var accumulator = LlmProvider.chatStreamAccumulateWithFailover(
                primary, fallback, "x", List.of(ChatMessage.user("hi")), null,
                _ -> { }, _ -> { }, null, null, null);
        assertTrue(accumulator.awaitCompletion(10_000), "the stream should settle well inside 10s");
        return accumulator;
    }

    /** The call {@code chatStreamAccumulateWithFailover} starts, which must return within {@code within}. */
    private static LlmProvider.StreamAccumulator startedWithin(Duration within, LlmProvider primary,
                                                               LlmProvider.Fallback fallback) throws InterruptedException {
        var started = new AtomicReference<LlmProvider.StreamAccumulator>();
        var starting = Thread.ofVirtual().start(() -> started.set(LlmProvider.chatStreamAccumulateWithFailover(primary,
                fallback, "x", List.of(ChatMessage.user("hi")), null, _ -> { }, _ -> { }, null, null, null)));
        assertTrue(starting.join(within), "the call returned while its fallback's request was still being built");
        return started.get();
    }

    private LlmProvider.StreamAccumulator streamOrFail(LlmProvider primary, @Nullable LlmProvider secondary) {
        return streamViaOrFail(primary, secondary == null ? null : new LlmProvider.Fallback(secondary, "x-fallback"));
    }

    private LlmProvider.StreamAccumulator streamViaOrFail(LlmProvider primary, LlmProvider.@Nullable Fallback fallback) {
        try {
            return streamVia(primary, fallback);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while streaming", e);
        }
    }

    /** The failover warning naming {@code primary}, which this class minted, so no other test's event matches. */
    private static Predicate<EventLogger.Captured> failoverFrom(String primary) {
        return event -> event.message().startsWith("Failing over from " + primary + " ");
    }

    /** A provider at an address nothing listens on, so every call is refused before a byte is sent. */
    private OpenAiProvider refusingProvider(String name) throws Exception {
        var server = new MockWebServer();
        server.start();
        var url = server.url("/v1").toString();
        server.close();
        servers.add(server);
        names.add(name);
        return new OpenAiProvider(new ProviderConfig(name, url, "sk-test", List.of()));
    }

    /** Trip {@code providerName}'s breaker with no wait, so the next call it admits is its one trial call. */
    private static CircuitBreaker halfOpenOnNextCall(String providerName) {
        var keys = Map.of("llm.breaker.wait-seconds", "0", "llm.breaker.half-open-probes", "1");
        keys.forEach(ConfigService::set);
        try {
            var breaker = LlmResilience.breakerFor(providerName);
            breaker.trip();
            return breaker;
        } finally {
            keys.keySet().forEach(ConfigService::delete);
        }
    }

    /** A provider whose one reply is an SSE stream of {@code content}, so a test can tell which answered. */
    private OpenAiProvider streamingProvider(String name, String content) throws Exception {
        return provider(name, new MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(sse(content))
                .build());
    }

    /** A provider on its own MockWebServer, primed with one reply. The server is torn down with the test. */
    private OpenAiProvider provider(String name, MockResponse reply) throws Exception {
        var server = new MockWebServer();
        server.start();
        servers.add(server);
        names.add(name);
        server.enqueue(reply);
        return new OpenAiProvider(new ProviderConfig(name, server.url("/v1").toString(), "sk-test", List.of()));
    }

    /** The messages of the one request {@code server} took. */
    private static JsonArray messages(MockWebServer server) throws InterruptedException {
        return JsonParser.parseString(server.takeRequest().getBody().utf8()).getAsJsonObject().getAsJsonArray("messages");
    }

    /** {@code messages} as a request carries them. */
    private static JsonArray sentMessages(ChatMessage... messages) {
        var out = new JsonArray();
        for (var message : messages) {
            var json = new JsonObject();
            json.addProperty("role", message.role());
            json.addProperty("content", (String) message.content());
            out.add(json);
        }
        return out;
    }

    private MockWebServer server(LlmProvider provider) {
        return servers.get(names.indexOf(provider.config().name()));
    }

    /** Open a breaker the way an outage does, so the failure class is a plain ServerError. */
    private static void openByFailures(String providerName) {
        var breaker = LlmResilience.breakerFor(providerName);
        IntStream.range(0, FAILURES_TO_OPEN).forEach(_ -> breaker.recordFailure());
        assertFalse(breaker.allowRequest(), "the fixture must actually have opened the breaker");
    }

    private static String sse(String content) {
        return """
                data: {"id":"c1","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"%s"},"finish_reason":"stop"}]}

                data: [DONE]

                """.formatted(content);
    }
}
