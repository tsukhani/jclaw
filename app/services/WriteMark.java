package services;

import org.hibernate.resource.jdbc.spi.StatementInspector;

/**
 * Marks the thread whenever Hibernate prepares a statement that may write, so {@link DoomedTransaction} reports only a
 * doomed transaction that saved or tried to save something (JF-1084). Hibernate creates it from
 * {@code hibernate.session_factory.statement_inspector} in {@code conf/application.conf}.
 *
 * <p>A statement may write unless its first word is {@code SELECT}: a {@code WITH}, a leading comment or anything else
 * counts, erring toward reporting. It runs on every statement, so it uses no regex and allocates nothing.
 *
 * <p>Framework classes only, as {@link DoomedTransaction} explains.
 */
public final class WriteMark implements StatementInspector {

    private static final ThreadLocal<Boolean> MARKED = new ThreadLocal<>();

    @Override
    public String inspect(String sql) {
        if (writes(sql)) MARKED.set(Boolean.TRUE);
        return sql;
    }

    /** Whether {@code sql} may write: its first word, after leading whitespace, is anything but {@code SELECT}. */
    public static boolean writes(String sql) {
        var i = 0;
        var length = sql.length();
        while (i < length && Character.isWhitespace(sql.charAt(i))) i++;
        if (!sql.regionMatches(true, i, "select", 0, 6)) return true;
        var after = i + 6;
        return after < length && isWordPart(sql.charAt(after));
    }

    /** Whether this thread prepared a statement that may write since the mark was last cleared. */
    public static boolean isSet() {
        return Boolean.TRUE.equals(MARKED.get());
    }

    /** Clears the mark, as a transaction or an invocation begins, so none leaks into the next on a reused thread. */
    public static void clear() {
        MARKED.set(Boolean.FALSE);
    }

    private static boolean isWordPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}
