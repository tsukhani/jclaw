import agents.AgentRunner;
import agents.CancellationManager;
import models.Agent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;


/**
 * JCLAW-299: the contract of {@link CancellationManager}'s checkpoint, {@code checkCancelled}, which the
 * streaming path calls at safe boundaries (between LLM rounds, between tool calls, at the top of
 * queue-drain). When the flag is set it logs the cancellation to event_log, invokes the callbacks'
 * {@code onCancel} Runnable (so transports like Telegram can quiesce typing heartbeats) and returns
 * {@code true}. Called via reflection, as {@code StreamingToolRoundTest} does for {@code cancelledReturn}.
 * Mid-stream SSE cancellation is not covered here.
 */
class AgentRunnerCancellationTest extends TransactionalUnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    // === checkCancelled (private static) — unit contract via reflection ===

    private static Method checkCancelledMethod() throws Exception {
        var m = CancellationManager.class.getDeclaredMethod("checkCancelled",
                AtomicBoolean.class,
                Agent.class,
                String.class,
                AgentRunner.StreamingCallbacks.class);
        m.setAccessible(true);
        return m;
    }

    @Test
    void checkCancelledReturnsFalseWhenFlagUnset() throws Exception {
        var agent = persistedAgent();
        var counter = new AtomicInteger(0);
        var result = (boolean) checkCancelledMethod().invoke(null,
                new AtomicBoolean(false), agent, "web", callbacksRecordingOnCancel(counter));
        assertFalse(result, "checkCancelled must return false when isCancelled flag is unset");
        assertEquals(0, counter.get(), "onCancel must NOT fire when flag is unset");
    }

    @Test
    void checkCancelledReturnsTrueAndInvokesOnCancelWhenFlagSet() throws Exception {
        var agent = persistedAgent();
        var counter = new AtomicInteger(0);
        var result = (boolean) checkCancelledMethod().invoke(null,
                new AtomicBoolean(true), agent, "web", callbacksRecordingOnCancel(counter));
        assertTrue(result, "checkCancelled must return true when isCancelled flag is set");
        assertEquals(1, counter.get(),
                "onCancel must fire exactly once when flag is set and callbacks are provided");
    }

    @Test
    void checkCancelledHandlesNullCallbacksWithoutNpe() throws Exception {
        var agent = persistedAgent();
        // The caller may pass null for the callbacks record (e.g., test
        // harnesses that don't need transport-side quiesce). checkCancelled
        // still has to return the right boolean and log the cancellation.
        var result = (boolean) checkCancelledMethod().invoke(null,
                new AtomicBoolean(true), agent, "web", null);
        assertTrue(result, "checkCancelled must return true even with null callbacks");
    }

    @Test
    void checkCancelledHandlesNullOnCancelFieldWithoutNpe() throws Exception {
        var agent = persistedAgent();
        // The callbacks record exists but its onCancel Runnable is null —
        // checkCancelled guards both the record itself and the field, so
        // this is the canonical "I don't care about cancel-side quiesce
        // but I do want the rest of the callbacks wired" shape.
        var cb = new AgentRunner.StreamingCallbacks(
                _ -> {},   // onInit
                _ -> {},   // onToken
                _ -> {},   // onReasoning
                _ -> {},   // onStatus
                _ -> {},   // onToolCall
                _ -> {},   // onComplete
                _ -> {},   // onError
                null       // onCancel
        );
        var result = (boolean) checkCancelledMethod().invoke(null,
                new AtomicBoolean(true), agent, "web", cb);
        assertTrue(result, "checkCancelled must return true when onCancel field is null");
    }

    // === Helpers ===

    /**
     * Build a {@link AgentRunner.StreamingCallbacks} whose onCancel
     * Runnable increments {@code counter}. All other callbacks are no-ops.
     */
    private AgentRunner.StreamingCallbacks callbacksRecordingOnCancel(AtomicInteger counter) {
        return new AgentRunner.StreamingCallbacks(
                _ -> {},                                   // onInit: Consumer<Conversation>
                _ -> {},                                   // onToken: Consumer<String>
                _ -> {},                                   // onReasoning: Consumer<String>
                _ -> {},                                   // onStatus: Consumer<String>
                _ -> {},                                   // onToolCall: Consumer<ToolCallEvent>
                _ -> {},                                   // onComplete: Consumer<String>
                _ -> {},                                   // onError: Consumer<Exception>
                counter::incrementAndGet                   // onCancel: Runnable
        );
    }

    /**
     * Persist a minimal Agent so EventLogger's read of {@code agent.name}
     * inside checkCancelled doesn't NPE and the event-log write succeeds
     * within the test's JPA transaction. {@code modelProvider} and
     * {@code modelId} are non-null in the schema, hence the placeholder
     * values — checkCancelled doesn't read them, so the values are
     * irrelevant beyond satisfying the NOT NULL constraints.
     */
    private Agent persistedAgent() {
        var agent = new Agent();
        agent.name = "cancel-test-agent";
        agent.modelProvider = "test-provider";
        agent.modelId = "test-model";
        agent.enabled = true;
        agent.save();
        return agent;
    }
}
