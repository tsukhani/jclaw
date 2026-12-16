import memory.JpaMemoryStore;
import memory.graph.GraphLifecycle;
import memory.graph.GraphStore;
import memory.graph.GraphWithdrawal;
import memory.graph.GraphWithdrawal.LineageDecision;
import memory.graph.GraphWithdrawal.Retirement;
import memory.ontology.OntologyRecord;
import memory.ontology.OntologyRecord.Evidence;
import memory.ontology.OntologyRecord.Lineage;
import memory.ontology.OntologyRecord.Meta;
import memory.ontology.OntologyRecord.Relation;
import memory.ontology.OntologyRecord.Term;
import memory.ontology.OntologyRecord.Tier;
import models.Agent;
import models.Memory;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.AgentService;
import services.EventLogger;
import services.Tx;

import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The graph follows its memories only once their change commits. Every mutation runs in a
 * {@code Tx.run} of its own, which commits or rolls back when its block ends, and every
 * assertion reads this class's own agents only.
 */
class MemoryGraphLifecycleTest extends UnitTest {

    private record Fixture(long agentId, long first, long second) {}

    private static Memory memory(Agent agent, String text) {
        var m = new Memory();
        m.agent = agent;
        m.text = text;
        m.category = "fact";
        m.importance = 0.5;
        m.save();
        return m;
    }

    private static Meta meta(long agentId, String id) {
        return Meta.fresh(id, agentId, Tier.TENTATIVE);
    }

    /** T rests on both memories; R on the first only. */
    private static List<OntologyRecord> graph(Fixture f) {
        var a = f.agentId();
        return List.of(
                new Evidence(meta(a, "eA"), GraphStore.memorySource(f.first()), null),
                new Evidence(meta(a, "eB"), GraphStore.memorySource(f.second()), null),
                new Term(meta(a, "T"), "Person", "Ada", List.of(), List.of("eA", "eB")),
                new Term(meta(a, "O"), "Organization", "Acme", List.of(), List.of("eB")),
                new Relation(meta(a, "R"), "works_at", "T", "O", 0.5, List.of("eA")));
    }

    private static Fixture seed() throws Exception {
        try (var _ = LuceneTestIndex.closedLease()) {
            var f = Tx.run(() -> {
                var agent = AgentService.create("graph-life-" + System.nanoTime(), "openrouter", "gpt-4.1");
                var first = memory(agent, "The user works at Acme");
                var second = memory(agent, "Ada is the user's name");
                return new Fixture(agent.id, first.id, second.id);
            });
            GraphStore.get().write(f.agentId(), graph(f));
            return f;
        }
    }

    private static Set<String> ids(long agentId) throws Exception {
        var out = new HashSet<String>();
        GraphStore.get().read(agentId).forEach(r -> out.add(r.id()));
        return out;
    }

    private static void assertFirstWithdrawn(Fixture f) throws Exception {
        assertEquals(Set.of("eB", "T", "O"), ids(f.agentId()));
        var index = GraphStore.get().index(f.agentId());
        assertNotNull(index);
        assertFalse(index.byId().containsKey("eA"));
        assertFalse(index.byId().containsKey("R"));
        assertNull(index.evidenceIdsBySource().get(GraphStore.memorySource(f.first())));
    }

