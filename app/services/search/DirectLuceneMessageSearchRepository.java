package services.search;

import com.google.errorprone.annotations.MustBeClosed;
import models.TaskRunMessage;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.MultiTermQuery;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.util.BytesRef;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.ConfigService;
import services.Tx;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

/**
 * Lucene 10 backed implementation of {@link MessageSearchRepository}.
 * Owns the per-scope SearcherManager dispatch that sits behind
 * {@link MessageSearch}; {@link SearchIndexRebuild} fills the index.
 *
 * <h2>Why direct over H2.FullTextLucene</h2>
 * H2 2.3.232's {@code FullTextLucene} was compiled against Lucene 9.x
 * and reads {@code TotalHits.value} as a public field. Lucene 10 made
 * that field private (now accessed via a getter), so H2.FullTextLucene
 * IllegalAccessError's at the first search query against a Lucene-10
 * classpath. Carrying H2.FullTextLucene means we can't move past
 * Lucene 9.12.3 until H2 ships a fix — uncertain timeline. Owning the
 * lifecycle ourselves removes that coupling permanently and gives the
 * Postgres path a clean unified implementation (the same direct repo
 * works against either dialect; only the disk location and crawl
 * source vary).
 *
 * <h2>Multi-scope (JCLAW-304)</h2>
 * Each {@link LuceneIndexer.Scope} maintains its own on-disk index
 * under {@code data/jclaw-lucene/<scope>/}. The id-only search path
 * ({@link #searchIds}) takes a scope explicitly and returns a list
 * of matching primary-key ids ordered by Lucene's relevance scoring;
 * callers hydrate entity rows from JPA. The legacy entity-typed
 * {@link #search(String, int)} path is preserved for the existing
 * {@code /api/task-runs/search} endpoint, which still wants
 * {@link TaskRunMessage} rows back directly.
 */
public final class DirectLuceneMessageSearchRepository implements MessageSearchRepository {

    /** {@inheritDoc} */
    @Override
    public void init() throws IOException {
        SearchIndexRebuild.prepare();
    }

