package services.search;

import java.util.Collection;
import java.util.List;

/**
 * Which ids a memory search may return, applied before it ranks so its limit fills from the rest: every id but
 * {@code ids}, or only {@code ids} (JF-147, JF-1060). Only a keep list holds against a row written after it was read,
 * so a search that must never return a row the list did not name keeps.
 */
public record IdFilter(boolean keepOnly, List<Long> ids) {

    public static final IdFilter NONE = new IdFilter(false, List.of());

    public IdFilter {
        ids = List.copyOf(ids);
    }

    public static IdFilter excluding(Collection<Long> ids) {
        return new IdFilter(false, List.copyOf(ids));
    }

    public static IdFilter keeping(Collection<Long> ids) {
        return new IdFilter(true, List.copyOf(ids));
    }

    /** Whether no id can pass: a keep list of none. */
    public boolean passesNothing() {
        return keepOnly && ids.isEmpty();
    }
}
