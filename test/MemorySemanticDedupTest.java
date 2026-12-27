import agents.ToolContext;
import memory.JpaMemoryStore;
import memory.MemoryAutoCapture;
import memory.MemoryProvenance;
import memory.MemoryStoreFactory;
import models.Agent;
import models.Conversation;
import models.Memory;
import models.MemoryAuthorType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConversationService;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;
import tools.MemoryTool;
import utils.CircuitBreaker;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;


/**
 * JCLAW-922 semantic tier: a restatement sharing too little wording for any safe
 * lexical threshold is still NOOPed, because its embedding is near-identical.
 *
 * <p>Canned embeddings via {@link JpaMemoryStore#setEmbedderForTest} and a directly
 * constructed {@code (vectorEnabled=true, isPostgres=false)} store, matching
 * {@code JpaMemoryStoreVectorTest} — no provider call, and no process-global config
 * to set and put back.
 */
class MemorySemanticDedupTest extends TransactionalUnitTest {

    /** Stored first. */
    private static final String STORED =
            "Priya has a reminder scheduled for the last Friday of every month at 5 PM to pay salaries.";
    /** Same fact, different wording — containment 0.818, under any safe lexical bound. */
    private static final String PARAPHRASE =
            "The user has a recurring reminder to pay salaries on the last Friday of every month at 5:00 PM.";
    /** Unrelated: proves the tier is discriminating, not just rejecting everything. */
    private static final String UNRELATED =
            "The office printer on the third floor jams on A3 paper.";

