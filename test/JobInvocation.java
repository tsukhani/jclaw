import play.Invoker;
import play.db.jpa.JPA;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/** Runs a body as Play runs a job's, to see what its invocation context opens around it. */
public final class JobInvocation {

    private JobInvocation() {}

    /** Whether a job's body, run as Play runs it with {@code context}, finds a transaction open. */
    public static boolean findsATransaction(Invoker.InvocationContext context) throws InterruptedException {
        var inside = new AtomicReference<Boolean>();
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofPlatform().start(() -> {
            Invoker.InvocationContext.current.set(context);
            try {
                inside.set(JPA.withinFilter(JPA::isInsideTransaction));
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                Invoker.InvocationContext.current.remove();
            }
        });
        if (!thread.join(Duration.ofSeconds(30))) throw new IllegalStateException("the job body did not finish in 30 s");
        if (failure.get() != null) throw new IllegalStateException(failure.get());
        return inside.get();
    }
}
