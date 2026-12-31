import llm.LlmProvider.LlmException;
import models.Agent;
import models.Task;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.test.Fixtures;
import services.EventLogger;
import services.JClawFailureHandler;
import services.JClawFailureHandler.Decision;
import services.Tx;
import utils.AppClock;

import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * Coverage for {@link JClawFailureHandler#decide}. Drives the retry policy directly without an {@link
 * com.github.kagkarlsson.scheduler.task.ExecutionOperations} stub, as the integration shell
 * ({@code onFailure}) is a one-line translator from the {@link Decision} record into the scheduler call.
 */
class JClawFailureHandlerTest extends TransactionalUnitTest {

    private Agent agent;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        agent = persistAgent();
    }

    @Test
    void transientWithBudgetLeftReschedules() {
        var task = persistTask(agent, 0, 3);
        var transientErr = new SocketTimeoutException("read");

        var before = Instant.now();
        var decision = JClawFailureHandler.decide(task.id, transientErr, null);
        var after = Instant.now();

        assertInstanceOf(Decision.Reschedule.class, decision);
        var r = (Decision.Reschedule) decision;
        assertEquals(1, r.newRetryCount());
        // First retry → 30 seconds.
        assertTrue(r.nextRunAt().isAfter(before.plusSeconds(29))
                && r.nextRunAt().isBefore(after.plusSeconds(31)),
                "first retry should be ~30s out, got " + r.nextRunAt());

        var fresh = (Task) Tx.run(() -> Task.findById(task.id));
        assertEquals(1, fresh.retryCount);
        assertEquals(Task.Status.PENDING, fresh.status, "row stays PENDING on retry");
        assertNotNull(fresh.lastError);
        assertTrue(fresh.lastError.contains("read") || fresh.lastError.contains("SocketTimeout"),
                "lastError should carry the exception signal, got: " + fresh.lastError);
    }

    @Test
    void backoffSchedulePositions() {
        long[] expected = {30, 60, 5 * 60, 15 * 60, 60 * 60};
        IntStream.range(0, expected.length).forEach(i -> {
            var task = persistTask(agent, i, 10);
            var before = Instant.now();
            var decision = JClawFailureHandler.decide(task.id, new SocketTimeoutException("x"), null);
            assertInstanceOf(Decision.Reschedule.class, decision,
                    "position " + i + " should reschedule");
            var r = (Decision.Reschedule) decision;
            long deltaSecs = r.nextRunAt().getEpochSecond() - before.getEpochSecond();
            assertTrue(Math.abs(deltaSecs - expected[i]) <= 2,
                    "position " + i + " expected ~" + expected[i] + "s, got " + deltaSecs);
        });
    }

    @Test
    void permanentErrorFails() {
        var task = persistTask(agent, 0, 3);
        var permanent = new RuntimeException("HTTP 401 Unauthorized");

        var decision = JClawFailureHandler.decide(task.id, permanent, null);

        assertInstanceOf(Decision.Fail.class, decision);
        var fresh = (Task) Tx.run(() -> Task.findById(task.id));
        assertEquals(Task.Status.FAILED, fresh.status);
        assertEquals("HTTP 401 Unauthorized", fresh.lastError);
    }

    /** Marked FAILED, a task canceled during its run would be armed again by an edit made in that run (JF-50). */
    @ParameterizedTest
    @EnumSource(value = Task.Type.class, names = {"SCHEDULED", "CRON"})
    void aTaskCanceledDuringTheRunThatFailedStaysCanceledAndKeepsTheError(Task.Type type) {
        var task = persistCronTask(agent, "0 0 9 * * *", "UTC");
        task.type = type;
        task.status = Task.Status.CANCELLED;
        task.save();

        var decision = JClawFailureHandler.decide(task.id, new RuntimeException("HTTP 401 Unauthorized"), null);

        assertEquals(new Decision.Fail("permanent error"), decision);
        var fresh = (Task) Tx.run(() -> Task.findById(task.id));
        assertEquals(Task.Status.CANCELLED, fresh.status);
        assertEquals("HTTP 401 Unauthorized", fresh.lastError);
    }

    @Test
    void transientWithRetriesExhaustedFails() {
        // maxRetries=2 means budget is min(2, 5) = 2. retryCount=2
        // is already at-budget; the next failure is permanent.
        var task = persistTask(agent, 2, 2);
        var transientErr = new SocketTimeoutException("read");

        var decision = JClawFailureHandler.decide(task.id, transientErr, null);
        assertInstanceOf(Decision.Fail.class, decision);
        var fresh = (Task) Tx.run(() -> Task.findById(task.id));
        assertEquals(Task.Status.FAILED, fresh.status,
                "transient with retries exhausted should still mark FAILED");
    }

    @Test
    void maxRetriesCapsBudgetShorterThanBackoffArray() {
        // maxRetries=1 means only ONE retry attempt allowed, even
        // though the backoff array has 5 entries.
        var task = persistTask(agent, 0, 1);
        assertInstanceOf(Decision.Reschedule.class,
                JClawFailureHandler.decide(task.id, new SocketTimeoutException("x"), null));

        // After retryCount became 1, another transient should now FAIL
        // because budget=min(1,5)=1 and currentRetry=1 is at-budget.
        var decision = JClawFailureHandler.decide(task.id, new SocketTimeoutException("x"), null);
        assertInstanceOf(Decision.Fail.class, decision);
    }

    @Test
    void missingTaskRowFailsCleanly() {
        var decision = JClawFailureHandler.decide(999_999L, new SocketTimeoutException("x"), null);
        assertInstanceOf(Decision.Fail.class, decision);
        // Doesn't throw, doesn't leave anything in a bad state — just
        // logs a warn and returns the Fail decision so the
        // db-scheduler row gets stopped.
    }

    @Test
    void nullThrowableCountsAsPermanent() {
        var task = persistTask(agent, 0, 3);
        var decision = JClawFailureHandler.decide(task.id, null, null);
        assertInstanceOf(Decision.Fail.class, decision,
                "null throwable: no signal to retry on → fail");
        var fresh = (Task) Tx.run(() -> Task.findById(task.id));
        assertEquals(Task.Status.FAILED, fresh.status);
        assertEquals("Unknown error", fresh.lastError);
    }

    @Test
    void transientUsesExceptionClassNameWhenMessageIsNull() {
        var task = persistTask(agent, 0, 3);
        var decision = JClawFailureHandler.decide(task.id, new SocketTimeoutException(), null);
        assertInstanceOf(Decision.Reschedule.class, decision);
        var fresh = (Task) Tx.run(() -> Task.findById(task.id));
        // No message → fall back to the simple class name as the
        // lastError so operators have something to grep.
        assertEquals("SocketTimeoutException", fresh.lastError);
    }

    // === Helpers ===

    private Agent persistAgent() {
        var a = new Agent();
        a.name = "failure-handler-test-agent";
        a.modelProvider = "test-provider";
        a.modelId = "test-model";
        a.enabled = true;
        a.save();
        return a;
    }

    // JF-506: 01:30 EDT on 2026-11-01 is the first of that day's two 01:30s in New York; the second is at 06:30Z.
    private static final Instant FIRST_0130 = Instant.parse("2026-11-01T05:30:00Z");

    @Test
    void aCronTaskThatFailsAtATimeTheClocksGoBackOverMovesToTheNextDayNotTheRepeat() {
        var task = persistCronTask(agent, "0 30 1 * * *", "America/New_York");

        var decision = AppClock.callWith(Clock.fixed(FIRST_0130.plusSeconds(5), ZoneOffset.UTC),
                () -> JClawFailureHandler.decide(task.id, new RuntimeException("HTTP 401 Unauthorized"), FIRST_0130));

        var next = assertInstanceOf(Decision.NextOccurrence.class, decision);
        assertEquals(Instant.parse("2026-11-02T06:30:00Z"), next.nextRunAt());
    }

    @Test
    void aCronFailureWhoseDueTimeIsUnknownCountsItsNextOccurrenceFromNow() {
        var task = persistCronTask(agent, "0 30 1 * * *", "America/New_York");

        var decision = AppClock.callWith(Clock.fixed(FIRST_0130.plusSeconds(5), ZoneOffset.UTC),
                () -> JClawFailureHandler.decide(task.id, new RuntimeException("HTTP 401 Unauthorized"), null));

        var next = assertInstanceOf(Decision.NextOccurrence.class, decision);
        assertEquals(Instant.parse("2026-11-01T06:30:00Z"), next.nextRunAt());
    }

    // === JF-1448: a fire an open breaker refused ===

    private static final Clock NOW = Clock.fixed(Instant.parse("2026-12-24T03:00:00Z"), ZoneOffset.UTC);

    @Test
    void aRefusalWhoseBreakerAdmitsCallsAfterTheBackoffRetriesWhenItDoes() {
        var task = persistTask(agent, 0, 3);
        var refused = refusal("p", 600);

        var decision = new AtomicReference<Decision>();
        var events = EventLogger.captureForTest(() -> decision.set(decideAtNow(task, refused)));

        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(600), 1), decision.get());
        var fresh = (Task) Tx.run(() -> Task.findById(task.id));
        assertEquals(NOW.instant().plusSeconds(600), fresh.nextRunAt);
        assertEquals(1, fresh.retryCount);
        assertEquals(List.of("Task '%s' transient failure 1/3, retry in 600s, when its provider's circuit breaker "
                .formatted(task.name) + "admits calls again: " + refused.getMessage()), taskWarnings(events));
    }

    @Test
    void aRefusalWhoseBreakerAdmitsCallsBeforeTheBackoffRetriesOnTheBackoff() {
        var task = persistTask(agent, 0, 3);
        var refused = refusal("p", 10);

        var decision = new AtomicReference<Decision>();
        var events = EventLogger.captureForTest(() -> decision.set(decideAtNow(task, refused)));

        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(30), 1), decision.get());
        assertEquals(List.of("Task '%s' transient failure 1/3, retry in 30s: %s".formatted(task.name,
                refused.getMessage())), taskWarnings(events));
    }

    /** With the default 60 s wait, a fire refused 15 s, 30 s or 31 s after the breaker opened. */
    @Test
    void aRefusalRetriesAtTheLaterOfTheBackoffAndTheBreakersReopenToTheSecond() {
        var expected = Map.of(45L, 45L, 30L, 30L, 29L, 30L);
        expected.forEach((reopensIn, retryIn) -> assertEquals(
                new Decision.Reschedule(NOW.instant().plusSeconds(retryIn), 1),
                decideAtNow(persistTask(agent, 0, 3), refusal("p", reopensIn)),
                () -> "a breaker admitting calls in " + reopensIn + " s"));
    }

    @Test
    void aRefusalSpendsARetryAndEndsTheTaskOnceTheyAreSpent() {
        var task = persistTask(agent, 2, 3);

        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(600), 3), decideAtNow(task, refusal("p", 600)));
        assertEquals(new Decision.Fail("retries exhausted"), decideAtNow(task, refusal("p", 600)));
        var fresh = (Task) Tx.run(() -> Task.findById(task.id));
        assertEquals(Task.Status.FAILED, fresh.status);
        assertEquals(3, fresh.retryCount);
    }

    /** A failed failover throws the fallback's failure carrying the primary's, so either may reopen first. */
    @Test
    void aFireBothProvidersRefusedRetriesWhenTheEarlierOfTheirBreakersAdmitsCalls() {
        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(400), 1),
                decideAtNow(persistTask(agent, 0, 3), carrying(refusal("fallback", 900), refusal("primary", 400))));
        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(400), 1),
                decideAtNow(persistTask(agent, 0, 3), carrying(refusal("fallback", 400), refusal("primary", 900))));
    }

    @Test
    void aFireBothProvidersRefusedRetriesOnTheBackoffWhenTheEarlierBreakerAdmitsCallsBeforeIt() {
        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(30), 1),
                decideAtNow(persistTask(agent, 0, 3), carrying(refusal("fallback", 900), refusal("primary", 10))));
    }

    @Test
    void aFireWhosePrimaryWasRefusedAndWhoseFallbackFailedOtherwiseRetriesOnTheBackoff() {
        var failure = carrying(new LlmException.ServerError("HTTP 503: overloaded"), refusal("primary", 600));

        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(30), 1),
                decideAtNow(persistTask(agent, 0, 3), failure));
    }

    @Test
    void aFireWhosePrimaryFailedOtherwiseAndWhoseFallbackWasRefusedRetriesOnTheBackoff() {
        var failure = carrying(refusal("fallback", 600), new LlmException.ServerError("HTTP 503: overloaded"));

        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(30), 1),
                decideAtNow(persistTask(agent, 0, 3), failure));
    }

    @Test
    void aFireTheOperatorsIsolationRefusedRetriesWhenTheIsolationsCooldownEnds() {
        var isolated = new LlmException.ManuallyIsolated("Circuit breaker for p was opened by the operator: not "
                + "calling it until it is restored", null, NOW.instant().plusSeconds(600));

        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(600), 1),
                decideAtNow(persistTask(agent, 0, 3), isolated));
    }

    @Test
    void aRefusalThatDoesNotSayWhenItsBreakerAdmitsCallsRetriesOnTheBackoff() {
        var refused = new LlmException.BreakerOpen("Circuit breaker open for p: not calling it until it recovers");

        assertEquals(new Decision.Reschedule(NOW.instant().plusSeconds(30), 1),
                decideAtNow(persistTask(agent, 0, 3), refused));
    }

    // === JF-1461: the wait a retry's log line names ===

    @Test
    void aRetryAtTheBreakersReopenTimeLogsItsWaitRoundedToTheNearestSecond() {
        var task = persistTask(agent, 0, 3);
        var refused = refusalInMillis("p", 59_970);

        var decision = new AtomicReference<Decision>();
        var events = EventLogger.captureForTest(() -> decision.set(decideAtNow(task, refused)));

        assertEquals(new Decision.Reschedule(NOW.instant().plusMillis(59_970), 1), decision.get());
        assertEquals(List.of("Task '%s' transient failure 1/3, retry in 60s, when its provider's circuit breaker "
                .formatted(task.name) + "admits calls again: " + refused.getMessage()), taskWarnings(events));
    }

    @Test
    void aRetryAtTheBreakersReopenTimeLogsItsWaitRoundedHalfUpOnEitherSideOfTheHalfSecond() {
        var expected = new LinkedHashMap<Long, Long>();
        expected.put(30_003L, 30L);
        expected.put(59_499L, 59L);
        expected.put(59_500L, 60L);
        expected.forEach((reopensInMillis, loggedSecs) -> {
            var task = persistTask(agent, 0, 3);
            var refused = refusalInMillis("p", reopensInMillis);

            var events = EventLogger.captureForTest(() -> decideAtNow(task, refused));

            assertEquals(List.of("Task '%s' transient failure 1/3, retry in %ds, when its provider's circuit breaker "
                    .formatted(task.name, loggedSecs) + "admits calls again: " + refused.getMessage()),
                    taskWarnings(events), () -> "a breaker admitting calls in " + reopensInMillis + " ms");
        });
    }

    @Test
    void aRetryOnThePlainBackoffLogsTheBackoffsWholeSeconds() {
        var first = persistTask(agent, 0, 3);
        var third = persistTask(agent, 2, 3);

        var firstEvents = EventLogger.captureForTest(() -> decideAtNow(first, new SocketTimeoutException("read")));
        var thirdEvents = EventLogger.captureForTest(() -> decideAtNow(third, new SocketTimeoutException("read")));

        assertEquals(List.of("Task '%s' transient failure 1/3, retry in 30s: read".formatted(first.name)),
                taskWarnings(firstEvents));
        assertEquals(List.of("Task '%s' transient failure 3/3, retry in 300s: read".formatted(third.name)),
                taskWarnings(thirdEvents));
    }

    private static LlmException.BreakerOpen refusal(String provider, long reopensInSeconds) {
        return refusalInMillis(provider, reopensInSeconds * 1000);
    }

    private static LlmException.BreakerOpen refusalInMillis(String provider, long reopensInMillis) {
        return new LlmException.BreakerOpen("Circuit breaker open for " + provider + ": not calling it until it "
                + "recovers", null, NOW.instant().plusMillis(reopensInMillis));
    }

    private static <E extends Exception> E carrying(E fallbackFailure, Exception primaryFailure) {
        fallbackFailure.addSuppressed(primaryFailure);
        return fallbackFailure;
    }

    private static Decision decideAtNow(Task task, Throwable failure) {
        return AppClock.callWith(NOW, () -> JClawFailureHandler.decide(task.id, failure, null));
    }

    private static List<String> taskWarnings(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> "task".equals(e.category())).map(EventLogger.Captured::message).toList();
    }

    private Task persistCronTask(Agent agent, String cron, String timezone) {
        var t = persistTask(agent, 0, 0);
        t.type = Task.Type.CRON;
        t.status = Task.Status.RUNNING;
        t.cronExpression = cron;
        t.timezone = timezone;
        t.save();
        return t;
    }

    private Task persistTask(Agent agent, int retryCount, int maxRetries) {
        var t = new Task();
        t.agent = agent;
        t.name = "fh-test-" + System.nanoTime();
        t.description = "Test task";
        t.type = Task.Type.IMMEDIATE;
        t.status = Task.Status.PENDING;
        t.retryCount = retryCount;
        t.maxRetries = maxRetries;
        t.nextRunAt = Instant.now();
        t.createdAt = Instant.now();
        t.updatedAt = Instant.now();
        t.save();
        return t;
    }
}
