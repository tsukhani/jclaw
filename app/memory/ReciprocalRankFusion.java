package memory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Reciprocal Rank Fusion (JCLAW-555, shared with JCLAW-527): combines two or
 * more ranked id lists into one ranking without comparing raw scores. Each
 * list contributes {@code 1 / (k + rank)} for every id it contains (rank is
 * 1-based); ids appearing in multiple lists accumulate. This sidesteps the
 * incomparable-score-scales problem the old weighted sum had (unbounded
 * ts_rank vs bounded cosine on Postgres; BM25 vs cosine on Lucene).
 *
 * <p>Deliberately backend-agnostic and pure: the H2 path fuses Lucene FTS +
 * Lucene KNN legs, and the Postgres retrieval rework (JCLAW-527) fuses
 * ts_rank + pgvector legs through this same helper — fusion is written once,
 * above the backend seam, so dev/test exercise the same logic as production.
 */
public final class ReciprocalRankFusion {

    /**
     * The conventional RRF constant; dampens the impact of top ranks.
     *
     * <p>Correct when a caller consumes the output as a <em>ranking</em>. Memory recall
     * consumes the scores as magnitudes and deliberately overrides this — see
     * {@link JpaMemoryStore#DEFAULT_RECALL_RRF_K} before restoring 60 there.
     */
    public static final int DEFAULT_K = 60;

    /** One fused hit: the id and its top-normalized fused score in (0, 1]. */
    public record Ranked(long id, double score) {}

    private ReciprocalRankFusion() {}

    /**
     * Fuse ranked id lists (each best-first) into a single best-first ranking.
     * Scores are normalized against the top fused score so the strongest hit
     * is {@code 1.0} — matching the relevance contract of
     * {@link MemoryStore.MemoryEntry#relevance()} (JCLAW-532). Empty input
     * lists contribute nothing; an entirely empty input yields an empty result.
     */
    @SafeVarargs
    public static List<Ranked> fuse(int k, List<Long>... rankedLists) {
        // k < 0 makes the first term 1.0/0 = Infinity, and the normalization below then yields
        // NaN for the top hit and 0.0 for the rest — one id pinned above every other (JCLAW-970).
        int safeK = Math.max(0, k);
        var scores = new HashMap<Long, Double>();
        for (var list : rankedLists) {
            IntStream.range(0, list.size())
                    .forEach(i -> scores.merge(list.get(i), 1.0 / (safeK + i + 1), Double::sum));
        }
        if (scores.isEmpty()) return List.of();
        var fused = new ArrayList<>(scores.entrySet());
        // Descending by fused score; ties broken by id for deterministic output.
        fused.sort((a, b) -> {
            int byScore = Double.compare(b.getValue(), a.getValue());
            return byScore == 0 ? Long.compare(a.getKey(), b.getKey()) : byScore;
        });
        double top = fused.getFirst().getValue();
        return fused.stream().map(e -> new Ranked(e.getKey(), e.getValue() / top)).toList();
    }
}
