package utils;

import java.sql.SQLException;

/**
 * Tells a unique-key violation from every other database error: the one failure an insert of a row that may already
 * exist treats as having lost the race to a concurrent insert. Anything else, a lock timeout or a closed database
 * included, is a real error its caller must not take for "already there".
 */
public final class UniqueViolations {

    /** SQLSTATE class 23 (integrity constraint violation), subclass 505: a duplicate key. */
    private static final String UNIQUE_VIOLATION = "23505";

    private UniqueViolations() {}

    /** Whether {@code e}, or an exception in its cause chain, is a {@link SQLException} reporting a duplicate key. */
    public static boolean causedBy(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && UNIQUE_VIOLATION.equals(sql.getSQLState())) return true;
        }
        return false;
    }
}
