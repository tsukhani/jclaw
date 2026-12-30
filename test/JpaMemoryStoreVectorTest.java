import agents.DangerousActionGate;
import agents.ToolContext;
import memory.JpaMemoryStore;
import memory.MemoryProvenance;
import memory.MemoryStore;
import memory.MemoryStore.EmbedOutcome;
import memory.MemoryStoreFactory;
import models.Agent;
import models.Memory;
import models.MemoryAuthorType;
import models.MemoryScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.ConfigService;
import services.ConversationService;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;
import services.search.MessageSearchTestHooks;
import tools.MemoryTool;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JCLAW-555: store-then-recall through the Lucene HNSW vector backend — the
 * dialect the bundled H2 (all dev/test, default prod) routes to. Uses the real
 * Lucene index (opened and wiped through LuceneTestIndex, JCLAW-428) and canned
 * embeddings via the {@link JpaMemoryStore#setEmbedderForTest} seam, so no LLM
 * provider is needed. The store is constructed directly with {@code (vectorEnabled=true,
 * isPostgres=false)} instead of flipping process-global config.
 */
class JpaMemoryStoreVectorTest extends TransactionalUnitTest {

    private static final String BERLIN = "The user lives in Berlin and enjoys hiking";
    private static final String VIM = "Favorite editor is Vim with a dark theme";
    private static final String FINANCE = "Quarterly finance report is due in October";
    /** Deliberately absent from the canned map — stores with NO vector doc. */
    private static final String DEPLOY = "The deploy pipeline requires manual approval";
    /** Lexically matches NOTHING stored — only the KNN leg can recall via it. */
    private static final String NONSENSE_QUERY = "zebra quix flurble";
    /** Lexically overlaps the Berlin memory — exercises FTS + KNN fusion. */
    private static final String BERLIN_QUERY = "hiking in Berlin";
    /** Lexically overlaps only DEPLOY; its vector is far from every memory. */
    private static final String DEPLOY_QUERY = "deploy pipeline";
    /**
     * Lexically matches only the Vim memory while its vector points at
     * Berlin/finance. Single token on purpose: the unit lane's FTS leg is the
     * substring-LIKE fallback ({@code MessageSearch.activeDialect() == "none"}),
     * so the query must be a literal substring of the stored text.
     */
    private static final String VIM_NEAR_BERLIN_QUERY = "Vim";

    /**
     * Canned 4-dim embeddings. Berlin-ish vectors cluster on the first axis,
     * Vim on the second. The nonsense query is deliberately near Berlin so a
     * hit proves the vector leg (no lexical overlap exists). Unmapped text
     * returns null — the "embedding unavailable" degradation path.
     */
    private static final Map<String, float[]> EMBEDDINGS = Map.of(
            BERLIN, new float[] {1f, 0f, 0f, 0f},
            VIM, new float[] {0f, 1f, 0f, 0f},
            FINANCE, new float[] {0.95f, 0.05f, 0f, 0f},
            NONSENSE_QUERY, new float[] {0.9f, 0.1f, 0f, 0f},
            BERLIN_QUERY, new float[] {0.85f, 0.15f, 0f, 0f},
            DEPLOY_QUERY, new float[] {0f, 0f, 1f, 0f},
            VIM_NEAR_BERLIN_QUERY, new float[] {0.9f, 0.1f, 0f, 0f});

    private MemoryStore store;

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        JpaMemoryStore.setEmbedderForTest(EMBEDDINGS::get);
        store = new JpaMemoryStore(true, false);
    }

    @AfterEach
    void teardown() {
        JpaMemoryStore.setEmbedderForTest(null);
        LuceneTestIndex.release();
    }

    /** Create a real agent (memories carry a real FK, JCLAW-537). */
    private String agentId(String name) {
        var a = new Agent();
        a.name = name;
        a.modelProvider = "openrouter";
        a.modelId = "gpt-4.1";
        a.save();
        return String.valueOf(a.id);
    }

    // --- JCLAW-921: a metadata edit must not evict the vector ---

    /**
     * NONSENSE_QUERY shares no words with any stored memory, so it can only be recalled
     * through the KNN leg. If an edit strips the vector, this recall goes empty while
     * FTS keeps working — which is precisely why the loss was invisible in production.
     */
    private boolean knnStillFinds(String agent, String text) {
        return store.search(agent, NONSENSE_QUERY, 10).stream().anyMatch(e -> e.text().equals(text));
    }

    @Test
    void adjustingImportanceKeepsTheMemoryInKnnRecall() {
        var agent = agentId("vec-importance-edit");
        var id = store.store(agent, BERLIN, "fact", 0.6);
        assertTrue(knnStillFinds(agent, BERLIN), "precondition: the vector is indexed");

        // What the Memories page does when an operator nudges importance.
        var m = (Memory) Memory.findById(Long.valueOf(id));
        m.importance = 0.95;
        m.save();

        assertTrue(knnStillFinds(agent, BERLIN),
                "an importance edit must not strip the vector — the document does not even carry importance");
    }

    @Test
    void changingCategoryKeepsTheMemoryInKnnRecall() {
        var agent = agentId("vec-category-edit");
        var id = store.store(agent, BERLIN, "fact", 0.6);

        var m = (Memory) Memory.findById(Long.valueOf(id));
        m.category = "core";
        m.save();

        assertTrue(knnStillFinds(agent, BERLIN), "category is not an indexed field either");
    }

    @Test
    void supersessionStillRemovesTheMemoryFromRecall() {
        // The skip must not swallow the one update that genuinely has to touch the index.
        var agent = agentId("vec-supersede");
        var id = store.store(agent, BERLIN, "fact", 0.6);
        assertTrue(knnStillFinds(agent, BERLIN));

        var m = (Memory) Memory.findById(Long.valueOf(id));
        m.supersede(999_999L);

        assertFalse(knnStillFinds(agent, BERLIN),
                "a superseded memory must leave the index even though its text never changed");
    }

    @Test
    void knnRecallsSemanticMatchWithZeroLexicalOverlap() {
        var agent = agentId("vec-knn");
        store.store(agent, BERLIN, "fact", 0.6);
        store.store(agent, VIM, "preference", 0.6);

        var results = store.search(agent, NONSENSE_QUERY, 5);

        // No stored text contains any query token — only the KNN leg can match.
        assertFalse(results.isEmpty(), "vector leg must recall despite zero lexical overlap");
        assertEquals(BERLIN, results.getFirst().text(),
                "the cosine-nearest memory must rank first");
    }

    @Test
    void hybridFusionRanksTheDoublyMatchedMemoryFirst() {
        var agent = agentId("vec-fuse");
        store.store(agent, BERLIN, "fact", 0.6);
        store.store(agent, VIM, "preference", 0.6);

        var results = store.search(agent, BERLIN_QUERY, 5);

        assertFalse(results.isEmpty());
        assertEquals(BERLIN, results.getFirst().text(),
                "memory matched by both FTS and KNN legs must fuse to the top");
        assertEquals(1.0, results.getFirst().relevance(), 1e-9,
                "fused relevance is top-normalized (JCLAW-532 contract)");
        // KNN returns the k nearest regardless of distance, so Vim rides along
        // as a lower-ranked hit — verify it never outranks the double match.
        if (results.size() > 1) {
            assertEquals(VIM, results.get(1).text());
            assertTrue(results.get(1).relevance() < 1.0);
        }
    }

    @Test
    void recallNeverCrossesAgents() {
        var mine = agentId("vec-mine");
        var other = agentId("vec-other");
        store.store(mine, BERLIN, "fact", 0.6);
        // FINANCE's vector is deliberately the closest to the nonsense query —
        // if the agent filter leaked, it would win the KNN ranking.
        store.store(other, FINANCE, "fact", 0.9);

        var results = store.search(mine, NONSENSE_QUERY, 5);

        assertFalse(results.isEmpty());
        assertTrue(results.stream().noneMatch(e -> e.text().equals(FINANCE)),
                "another agent's memory must never surface (per-agent privacy)");
        assertEquals(BERLIN, results.getFirst().text());
    }

    @Test
    void unavailableQueryEmbeddingDegradesToTextSearch() {
        var agent = agentId("vec-degrade");
        store.store(agent, BERLIN, "fact", 0.6);

        // "Berlin" is not in the canned map → null embedding → FTS/LIKE path.
        var results = store.search(agent, "Berlin", 5);

        assertEquals(1, results.size(), "text search must still recall when embeddings are unavailable");
        assertEquals(BERLIN, results.getFirst().text());
    }

    @Test
    void storeOnH2WithVectorEnabledNeverTouchesPgvectorSql() {
        // The pre-555 gap: the raw `::vector` UPDATE ran on any dialect when the
        // flag was on, failing on every H2 store. Post-555 the H2 branch indexes
        // into Lucene instead — a successful store with a mapped embedding plus
        // a successful KNN recall is the positive proof the path never needs
        // Postgres syntax.
        var agent = agentId("vec-h2");
        var id = store.store(agent, BERLIN, "fact", 0.6);
        assertNotNull(id);
        assertEquals(1, store.list(agent).size());
        assertFalse(store.search(agent, NONSENSE_QUERY, 5).isEmpty());
    }

    @Test
    void storeWithoutEmbeddingDegradesToFtsOnlyRecall() {
        // DEPLOY has no canned vector: the store must skip vector indexing
        // (never fail the write) and, because no doc carries a vector, the KNN
        // leg comes back empty at search time — recall must return the pure
        // FTS ranking, relevance intact (JCLAW-532: top hit = 1.0).
        var agent = agentId("vec-ftsonly");
        var id = store.store(agent, DEPLOY, "fact", 0.6);
        assertNotNull(id, "an unavailable embedding must never fail the write");

        // DEPLOY_QUERY has a vector (the KNN leg runs) but only lexical overlap
        // can produce the hit — there is nothing in the KNN graph.
        var results = store.search(agent, DEPLOY_QUERY, 5);

        assertEquals(1, results.size(), "FTS leg alone must still recall");
        assertEquals(DEPLOY, results.getFirst().text());
        assertEquals(1.0, results.getFirst().relevance(), 1e-9,
                "FTS-only degradation keeps the normalized FTS score");
    }

    @Test
    void fusedResultsAreTruncatedToLimit() {
        // Legs deliberately disagree: the FTS leg (substring LIKE in this lane)
        // matches only Vim, while the KNN top-2 for the query vector are
        // finance (cos ≈ .998) then Berlin (cos ≈ .994). Union = 3 candidates,
        // limit = 2 — the fused list must be cut at the limit, dropping the
        // weakest (Berlin: KNN rank 2 only, 1/62, vs the rank-1 legs at 1/61).
        var agent = agentId("vec-limit");
        store.store(agent, BERLIN, "fact", 0.6);
        store.store(agent, VIM, "preference", 0.6);
        store.store(agent, FINANCE, "fact", 0.6);

        var results = store.search(agent, VIM_NEAR_BERLIN_QUERY, 2);

        assertEquals(2, results.size(), "fusion must honor the caller's limit");
        assertTrue(results.stream().noneMatch(e -> e.text().equals(BERLIN)),
                "the lowest-fused candidate is the one truncated");
        assertEquals(1.0, results.getFirst().relevance(), 1e-9);
    }

    @Test
    void staleIndexIdNeverLeaksAPhantomEntry() {
        // A KNN hit whose DB row no longer exists (stale index doc) must be
        // silently dropped at hydration — never surface as a phantom memory.
        var agent = agentId("vec-stale");
        store.store(agent, BERLIN, "fact", 0.6);
        // Plant a vector doc under this agent's key with an id that has no
        // Memory row; its vector is the closest to the query, so it tops the
        // KNN leg — the exact shape of an index left behind by a deleted row.
        LuceneIndexer.upsert(Scope.MEMORY,
                999_999L, "ghost row", agent, new float[] {0.95f, 0.05f, 0f, 0f});

        var results = store.search(agent, NONSENSE_QUERY, 5);

        assertEquals(1, results.size(), "only the real row may be returned");
        assertEquals(BERLIN, results.getFirst().text());
        assertTrue(results.stream().noneMatch(e -> e.id().equals("999999")),
                "the dangling index id must not hydrate into a result");
    }

    // ─── deferred embedding (JCLAW-807-follow-up) ─────────────────────────────

    @Test
    void storeDeferredPersistsRowButWritesNoEmbedding() {
        // The memory-auto-capture apply phase persists rows inside its write tx but
        // defers the (blocking) embedding to a post-commit pass. storeDeferred is the
        // row-only leg: the Memory row is durable immediately, but no vector is written.
        var agent = agentId("vec-defer");
        var id = store.storeDeferred(agent, BERLIN, "fact", 0.6);

        assertNotNull(id);
        assertEquals(1, store.list(agent).size(), "the row must be persisted immediately");
        // NONSENSE_QUERY has zero lexical overlap with BERLIN — only a KNN hit could
        // recall it, and storeDeferred wrote no vector, so the KNN leg stays empty.
        assertTrue(store.search(agent, NONSENSE_QUERY, 5).isEmpty(),
                "a deferred store leaves the row out of the KNN index until embedStored runs");
    }

    @Test
    void embedStoredWritesTheVectorForADeferredRow() {
        var agent = agentId("vec-embed");
        var id = store.storeDeferred(agent, BERLIN, "fact", 0.6);
        assertTrue(store.search(agent, NONSENSE_QUERY, 5).isEmpty(), "precondition: no vector yet");

        store.embedStored(id);

        // Same end state as the inline store() path (see knnRecallsSemanticMatch…):
        // the vector is now written, so the KNN leg recalls despite zero lexical overlap.
        var results = store.search(agent, NONSENSE_QUERY, 5);
        assertFalse(results.isEmpty(),
                "embedStored must write the vector so the deferred row becomes KNN-recallable");
        assertEquals(BERLIN, results.getFirst().text());
    }

    // --- JF-78: embedStored says what it did ---

    @Test
    void embedStoredReportsAStoredVectorAsEmbedded() {
        var id = store.storeDeferred(agentId("vec-outcome"), BERLIN, "fact", 0.6);

        assertEquals(EmbedOutcome.EMBEDDED, store.embedStored(id));
    }

    @Test
    void embedStoredReportsAnEmbedderWithNoVectorApartFromAFailedSave() {
        var id = store.storeDeferred(agentId("vec-outcome-null"), DEPLOY, "fact", 0.6);

        assertEquals(EmbedOutcome.NO_VECTOR, store.embedStored(id));
    }

    @Test
    void embedStoredReportsAThrowAsFailedRatherThanPassingItOn() {
        var id = store.storeDeferred(agentId("vec-outcome-throw"), BERLIN, "fact", 0.6);
        JpaMemoryStore.setEmbedderForTest(_ -> {
            throw new IllegalStateException("no connection");
        });

        assertEquals(EmbedOutcome.FAILED, store.embedStored(id));
    }

    @Test
    void embedStoredReportsAVectorTheIndexRefusesAsFailedAndKeepsTheOldOne() {
        var agent = agentId("vec-outcome-dims");
        var id = store.store(agent, BERLIN, "fact", 0.6);
        JpaMemoryStore.setEmbedderForTest(_ -> new float[] {1f, 0f, 0f});

        assertEquals(EmbedOutcome.FAILED, store.embedStored(id));

        JpaMemoryStore.setEmbedderForTest(EMBEDDINGS::get);
        assertTrue(knnStillFinds(agent, BERLIN), "a refused write leaves the document it would have replaced");
    }

    @Test
    void embedStoredReportsAClosedIndexAsFailed() {
        var id = store.storeDeferred(agentId("vec-outcome-closed"), BERLIN, "fact", 0.6);
        LuceneTestIndex.closedForTest();

        assertEquals(EmbedOutcome.FAILED, store.embedStored(id));
    }

    @Test
    void embedStoredReportsAnUnknownIdAsAMissingRow() {
        assertEquals(EmbedOutcome.MISSING_ROW, store.embedStored("999999"));
    }

    @Test
    void embedStoredReportsVectorMemoryThatIsOff() {
        var off = new JpaMemoryStore(false, false);
        var id = off.storeDeferred(agentId("vec-outcome-off"), BERLIN, "fact", 0.6);

        assertEquals(EmbedOutcome.VECTOR_DISABLED, off.embedStored(id));
    }

    // --- JCLAW-940: the absolute relevance gate ---

    @Test
    void aQueryWithNothingRelevantRecallsNothingRatherThanTheFullBudget() {
        // Before the gate, recall returned the full budget for any query at all: both
        // vector legs took the k nearest regardless of distance, and RRF then normalized
        // the best hit to 1.0 whatever its true similarity. Live, four invented words and
        // a bare "hey" each returned ten memories.
        var agent = agentId("gate-empty");
        store.store(agent, BERLIN, "fact", 0.6);

        // DEPLOY_QUERY's vector is orthogonal to BERLIN (cosine 0) and shares no wording
        // with it, so neither leg has anything to contribute.
        assertTrue(store.search(agent, DEPLOY_QUERY, 10).isEmpty(),
                "a query unrelated on both legs must recall nothing");
    }

    @Test
    void theGateIsAllOrNothingPerLegSoAWeakTailSurvivesAStrongHit() {
        // Measured on the live corpus: a real question's best hit clears the floor while
        // its tenth sits down in the same band as a nonsense query. Filtering hit by hit
        // therefore cost legitimate recall — complete misses rose from 4 to 8 of 150 —
        // so the leg is gated on its best hit instead. FINANCE is the weak tail here: its
        // vector is close to BERLIN's, so it rides in on BERLIN_QUERY's strong hit.
        var agent = agentId("gate-tail");
        store.store(agent, BERLIN, "fact", 0.6);
        store.store(agent, FINANCE, "fact", 0.6);

        var texts = store.search(agent, BERLIN_QUERY, 10).stream().map(MemoryStore.MemoryEntry::text).toList();
        assertTrue(texts.contains(BERLIN), "the strong hit must survive: " + texts);
        assertTrue(texts.contains(FINANCE), "the weaker tail must ride in with it: " + texts);
    }

    @Test
    void loweringTheFloorRestoresThePreGateBehavior() {
        // The floor is an operator knob because the right value is a property of the
        // embedding model, not of the code — a different model needs a different sweep.
        var agent = agentId("gate-knob");
        store.store(agent, BERLIN, "fact", 0.6);
        assertTrue(store.search(agent, DEPLOY_QUERY, 10).isEmpty(), "precondition: gated at the default");

        ConfigService.set(JpaMemoryStore.KEY_RECALL_MIN_COSINE, "-1.0");
        try {
            assertFalse(store.search(agent, DEPLOY_QUERY, 10).isEmpty(),
                    "a floor below every cosine must let the vector leg through again");
        } finally {
            ConfigService.delete(JpaMemoryStore.KEY_RECALL_MIN_COSINE);
        }
    }

    // --- JF-147: another customer's memories are excluded before ranking ---

    private static final int FILL = 3;

    /**
     * {@code FILL + 1} of one customer's memories that outrank {@code FILL} visible ones on every
     * leg — more of the query's words, nearer vectors, lower ids — then a search for another
     * customer's chat, returning the texts it recalled and the texts it should have.
     */
    private List<Set<String>> fillCase(MemoryStore searched, String agentName, String query) {
        var agent = agentId(agentName);
        var owner = (Agent) Agent.findById(Long.valueOf(agent));
        var first = ConversationService.create(owner, "whatsapp", "60111");
        var other = ConversationService.create(owner, "whatsapp", "60222");
        var vectors = new HashMap<String, float[]>();
        vectors.put(query, new float[] {1f, 0f, 0f, 0f});
        IntStream.rangeClosed(0, FILL).forEach(i -> {
            var text = "widget gadget sprocket order %d from the first customer".formatted(i);
            vectors.put(text, new float[] {1f, 0.01f * i, 0f, 0f});
        });
        var visible = new HashSet<String>();
        IntStream.range(0, FILL).forEach(i -> {
            var text = "widget order %d the shop knows".formatted(i);
            vectors.put(text, new float[] {0.8f, 0.6f, 0f, 0f});
            visible.add(text);
        });
        JpaMemoryStore.setEmbedderForTest(vectors::get);
        IntStream.rangeClosed(0, FILL).forEach(i -> {
            var id = searched.storeDeferred(agent, "widget gadget sprocket order %d from the first customer".formatted(i),
                    "fact", 0.6, null, new MemoryProvenance(first.id, null, MemoryProvenance.guest("whatsapp"),
                            MemoryAuthorType.GUEST_TURN, List.of()));
            searched.embedStored(id);
        });
        for (var text : visible) searched.store(agent, text, "fact", 0.6);

        var hits = searched.search(agent, query, FILL, null, MemoryScope.of(other));
        return List.of(hits.stream().map(MemoryStore.MemoryEntry::text)
                .collect(Collectors.toUnmodifiableSet()), visible);
    }

    @Test
    void bothLuceneLegsFillTheLimitPastAnotherCustomersCloserMemories() {
        MessageSearchTestHooks.setRepository(
                new DirectLuceneMessageSearchRepository());
        try {
            var outcome = fillCase(store, "vec-guest-fill-lucene", "widget gadget sprocket");
            assertEquals(outcome.get(1), outcome.getFirst());
        } finally {
            MessageSearchTestHooks.setRepository(null);
        }
    }

    @Test
    void theKeywordLegAloneFillsTheLimitPastAnotherCustomersBetterMatches() {
        MessageSearchTestHooks.setRepository(
                new DirectLuceneMessageSearchRepository());
        try {
            var outcome = fillCase(new JpaMemoryStore(false, false), "vec-guest-fill-keyword", "widget gadget sprocket");
            assertEquals(outcome.get(1), outcome.getFirst());
        } finally {
            MessageSearchTestHooks.setRepository(null);
        }
    }

    @Test
    void theVectorLegAloneFillsTheLimitPastAnotherCustomersNearerMemories() {
        // No stored text shares a word with the query, so the keyword leg returns nothing.
        var outcome = fillCase(store, "vec-guest-fill-vector", NONSENSE_QUERY);
        assertEquals(outcome.get(1), outcome.getFirst());
    }

    @Test
    void theLikeFallbackFillsTheLimitPastAnotherCustomersEarlierMemories() {
        // No search backend installed: keyword recall is the substring scan, which reads in id order.
        MessageSearchTestHooks.setRepository(null);
        var outcome = fillCase(new JpaMemoryStore(false, false), "vec-guest-fill-like", "widget");
        assertEquals(outcome.get(1), outcome.getFirst());
    }

    // --- JF-1060: on a guest's turn of main, the owner's memories are excluded before ranking ---

    /**
     * {@code FILL + 1} of the owner's memories that outrank {@code FILL} of a group's guest memories on every leg,
     * then the memory tool's recall, limited to {@code FILL}, on a group member's turn of main: the texts it recalled
     * and the texts it should have. Recall over-fetches twice its limit, so a filter applied to the search's results
     * would leave it {@code FILL - 1}.
     */
    private List<Set<String>> mainGuestFillCase(MemoryStore searched, String query) {
        var mainId = agentId(Agent.MAIN_AGENT_NAME);
        var main = (Agent) Agent.findById(Long.valueOf(mainId));
        var group = ConversationService.create(main, "telegram", "-100200");
        var vectors = new HashMap<String, float[]>();
        vectors.put(query, new float[] {1f, 0f, 0f, 0f});
        IntStream.rangeClosed(0, FILL).forEach(i -> vectors.put(
                "widget gadget sprocket order %d the owner placed".formatted(i), new float[] {1f, 0.01f * i, 0f, 0f}));
        var visible = new HashSet<String>();
        IntStream.range(0, FILL).forEach(i -> {
            var text = "widget order %d the group asked about".formatted(i);
            vectors.put(text, new float[] {0.8f, 0.6f, 0f, 0f});
            visible.add(text);
        });
        JpaMemoryStore.setEmbedderForTest(vectors::get);
        IntStream.rangeClosed(0, FILL).forEach(i -> searched.embedStored(searched.storeDeferred(mainId,
                "widget gadget sprocket order %d the owner placed".formatted(i), "fact", 0.6, null,
                MemoryProvenance.extractor("m1"))));
        for (var text : visible) {
            searched.embedStored(searched.storeDeferred(mainId, text, "fact", 0.6, null, new MemoryProvenance(
                    group.id, null, MemoryProvenance.guest("telegram"), MemoryAuthorType.GUEST_TURN,
                    List.of())));
        }

        MemoryStoreFactory.setForTest(searched);
        try {
            var reply = DangerousActionGate.withOwnerInitiated(false, group.channelType, group.peerId,
                    () -> ToolContext.withConversation(group.id, () -> new MemoryTool().execute(
                            "{\"action\":\"recall\",\"query\":\"%s\",\"limit\":%d}".formatted(query, FILL), main)));
            var recalled = reply.lines().filter(l -> l.startsWith("- [fact] ")).map(l -> l.substring(9))
                    .collect(Collectors.toUnmodifiableSet());
            return List.of(recalled, visible);
        } finally {
            MemoryStoreFactory.reset();
        }
    }

    @Test
    void bothLuceneLegsFillAGuestsRecallOnMainPastTheOwnersCloserMemories() {
        MessageSearchTestHooks.setRepository(
                new DirectLuceneMessageSearchRepository());
        try {
            var outcome = mainGuestFillCase(store, "widget gadget sprocket");
            assertEquals(outcome.get(1), outcome.getFirst());
        } finally {
            MessageSearchTestHooks.setRepository(null);
        }
    }

    @Test
    void theKeywordLegAloneFillsAGuestsRecallOnMainPastTheOwnersBetterMatches() {
        MessageSearchTestHooks.setRepository(
                new DirectLuceneMessageSearchRepository());
        try {
            var outcome = mainGuestFillCase(new JpaMemoryStore(false, false), "widget gadget sprocket");
            assertEquals(outcome.get(1), outcome.getFirst());
        } finally {
            MessageSearchTestHooks.setRepository(null);
        }
    }

    @Test
    void theVectorLegAloneFillsAGuestsRecallOnMainPastTheOwnersNearerMemories() {
        var outcome = mainGuestFillCase(store, NONSENSE_QUERY);
        assertEquals(outcome.get(1), outcome.getFirst());
    }

    @Test
    void theLikeFallbackFillsAGuestsRecallOnMainPastTheOwnersEarlierMemories() {
        MessageSearchTestHooks.setRepository(null);
        var outcome = mainGuestFillCase(new JpaMemoryStore(false, false), "widget");
        assertEquals(outcome.get(1), outcome.getFirst());
    }
}