    /** {@inheritDoc} */
    @Override
    public List<TaskRunMessage> search(String query, int limit) throws IOException {
        var ids = searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, query, limit);
        if (ids.isEmpty()) return List.of();
        return taskRunMessagesInOrder(ids);
    }

    /** {@inheritDoc} */
    @Override
    public List<Long> searchIds(LuceneIndexer.Scope scope, String query, int limit) throws IOException {
        if (query == null || query.isBlank()) return List.of();
        var sm = LuceneIndexer.searcherManager(scope);
        if (sm == null) return List.of();
        return collectMatchingIds(scope, sm, query, limit);
    }

    /** {@inheritDoc} */
    @Override
    public List<ScoredId> searchMemoryIds(String agentId, String query, int limit, IdFilter filter)
            throws IOException {
        if (query == null || query.isBlank() || agentId == null || filter.passesNothing()) return List.of();
        var sm = LuceneIndexer.searcherManager(LuceneIndexer.Scope.MEMORY);
        if (sm == null) return List.of();
        return normalizeByTop(collectScored(LuceneIndexer.Scope.MEMORY, sm, query, agentId, filter, limit, false));
    }

    /** {@inheritDoc} */
    @Override
    public List<Long> searchScrapePageIds(Collection<Long> scrapeIds, String query, int limit) throws IOException {
        if (query == null || query.isBlank() || scrapeIds.isEmpty()) return List.of();
        var sm = LuceneIndexer.searcherManager(LuceneIndexer.Scope.SCRAPE_PAGE);
        var content = buildContentQuery(query, true);
        if (sm == null || content == null) return List.of();
        var owners = scrapeIds.stream().map(id -> new BytesRef(String.valueOf(id))).toList();
        var owned = new BooleanQuery.Builder()
                .add(content, BooleanClause.Occur.MUST)
                .add(new TermInSetQuery(LuceneIndexer.OWNER_FIELD, owners), BooleanClause.Occur.FILTER)
                .build();
        return topHits(LuceneIndexer.Scope.SCRAPE_PAGE, sm, owned, limit, false).stream().map(ScoredId::id).toList();
    }

    /**
     * JCLAW-555: KNN recall leg for the Lucene HNSW vector backend (H2 / any
     * non-Postgres dialect). Returns up to {@code k} memory ids nearest to
     * {@code queryVector} by cosine similarity, restricted to {@code agentId}'s
     * documents via the exact-match {@link LuceneIndexer#OWNER_FIELD} pre-filter
     * (memories never cross agents). Docs without a
     * {@link LuceneIndexer#VECTOR_FIELD} simply aren't in the KNN graph — rows
     * whose embedding generation failed degrade to FTS-only matching.
     *
     * <p>Static rather than part of {@link MessageSearchRepository}: the KNN leg
     * exists only on the Lucene backend (Postgres runs pgvector inside SQL), so
     * putting it on the dialect-shared interface would force a meaningless
     * implementation on {@link PostgresMessageSearchRepository}. Raw
     * best-first-ordered scores are returned; the caller fuses ranks via RRF
     * (rank-based — the raw score scale never matters).
     */
    public static List<ScoredId> searchMemoryIdsByVector(String agentId, float[] queryVector, int k)
            throws IOException {
        return searchMemoryIdsByVector(agentId, queryVector, k, IdFilter.NONE);
    }

    /**
     * As {@link #searchMemoryIdsByVector(String, float[], int)}, returning only ids {@code filter} passes
     * (JF-147, JF-1060). The filter rides the pre-filter, so the k nearest are the k nearest it passes.
     */
    public static List<ScoredId> searchMemoryIdsByVector(String agentId, float[] queryVector, int k,
                                                         IdFilter filter) throws IOException {
        if (agentId == null || queryVector == null || k <= 0 || filter.passesNothing()) return List.of();
        var sm = LuceneIndexer.searcherManager(LuceneIndexer.Scope.MEMORY);
        if (sm == null) return List.of();
        var q = new KnnFloatVectorQuery(LuceneIndexer.VECTOR_FIELD, queryVector, k,
                filtered(new TermQuery(new Term(LuceneIndexer.OWNER_FIELD, agentId)), filter));
        refresh(LuceneIndexer.Scope.MEMORY, sm);
        var out = new ArrayList<ScoredId>(k);
        try (var leased = lease(LuceneIndexer.Scope.MEMORY, sm)) {
            var searcher = leased.get();
            var top = searcher.search(q, k);
            var storedFields = searcher.storedFields();
            for (var sd : top.scoreDocs) {
                var raw = storedFields.document(sd.doc).get(LuceneIndexer.ID_FIELD);
                if (raw == null) continue;
                try {
                    out.add(new ScoredId(Long.parseLong(raw), sd.score));
                } catch (NumberFormatException _) {
                    // Skip malformed ids; partial results beat failing the query.
                }
            }
        }
        return out;
    }

    private static List<Long> collectMatchingIds(LuceneIndexer.Scope scope, SearcherManager sm, String query, int limit) throws IOException {
        return collectScored(scope, sm, query, null, IdFilter.NONE, limit, true).stream().map(ScoredId::id).toList();
    }

    private static Query filtered(Query query, IdFilter filter) {
        if (!filter.keepOnly() && filter.ids().isEmpty()) return query;
        var terms = filter.ids().stream().map(id -> new BytesRef(String.valueOf(id))).toList();
        return new BooleanQuery.Builder()
                .add(query, BooleanClause.Occur.MUST)
                .add(new TermInSetQuery(LuceneIndexer.ID_FIELD, terms),
                        filter.keepOnly() ? BooleanClause.Occur.FILTER : BooleanClause.Occur.MUST_NOT)
                .build();
    }

    /** The index-time analyzer itself, not a matching copy (JCLAW-1052): query tokens have to
     *  line up with indexed terms, and a divergence returns nothing rather than failing. */
    private static final Analyzer CONTENT_ANALYZER = LuceneIndexer.ANALYZER;

    /** Max index terms a single prefix token expands to (scored). Bounds the work
     *  on a large corpus while keeping BM25 scoring for the recall relevance floor. */
    private static final int MAX_PREFIX_EXPANSIONS = 50;

    /** Below this length a token matches exactly — a 1-char prefix would match
     *  almost everything and carry no signal. */
    static final int MIN_PREFIX_LEN = 2;

    /**
     * Build the content-field query from free text: tokenize with the index-time
     * analyzer, then match each token as a bounded, scored {@link PrefixQuery} so a
     * partial term surfaces its longer forms — "pho" finds "phone".
     *
     * <p>Partial matching is now the only thing the prefix contributes. It was introduced
     * for possessives and plurals too, and the analyzer took both over in JCLAW-1052:
     * measured against the shipped analyzer, plain term matching alone already resolves
     * "marissa" to "Marissa's" (the possessive filter) and "phones" to "phone" (KStem).
     * Only "pho" still needs it — 0 hits as a term, 2 as a prefix — so the prefix stays,
     * on a narrower justification than it was added with.
     *
     * <p>Tokens shorter than {@link #MIN_PREFIX_LEN} match exactly. {@code requireAll} ANDs
     * the tokens (admin filter — all must appear), else ORs them (agent recall — any token,
     * then relevance-ranked + floored). Returns {@code null} when the query yields no
     * usable tokens (only punctuation, say: the analyzer drops no words).
     */
    private static @Nullable Query buildContentQuery(String query, boolean requireAll) throws IOException {
        var terms = distinctCapped(analyzeToTerms(query));
        if (terms.isEmpty()) return null;
        var occur = requireAll ? BooleanClause.Occur.MUST : BooleanClause.Occur.SHOULD;
        var b = new BooleanQuery.Builder();
        for (var t : terms) {
            Query tq = t.length() >= MIN_PREFIX_LEN
                    ? new PrefixQuery(new Term(LuceneIndexer.CONTENT_FIELD, t),
                            new MultiTermQuery.TopTermsScoringBooleanQueryRewrite(MAX_PREFIX_EXPANSIONS))
                    : new TermQuery(new Term(LuceneIndexer.CONTENT_FIELD, t));
            b.add(tq, occur);
        }
        return b.build();
    }

    /**
     * Cap on distinct query terms. Each term is one clause of the content query and Lucene
     * refuses a BooleanQuery past 1024 clauses; a 16k-character user message produced more
     * than that and recall failed outright (JCLAW-1200). A long message opens with its ask,
     * so the first terms are kept; the rest is quoted material that only dilutes the ranking.
     */
    static final int MAX_QUERY_TERMS = 256;

    private static List<String> distinctCapped(List<String> terms) {
        return terms.stream().distinct().limit(MAX_QUERY_TERMS).toList();
    }

    /** Run {@link #CONTENT_ANALYZER} over {@code text} and collect the emitted
     *  tokens (lowercased and stemmed; no stopword is dropped). */
    static List<String> analyzeToTerms(String text) throws IOException {
        var terms = new ArrayList<String>();
        try (var ts = CONTENT_ANALYZER.tokenStream(LuceneIndexer.CONTENT_FIELD, text)) {
            var attr = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) terms.add(attr.toString());
            ts.end();
        }
        return terms;
    }

    /**
     * As collectMatchingIds, but when {@code agentKey} is non-null the parsed
     * content query is AND-ed with an exact-match term on
     * {@link LuceneIndexer#OWNER_FIELD}, so only that owner's docs match (the
     * per-agent {@link LuceneIndexer.Scope#MEMORY} scope). A null
     * {@code agentKey} searches unfiltered. Only ids {@code filter} passes match.
     */
    private static List<ScoredId> collectScored(LuceneIndexer.Scope scope, SearcherManager sm, String query,
                                                @Nullable String agentKey, IdFilter filter, int limit,
                                                boolean requireAll) throws IOException {
        // Prefix-match each query token (see buildContentQuery) rather than the
        // free-form QueryParser: operators typing free text get partial-word matching,
        // and stray Lucene operator characters can't ParseException the query out from
        // under the UI. Possessives and plurals are the analyzer's job since JCLAW-1052.
        Query content = buildContentQuery(query, requireAll);
        if (content == null) return List.of(); // no usable tokens, e.g. only punctuation
        Query q = content;
        if (agentKey != null) {
            q = new BooleanQuery.Builder()
                    .add(content, BooleanClause.Occur.MUST)
                    .add(new TermQuery(new Term(LuceneIndexer.OWNER_FIELD, agentKey)),
                            BooleanClause.Occur.MUST)
                    .build();
        }
        // JCLAW-532: on agent-scoped recall (agentKey != null) keep only hits
        // within a fraction of the best match's score, so a long user message
        // can't pull loosely-related memories into the prompt. The admin
        // q-search (agentKey == null) keeps every match.
        return topHits(scope, sm, filtered(q, filter), limit, agentKey != null);
    }

    /**
     * Writes wait in memory, so on a full disk this is often what fails first, after which Lucene closes the index
     * (JF-1849). What {@code sm} held by then still answers, until {@link SearchIndexRebuild} has opened it again.
     */
    private static void refresh(LuceneIndexer.Scope scope, SearcherManager sm) throws IOException {
        try {
            // Blocking: maybeRefresh returns at once while another thread refreshes, and this search would then miss
            // what was written just before it. Cheap when nothing changed.
            sm.maybeRefreshBlocking();
        } catch (AlreadyClosedException _) {
            // Closed by a failure before this one, or replaced since, which lease() sees to.
        } catch (IOException e) {
            if (!LuceneIndexer.closedByAFailure(scope)) throw e;
        }
    }

    /** @param floored whether hits scoring below {@link #recallMinScoreRatio} of the best one's are dropped */
    private static List<ScoredId> topHits(LuceneIndexer.Scope scope, SearcherManager sm, Query q, int limit,
                                          boolean floored) throws IOException {
        refresh(scope, sm);

        var out = new ArrayList<ScoredId>(limit);
        try (var leased = lease(scope, sm)) {
            var searcher = leased.get();
            var top = searcher.search(q, limit);
            var storedFields = searcher.storedFields();
            var sds = top.scoreDocs;
            var scores = new float[sds.length];
            IntStream.range(0, sds.length).forEach(i -> scores[i] = sds[i].score);
            int keep = floored ? recallFloorCount(scores, recallMinScoreRatio()) : sds.length;
            for (int i = 0; i < keep; i++) {
                var doc = storedFields.document(sds[i].doc);
                var raw = doc.get(LuceneIndexer.ID_FIELD);
                if (raw == null) continue;
                try {
                    out.add(new ScoredId(Long.parseLong(raw), sds[i].score));
                } catch (NumberFormatException _) {
                    // Skip rows with malformed id values; partial results
                    // beat failing the whole query.
                }
            }
        }
        return out;
    }

    /**
     * JCLAW-532: normalize raw Lucene scores (already descending, best-first) to
     * {@code [0,1]} against the top hit, so the strongest match is {@code 1.0} and
     * the recall caller can blend a real relevance score with importance instead
     * of using rank position. Pure and public so it's unit-testable without a
     * live index. A non-positive top score (degenerate/constant-score query)
     * yields a uniform {@code 1.0} rather than dividing by zero.
     */
    public static List<ScoredId> normalizeByTop(List<ScoredId> rawDesc) {
        if (rawDesc.isEmpty()) return rawDesc;
        double topScore = rawDesc.getFirst().score();
        if (topScore <= 0.0) {
            return rawDesc.stream().map(s -> new ScoredId(s.id(), 1.0)).toList();
        }
        return rawDesc.stream().map(s -> new ScoredId(s.id(), s.score() / topScore)).toList();
    }

    /**
     * JCLAW-532: agent-recall relevance floor, expressed as a fraction of the top
     * hit's score (0 or negative disables). Hits scoring below
     * {@code topScore * ratio} are dropped from recall so loosely-related
     * memories don't crowd the prompt. Tunable via {@code memory.recall.minScoreRatio}.
     */
    private static double recallMinScoreRatio() {
        return ConfigService.getDouble("memory.recall.minScoreRatio", 0.2);
    }

    /**
     * Number of leading entries in a descending-sorted score array that clear the
     * relevance floor ({@code scores[0] * ratio}). Public and pure so the floor
     * decision is unit-testable without standing up a Lucene index (the end-to-end
     * search path needs the JVM-global index opened and wiped — see JCLAW-428).
     */
    public static int recallFloorCount(float[] scoresDesc, double ratio) {
        if (ratio <= 0.0 || scoresDesc.length == 0) return scoresDesc.length;
        var floor = (float) (scoresDesc[0] * ratio);
        int n = 0;
        for (float s : scoresDesc) {
            if (s >= floor) n++;
            else break;
        }
        return n;
    }

    /** The rows of {@code ids}, each with its run and task, in the order Lucene ranked them. */
    static List<TaskRunMessage> taskRunMessagesInOrder(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        var rows = Tx.run(() -> JPA.em()
                .createQuery("SELECT m FROM TaskRunMessage m JOIN FETCH m.taskRun r JOIN FETCH r.task "
                        + "WHERE m.id IN :ids", TaskRunMessage.class)
                .setParameter("ids", ids)
                .getResultList());
        var byId = HashMap.<Long, TaskRunMessage>newHashMap(rows.size());
        for (var row : rows) byId.put(row.id, row);
        return ids.stream().map(byId::get).filter(Objects::nonNull).toList();
    }

    /**
     * Pairs a {@link SearcherManager#acquire()} with its matching
     * {@link SearcherManager#release} so callers can use
     * try-with-resources around the lease.
     */
    private static final class LeasedSearcher implements AutoCloseable {
        private final SearcherManager sm;
        private final IndexSearcher searcher;

        @MustBeClosed
        LeasedSearcher(SearcherManager sm) throws IOException {
            this.sm = sm;
            this.searcher = sm.acquire();
        }

        IndexSearcher get() {
            return searcher;
        }

        @Override
        public void close() throws IOException {
            sm.release(searcher);
        }
    }

    /** A lease of {@code sm}, or of its successor when {@code scope} was opened again since {@code sm} was looked up. */
    @MustBeClosed
    private static LeasedSearcher lease(LuceneIndexer.Scope scope, SearcherManager sm) throws IOException {
        try {
            return new LeasedSearcher(sm);
        } catch (AlreadyClosedException e) {
            var successor = LuceneIndexer.searcherManager(scope);
            if (successor == null || successor == sm) throw e;
            return new LeasedSearcher(successor);
        }
    }

    /** {@inheritDoc} */
    @Override
    public String dialectName() {
        return "lucene";
    }
}
