package services.search;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What JClaw last did to the search index since it started, and how far that rebuild has got: the answer of {@code GET /api/search/index}
 * and the data of the {@code search.index} event. Kept by the process alone ({@link SearchIndexRebuild#state()}), so the
 * next start begins with its own.
 *
 * @param scopes      the parts this rebuild covers, in the order it takes them. A start's never holds {@code MEMORY},
 *                    which is rebuilt before JClaw answers, or a part whose table is empty
 * @param startedAt   when JClaw found a part short, which also tells one rebuild from another; null when none was
 * @param tookSeconds whole seconds, rounded down, from the first part's first row; null until the rebuild has finished
 * @param secondsLeft see {@link SearchIndexRebuild#secondsLeft}
 * @param error       the system's own words for why the rebuild failed or the index did not open; can name a path
 * @param memoryError as {@code error}, for the memory index's rebuild at the start
 */
public record SearchIndexState(Phase phase, List<Part> scopes, @Nullable Instant startedAt, @Nullable Instant finishedAt,
                               @Nullable Long tookSeconds, @Nullable Long secondsLeft, @Nullable String error,
                               @Nullable String memoryError) {

    public enum Phase {
        /** This start found every part whole, or empty. */
        IDLE,
        REBUILDING,
        FINISHED,
        /** Stopped at an error, short, until {@link SearchIndexRebuild#repairIfNeeded} tries again. */
        FAILED,
        /** No part could be opened, the memories' included, so every search finds nothing. */
        NOT_OPENED
    }

    /**
     * One part of the rebuild. {@code rows} is the table's count as the start began, and once {@code done} the rows the
     * rebuild went through, which rows written or deleted meanwhile can make another number.
     */
    public record Part(LuceneIndexer.Scope scope, long rows, long indexed, boolean done) {}

    static final SearchIndexState IDLE = new SearchIndexState(Phase.IDLE, List.of(), null, null, null, null, null, null);

    /** What an agent reads beside a search of a part that is still filling. It names no cause: a guest's turn can search. */
    public static final String REBUILDING_NOTE = "The search index is still being rebuilt, so matches can be missing here. "
            + "Search again later before you say that something does not exist.";

    /** The same for a part no rebuild is filling now. */
    public static final String INCOMPLETE_NOTE = "The search index is incomplete, so matches can be missing here. "
            + "Do not take an empty result as proof that something does not exist.";

    /** Whether one of {@code searched} is still filling, so the same search run later can find more. */
    public boolean stillFilling(LuceneIndexer.Scope... searched) {
        return phase == Phase.REBUILDING && missesPartOf(searched);
    }

    /** The line that goes to an agent with a search of {@code searched}; null when each of those parts is whole. */
    public @Nullable String agentNote(LuceneIndexer.Scope... searched) {
        if (stillFilling(searched)) return REBUILDING_NOTE;
        boolean memoriesShort = memoryError != null && List.of(searched).contains(LuceneIndexer.Scope.MEMORY);
        return phase == Phase.NOT_OPENED || memoriesShort || missesPartOf(searched) ? INCOMPLETE_NOTE : null;
    }

    /** Whether a rebuild that failed left {@code scope} short. */
    boolean leftShort(LuceneIndexer.Scope scope) {
        return phase == Phase.FAILED && missesPartOf(scope) || memoryError != null && scope == LuceneIndexer.Scope.MEMORY;
    }

    private boolean missesPartOf(LuceneIndexer.Scope... searched) {
        var wanted = List.of(searched);
        return scopes.stream().anyMatch(part -> !part.done() && wanted.contains(part.scope()));
    }

    /** The whole state as an event's data, null fields included. */
    Map<String, Object> asEvent() {
        var data = new LinkedHashMap<String, Object>();
        data.put("phase", phase);
        data.put("scopes", scopes);
        data.put("startedAt", startedAt);
        data.put("finishedAt", finishedAt);
        data.put("tookSeconds", tookSeconds);
        data.put("secondsLeft", secondsLeft);
        data.put("error", error);
        data.put("memoryError", memoryError);
        return data;
    }
}
