import play.db.jpa.JPA;

/**
 * {@code TransactionalUnitTest} commits a test's transaction after the test's own {@code @AfterEach} methods, so a
 * scheduler call the test deferred (JCLAW-1515) and never committed would fire then, after the test's cleanup.
 */
public final class DeferredSchedulerCalls {

    private DeferredSchedulerCalls() {}

    /** Roll back the test's open transaction, dropping its deferred calls, and begin a fresh one. */
    public static void discard() {
        var tx = JPA.em().getTransaction();
        if (!tx.isActive()) return;
        tx.rollback();
        tx.begin();
    }
}
