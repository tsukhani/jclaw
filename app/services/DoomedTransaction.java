package services;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.db.jpa.JPA;

import java.util.function.Consumer;

/**
 * A JPA transaction that an error caught inside it doomed after it saved or tried to save something. Hibernate marks a
 * transaction rollback-only when it converts a database error, and the play1 fork's {@code withTransaction} and
 * {@code closeTx} then roll it back without an error, so code that caught the error would report as saved writes that
 * were lost (JF-1084). {@code Tx.run} and {@link DoomedTransactionPlugin} turn that into a visible error; a doomed
 * transaction that wrote nothing lost nothing, and stays quiet.
 *
 * <p>Framework classes only: Play compiles a {@code conf/play.plugins} entry, with every application class it reaches,
 * before the application, and the plugin reaches this class (docs/agents/telemetry.md).
 */
public final class DoomedTransaction {

    public static final String MESSAGE =
            "The changes were not saved: an error caught inside the transaction doomed it, so it rolled back.";

    /** Where {@link #report} sends its line: {@code EventLogger} installs itself, which this class may not name. */
    @SuppressWarnings("java:S3077") // a sink installed whole, never changed in place
    private static volatile @Nullable Consumer<String> sink;

    private DoomedTransaction() {}

    /** Sends each later {@link #report} line to {@code eventSink}. */
    public static void reportTo(Consumer<String> eventSink) {
        sink = eventSink;
    }

    /** Records {@code line} as an error: through the installed sink, or {@code play.Logger} until one is installed. */
    static void report(String line) {
        var to = sink;
        if (to == null) Logger.error("%s", line);
        else to.accept(line);
    }

    /**
     * Whether this thread holds a transaction marked rollback-only that saved or tried to save something. A context no
     * code touched is a placeholder with no entity manager behind it, and this leaves it one (PF-106): an untouched
     * block or request costs a map lookup.
     */
    public static boolean onThisThread() {
        for (var context : JPA.currentEntityManager.get().values()) {
            if (!context.materialized || context.readonly) continue;
            var em = context.entityManager;
            var tx = em.getTransaction();
            if (tx.isActive() && tx.getRollbackOnly() && saved(em)) return true;
        }
        return false;
    }

    /**
     * Whether the doomed transaction prepared a statement that may write, or holds a change it never flushed. Asked only
     * once a transaction is doomed: {@code isDirty} checks every entity in the session.
     */
    private static boolean saved(EntityManager em) {
        if (WriteMark.isSet()) return true;
        try {
            return em.unwrap(Session.class).isDirty();
        } catch (RuntimeException _) {
            // A session that cannot tell may hold changes the rollback lost.
            return true;
        }
    }
}
