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
import utils.CircuitBreaker;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;


/**
 * JCLAW-920 + JCLAW-922: the capture-time dedup pool. Runs with the Lucene index
 * OPEN because the pool's retrieval leg is the FTS search — the closed-index DB
 * LIKE fallback only matches whole substrings, which would not exercise the
 * paraphrase path at all.
 */
class MemoryDedupScopeTest extends TransactionalUnitTest {

    /** Above the default memory.autocapture.dedup.scanLimit, so filler evicts the target. */
    private static final int FILLER_ROWS = 105;

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        MemoryStoreFactory.reset();
    }

    @AfterEach
    void release() {
        LuceneTestIndex.release();
    }

    private CircuitBreaker freshBreaker() {
        return new CircuitBreaker(20, 0.5, 5, 30_000L);
    }

    private String agentId(String name) {
        var a = Agent.find("name = ?1", name).<Agent>first();
        if (a == null) {
            a = new Agent();
            a.name = name;
            a.modelProvider = "openrouter";
            a.modelId = "gpt-4.1";
            a.save();
        }
        return String.valueOf(a.id);
    }

    /** Drive capture with one canned candidate; returns how many rows it stored. */
    private int captureOne(String agentId, String candidateText) {
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"%s\",\"category\":\"fact\",\"importance\":0.7}]}"
                        .formatted(candidateText.replace("\"", "\\\""));
        var result = MemoryAutoCapture.capture(agentId, "dedup-agent",
                "Here is something durable worth remembering about my setup.",
                "Understood, noted.", extractor, freshBreaker());
        return result.captured();
    }

    /** Read past the persistence context: corroboration is a bulk update. */
    private static int corroborations(Long id) {
        return JPA.em()
                .createQuery("SELECT m.corroborationCount FROM Memory m WHERE m.id = :id", Integer.class)
                .setParameter("id", id).getSingleResult();
    }

    @Test
    void aWithinTurnDuplicateStoresOneRowAndCorroboratesNothing() {
        var agent = agentId("dedup-within-turn");
        var item = "{\"text\":\"The user drives a Tesla Model Y in Malaysia.\",\"category\":\"fact\",\"importance\":0.7}";
        MemoryAutoCapture.Extractor extractor = _ -> "{\"memories\":[" + item + "," + item + "]}";
        var result = MemoryAutoCapture.capture(agent, "dedup-agent",
                "Here is something durable worth remembering about my setup.",
                "Understood, noted.", extractor, freshBreaker());

        assertEquals(1, result.captured());
        var rows = Memory.findByAgent(agent);
        assertEquals(1, rows.size());
        assertEquals(0, corroborations(rows.getFirst().id), "a survivor match is not a corroboration");
    }

    @Test
    void twoRestatementsInOneTurnCorroborateTheStoredRowOnce() {
        var agent = agentId("dedup-once-per-turn");
        var stored = "The user has a NAS at home with IP address 192.168.0.50 with various SMB shares.";
        MemoryStoreFactory.get().store(agent, stored, "fact", 0.7);
        MemoryAutoCapture.Extractor extractor = _ -> ("{\"memories\":["
                + "{\"text\":\"%s\",\"category\":\"fact\",\"importance\":0.7},"
                + "{\"text\":\"The user's NAS/SMB server is at IP address 192.168.0.50.\",\"category\":\"fact\",\"importance\":0.6}]}")
                .formatted(stored);
        var result = MemoryAutoCapture.capture(agent, "dedup-agent",
                "Here is something durable worth remembering about my setup.",
                "Understood, noted.", extractor, freshBreaker());

        assertEquals(0, result.captured());
        var rows = Memory.findByAgent(agent);
        assertEquals(1, rows.size());
        assertEquals(1, corroborations(rows.getFirst().id), "repetition inside one turn counts once");
    }

    // ─── JCLAW-1353: a guest's restatement is a duplicate but not a corroboration ──

    private int captureAs(String agentId, String candidateText, MemoryProvenance provenance) {
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"%s\",\"category\":\"fact\",\"importance\":0.7}]}"
                        .formatted(candidateText);
        return MemoryAutoCapture.capture(agentId, "dedup-agent",
                "Here is something durable worth remembering about my setup.",
                "Understood, noted.", extractor, null, freshBreaker(), provenance).captured();
    }

    @Test
    void aGuestLexicalRestatementIsDroppedWithoutCorroborating() {
        var agent = agentId("dedup-guest-lexical");
        var stored = "The user drives a Tesla Model Y in Malaysia.";
        MemoryStoreFactory.get().store(agent, stored, "fact", 0.7);

        assertEquals(0, captureAs(agent, stored,
                MemoryProvenance.extractor("m1", MemoryAuthorType.GUEST_TURN)));
        var rows = Memory.findByAgent(agent);
        assertEquals(1, rows.size(), "still a duplicate, so no second row");
        assertEquals(0, corroborations(rows.getFirst().id));
    }

    @Test
    void anOperatorLexicalRestatementCorroborates() {
        var agent = agentId("dedup-operator-lexical");
        var stored = "The user drives a Tesla Model Y in Malaysia.";
        MemoryStoreFactory.get().store(agent, stored, "fact", 0.7);

        assertEquals(0, captureAs(agent, stored,
                MemoryProvenance.extractor("m1", MemoryAuthorType.HUMAN_TURN)));
        assertEquals(1, corroborations(Memory.findByAgent(agent).getFirst().id));
    }

    // ─── JF-147: a guest's write and the operator's never retire each other ──

    private static MemoryProvenance guestIn(Conversation chat) {
        return new MemoryProvenance(chat.id, null, MemoryProvenance.guest(chat.channelType),
                MemoryAuthorType.GUEST_TURN, List.of());
    }

    private static Conversation chat(String agentId, String channel, String peer) {
        return ConversationService.create(Agent.findById(Long.valueOf(agentId)), channel, peer);
    }

    @Test
    void anOperatorRestatingAGuestsFactInTheSameGroupStoresTheirOwnRow() {
        var agent = agentId("dedup-owner-over-guest");
        var group = chat(agent, "telegram", "-100555");
        var stated = "The user drives a Tesla Model Y in Malaysia.";
        var guestRow = Long.valueOf(MemoryStoreFactory.get().storeDeferred(agent, stated, "fact", 0.7, null,
                guestIn(group)));

        assertEquals(1, captureAs(agent, stated,
                MemoryProvenance.extractor("m1", MemoryAuthorType.HUMAN_TURN).withSource(group.id, null)));

        var rows = Memory.findByAgent(agent);
        assertEquals(2, rows.size(), "the operator's statement is stored as the operator's own row");
        assertEquals(Set.of(MemoryAuthorType.GUEST_TURN, MemoryAuthorType.HUMAN_TURN),
                rows.stream().map(m -> m.authorType).collect(Collectors.toUnmodifiableSet()));
        assertEquals(0, corroborations(guestRow), "the guest's row is untouched");
    }

    @Test
    void aGuestContradictingTheOperatorsFactNeverSupersedesIt() {
        var agent = agentId("dedup-guest-contradicts");
        var operatorsRow = Long.valueOf(MemoryStoreFactory.get().store(agent, "The user drives an Xpeng G6", "fact", 0.7));
        var judged = new AtomicBoolean();
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"The user drives a Volvo EX30 since March\",\"category\":\"fact\",\"importance\":0.7}]}";
        MemoryAutoCapture.Consolidator consolidator = _ -> {
            judged.set(true);
            return "{\"supersessions\":[{\"new\":0,\"old\":[0]}]}";
        };

        var result = MemoryAutoCapture.capture(agent, "dedup-agent", "I swapped the Xpeng for a Volvo EX30 in March.",
                "Noted.", extractor, consolidator, freshBreaker(), guestIn(chat(agent, "whatsapp", "60111")));

        assertEquals(1, result.captured());
        assertTrue(judged.get(), "precondition: the judge paired the two, so the guard is what kept the row");
        Memory kept = Memory.findById(operatorsRow);
        assertNull(kept.supersededAt);
        assertEquals(2, Memory.findByAgent(agent).size());
    }

    // ─── JF-1060: a guest's capture on main meets only that chat's guest rows ─

    @Test
    void aGuestRestatingTheOwnersFactOnMainIsStoredAsTheGuestsOwnRow() {
        var main = agentId(Agent.MAIN_AGENT_NAME);
        var stated = "The user drives a Tesla Model Y in Malaysia.";
        var ownersRow = Long.valueOf(MemoryStoreFactory.get().storeDeferred(main, stated, "fact", 0.7, null,
                MemoryProvenance.extractor("m1")));

        assertEquals(1, captureAs(main, stated, guestIn(chat(main, "telegram", "-100200"))));

        var rows = Memory.findByAgent(main);
        assertEquals(Set.of(MemoryAuthorType.GUEST_TURN, MemoryAuthorType.HUMAN_TURN),
                rows.stream().map(m -> m.authorType).collect(Collectors.toUnmodifiableSet()));
        assertEquals(2, rows.size());
        assertEquals(0, corroborations(ownersRow), "the owner's row is untouched");
    }

    @Test
    void aGuestContradictingTheOwnersFactOnMainNeverPutsItBeforeTheJudge() {
        var main = agentId(Agent.MAIN_AGENT_NAME);
        var ownersRow = Long.valueOf(MemoryStoreFactory.get().storeDeferred(main, "The user drives an Xpeng G6",
                "fact", 0.7, null, MemoryProvenance.extractor("m1")));
        var judged = new AtomicBoolean();
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"The user drives a Volvo EX30 since March\",\"category\":\"fact\",\"importance\":0.7}]}";
        MemoryAutoCapture.Consolidator consolidator = _ -> {
            judged.set(true);
            return "{\"supersessions\":[{\"new\":0,\"old\":[0]}]}";
        };

        var result = MemoryAutoCapture.capture(main, "dedup-agent", "I swapped the Xpeng for a Volvo EX30 in March.",
                "Noted.", extractor, consolidator, freshBreaker(), guestIn(chat(main, "whatsapp", "60111")));

        assertEquals(1, result.captured());
        assertFalse(judged.get(), "the owner's row is no candidate for the guest's fact to replace");
        Memory kept = Memory.findById(ownersRow);
        assertNull(kept.supersededAt);
        assertEquals(2, Memory.findByAgent(main).size());
    }

    @Test
    void aGuestRestatingTheirChatsOwnFactOnMainIsStillADuplicate() {
        var main = agentId(Agent.MAIN_AGENT_NAME);
        var group = chat(main, "telegram", "-100200");
        var stated = "The user drives a Tesla Model Y in Malaysia.";
        MemoryStoreFactory.get().storeDeferred(main, stated, "fact", 0.7, null, guestIn(group));

        assertEquals(0, captureAs(main, stated, guestIn(group)));
        assertEquals(1, Memory.findByAgent(main).size());
    }

    // ─── control: the harness can still store something ──────────────────────

    @Test
    void unrelatedCandidateIsStored() {
        var agent = agentId("dedup-control");
        MemoryStoreFactory.get().store(agent, "The user's NAS is at 192.168.0.50.", "fact", 0.7);

        assertEquals(1, captureOne(agent, "The user drives a Tesla Model Y in Malaysia."),
                "an unrelated fact must still be captured — otherwise the dedup assertions below prove nothing");
    }

    // ─── JCLAW-922: semantic restatement, Jaccard below threshold ────────────

    @Test
    void paraphraseOfExistingMemoryIsRejected() {
        var agent = agentId("dedup-paraphrase");
        MemoryStoreFactory.get().store(agent,
                "The user has a NAS at home with IP address 192.168.0.50 with various SMB shares.",
                "fact", 0.7);

        // Token Jaccard 0.55 — under the 0.85 NOOP, so pre-JCLAW-922 this appended.
        assertEquals(0, captureOne(agent, "The user's NAS/SMB server is at IP address 192.168.0.50."),
                "a paraphrase of a stored memory must NOOP");
        assertEquals(1, Memory.findByAgent(agent).size(), "no second row may be written");
        assertEquals(1, corroborations(Memory.findByAgent(agent).getFirst().id),
                "the dropped restatement corroborates the stored row (JCLAW-1318)");
    }

    @Test
    void subsetRestatementOfExistingMemoryIsRejected() {
        var agent = agentId("dedup-subset");
        MemoryStoreFactory.get().store(agent,
                "The user enjoys action, sci-fi, and thriller movies, but not horror or romance as primary genres.",
                "preference", 0.7);

        // Jaccard 0.53 — the shorter restatement is a strict subset.
        assertEquals(0, captureOne(agent, "The user enjoys Action, Sci-Fi, and Thriller genres."));
        assertEquals(1, Memory.findByAgent(agent).size());
    }

    // ─── JCLAW-920: duplicate older than the recency window ─────────────────

    @Test
    void duplicateOlderThanScanLimitIsRejected() {
        var agent = agentId("dedup-window");
        var store = MemoryStoreFactory.get();
        var target = "The user's mother is named Martha Kowalczyk.";
        store.store(agent, target, "core", 0.9);

        // Push the target out of the recency slice the pre-JCLAW-920 dedup scanned.
        IntStream.range(0, FILLER_ROWS)
                .forEach(i -> store.store(agent, "Unrelated filler observation number %d about widgets.".formatted(i),
                        "fact", 0.4));
        assertTrue(Memory.findByAgent(agent, FILLER_ROWS + 10).size() > 100,
                "filler must exceed the default scan limit for this test to mean anything");

        assertEquals(0, captureOne(agent, target),
                "an exact duplicate outside the recency window must still NOOP");
    }
}