    /**
     * Cosine(STORED, PARAPHRASE) = 0.9999 — above the 0.90 default. UNRELATED is
     * orthogonal to both, so it must survive.
     */
    private static final Map<String, float[]> EMBEDDINGS = Map.of(
            STORED, new float[] {1f, 0f, 0f, 0f},
            PARAPHRASE, new float[] {0.99f, 0.01f, 0f, 0f},
            UNRELATED, new float[] {0f, 0f, 1f, 0f});

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        MemoryStoreFactory.reset();
        JpaMemoryStore.setEmbedderForTest(EMBEDDINGS::get);
        MemoryStoreFactory.setForTest(new JpaMemoryStore(true, false));
    }

    @AfterEach
    void teardown() {
        JpaMemoryStore.setEmbedderForTest(null);
        MemoryStoreFactory.reset();
        LuceneTestIndex.release();
    }

    private String agentId() {
        var a = new Agent();
        a.name = "semantic-dedup-agent";
        a.modelProvider = "openrouter";
        a.modelId = "gpt-4.1";
        a.save();
        return String.valueOf(a.id);
    }

    private int captureOne(String agentId, String text) {
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"%s\",\"category\":\"fact\",\"importance\":0.7}]}".formatted(text);
        return MemoryAutoCapture.capture(agentId, "semantic-dedup-agent",
                "Here is something durable worth remembering about my setup.",
                "Understood, noted.", extractor, new CircuitBreaker(20, 0.5, 5, 30_000L)).captured();
    }

    @Test
    void paraphraseBeyondTheLexicalRuleIsRejectedByEmbeddingCosine() {
        var agent = agentId();
        MemoryStoreFactory.get().store(agent, STORED, "core", 0.9);

        assertEquals(0, captureOne(agent, PARAPHRASE),
                "cosine 0.9999 — the semantic tier must NOOP what the lexical rule cannot reach");
        assertEquals(1, Memory.findByAgent(agent).size(), "no second row may be written");
        int count = JPA.em()
                .createQuery("SELECT m.corroborationCount FROM Memory m WHERE m.id = :id", Integer.class)
                .setParameter("id", Memory.findByAgent(agent).getFirst().id).getSingleResult();
        assertEquals(1, count, "the cosine match corroborates its top neighbor (JCLAW-1318)");
    }

    @Test
    void aGuestSemanticRestatementIsDroppedWithoutCorroborating() {
        var agent = agentId();
        MemoryStoreFactory.get().store(agent, STORED, "core", 0.9);
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"%s\",\"category\":\"fact\",\"importance\":0.7}]}".formatted(PARAPHRASE);

        var captured = MemoryAutoCapture.capture(agent, "semantic-dedup-agent",
                "Here is something durable worth remembering about my setup.",
                "Understood, noted.", extractor, null, new CircuitBreaker(20, 0.5, 5, 30_000L),
                MemoryProvenance.extractor("m1", MemoryAuthorType.GUEST_TURN)).captured();

        assertEquals(0, captured, "still a semantic duplicate, so no second row");
        assertEquals(1, Memory.findByAgent(agent).size());
        int count = JPA.em()
                .createQuery("SELECT m.corroborationCount FROM Memory m WHERE m.id = :id", Integer.class)
                .setParameter("id", Memory.findByAgent(agent).getFirst().id).getSingleResult();
        assertEquals(0, count, "a guest restatement does not corroborate (JCLAW-1353)");
    }

    @Test
    void aSupersededMemoryDoesNotNoopANewOneAsASemanticDuplicate() {
        // JCLAW-525's invariant, on the semantic tier. The pgvector leg filters
        // superseded rows in SQL; the Lucene leg gets its ids from the index, which can
        // still hold a document for a row superseded since it was written — during a
        // re-embed, for instance. Without the filter that stale vector would NOOP a
        // re-emerging fact, which is exactly what supersession is meant to allow.
        var agent = agentId();
        var store = MemoryStoreFactory.get();
        var id = store.store(agent, STORED, "core", 0.9);

        var superseded = (Memory) Memory.findById(Long.valueOf(id));
        superseded.supersede(999_999L);
        // Put the vector back, simulating an index that has not caught up with the
        // supersession — supersede() removes the document via @PostUpdate.
        LuceneIndexer.upsert(Scope.MEMORY,
                superseded.id, STORED, String.valueOf(superseded.agent.id), EMBEDDINGS.get(STORED));

        assertEquals(1, captureOne(agent, PARAPHRASE),
                "a superseded memory must not block a re-emerging fact");
    }

    // ─── JF-147: one customer's memory is not another customer's neighbor ───

    private static MemoryProvenance guestIn(Conversation chat) {
        return new MemoryProvenance(chat.id, null, MemoryProvenance.guest(chat.channelType),
                MemoryAuthorType.GUEST_TURN, List.of());
    }

    private static Conversation whatsAppChat(String agentKey, String peer) {
        return ConversationService.create(Agent.findById(Long.valueOf(agentKey)), "whatsapp", peer);
    }

    /** STORED as the first customer said it, embedded; returns the second customer's chat. */
    private static Conversation storedByAnotherCustomer(String agent) {
        var store = MemoryStoreFactory.get();
        store.embedStored(store.storeDeferred(agent, STORED, "fact", 0.9, null, guestIn(whatsAppChat(agent, "60111"))));
        return whatsAppChat(agent, "60222");
    }

    @Test
    void anotherCustomersParaphraseIsStoredRatherThanDroppedAsADuplicate() {
        var agent = agentId();
        var second = storedByAnotherCustomer(agent);
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"%s\",\"category\":\"fact\",\"importance\":0.7}]}".formatted(PARAPHRASE);

        var captured = MemoryAutoCapture.capture(agent, "semantic-dedup-agent",
                "Here is something durable worth remembering about my setup.",
                "Understood, noted.", extractor, null, new CircuitBreaker(20, 0.5, 5, 30_000L), guestIn(second))
                .captured();

        assertEquals(1, captured);
        assertEquals(2, Memory.findByAgent(agent).size());
    }

    @Test
    void aForgetInAnotherCustomersChatDoesNotOfferTheirMemoryAsRelated() {
        var agent = agentId();
        var second = storedByAnotherCustomer(agent);

        var out = ToolContext.withConversation(second.id, () -> new MemoryTool().execute(
                "{\"action\":\"forget\",\"query\":\"" + PARAPHRASE + "\"}", Agent.findById(Long.valueOf(agent))));

        assertEquals("Nothing stored matches \"" + PARAPHRASE + "\" — nothing to forget.", out);
        assertEquals(1, Memory.findByAgent(agent).size());
    }

    // ─── JF-1060: a guest's capture on main searches only that chat's guest rows ───

    @Test
    void anOwnersMemoryWrittenWhileAGuestsCaptureOnMainEmbedsTakesNoneOfItsDedupSlots() {
        var main = new Agent();
        main.name = Agent.MAIN_AGENT_NAME;
        main.modelProvider = "openrouter";
        main.modelId = "gpt-4.1";
        main.save();
        var mainId = String.valueOf(main.id);
        var group = ConversationService.create(main, "telegram", "-100200");
        var guestsRow = "The group member rents a kayak on Sundays";
        var restated = "Every week this person hires a canoe at the jetty";
        var store = MemoryStoreFactory.get();
        var late = new ArrayList<String>();
        // Every text but the guest's row embeds at the restatement itself, so the owner's rows are nearer to it than
        // the guest's row. They are written as the restatement is embedded: after capture has read what its searches
        // may return, before it searches.
        JpaMemoryStore.setEmbedderForTest(text -> {
            if (text.startsWith(restated) && late.isEmpty()) {
                IntStream.range(0, 5).forEach(i -> late.add("The owner noted paddling gear item " + i));
                for (var row : late) store.store(mainId, row, "fact", 0.6);
            }
            return text.equals(guestsRow) ? new float[] {0.95f, 0.3122f, 0f, 0f} : new float[] {1f, 0f, 0f, 0f};
        });
        store.embedStored(store.storeDeferred(mainId, guestsRow, "fact", 0.6, null, guestIn(group)));
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"%s\",\"category\":\"fact\",\"importance\":0.7}]}".formatted(restated);

        var captured = MemoryAutoCapture.capture(mainId, "semantic-dedup-agent",
                "Here is something durable worth remembering about my week.",
                "Understood, noted.", extractor, null, new CircuitBreaker(20, 0.5, 5, 30_000L), guestIn(group))
                .captured();

        assertEquals(0, captured, "a duplicate of the chat's own row, at cosine 0.95");
        var expected = new TreeSet<>(late);
        expected.add(guestsRow);
        assertEquals(expected, Memory.findByAgent(mainId).stream().map(m -> m.text)
                .collect(Collectors.toCollection(TreeSet::new)));
    }

    @Test
    void unrelatedFactIsStillStoredWithSemanticDedupActive() {
        var agent = agentId();
        MemoryStoreFactory.get().store(agent, STORED, "core", 0.9);

        assertEquals(1, captureOne(agent, UNRELATED),
                "an orthogonal embedding must not be treated as a duplicate");
        assertEquals(2, Memory.findByAgent(agent).size());
    }
}
