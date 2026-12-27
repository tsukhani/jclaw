import memory.MemoryProvenance;
import memory.MemoryStoreFactory;
import models.Agent;
import models.Memory;
import models.MemoryAuthorType;
import models.MemoryDerivation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;

import java.util.List;

/**
 * JCLAW-529: deleting a memory must not leave retired rows pointing at an id that no
 * longer exists.
 *
 * <p>{@code supersededById} carries no foreign key — only {@code agent_id} does — so
 * referential integrity here is the application's job. A live store had accumulated 265
 * dangling pointers before this was closed.
 */
class MemoryLineageTest extends TransactionalUnitTest {

    private Agent agent;

    @BeforeEach
    void setup() {
        LuceneTestIndex.closedForTest();
        Fixtures.deleteDatabase();
        agent = new Agent();
        agent.name = "lineage-agent";
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.save();
    }

    /** The index is JVM-global: left open, it puts the next class's memory recall on the Lucene path. */
    @AfterEach
    void release() {
        LuceneTestIndex.release();
    }

    private Memory mem(String text) {
        var m = new Memory();
        m.agent = agent;
        m.text = text;
        m.category = "fact";
        m.importance = 0.5;
        m.save();
        return m;
    }

    @Test
    void deletingASuccessorClearsThePointersAimedAtIt() {
        var older = mem("The user lives in Berlin");
        var newer = mem("The user lives in Porto");
        older.supersede(newer.id);

        newer.deleteWithLineage();

        var reloaded = (Memory) Memory.findById(older.id);
        assertNull(reloaded.supersededById,
                "the successor is gone, so the pointer must say so rather than name a missing row");
        assertNotNull(reloaded.supersededAt,
                "the row is still retired — only the pointer to a vanished successor is cleared");
    }

    @Test
    void deletingAMidChainRowRepointsItsPredecessorToTheLiveHead() {
        var first = mem("The user lives in Berlin");
        var middle = mem("The user lives in Porto");
        var head = mem("The user lives in Lisbon");
        first.supersede(middle.id);
        middle.supersede(head.id);

        ((Memory) Memory.findById(middle.id)).deleteWithLineage();

        assertEquals(head.id, ((Memory) Memory.findById(first.id)).supersededById);
    }

    @Test
    void deletingARetiredRoutineRepointsItsAddendaToTheReplacement() {
        var routine = mem("The user's morning routine is coffee, then news");
        var replacement = mem("The user's morning routine is tea, then news, then the calendar");
        var addendum = mem("The user wants the weather checked during their morning routine");
        addendum.extendsId = routine.id;
        addendum.save();
        routine.supersede(replacement.id);

        ((Memory) Memory.findById(routine.id)).deleteWithLineage();

        assertEquals(replacement.id, ((Memory) Memory.findById(addendum.id)).extendsId);
    }

    @Test
    void deletingALiveRoutineUnlinksItsAddenda() {
        var routine = mem("The user's morning routine is coffee, then news");
        var addendum = mem("The user wants the weather checked during their morning routine");
        addendum.extendsId = routine.id;
        addendum.save();

        routine.deleteWithLineage();

        assertNull(((Memory) Memory.findById(addendum.id)).extendsId);
    }

    @Test
    void deletingAMemoryNothingPointsAtIsUnaffected() {
        var solo = mem("The deploy pipeline requires manual approval");
        solo.deleteWithLineage();
        assertNull(Memory.findById(solo.id));
    }

    @Test
    void theRepairSweepClearsPointersLeftByAnEarlierDelete() {
        // The 265 already in the live store: written before deleteWithLineage existed.
        var older = mem("The user lives in Berlin");
        var newer = mem("The user lives in Porto");
        older.supersede(newer.id);
        newer.delete();                     // the old path, which left the pointer dangling

        assertEquals(1, Memory.clearDanglingSupersessionPointers());
        assertNull(((Memory) Memory.findById(older.id)).supersededById);
    }

    @Test
    void theRepairSweepIsIdempotentAndSparesLivePointers() {
        var older = mem("The user lives in Berlin");
        var newer = mem("The user lives in Porto");
        older.supersede(newer.id);

        assertEquals(0, Memory.clearDanglingSupersessionPointers(),
                "the successor still exists, so this lineage is intact and must be left alone");
        assertEquals(newer.id, ((Memory) Memory.findById(older.id)).supersededById);
    }

    @Test
    void deletingAnInputKeepsItsDerivationLinksTurnRefs() {
        var store = MemoryStoreFactory.get();
        var aid = String.valueOf(agent.id);
        var input = store.storeDeferred(aid, "The user lives in Berlin", "fact", 0.5, null,
                MemoryProvenance.extractor("m1").withSource(31L, 310L));
        var derived = store.storeDeferred(aid, "The user is based in Germany", "fact", 0.5, null,
                new MemoryProvenance(null, null, MemoryProvenance.process("consolidation"),
                        MemoryAuthorType.CONSOLIDATION_DERIVED, List.of(Long.parseLong(input))));

        ((Memory) Memory.findById(Long.parseLong(input))).deleteWithLineage();

        List<MemoryDerivation> links =
                MemoryDerivation.find("derivedMemory.id = ?1", Long.parseLong(derived)).fetch();
        assertEquals(1, links.size(), "the link outlives its input");
        assertNull(links.getFirst().inputMemoryId, "the input is gone, so the pointer must say so");
        assertEquals(31L, links.getFirst().inputConversationId);
        assertEquals(310L, links.getFirst().inputMessageId);
    }
}
