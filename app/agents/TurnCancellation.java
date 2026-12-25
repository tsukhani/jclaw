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
import java.util.function.Supplier;

/**
 * Actions to run when a turn is canceled, keyed by the turn's own cancel flag (by identity).
 * Every path that cancels a turn calls {@link #cancel}, so a tool registers once and is reached
 * by a stop or an SSE disconnect alike, with no poller and no interrupt.
 */
public final class TurnCancellation {

    private static final ConcurrentHashMap<AtomicBoolean, Set<Registration>> ACTIONS = new ConcurrentHashMap<>();

    private static final Supplier<Runnable> NO_HOLD = () -> () -> {};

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
        private final Supplier<Runnable> hold;
        /** Claimed by whichever of run and close comes first, so the action runs at most once. */
        private final AtomicBoolean claimed = new AtomicBoolean(false);

        private Registration(@Nullable AtomicBoolean flag, Runnable action, Supplier<Runnable> hold) {
            this.flag = flag;
            this.action = action;
            this.hold = hold;
        }

        /** A registration with nothing behind it, for a scope with no turn flag. */
        public static Registration none() {
            return new Registration(null, () -> {}, NO_HOLD);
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
        return register(flag, action, NO_HOLD);
    }

    /**
     * {@link #register(AtomicBoolean, Runnable)} for an action others must not overtake, though
     * {@link Registration#close} waits for none: some are slow, such as a process kill.
     *
     * @param hold run on the canceling thread before the action's thread starts, so it must neither wait nor throw; what
     *             it returns runs once the action has ended, or could not be started
     */
    @MustBeClosed
    public static Registration register(AtomicBoolean flag, Runnable action, Supplier<Runnable> hold) {
        var reg = new Registration(flag, action, hold);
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

    private record Claimed(Runnable action, Runnable giveBack) {}

    /** Claimed on the canceling thread, so a scope that closes before an action's thread starts cannot take it back. */
    private static List<Claimed> claim(Collection<Registration> regs) {
        var claimed = new ArrayList<Claimed>();
        for (var reg : regs) {
            // Held before the claim: a scope that finds its action claimed goes on at once, and must find it held.
            var giveBack = reg.hold.get();
            if (reg.claimed.compareAndSet(false, true)) claimed.add(new Claimed(reg.action, giveBack));
            else giveBack.run();
        }
        return claimed;
    }

    // Platform threads: an action may wait a timed grace (JDK-8373224) or open a transaction. One each,
    // so a slow kill (an ACP harness's graceful close) cannot hold back exec's half-second one.
    private static void runOffThread(List<Claimed> claimed) {
        int started = 0;
        try {
            for (var claim : claimed) {
                if (THREADS_REFUSED_FOR_TEST.isBound()) throw new OutOfMemoryError("thread refused for a test");
                Thread.ofPlatform().daemon().name("turn-cancel").start(() -> run(claim));
                started++;
            }
        } finally {
            // A refused thread leaves its action, and those after it, never to run.
            for (var unstarted : claimed.subList(started, claimed.size())) unstarted.giveBack().run();
        }
    }

    private static void run(Claimed claim) {
        try {
            claim.action().run();
        } catch (RuntimeException e) {
            EventLogger.warn("agent", "Turn cancel action threw: %s".formatted(e));
        } finally {
            claim.giveBack().run();
        }
    }
}
