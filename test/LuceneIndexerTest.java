import org.apache.lucene.store.AlreadyClosedException;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Direct {@link LuceneIndexer} unit test for JCLAW-406: {@link LuceneIndexer#upsert} and
 * {@link LuceneIndexer#remove} no longer {@code commit()} (fsync) per write, and search must still see
 * both, since the SearcherManager is writer-NRT and {@link DirectLuceneMessageSearchRepository#searchIds}
 * calls {@code maybeRefresh} on every query.
 *
 * <p>Companion to {@link DirectLuceneMessageSearchRepositoryTest}, which drives the same property through
 * the full JPA @PostPersist/@PostRemove round-trip. This class isolates the writer/searcher contract,
 * with no JPA or entity hooks.
 */
class LuceneIndexerTest extends UnitTest {

    private static final LuceneIndexer.Scope SCOPE = LuceneIndexer.Scope.TASK_RUN_MESSAGE;

    @Test
    void upsertedDocIsSearchableAfterRefreshWithoutPerWriteCommit() throws Exception {
        try (var _ = LuceneTestIndex.openLease()) {
            var repo = new DirectLuceneMessageSearchRepository();
            // No commit() between upsert and search. searchIds() calls
            // maybeRefresh internally; the writer-NRT SearcherManager surfaces
            // the in-RAM segment even though it was never fsynced.
            LuceneIndexer.upsert(SCOPE, 42L, "the quick brown fox");

            var hits = repo.searchIds(SCOPE, "brown", 10);
            assertEquals(1, hits.size(), "upserted doc must be searchable via maybeRefresh, no per-write commit");
            assertEquals(42L, hits.getFirst());
        }
    }

    @Test
    void removeMakesDocNonSearchableAfterRefresh() throws Exception {
        try (var _ = LuceneTestIndex.openLease()) {
            var repo = new DirectLuceneMessageSearchRepository();
            LuceneIndexer.upsert(SCOPE, 7L, "uniquetoken12345 payload");
            assertEquals(1, repo.searchIds(SCOPE, "uniquetoken12345", 10).size(),
                    "doc must be findable before remove");

            LuceneIndexer.remove(SCOPE, 7L);

            // Again no commit() — maybeRefresh inside searchIds picks up the
            // in-RAM delete.
            assertTrue(repo.searchIds(SCOPE, "uniquetoken12345", 10).isEmpty(),
                    "removed doc must drop from search via maybeRefresh, no per-write commit");
        }
    }

    @Test
    void upsertOverwritesPriorContentForSameId() throws Exception {
        try (var _ = LuceneTestIndex.openLease()) {
            var repo = new DirectLuceneMessageSearchRepository();
            // updateDocument keys on the id Term, so a second upsert for the
            // same id replaces — not duplicates — the doc. Verifies the
            // commit-free path keeps the id unique.
            LuceneIndexer.upsert(SCOPE, 99L, "originalcontenttoken");
            assertEquals(1, repo.searchIds(SCOPE, "originalcontenttoken", 10).size());

            LuceneIndexer.upsert(SCOPE, 99L, "replacementcontenttoken");

            assertTrue(repo.searchIds(SCOPE, "originalcontenttoken", 10).isEmpty(),
                    "old content must no longer match after overwrite");
            var hits = repo.searchIds(SCOPE, "replacementcontenttoken", 10);
            // Exactly one hit proves the id was overwritten, not duplicated — a
            // second copy of id 99 would surface as a second hit for this token.
            assertEquals(1, hits.size(), "new content must match the same id exactly once, not duplicated");
            assertEquals(99L, hits.getFirst());
        }
    }

    @Test
    void closeStopsTheCommitSchedulerAndKeepsUncommittedWritesDurable() throws Exception {
        try (var _ = LuceneTestIndex.openLease()) {
            var repo = new DirectLuceneMessageSearchRepository();
            // JCLAW-752: close() now shuts the periodic-commit daemon down and waits
            // for an in-flight commit instead of interrupting it mid-fsync. The
            // observable contract either way is that nothing buffered is lost across
            // the shutdown and the next open() re-reads it from disk.
            LuceneIndexer.upsert(SCOPE, 4242L, "shutdownsurvivortoken");
            LuceneIndexer.close();
            assertFalse(LuceneIndexer.isOpen(), "close() must publish the closed state");

            LuceneIndexer.open();
            assertEquals(1, repo.searchIds(SCOPE, "shutdownsurvivortoken", 10).size(),
                    "close() must commit the in-RAM segment, not abandon it");
        }
    }

    @Test
    void aScopeThatLuceneClosedAfterAFailedWriteIsOpenedAgainWithWhatWasCommitted() throws Exception {
        try (var _ = LuceneTestIndex.openLease()) {
            var repo = new DirectLuceneMessageSearchRepository();
            LuceneIndexer.upsertOrThrow(SCOPE, 1L, "keptwalrus", null);
            LuceneIndexer.commitOrThrow(SCOPE);
            var folder = Path.of(Play.configuration.getProperty(LuceneIndexer.INDEX_PATH_PROPERTY), SCOPE.dirName());
            var away = folder.resolveSibling(SCOPE.dirName() + "-away");
            Files.move(folder, away);
            try {
                assertThrows(NoSuchFileException.class, () -> LuceneIndexer.upsertOrThrow(SCOPE, 2L, "lostwalrus", null));
            } finally {
                Files.move(away, folder);
            }
            assertThrows(AlreadyClosedException.class, () -> LuceneIndexer.upsertOrThrow(SCOPE, 2L, "walrus", null));
            assertThrows(AlreadyClosedException.class, () -> LuceneIndexer.removeByOwnerOrThrow(SCOPE, "1"));

            LuceneIndexer.reopenIfFailed(SCOPE);

            assertEquals(List.of(1L), repo.searchIds(SCOPE, "keptwalrus", 10));
            assertEquals(List.of(), repo.searchIds(SCOPE, "lostwalrus", 10));
            LuceneIndexer.upsertOrThrow(SCOPE, 2L, "newwalrus", null);
            assertEquals(List.of(2L), repo.searchIds(SCOPE, "newwalrus", 10));
        }
    }

    @Test
    void anOpenScopeIsNotOpenedAgainAndAClosedIndexStaysClosed() throws Exception {
        try (var _ = LuceneTestIndex.openLease()) {
            LuceneIndexer.upsertOrThrow(SCOPE, 1L, "uncommittedwalrus", null);
            LuceneIndexer.reopenIfFailed(SCOPE);
            assertEquals(List.of(1L), new DirectLuceneMessageSearchRepository().searchIds(SCOPE, "uncommittedwalrus", 10));

            LuceneIndexer.close();
            LuceneIndexer.reopenIfFailed(SCOPE);
            assertFalse(LuceneIndexer.isOpen());
            assertEquals("the search index is closed",
                    assertThrows(IOException.class, () -> LuceneIndexer.upsertOrThrow(SCOPE, 1L, "walrus", null)).getMessage());
            assertEquals("the search index is closed",
                    assertThrows(IOException.class, () -> LuceneIndexer.removeByOwnerOrThrow(SCOPE, "1")).getMessage());
        }
    }

    @Test
    void aCloseWhileEveryScopeIsCommittedClosesThemAll() throws Exception {
        try (var _ = LuceneTestIndex.openLease()) {
            for (int round = 0; round < 20; round++) closeWhileCommitting();
        }
    }

    private static void closeWhileCommitting() throws Exception {
        LuceneIndexer.open();
        var scopes = LuceneIndexer.Scope.values();
        var closed = new AtomicBoolean();
        var committed = new CountDownLatch(scopes.length);
        var committers = Arrays.stream(scopes).map(scope -> Thread.ofVirtual().start(() -> {
            for (long id = 1; !closed.get(); id++) {
                LuceneIndexer.upsert(scope, id, "racing");
                LuceneIndexer.commit(scope);
                committed.countDown();
            }
        })).toList();
        assertTrue(committed.await(30, TimeUnit.SECONDS));
        try {
            LuceneIndexer.close();
        } finally {
            closed.set(true);
            for (var committer : committers) committer.join();
        }
        assertFalse(LuceneIndexer.isOpen());
    }
}
