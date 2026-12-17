package agents;

import com.google.errorprone.annotations.MustBeClosed;
import org.jspecify.annotations.Nullable;
import services.EventLogger;

import java.lang.ScopedValue.CallableOp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Actions to run when a turn is canceled, keyed by the turn's own cancel flag (by identity).
 * Every path that cancels a turn calls {@link #cancel}, so a tool registers once and is reached
 * by a stop or an SSE disconnect alike, with no poller and no interrupt.
 */
public final class TurnCancellation {

    private static final ConcurrentHashMap<AtomicBoolean, Set<Registration>> ACTIONS = new ConcurrentHashMap<>();

    // The JDK's own message when the OS refuses a platform thread.
    private static final String THREAD_REFUSED =
            "unable to create native thread: possibly out of memory or process/resource limits reached";

    private static final ScopedValue<Boolean> THREADS_REFUSED_FOR_TEST = ScopedValue.newInstance();

    private TurnCancellation() {}

    /**
     * Test seam: run {@code body} with every thread a cancel action would start on this thread refused, as the OS
     * refuses one when the process is out of threads. {@code CapabilityRulesTest} fails the build if {@code app/} calls
     * it.
     */
    public static <T, X extends Throwable> T callWithThreadsRefusedForTest(CallableOp<T, X> body) throws X {
        return ScopedValue.where(THREADS_REFUSED_FOR_TEST, Boolean.TRUE).call(body);
    }

    /** One registered action; {@link #close} deregisters it, after which it never runs. */
    public static final class Registration implements AutoCloseable {
        private final @Nullable AtomicBoolean flag;
        private final Runnable action;
        /** Claimed by whichever of run and close comes first, so the action runs at most once. */
        private final AtomicBoolean claimed = new AtomicBoolean(false);

        private Registration(@Nullable AtomicBoolean flag, Runnable action) {
            this.flag = flag;
            this.action = action;
        }

        /** A registration with nothing behind it, for a scope with no turn flag. */
        public static Registration none() {
            return new Registration(null, () -> {});
        }

        @Override
        public void close() {
            claimed.set(true);
            var f = flag;
            if (f == null) return;
            ACTIONS.computeIfPresent(f, (_, set) -> {
                set.remove(this);
                return set.isEmpty() ? null : set;
            });
        }
    }

    /**
     * Register {@code action} to run when {@code flag} is canceled through {@link #cancel}. When the
     * flag is already set, the action runs at once (still off the caller's thread).
     */
    @MustBeClosed
    public static Registration register(AtomicBoolean flag, Runnable action) {
        var reg = new Registration(flag, action);
        ACTIONS.compute(flag, (_, set) -> {
            var s = set != null ? set : ConcurrentHashMap.<Registration>newKeySet();
            s.add(reg);
            return s;
        });
        if (flag.get()) {
            ACTIONS.computeIfPresent(flag, (_, set) -> {
                set.remove(reg);
                return set.isEmpty() ? null : set;
            });
            runOffThread(claim(List.of(reg)));
        }
        return reg;
    }

    /** Set {@code flag} and run every action registered against it, once, each on its own platform thread. */
    public static void cancel(AtomicBoolean flag) {
        flag.set(true);
        var regs = ACTIONS.remove(flag);
        if (regs != null) runOffThread(claim(regs));
    }

    /** Claimed on the canceling thread, so a scope that closes before an action's thread starts cannot take it back. */
    private static List<Registration> claim(Collection<Registration> regs) {
        var claimed = new ArrayList<Registration>();
        for (var reg : regs) {
            if (reg.claimed.compareAndSet(false, true)) claimed.add(reg);
        }
        return claimed;
    }

    // Platform threads: an action may wait a timed grace (JDK-8373224) or open a transaction. One each,
    // so a slow kill (an ACP harness's graceful close) cannot hold back exec's half-second one.
    private static void runOffThread(List<Registration> regs) {
        for (var reg : regs) {
            if (THREADS_REFUSED_FOR_TEST.isBound()) throw new OutOfMemoryError(THREAD_REFUSED);
            Thread.ofPlatform().daemon().name("turn-cancel").start(() -> {
                try {
                    reg.action.run();
                } catch (RuntimeException e) {
                    EventLogger.warn("agent", "Turn cancel action threw: %s".formatted(e));
                }
            });
        }
    }
}