    @Test
    void deleteWithLineageWithdrawsOnceCommitted() throws Exception {
        var f = seed();
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> {
                Memory.<Memory>findById(f.first()).deleteWithLineage();
                return null;
            });
        }
        assertFirstWithdrawn(f);
    }

    private static void supersede(long memoryId, long by) {
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> {
                Memory.<Memory>findById(memoryId).supersede(by);
                return null;
            });
        }
    }

    private static Instant supersededAt(long memoryId) {
        return Tx.run(() -> Memory.<Memory>findById(memoryId).supersededAt);
    }

    private static Retirement rowRetirement(long memoryId) {
        return Tx.run(() -> {
            Memory m = Memory.findById(memoryId);
            return Retirement.of(m.supersededAt, m.supersededById);
        });
    }

    private static Evidence evidence(long agentId, String id) throws Exception {
        return (Evidence) GraphStore.get().read(agentId).stream().filter(r -> r.id().equals(id)).findFirst()
                .orElseThrow();
    }

    private static Map<String, String> files(long agentId) throws Exception {
        var out = new TreeMap<String, String>();
        try (var list = Files.list(GraphStore.get().agentDir(agentId))) {
            for (var file : list.toList()) out.put(file.getFileName().toString(), Files.readString(file));
        }
        return out;
    }

    @Test
    void supersedeRetiresOnceCommitted() throws Exception {
        var f = seed();
        supersede(f.first(), f.second());

        assertEquals(Set.of("eA", "eB", "T", "O", "R"), ids(f.agentId()));
        var eA = evidence(f.agentId(), "eA");
        assertNotNull(eA.retiredAt());
        assertEquals(supersededAt(f.first()), eA.retiredAt());
        assertEquals(GraphStore.memorySource(f.second()), eA.retiredBy());
        assertNull(evidence(f.agentId(), "eB").retiredAt());
    }

    /** The graph hook failures a commit logged, and whether its thread still had an interrupt afterwards. */
    private record Committed(List<String> hookFailures, boolean interruptKept) {}

    /** Captures the agent's lines from any thread, the retirement read's own included. */
    private static Committed commit(long agentId, Runnable change) {
        var kept = new AtomicBoolean();
        var agent = String.valueOf(agentId);
        List<EventLogger.Captured> events;
        try (var _ = LuceneTestIndex.closedLease()) {
            events = EventLogger.captureMatchingForTest(e -> agent.equals(e.agentId()), _ -> {
                try {
                    Tx.run(change);
                } finally {
                    kept.set(Thread.interrupted());
                }
            });
        }
        var failures = events.stream().filter(e -> e.message().startsWith("Memory graph "))
                .map(e -> e.level() + " " + e.message()).toList();
        return new Committed(failures, kept.get());
    }

    /** {@link #commit} with the retirement read interrupting the committing thread while it waits for the read. */
    private static Committed commitWithAnInterruptDuringTheRetirementRead(long agentId, Runnable change) {
        var committer = Thread.currentThread();
        return GraphLifecycle.callWithRetirementReadHookForTest(committer::interrupt, () -> commit(agentId, change));
    }

    /** Interrupts the committing thread ahead of the hooks registered after it, Hibernate keeping their order. */
    private static void interruptOnceCommitted() {
        Tx.afterCommit(() -> Thread.currentThread().interrupt());
    }

    @Test
    void anInterruptDuringTheRetirementReadStillStampsTheEvidenceAndIsKept() throws Exception {
        var f = seed();

        var committed = commitWithAnInterruptDuringTheRetirementRead(f.agentId(),
                () -> Memory.<Memory>findById(f.first()).supersede(f.second()));

        assertEquals(new Committed(List.of(), true), committed);
        var eA = evidence(f.agentId(), "eA");
        assertEquals(rowRetirement(f.first()), new Retirement(eA.retiredAt(), eA.retiredBy()));
    }

    @Test
    void aRetirementReadThatFailsLogsItsOwnCauseOnceAndStampsNothing() throws Exception {
        var f = seed();
        var before = files(f.agentId());

        var committed = GraphLifecycle.callWithRetirementReadHookForTest(() -> {
            throw new IllegalStateException("the database cannot answer");
        }, () -> commit(f.agentId(), () -> Memory.<Memory>findById(f.first()).supersede(f.second())));

        assertEquals(List.of("WARN Memory graph retire memory " + f.first() + " failed: the database cannot answer"),
                committed.hookFailures());
        assertEquals(before, files(f.agentId()));
        assertNotNull(supersededAt(f.first()), "the supersession still committed");
    }

    /** The withdrawal's hook runs after the retirement's, on the thread the retirement read kept interrupted. */
    @Test
    void anInterruptDuringTheRetirementReadOfAMemoryAlsoDeletedStillWithdrawsItAndIsKept() throws Exception {
        var f = seed();

        var committed = commitWithAnInterruptDuringTheRetirementRead(f.agentId(), () -> {
            Memory m = Memory.findById(f.first());
            m.supersede(f.second());
            m.deleteWithLineage();
        });

        assertEquals(new Committed(List.of(), true), committed);
        assertFirstWithdrawn(f);
    }

    @Test
    void deleteAllOnAnInterruptedCommittingThreadStillWithdrawsEveryMemorySourceAndKeepsTheInterrupt()
            throws Exception {
        var f = seed();

        var committed = commit(f.agentId(), () -> {
            interruptOnceCommitted();
            new JpaMemoryStore(false, false).deleteAll(String.valueOf(f.agentId()));
        });

        assertEquals(new Committed(List.of(), true), committed);
        assertEquals(Set.of(), ids(f.agentId()));
    }

    @Test
    void deletingTheAgentOnAnInterruptedCommittingThreadStillRemovesItsGraphAndKeepsTheInterrupt() throws Exception {
        var f = seed();

        var committed = commit(f.agentId(), () -> {
            interruptOnceCommitted();
            AgentService.delete(Agent.findById(f.agentId()));
        });

        assertEquals(new Committed(List.of(), true), committed);
        assertFalse(Files.exists(GraphStore.get().agentDir(f.agentId())));
        assertNull(GraphStore.get().index(f.agentId()));
    }

    @Test
    void supersedeAndDeleteInOneTransactionWithdraws() throws Exception {
        var f = seed();
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> {
                Memory m = Memory.findById(f.first());
                m.supersede(f.second());
                m.deleteWithLineage();
                return null;
            });
        }
        assertFirstWithdrawn(f);
    }

    @Test
    void theHookAndReconcileWriteIdenticalBytes() throws Exception {
        var f = seed();
        supersede(f.first(), f.second());
        var byHook = files(f.agentId());

        GraphStore.get().write(f.agentId(), graph(f));
        assertNotEquals(byHook, files(f.agentId()));
        GraphLifecycle.reconcile();

        assertEquals(byHook, files(f.agentId()));
    }

    @Test
    void deletingTheSuccessorClearsLineageOnReconcile() throws Exception {
        var f = seed();
        supersede(f.first(), f.second());
        var retiredAt = supersededAt(f.first());
        assertTrue(GraphStore.get().recordLineage(f.agentId(), Map.of(f.first(),
                new LineageDecision(Lineage.UPDATE, LocalDate.parse("2026-10-01"), rowRetirement(f.first())))));
        assertEquals(Lineage.UPDATE, evidence(f.agentId(), "eA").lineage());
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> {
                Memory.<Memory>findById(f.second()).deleteWithLineage();
                return null;
            });
        }
        assertFalse(ids(f.agentId()).contains("eB"));

        GraphLifecycle.reconcile();

        var eA = evidence(f.agentId(), "eA");
        assertEquals(retiredAt, eA.retiredAt());
        assertNull(eA.retiredBy());
        assertNull(eA.lineage());
        assertNull(eA.changedBy());
    }

    @Test
    void aSecondSupersessionKeepsTheFirstLineage() throws Exception {
        var f = seed();
        long third;
        try (var _ = LuceneTestIndex.closedLease()) {
            third = Tx.run(() -> memory(Agent.findById(f.agentId()), "Ada works at Initech").id);
        }
        supersede(f.first(), f.second());
        GraphStore.get().recordLineage(f.agentId(), Map.of(f.first(),
                new LineageDecision(Lineage.UPDATE, LocalDate.parse("2026-10-01"), rowRetirement(f.first()))));
        supersede(f.second(), third);
        GraphStore.get().recordLineage(f.agentId(), Map.of(f.second(),
                new LineageDecision(Lineage.CORRECTION, null, rowRetirement(f.second()))));
        var before = evidence(f.agentId(), "eA");

        GraphLifecycle.reconcile();

        assertEquals(before, evidence(f.agentId(), "eA"));
        assertEquals(GraphStore.memorySource(f.second()), before.retiredBy());
        assertEquals(Lineage.UPDATE, before.lineage());
        assertEquals(LocalDate.parse("2026-10-01"), before.changedBy());
        assertEquals(Lineage.CORRECTION, evidence(f.agentId(), "eB").lineage());
    }

    @Test
    void claimFreeEvidenceTakesAnUpdateLineage() throws Exception {
        var f = seed();
        supersede(f.first(), f.second());

        assertTrue(GraphStore.get().recordLineage(f.agentId(), Map.of(f.first(),
                new LineageDecision(Lineage.UPDATE, LocalDate.parse("2026-01-01"), rowRetirement(f.first())))));

        var eA = evidence(f.agentId(), "eA");
        assertEquals(Lineage.UPDATE, eA.lineage());
        assertEquals(LocalDate.parse("2026-01-01"), eA.changedBy());
    }

    @Test
    void deleteAllWithdrawsEveryMemorySourceOnceCommitted() throws Exception {
        var f = seed();
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> new JpaMemoryStore(false, false).deleteAll(String.valueOf(f.agentId())));
        }
        assertEquals(Set.of(), ids(f.agentId()));
        var index = GraphStore.get().index(f.agentId());
        assertNotNull(index);
        assertTrue(index.byId().isEmpty());
    }

    @Test
    void aRolledBackDeleteLeavesTheGraphUnchanged() throws Exception {
        var f = seed();
        var before = Files.readString(GraphStore.get().agentDir(f.agentId()).resolve("evidence.jsonl"));
        try (var _ = LuceneTestIndex.closedLease()) {
            assertThrows(RuntimeException.class, () -> Tx.run(() -> {
                Memory.<Memory>findById(f.first()).deleteWithLineage();
                throw new IllegalStateException("roll the delete back");
            }));
        }
        assertEquals(before, Files.readString(GraphStore.get().agentDir(f.agentId()).resolve("evidence.jsonl")));
        assertEquals(ids(f.agentId()), Set.of("eA", "eB", "T", "O", "R"));
    }

    @Test
    void deletingTheAgentRemovesItsGraphDirectory() throws Exception {
        var f = seed();
        var root = GraphStore.get().root();
        Files.createDirectories(root.resolve(f.agentId() + ".staging"));
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> {
                AgentService.delete(Agent.findById(f.agentId()));
                return null;
            });
        }
        assertFalse(Files.exists(GraphStore.get().agentDir(f.agentId())));
        assertFalse(Files.exists(root.resolve(f.agentId() + ".staging")));
        assertFalse(Files.exists(root.resolve(f.agentId() + ".previous")));
        assertNull(GraphStore.get().index(f.agentId()));
    }

    @Test
    void reconcileWithdrawsAMemoryDeletedWithNoHookFiring() throws Exception {
        var f = seed();
        var expected = new HashSet<>(GraphWithdrawal.withdraw(graph(f),
                Set.of(GraphStore.memorySource(f.first()))).survivors());
        try (var _ = LuceneTestIndex.closedLease()) {
            // Bulk JPQL skips deleteWithLineage, as a crash between commit and hook would.
            Tx.run(() -> JPA.em().createQuery("DELETE FROM Memory m WHERE m.id = :id")
                    .setParameter("id", f.first()).executeUpdate());
        }
        assertEquals(ids(f.agentId()), Set.of("eA", "eB", "T", "O", "R"), "no hook ran");

        GraphLifecycle.reconcile();

        assertEquals(expected, new HashSet<>(GraphStore.get().read(f.agentId())));
        assertFirstWithdrawn(f);
    }

    @Test
    void reconcileRetiresAMemorySupersededWithNoHookFiring() throws Exception {
        var f = seed();
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> JPA.em().createQuery("UPDATE Memory m SET m.supersededAt = :at WHERE m.id = :id")
                    .setParameter("at", Instant.parse("2026-10-01T00:00:00Z"))
                    .setParameter("id", f.first()).executeUpdate());
        }
        assertNull(evidence(f.agentId(), "eA").retiredAt(), "no hook ran");

        GraphLifecycle.reconcile();

        assertEquals(Set.of("eA", "eB", "T", "O", "R"), ids(f.agentId()));
        var eA = evidence(f.agentId(), "eA");
        assertEquals(Instant.parse("2026-10-01T00:00:00Z"), eA.retiredAt());
        assertNull(eA.retiredBy());
    }

    @Test
    void aRolledBackSupersedeLeavesTheGraphUnchanged() throws Exception {
        var f = seed();
        var before = files(f.agentId());
        try (var _ = LuceneTestIndex.closedLease()) {
            assertThrows(RuntimeException.class, () -> Tx.run(() -> {
                Memory.<Memory>findById(f.first()).supersede(f.second());
                throw new IllegalStateException("roll the supersede back");
            }));
        }
        assertEquals(before, files(f.agentId()));
    }

    @Test
    void aRowNoLongerSupersededAtReadBackWritesNothing() throws Exception {
        var f = seed();
        var before = files(f.agentId());
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> {
                Memory m = Memory.findById(f.first());
                m.supersede(f.second());
                m.supersededAt = null;
                m.supersededById = null;
                m.save();
                return null;
            });
        }
        assertEquals(before, files(f.agentId()));
    }

    @Test
    void reconcileClearsTheRetirementOfAnUnsupersededRow() throws Exception {
        var f = seed();
        supersede(f.first(), f.second());
        GraphStore.get().recordLineage(f.agentId(), Map.of(f.first(),
                new LineageDecision(Lineage.UPDATE, LocalDate.parse("2026-10-01"), rowRetirement(f.first()))));
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> JPA.em().createQuery(
                            "UPDATE Memory m SET m.supersededAt = NULL, m.supersededById = NULL WHERE m.id = :id")
                    .setParameter("id", f.first()).executeUpdate());
        }

        var result = GraphLifecycle.reconcile();

        assertTrue(result.evidenceRetired() >= 1);
        assertTrue(result.lineageCleared() >= 1);
        assertEquals(new HashSet<>(graph(f)), new HashSet<>(GraphStore.get().read(f.agentId())));
    }

    @Test
    void aRefusedStampLeavesTheGraphUnchanged() throws Exception {
        var f = seed();
        var a = f.agentId();
        var future = new Evidence(meta(a, "eA"), GraphStore.memorySource(f.first()), null, null, null, null,
                Instant.parse("2999-01-01T00:00:00Z"), null, null, null, null, null, null, null, null, null);
        var records = new ArrayList<>(graph(f));
        records.set(0, future);
        GraphStore.get().write(a, records);
        var before = files(a);

        supersede(f.first(), f.second());
        assertEquals(before, files(a), "the hook's refused stamp is logged, not written");
        assertNotNull(supersededAt(f.first()), "the supersession still committed");

        GraphLifecycle.reconcile();
        assertEquals(before, files(a), "reconcile's refused stamp is logged, not written");
    }

    @Test
    void reconcileWithdrawsADeletedMemoryEvenWhenAStampIsRefused() throws Exception {
        var f = seed();
        var a = f.agentId();
        var future = new Evidence(meta(a, "eA"), GraphStore.memorySource(f.first()), null, null, null, null,
                Instant.parse("2999-01-01T00:00:00Z"), null, null, null, null, null, null, null, null, null);
        var records = new ArrayList<>(graph(f));
        records.set(0, future);
        GraphStore.get().write(a, records);
        try (var _ = LuceneTestIndex.closedLease()) {
            // Bulk JPQL, so no hook fires for either change.
            Tx.run(() -> JPA.em().createQuery("UPDATE Memory m SET m.supersededAt = :at WHERE m.id = :id")
                    .setParameter("at", Instant.parse("2026-10-01T00:00:00Z"))
                    .setParameter("id", f.first()).executeUpdate());
            Tx.run(() -> JPA.em().createQuery("DELETE FROM Memory m WHERE m.id = :id")
                    .setParameter("id", f.second()).executeUpdate());
        }

        GraphLifecycle.reconcile();

        assertEquals(Set.of("eA", "T"), ids(a), "eB is withdrawn, with O and R cascading");
        assertEquals(future, evidence(a, "eA"), "the refused stamp left eA unretired");
    }

    @Test
    void reconcileWithdrawsASourceNamingAnotherAgentsMemory() throws Exception {
        var f = seed();
        var other = seed();
        var foreign = new Fixture(f.agentId(), other.first(), f.second());
        GraphStore.get().write(f.agentId(), graph(foreign));

        GraphLifecycle.reconcile();

        assertFirstWithdrawn(foreign);
        assertEquals(Set.of("eA", "eB", "T", "O", "R"), ids(other.agentId()), "the owner's graph is untouched");
    }

    @Test
    void anUnreadableGraphDoesNotStopTheNextAgentsRepair() throws Exception {
        var broken = seed();
        var f = seed();
        Files.writeString(GraphStore.get().agentDir(broken.agentId()).resolve("evidence.jsonl"), "not json\n");
        try (var _ = LuceneTestIndex.closedLease()) {
            Tx.run(() -> JPA.em().createQuery("DELETE FROM Memory m WHERE m.id = :id")
                    .setParameter("id", f.first()).executeUpdate());
        }

        GraphLifecycle.reconcile();

        assertFirstWithdrawn(f);
    }

    @Test
    void reconcileDeletesTheGraphOfAnAgentThatNoLongerExists() throws Exception {
        long missing = Long.MAX_VALUE - 11;
        var store = GraphStore.get();
        store.write(missing, List.of(
                new Evidence(meta(missing, "e1"), "message:1", null),
                new Term(meta(missing, "t1"), "Topic", "Chess", List.of(), List.of("e1"))));
        assertTrue(Files.isDirectory(store.agentDir(missing)));

        var result = GraphLifecycle.reconcile();

        assertTrue(result.orphansDeleted() >= 1);
        assertFalse(Files.exists(store.agentDir(missing)));
        assertNull(store.index(missing));
    }
}
