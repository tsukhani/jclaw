import jobs.SearchIndexRebuildJob;
import models.Agent;
import models.Conversation;
import models.Memory;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.apache.commons.io.FileUtils;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.db.jpa.JPA;
import play.server.Server;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;
import services.search.MessageSearchTestHooks;
import services.search.SearchIndexRebuild;
import services.search.SearchIndexState;
import services.search.SearchIndexState.Part;
import services.search.SearchIndexState.Phase;
import utils.AppClock;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.ObjIntConsumer;
import java.util.stream.IntStream;

import static services.search.LuceneIndexer.Scope.CONVERSATION_MESSAGE;
import static services.search.LuceneIndexer.Scope.MEMORY;
import static services.search.LuceneIndexer.Scope.SUBAGENT_RUN;
import static services.search.LuceneIndexer.Scope.TASK;
import static services.search.LuceneIndexer.Scope.TASK_RUN_MESSAGE;

/**
 * JF-900: a start leaves the rebuild of a short search index for after JClaw answers. What searches find meanwhile, what
 * the rebuild may not undo, what it reports, and what a stop or a failure leaves for the next start.
 */
class SearchIndexRebuildTest extends UnitTest {

    private static final List<String> SERVING = List.of("-XX:AOTCache=app.aot", "-Xmx2g");
    private static final String ANALYZER_KEY = "search.lucene.analyzerGeneration";
    private static final String MESSAGE_TEXT_KEY = "search.lucene.messageTextGeneration";
    private static void nothing(Scope unusedScope, int unusedPage) {
        // Stands in for the page hook of a rebuild no test interrupts between pages.
    }

    private DirectLuceneMessageSearchRepository repo;
    private Runnable unsubscribe = () -> { };

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        forgetGenerations();
        repo = new DirectLuceneMessageSearchRepository();
        MessageSearchTestHooks.setRepository(repo);
    }

    @AfterEach
    void teardown() {
        unsubscribe.run();
        MessageSearchTestHooks.setRepository(null);
        LuceneTestIndex.release();
        forgetGenerations();
    }

    private static void forgetGenerations() {
        ConfigService.delete(ANALYZER_KEY);
        ConfigService.delete(MESSAGE_TEXT_KEY);
    }

    // ─── a start does not wait for it ───

    @Test
    void aStartEndsAndSearchesAnswerWhileItsRebuildIsHeld() throws Exception {
        var ids = seedMessages(3, "heldtoken");
        LuceneIndexer.wipeForTest();
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        preparing(2, (_, _) -> {
            reached.countDown();
            awaitOpened(release);
        });
        startTheRebuildJob();

        assertTrue(reached.await(30, TimeUnit.SECONDS), "the rebuild never read a page");
        assertEquals(List.of(new Part(CONVERSATION_MESSAGE, 3, 0, false)), SearchIndexRebuild.state().scopes());
        assertEquals(Phase.REBUILDING, SearchIndexRebuild.state().phase());
        assertEquals(List.of(), found("heldtoken"), "nothing is indexed yet, and the search still answers");

        release.countDown();
        awaitPhase(Phase.FINISHED);
        assertEquals(ids, found("heldtoken"));
        assertGenerationsStored();
    }

    @Test
    void theRebuildReadsNothingUntilTheServerListens() throws Exception {
        seedMessages(1, "listentoken");
        LuceneIndexer.wipeForTest();
        var asked = new AtomicInteger();
        var askedAtFirstPage = new AtomicInteger();

        preparing(10, (_, _) -> askedAtFirstPage.set(asked.get()));
        SearchIndexRebuild.start(() -> asked.incrementAndGet() == 3);
        awaitPhase(Phase.FINISHED);

        assertEquals(3, askedAtFirstPage.get());
    }

    @Test
    void theStartJobsRebuildWaitsForTheServersHttpPort() throws Exception {
        assertTheJobWaitsFor(() -> Server.httpPort = 9000);
    }

    @Test
    void theStartJobsRebuildWaitsForTheServersHttpsPort() throws Exception {
        assertTheJobWaitsFor(() -> Server.httpsPort = 9443);
    }

    /** The ports are 0 until the server binds, as they are while a start runs its jobs. */
    private void assertTheJobWaitsFor(Runnable bind) throws Exception {
        var ids = seedMessages(1, "bindtoken");
        LuceneIndexer.wipeForTest();
        int http = Server.httpPort;
        int https = Server.httpsPort;
        var boundAtFirstPage = new AtomicReference<Boolean>();
        try {
            Server.httpPort = 0;
            Server.httpsPort = 0;
            preparing(10, (_, _) -> boundAtFirstPage.compareAndSet(null, Server.httpPort != 0 || Server.httpsPort != 0));
            startTheRebuildJob();
            AwaitFixture.await().until(() -> boundAtFirstPage.get() != null || theRebuildsThreadWaits());

            bind.run();
            awaitPhase(Phase.FINISHED);
        } finally {
            Server.httpPort = http;
            Server.httpsPort = https;
        }

        assertTrue(boundAtFirstPage.get());
        assertEquals(ids, found("bindtoken"));
    }

    private static boolean theRebuildsThreadWaits() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().equals("jclaw-search-rebuild") && t.getState() == Thread.State.TIMED_WAITING);
    }

    @Test
    void aStopWhileTheRebuildWaitsForTheServerReadsNothing() throws Exception {
        seedMessages(1, "neverlistentoken");
        LuceneIndexer.wipeForTest();
        var pages = new AtomicInteger();
        var asked = new CountDownLatch(1);

        preparing(10, (_, _) -> pages.incrementAndGet());
        SearchIndexRebuild.start(() -> {
            asked.countDown();
            return false;
        });
        assertTrue(asked.await(30, TimeUnit.SECONDS));
        SearchIndexRebuild.closeIndex();

        assertEquals(0, pages.get());
        assertFalse(LuceneIndexer.isOpen());
    }

    @Test
    void aWholeIndexLeavesNothingToRebuild() {
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        var ids = seedMessages(2, "wholetoken");
        var pages = new AtomicInteger();

        startAndRebuild(10, (_, _) -> pages.incrementAndGet());

        assertEquals(0, pages.get());
        assertEquals(new SearchIndexState(Phase.IDLE, List.of(), null, null, null, null, null, null),
                SearchIndexRebuild.state());
        assertEquals(ids, found("wholetoken"));
    }

    @Test
    void aNewInstallRebuildsNothingAndRecordsWhatItsIndexIsWrittenWith() throws Exception {
        preparing(10, SearchIndexRebuildTest::nothing);

        assertEquals(Phase.IDLE, SearchIndexRebuild.state().phase());
        assertGenerationsStored();
    }

    // ─── what searches find meanwhile ───

    @Test
    void aSearchDuringTheRebuildFindsTheNewestRowsIndexedSoFar() {
        var ids = seedMessages(5, "newesttoken");
        LuceneIndexer.wipeForTest();
        var duringSecondPage = new ArrayList<Long>();
        var pages = new AtomicInteger();

        startAndRebuild(2, (_, _) -> {
            if (pages.incrementAndGet() == 2) duringSecondPage.addAll(found("newesttoken"));
        });

        assertEquals(ids.subList(3, 5), duringSecondPage);
        assertEquals(ids, found("newesttoken"));
    }

    @Test
    void aRowDeletedAfterItsPageWasReadDoesNotComeBack() {
        var ids = seedMessages(3, "deletedtoken");
        LuceneIndexer.wipeForTest();

        startAndRebuild(10, (_, _) -> Tx.run(() -> {
            Message.<Message>findById(ids.get(1)).delete();
        }));

        assertEquals(List.of(ids.getFirst(), ids.get(2)), found("deletedtoken"));
        assertEquals(2, LuceneIndexer.docCount(CONVERSATION_MESSAGE));
    }

    @Test
    void aRowABulkDeleteTookAfterItsPageWasReadDoesNotComeBack() {
        var ids = seedMessages(3, "bulktoken");
        LuceneIndexer.wipeForTest();

        startAndRebuild(10, (_, _) -> Tx.run(() -> {
            JPA.em().createQuery("DELETE FROM Message m WHERE m.id = :id").setParameter("id", ids.get(1)).executeUpdate();
            LuceneIndexer.removeAll(CONVERSATION_MESSAGE, List.of(ids.get(1)));
        }));

        assertEquals(List.of(ids.getFirst(), ids.get(2)), found("bulktoken"));
        assertEquals(2, LuceneIndexer.docCount(CONVERSATION_MESSAGE));
    }

    /** The hook evicts at flush, so until the commit a page still holds the row, and re-reading the table would too. */
    @Test
    void aRowWhoseDeleteCommitsAfterTheRebuildReadItDoesNotComeBack() throws Exception {
        var ids = seedMessages(3, "uncommittedtoken");
        LuceneIndexer.wipeForTest();
        preparing(10, SearchIndexRebuildTest::nothing);
        var evicted = new CountDownLatch(1);
        var rebuilt = new CountDownLatch(1);
        var deleting = Thread.ofVirtual().start(() -> Tx.run(() -> {
            Message.<Message>findById(ids.get(1)).delete();
            JPA.em().flush();
            evicted.countDown();
            awaitOpened(rebuilt);
        }));
        assertTrue(evicted.await(30, TimeUnit.SECONDS));

        SearchIndexRebuild.rebuildHereForTest();
        rebuilt.countDown();
        assertTrue(deleting.join(Duration.ofSeconds(30)));

        assertEquals(List.of(ids.getFirst(), ids.get(2)), found("uncommittedtoken"));
        assertEquals(2, LuceneIndexer.docCount(CONVERSATION_MESSAGE));
    }

    @Test
    void aRowEditedAfterItsPageWasReadKeepsItsNewText() {
        var ids = seedMessages(2, "oldtexttoken");
        LuceneIndexer.wipeForTest();

        startAndRebuild(10, (_, _) -> Tx.run(() -> {
            Message m = Message.findById(ids.getFirst());
            m.content = "newtexttoken";
            m.save();
        }));

        assertEquals(List.of(ids.getFirst()), found("newtexttoken"));
        assertEquals(List.of(ids.get(1)), found("oldtexttoken"));
    }

    @Test
    void aRowWrittenDuringTheRebuildIsFoundAtOnceAndAfterIt() {
        seedMessages(2, "beforetoken");
        LuceneIndexer.wipeForTest();
        var written = new ArrayList<Long>();
        var foundAtOnce = new ArrayList<Long>();

        startAndRebuild(10, (_, _) -> {
            written.addAll(seedMessages(1, "duringtoken"));
            foundAtOnce.addAll(found("duringtoken"));
        });

        assertEquals(written, foundAtOnce);
        assertEquals(written, found("duringtoken"));
        assertEquals(3, LuceneIndexer.docCount(CONVERSATION_MESSAGE));
    }

    /** Once the part is whole nothing is held against a row any more, so a restore of its old text is indexed. */
    @Test
    void anEditAfterTheRebuildIsIndexedAsAlways() {
        var ids = seedMessages(1, "afterwardstoken");
        LuceneIndexer.wipeForTest();
        startAndRebuild(10, SearchIndexRebuildTest::nothing);

        Tx.run(() -> {
            Message m = Message.findById(ids.getFirst());
            m.content = "laterstoken";
            m.save();
        });

        assertEquals(ids, found("laterstoken"));
        assertEquals(List.of(), found("afterwardstoken"));
    }

    // ─── a stop, and the next start ───

    @Test
    void aStopHalfWayLeavesAShortIndexThatTheNextStartRebuilds() throws Exception {
        var ids = seedMessages(5, "stoptoken");
        LuceneIndexer.wipeForTest();
        var pages = new AtomicInteger();

        startAndRebuild(2, (_, _) -> {
            if (pages.incrementAndGet() == 2) SearchIndexRebuild.closeIndex();
        });

        assertEquals(Phase.REBUILDING, SearchIndexRebuild.state().phase(), "a stop is no failure");
        assertNull(ConfigService.get(ANALYZER_KEY));
        assertNull(ConfigService.get(MESSAGE_TEXT_KEY));

        preparing(10, SearchIndexRebuildTest::nothing);
        assertEquals(ids.subList(3, 5), found("stoptoken"), "the stopped rebuild's own pages were kept");
        assertEquals(List.of(new Part(CONVERSATION_MESSAGE, 5, 0, false)), SearchIndexRebuild.state().scopes());
        SearchIndexRebuild.rebuildHereForTest();
        assertEquals(ids, found("stoptoken"));
        assertGenerationsStored();
    }

    /** The document count is whole here, so only the generation can bring the next start to the rebuild still due. */
    @Test
    void aStopHalfWayThroughAnAnalyzerChangeIsRebuiltAtTheNextStart() throws Exception {
        seedMessages(5, "analyzertoken");
        var pages = new AtomicInteger();
        startAndRebuild(2, (_, _) -> {
            if (pages.incrementAndGet() == 2) SearchIndexRebuild.closeIndex();
        });

        preparing(10, SearchIndexRebuildTest::nothing);

        assertEquals(5, LuceneIndexer.docCount(CONVERSATION_MESSAGE));
        assertEquals(Phase.REBUILDING, SearchIndexRebuild.state().phase());
    }

    @Test
    void theIndexClosesOnlyAfterTheRebuildsThreadHasEnded() throws Exception {
        seedMessages(3, "closetoken");
        LuceneIndexer.wipeForTest();
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var openWhenReleased = new ArrayList<Boolean>();
        preparing(2, (_, _) -> {
            reached.countDown();
            awaitOpened(release);
            openWhenReleased.add(LuceneIndexer.isOpen());
        });
        startTheRebuildJob();
        assertTrue(reached.await(30, TimeUnit.SECONDS));

        var closing = Thread.ofVirtual().start(SearchIndexRebuild::closeIndex);
        AwaitFixture.await().until(() -> closing.getState() == Thread.State.TIMED_WAITING);
        release.countDown();
        assertTrue(closing.join(Duration.ofSeconds(30)));

        assertEquals(List.of(true), openWhenReleased, "one page read, and the index still open under it");
        assertFalse(LuceneIndexer.isOpen());
        assertEquals(Phase.REBUILDING, SearchIndexRebuild.state().phase());
    }

    /** The stop closes the database under a rebuild that is reading: its read fails, and nothing is wrong with the index. */
    @Test
    void aFailureDuringAStopIsReportedAsCutShortNotAsFailed() {
        seedMessages(3, "stopfailtoken");
        LuceneIndexer.wipeForTest();
        var phases = new ArrayList<>();
        unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (type.equals("search.index")) phases.add(data.get("phase"));
        });

        var logged = EventLogger.captureForTest(() -> startAndRebuild(2, (_, _) -> {
            SearchIndexRebuild.closeIndex();
            throw new IllegalStateException("wrapped", new IOException("The database has been closed"));
        }));

        assertEquals(Phase.REBUILDING, SearchIndexRebuild.state().phase());
        assertNull(SearchIndexRebuild.state().error());
        assertEquals(List.of(), phases);
        assertEquals(List.of("INFO Search index rebuild cut short by the shutdown: The database has been closed"),
                logged.stream().map(line -> line.level() + " " + line.message())
                        .filter(line -> line.contains("Search index rebuild")).toList());
        assertNull(ConfigService.get(ANALYZER_KEY));
    }

    // ─── what it reports ───

    @Test
    void thePartsGoSmallOnesFirstAndEndWithTheSameLogLines() throws Exception {
        var messages = seedMessages(4, "alltoken");
        var transcript = seedTranscript("alltoken");
        var run = seedSubagentRun("alltoken");
        var tasks = Tx.run(() -> Task.count());
        LuceneIndexer.wipeForTest();
        var read = new ArrayList<Scope>();
        var before = Instant.now();

        var logged = EventLogger.captureForTest(
                () -> startAndRebuild(100, System::nanoTime, (scope, _) -> read.add(scope)));

        assertEquals(List.of(MEMORY, TASK, SUBAGENT_RUN, TASK_RUN_MESSAGE, CONVERSATION_MESSAGE), read);
        var state = SearchIndexRebuild.state();
        assertEquals(Phase.FINISHED, state.phase());
        assertEquals(List.of(new Part(TASK, tasks, tasks, true), new Part(SUBAGENT_RUN, 1, 1, true),
                new Part(TASK_RUN_MESSAGE, 1, 1, true), new Part(CONVERSATION_MESSAGE, 4, 4, true)), state.scopes());
        assertFalse(state.startedAt().isBefore(before));
        assertFalse(state.finishedAt().isBefore(state.startedAt()));
        assertEquals(List.of("Lucene index backfilled: scope=TASK rows=" + tasks,
                "Lucene index backfilled: scope=SUBAGENT_RUN rows=1",
                "Lucene index backfilled: scope=TASK_RUN_MESSAGE rows=1",
                "Lucene index backfilled: scope=CONVERSATION_MESSAGE rows=4",
                "Search index rebuilt for analyzer generation kstem-1",
                "Search index rebuild finished: rows=" + (tasks + 6) + " in " + state.tookSeconds() + " s"),
                logged.stream().map(EventLogger.Captured::message).toList());
        assertEquals(messages, found("alltoken"));
        assertEquals(List.of(transcript), repo.searchIds(TASK_RUN_MESSAGE, "alltoken", 10));
        assertEquals(List.of(run), repo.searchIds(SUBAGENT_RUN, "alltoken", 10));
        assertGenerationsStored();
    }

    /** Pages at 0, 0.999999999, 1 and 1.5 s: the second is under a second after the first's event, the third is not. */
    @Test
    void progressGoesOutAtMostOnceASecondAndAsEachPartAndTheRebuildEnd() {
        seedMessages(3, "eventtoken");
        LuceneIndexer.wipeForTest();
        var clock = new AtomicLong();
        var pageTimes = List.of(0L, 999_999_999L, 1_000_000_000L, 1_500_000_000L).iterator();
        var events = new ArrayList<Map<String, Object>>();
        unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (type.equals("search.index")) events.add(data);
        });

        startAndRebuild(1, clock::get, afterTheStart((_, _) -> clock.set(pageTimes.next())));

        assertEquals(List.of(new Part(CONVERSATION_MESSAGE, 3, 1, false), new Part(CONVERSATION_MESSAGE, 3, 3, false),
                        new Part(CONVERSATION_MESSAGE, 3, 3, true), new Part(CONVERSATION_MESSAGE, 3, 3, true)),
                events.stream().map(e -> ((List<?>) e.get("scopes")).getFirst()).toList());
        assertEquals(List.of(Phase.REBUILDING, Phase.REBUILDING, Phase.REBUILDING, Phase.FINISHED),
                events.stream().map(e -> e.get("phase")).toList());
        assertEquals(1L, events.getLast().get("tookSeconds"), "1.5 s is said as 1, rounded down");
        assertEquals(Arrays.stream(SearchIndexState.class.getRecordComponents()).map(c -> c.getName()).toList(),
                List.copyOf(events.getFirst().keySet()));
    }

    @Test
    void theTimeLeftIsSaidOnlyInTheLastPartAndFromFiveSecondsIntoIt() {
        seedTaskNamed("estimatetoken one");
        seedMessages(4, "estimatetoken");
        LuceneIndexer.wipeForTest();
        var clock = new AtomicLong();
        var seconds = List.of(20, 20, 24, 25, 30, 30, 30).iterator();
        var left = new ArrayList<Long>();

        startAndRebuild(1, () -> {
            var state = SearchIndexRebuild.state();
            if (state.phase() == Phase.REBUILDING) left.add(state.secondsLeft());
            return clock.get();
        }, afterTheStart((_, _) -> clock.set(TimeUnit.SECONDS.toNanos(seconds.next()))));

        // The task's part ran 20 s. Messages: 4 s in, none; 5 s for 2 of 4 rows, 5 more; 10 s for 3 of 4, 3.3 rounded up.
        assertEquals(List.of(5L, 4L, 0L), left.stream().filter(Objects::nonNull).distinct().toList());
    }

    @Test
    void anEstimateNeedsFiveSecondsAndARowAndNeverGoesBelowZero() {
        assertNull(SearchIndexRebuild.secondsLeft(Duration.ofMillis(4_999), 100, 200));
        assertEquals(5L, SearchIndexRebuild.secondsLeft(Duration.ofSeconds(5), 100, 200));
        assertEquals(6L, SearchIndexRebuild.secondsLeft(Duration.ofSeconds(5), 100, 201), "5.05 s is rounded up");
        assertNull(SearchIndexRebuild.secondsLeft(Duration.ofSeconds(5), 0, 200));
        assertEquals(0L, SearchIndexRebuild.secondsLeft(Duration.ofSeconds(5), 201, 200), "rows written meanwhile");
    }

    // ─── failures ───

    @Test
    void aRebuildThatCannotWriteFailsWithTheReasonAndIsDueAtTheNextStart() {
        seedTaskNamed("failtoken task");
        var ids = seedMessages(5, "failtoken");
        LuceneIndexer.wipeForTest();
        var pages = new AtomicInteger();

        var logged = EventLogger.captureForTest(() -> startAndRebuild(2, (scope, _) -> {
            if (scope == CONVERSATION_MESSAGE && pages.incrementAndGet() == 2) LuceneIndexer.close();
        }));

        var state = SearchIndexRebuild.state();
        assertEquals(Phase.FAILED, state.phase());
        assertEquals("the search index is closed", state.error());
        assertEquals(List.of(new Part(TASK, 1, 1, true), new Part(CONVERSATION_MESSAGE, 5, 2, false)), state.scopes());
        assertNull(state.finishedAt());
        assertNull(state.tookSeconds());
        var messages = logged.stream().map(EventLogger.Captured::message).toList();
        assertTrue(messages.contains("Search index rebuild failed in CONVERSATION_MESSAGE; searches can miss matches. "
                + "JClaw tries again by itself: the search index is closed"), messages.toString());
        assertFalse(messages.stream().anyMatch(m -> m.startsWith("Lucene index backfilled: scope=CONVERSATION_MESSAGE")
                || m.startsWith("Search index rebuild finished")), messages.toString());
        assertNull(ConfigService.get(ANALYZER_KEY));
        assertNull(ConfigService.get(MESSAGE_TEXT_KEY));

        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        assertEquals(Phase.FINISHED, SearchIndexRebuild.state().phase());
        assertEquals(ids, found("failtoken"));
        assertGenerationsStored();
    }

    /** Every row was taken, and the commit that would keep them fails: the last page is the empty one before it. */
    @Test
    void aFailedCommitAtAPartsEndFailsTheRebuildThoughEveryRowWasRead() {
        var ids = seedMessages(4, "committoken");
        LuceneIndexer.wipeForTest();
        var folder = Path.of(Play.configuration.getProperty(LuceneIndexer.INDEX_PATH_PROPERTY), CONVERSATION_MESSAGE.dirName());

        var logged = EventLogger.captureForTest(() -> startAndRebuild(2, (_, rows) -> {
            if (rows == 0) FileUtils.deleteQuietly(folder.toFile());
        }));

        var state = SearchIndexRebuild.state();
        assertEquals(Phase.FAILED, state.phase());
        assertEquals(List.of(new Part(CONVERSATION_MESSAGE, 4, 4, false)), state.scopes());
        assertEquals(List.of("Search index rebuild failed in CONVERSATION_MESSAGE; searches can miss matches. JClaw tries "
                + "again by itself: " + state.error()),
                logged.stream().map(EventLogger.Captured::message)
                        .filter(m -> m.startsWith("Search index re") || m.startsWith("Lucene index backfilled")).toList());
        assertNull(ConfigService.get(MESSAGE_TEXT_KEY));

        SearchIndexRebuild.closeIndex();
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        assertEquals(ids, found("committoken"));
        assertGenerationsStored();
    }

    @Test
    void aFailureIsPublishedWithTheReasonUnderAnyWrapping() {
        seedMessages(1, "wrappedtoken");
        LuceneIndexer.wipeForTest();
        var events = new ArrayList<Map<String, Object>>();
        unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (type.equals("search.index")) events.add(data);
        });

        startAndRebuild(10, failing(CONVERSATION_MESSAGE));

        assertEquals(1, events.size());
        assertEquals(Phase.FAILED, events.getFirst().get("phase"));
        assertEquals("No space left on device", events.getFirst().get("error"));
    }

    /** The memories' rebuild runs before JClaw answers, and its failure keeps neither the start nor the rest from going on. */
    @Test
    void aFailedMemoryRebuildIsReportedApartAndKeepsTheAnalyzerGenerationUnwritten() {
        seedMemory("memoryfailtoken");
        var ids = seedMessages(2, "memoryfailtoken");
        LuceneIndexer.wipeForTest();

        startAndRebuild(10, System::nanoTime, failing(MEMORY));

        var state = SearchIndexRebuild.state();
        assertEquals(Phase.FINISHED, state.phase());
        assertNull(state.error());
        assertEquals("No space left on device", state.memoryError());
        assertEquals(ids, found("memoryfailtoken"));
        assertNull(ConfigService.get(ANALYZER_KEY), "the analyzer's generation covers the memories too");
        assertEquals("operator-words-1", ConfigService.get(MESSAGE_TEXT_KEY));

        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        assertNull(SearchIndexRebuild.state().memoryError());
        assertEquals(1, LuceneIndexer.docCount(MEMORY));
        assertGenerationsStored();
    }

    @Test
    void theMemoriesAreWholeBeforeJClawAnswers() throws Exception {
        seedMemory("memoryfirsttoken");
        seedMessages(1, "memoryfirsttoken");
        LuceneIndexer.wipeForTest();

        preparing(10, SearchIndexRebuildTest::nothing);

        assertEquals(1, repo.searchIds(MEMORY, "memoryfirsttoken", 10).size());
        assertEquals(List.of(), found("memoryfirsttoken"));
        assertEquals(List.of(new Part(CONVERSATION_MESSAGE, 1, 0, false)), SearchIndexRebuild.state().scopes());
    }

    @Test
    void anIndexAnotherProgramHoldsIsReportedAsNotOpened() throws Exception {
        seedMessages(1, "lockedtoken");
        LuceneIndexer.close();
        var folder = Path.of(Play.configuration.getProperty(LuceneIndexer.INDEX_PATH_PROPERTY), SUBAGENT_RUN.dirName());

        IOException refused;
        try (var directory = FSDirectory.open(folder); var _ = directory.obtainLock("write.lock")) {
            refused = assertThrows(IOException.class, () -> repo.init());
        }

        assertEquals(new SearchIndexState(Phase.NOT_OPENED, List.of(), null, null, null, null, refused.getMessage(), null),
                SearchIndexRebuild.state());
        assertEquals(List.of(), found("lockedtoken"));
        SearchIndexRebuild.start(() -> true);
        assertEquals(Phase.NOT_OPENED, SearchIndexRebuild.state().phase());
    }

    // ─── while JClaw runs ───

    /** What was written since the last commit is lost with the failed write, and what is written until the repair too. */
    @Test
    void anIndexLuceneClosedIsWholeAgainWithoutARestart() {
        var ids = seedMessages(4, "keptwalrus");
        startAndRebuild(2, SearchIndexRebuildTest::nothing);
        LuceneIndexer.commit(CONVERSATION_MESSAGE);
        var uncommitted = seedMessages(1, "uncommittedwalrus");

        var during = new ArrayList<Long>();
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> {
            during.addAll(seedMessages(1, "duringwalrus"));
            edit(ids.getFirst(), "editedwalrus");
            Tx.run(() -> {
                Message.<Message>findById(ids.get(1)).delete();
            });
        });

        tick(2, SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);

        assertEquals(List.of(ids.get(2), ids.get(3)), found("keptwalrus"));
        assertEquals(List.of(ids.getFirst()), found("editedwalrus"));
        assertEquals(uncommitted, found("uncommittedwalrus"));
        assertEquals(during, found("duringwalrus"));
        assertEquals(5, LuceneIndexer.docCount(CONVERSATION_MESSAGE), "no document is left of the deleted row");
        assertEquals(List.of(new Part(CONVERSATION_MESSAGE, 5, 5, true)), SearchIndexRebuild.state().scopes());
        assertNull(SearchIndexRebuild.state().agentNote(CONVERSATION_MESSAGE));
    }

    @Test
    void everyPartATableFillsIsRepaired() throws Exception {
        var task = seedTaskNamed("everywalrus task");
        var transcript = seedTranscript("everywalrus");
        var run = seedSubagentRun("everywalrus");
        seedMemory("everywalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        for (var scope : List.of(MEMORY, TASK, SUBAGENT_RUN, TASK_RUN_MESSAGE)) LuceneFaults.failAWrite(scope, () -> { });

        tick(10, SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);

        assertEquals(List.of(MEMORY, TASK, SUBAGENT_RUN, TASK_RUN_MESSAGE),
                SearchIndexRebuild.state().scopes().stream().map(Part::scope).toList());
        assertTrue(repo.searchIds(TASK, "everywalrus", 10).contains(task));
        assertEquals(List.of(transcript), repo.searchIds(TASK_RUN_MESSAGE, "everywalrus", 10));
        assertEquals(List.of(run), repo.searchIds(SUBAGENT_RUN, "everywalrus", 10));
        assertEquals(1, repo.searchIds(MEMORY, "everywalrus", 10).size());
    }

    @Test
    void aClosedIndexAnswersFromWhatItHeldUntilItIsRepaired() {
        var ids = seedMessages(2, "heldwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        assertEquals(ids, found("heldwalrus"));
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        assertEquals(ids, found("heldwalrus"));
        var duringTheRepair = new ArrayList<Long>();

        tick(10, (_, _) -> duringTheRepair.addAll(found("heldwalrus")));
        awaitPhase(Phase.FINISHED);

        assertEquals(ids, duringTheRepair);
    }

    /** A disk that stays full: the same failure is logged once, searches still answer, and each wait is longer. */
    @Test
    void aRepairThatFailsIsTriedAgainLaterAndItsFailureLoggedOnce() {
        var ids = seedMessages(2, "fullwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        assertEquals(ids, found("fullwalrus"));
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        var tries = new AtomicInteger();
        ObjIntConsumer<Scope> full = (scope, rows) -> {
            tries.incrementAndGet();
            failing(CONVERSATION_MESSAGE).accept(scope, rows);
        };

        var logged = EventLogger.captureMatchingForTest(line -> line.message().contains("earch index"), live -> {
            tickAfter(Duration.ZERO, full);
            awaitPhase(Phase.FAILED);
            assertEquals(ids, found("fullwalrus"));
            tickAfter(Duration.ofSeconds(50), full);
            assertEquals(1, tries.get(), "the second try waits a minute");
            tickAfter(Duration.ofSeconds(70), full);
            awaitPhase(Phase.FAILED);
            tickAfter(Duration.ofSeconds(110), full);
            assertEquals(2, tries.get(), "and the third two minutes");
            tickAfter(Duration.ofSeconds(130), SearchIndexRebuildTest::nothing);
            AwaitFixture.await().until(() -> live.stream().anyMatch(line -> line.message().contains("finished")));
        });

        assertEquals(List.of("A failed write closed the search index of CONVERSATION_MESSAGE",
                        "Search index rebuild failed in CONVERSATION_MESSAGE", "Search index rebuild finished: rows=2 in 0 s"),
                logged.stream().map(line -> line.message().split(";")[0]).toList());
        assertEquals(ids, found("fullwalrus"));
    }

    @Test
    void theWaitBetweenTriesEndsAtAnHour() {
        seedMessages(1, "hourwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        var tries = new AtomicInteger();
        ObjIntConsumer<Scope> full = (scope, rows) -> {
            tries.incrementAndGet();
            failing(CONVERSATION_MESSAGE).accept(scope, rows);
        };
        IntStream.rangeClosed(1, 9).forEach(n -> {
            tickAfter(Duration.ofSeconds(3_601), full);
            awaitPhase(Phase.FAILED);
            assertEquals(n, tries.get());
        });
        tickAfter(Duration.ofSeconds(3_500), full);
        assertEquals(9, tries.get());
    }

    /** A disk with just too little room: the repair fits, and the writes after it close the index again. */
    @Test
    void anIndexClosedAgainRightAfterARepairWaitsAndIsSaidToBeShortMeanwhile() {
        var ids = seedMessages(2, "againwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        tick(10, SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);

        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        tickAfter(Duration.ofSeconds(50), SearchIndexRebuildTest::nothing);

        assertEquals(Phase.FAILED, SearchIndexRebuild.state().phase());
        assertNotNull(SearchIndexRebuild.state().agentNote(CONVERSATION_MESSAGE));
        assertNull(SearchIndexRebuild.state().agentNote(TASK));
        tickAfter(Duration.ofSeconds(70), SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);
        assertEquals(ids, found("againwalrus"));

        // A tick that finds all well once the wait has passed ends the count: the next fault is repaired at once.
        tickAfter(Duration.ofSeconds(130), SearchIndexRebuildTest::nothing);
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        tick(10, SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);
        assertEquals(ids, found("againwalrus"));
    }

    /** Its row is in neither the closed index nor, until it commits, the table. */
    @Test
    void aRowSavedDuringTheFaultAndCommittedAsTheRepairBeginsIsFound() throws Exception {
        var earlier = seedMessages(1, "openwalrus").getFirst();
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        var started = new CountDownLatch(1);
        var flushed = new CountDownLatch(1);
        var added = new ArrayList<Long>();
        var saving = new ArrayList<Thread>();
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> {
            saving.add(Thread.ofVirtual().start(() -> Tx.run(() -> {
                var m = new Message();
                m.conversation = Message.<Message>findById(earlier).conversation;
                m.role = MessageRole.USER.value;
                m.content = "straddlingwalrus";
                m.save();
                JPA.em().flush();
                added.add(m.id);
                flushed.countDown();
                awaitOpened(started);
            })));
            awaitOpened(flushed);
        });

        LuceneFaults.tick();
        AwaitFixture.await().until(() -> SearchIndexRebuild.state().scopes().getFirst().rows() > 0);
        started.countDown();
        assertTrue(saving.getFirst().join(Duration.ofSeconds(30)));
        awaitPhase(Phase.FINISHED);

        assertEquals(added, found("straddlingwalrus"));
    }

    /** Rows wait in memory until something has them written, which is often a search. */
    @Test
    void theSearchThatMeetsTheFailedWriteAnswersFromWhatTheIndexHeld() {
        var ids = seedMessages(2, "metwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        assertEquals(ids, found("metwalrus"));
        var later = seedMessages(1, "metwalrus");

        LuceneFaults.outOfReach(CONVERSATION_MESSAGE, () -> assertEquals(ids, found("metwalrus")));
        tick(10, SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);

        assertEquals(List.of(ids.getFirst(), ids.getLast(), later.getFirst()), found("metwalrus"));
    }

    /** As many documents as rows, so the count a start takes cannot tell it of the edit. */
    @Test
    void aStopBeforeTheRepairLeavesItToTheNextStart() {
        var ids = seedMessages(2, "stoppedwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        LuceneIndexer.commit(CONVERSATION_MESSAGE);
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> edit(ids.getFirst(), "latertextwalrus"));

        SearchIndexRebuild.closeIndex();
        startAndRebuild(10, SearchIndexRebuildTest::nothing);

        assertEquals(List.of(ids.getFirst()), found("latertextwalrus"));
        assertEquals(List.of(ids.getLast()), found("stoppedwalrus"));
        assertNull(ConfigService.get(REPAIR_DUE_KEY));
    }

    /** What a kill leaves: the index is not closed in order, so only what the repair noted as it began is known. */
    @Test
    void aKillAfterAFailedRepairLeavesItToTheNextStart() throws Exception {
        var ids = seedMessages(2, "killedwalrus");
        seedMemory("killedwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        LuceneIndexer.commit(CONVERSATION_MESSAGE);
        LuceneIndexer.commit(MEMORY);
        LuceneFaults.failAWrite(MEMORY, () -> { });
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> edit(ids.getFirst(), "latertextwalrus"));
        tick(10, failing(CONVERSATION_MESSAGE));
        awaitPhase(Phase.FAILED);
        assertEquals("CONVERSATION_MESSAGE,MEMORY", ConfigService.get(REPAIR_DUE_KEY));

        LuceneIndexer.close();
        startAndRebuild(10, SearchIndexRebuildTest::nothing);

        assertEquals(List.of(ids.getFirst()), found("latertextwalrus"));
        assertEquals(List.of(ids.getLast()), found("killedwalrus"));
        assertEquals(1, repo.searchIds(MEMORY, "killedwalrus", 10).size());
        assertNull(ConfigService.get(REPAIR_DUE_KEY));
    }

    @Test
    void anIndexThatWaitsForItsNextRepairIsLeftToAStartToo() {
        seedMessages(1, "waitingwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        tick(10, SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);
        AwaitFixture.await().untilAsserted(() -> assertNull(ConfigService.get(REPAIR_DUE_KEY)));

        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        tick(10, SearchIndexRebuildTest::nothing);

        AwaitFixture.await().untilAsserted(() -> assertEquals("CONVERSATION_MESSAGE", ConfigService.get(REPAIR_DUE_KEY)));
    }

    /** A start's rebuild that failed is completed too, and only then are the generations it was for recorded. */
    @Test
    void aStartsFailedRebuildIsCompletedWithoutARestart() throws Exception {
        var task = seedTaskNamed("startwalrus task");
        var ids = seedMessages(3, "startwalrus");
        LuceneIndexer.wipeForTest();
        startAndRebuild(10, failing(CONVERSATION_MESSAGE));
        assertEquals(Phase.FAILED, SearchIndexRebuild.state().phase());
        assertNull(ConfigService.get(ANALYZER_KEY));

        tickAfter(Duration.ofSeconds(70), SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);

        assertEquals(List.of(new Part(CONVERSATION_MESSAGE, 3, 3, true)), SearchIndexRebuild.state().scopes());
        assertEquals(ids, found("startwalrus"));
        assertEquals(List.of(task), repo.searchIds(TASK, "startwalrus", 10));
        assertGenerationsStored();
    }

    @Test
    void theMemoriesAStartCouldNotRebuildAreCompletedWithoutARestart() throws Exception {
        seedMemory("latewalrus");
        LuceneIndexer.wipeForTest();
        startAndRebuild(10, System::nanoTime, failing(MEMORY));
        assertEquals("No space left on device", SearchIndexRebuild.state().memoryError());

        tick(10, SearchIndexRebuildTest::nothing);
        awaitPhase(Phase.FINISHED);

        assertNull(SearchIndexRebuild.state().memoryError());
        assertEquals(1, repo.searchIds(MEMORY, "latewalrus", 10).size());
    }

    @Test
    void aStopEndsARepairAndNoneStartsAfterIt() throws Exception {
        seedMessages(6, "stopwalrus");
        startAndRebuild(10, SearchIndexRebuildTest::nothing);
        LuceneFaults.failAWrite(CONVERSATION_MESSAGE, () -> { });
        var pages = new AtomicInteger();
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        tick(2, (_, _) -> {
            if (pages.incrementAndGet() == 1) {
                reached.countDown();
                awaitOpened(release);
            }
        });
        assertTrue(reached.await(30, TimeUnit.SECONDS));
        var closing = Thread.ofVirtual().start(SearchIndexRebuild::closeIndex);
        AwaitFixture.await().until(() -> closing.getState() == Thread.State.TIMED_WAITING);
        release.countDown();
        assertTrue(closing.join(Duration.ofSeconds(30)));

        assertEquals(1, pages.get());
        assertFalse(LuceneIndexer.isOpen());
        tick(2, (_, _) -> pages.incrementAndGet());
        assertEquals(1, pages.get());
    }

    // ─── what an agent is told, and when a delete waits ───

    private static SearchIndexState stateOf(Phase phase, String memoryError, Part... parts) {
        return new SearchIndexState(phase, List.of(parts), null, null, null, null, null, memoryError);
    }

    @Test
    void anAgentIsToldOnlyOfThePartsItsSearchReads() {
        var state = stateOf(Phase.REBUILDING, null, new Part(TASK, 3, 3, true), new Part(CONVERSATION_MESSAGE, 9, 2, false));

        assertNull(state.agentNote(TASK));
        assertNull(state.agentNote(SUBAGENT_RUN), "a part the rebuild does not cover was whole");
        assertNull(state.agentNote(MEMORY));
        assertEquals("The search index is still being rebuilt, so matches can be missing here. Search again later before you "
                + "say that something does not exist.", state.agentNote(CONVERSATION_MESSAGE));
        assertEquals(state.agentNote(CONVERSATION_MESSAGE), state.agentNote(SUBAGENT_RUN, CONVERSATION_MESSAGE));
        assertTrue(state.stillFilling(SUBAGENT_RUN, CONVERSATION_MESSAGE));
        assertFalse(state.stillFilling(SUBAGENT_RUN, TASK));
    }

    @Test
    void anAgentIsToldThatAPartNothingWillCompleteIsShort() {
        var incomplete = "The search index is incomplete, so matches can be missing here. Do not take an empty result as proof "
                + "that something does not exist.";
        var failed = stateOf(Phase.FAILED, null, new Part(TASK, 3, 3, true), new Part(CONVERSATION_MESSAGE, 9, 2, false));
        assertNull(failed.agentNote(TASK));
        assertEquals(incomplete, failed.agentNote(CONVERSATION_MESSAGE));
        assertFalse(failed.stillFilling(CONVERSATION_MESSAGE), "a failed rebuild fills no more, so a delete need not wait");

        for (var scope : Scope.values()) assertEquals(incomplete, stateOf(Phase.NOT_OPENED, null).agentNote(scope));

        var memories = stateOf(Phase.REBUILDING, "No space left on device", new Part(TASK, 3, 0, false));
        assertEquals(incomplete, memories.agentNote(MEMORY));
        assertFalse(memories.stillFilling(MEMORY));
        assertNull(stateOf(Phase.FINISHED, null, new Part(TASK, 3, 3, true)).agentNote(Scope.values()));
        assertNull(stateOf(Phase.IDLE, null).agentNote(Scope.values()));
    }

    // ─── fixtures ───

    private static ObjIntConsumer<Scope> failing(Scope failed) {
        return (scope, _) -> {
            if (scope == failed) {
                throw new IllegalStateException("wrapped", new UncheckedIOException(new IOException("No space left on device")));
            }
        };
    }

    /** {@code onPage} without the memories' pages, which are read before JClaw answers. */
    private static ObjIntConsumer<Scope> afterTheStart(ObjIntConsumer<Scope> onPage) {
        return (scope, rows) -> {
            if (scope != MEMORY) onPage.accept(scope, rows);
        };
    }

    private void preparing(int pageSize, ObjIntConsumer<Scope> onPage) throws IOException {
        preparing(pageSize, System::nanoTime, afterTheStart(onPage));
    }

    /** What a start does before JClaw answers. */
    private void preparing(int pageSize, LongSupplier nanos, ObjIntConsumer<Scope> onPage) throws IOException {
        SearchIndexRebuild.callWithBackfillPagesForTest(pageSize, nanos, onPage, () -> {
            repo.init();
            return null;
        });
    }

    private void startAndRebuild(int pageSize, ObjIntConsumer<Scope> onPage) {
        startAndRebuild(pageSize, System::nanoTime, afterTheStart(onPage));
    }

    /** A start, then the rebuild it leaves for after JClaw answers, on this thread. */
    private void startAndRebuild(int pageSize, LongSupplier nanos, ObjIntConsumer<Scope> onPage) {
        try {
            preparing(pageSize, nanos, onPage);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        SearchIndexRebuild.rebuildHereForTest();
    }

    /** One run of the commit timer, which starts a repair on a thread of its own. */
    private static void tick(int pageSize, ObjIntConsumer<Scope> onPage) {
        SearchIndexRebuild.callWithBackfillPagesForTest(pageSize, onPage, () -> {
            LuceneFaults.tick();
            return null;
        });
    }

    /** A tick that finds the clock {@code later} than it is. */
    private static void tickAfter(Duration later, ObjIntConsumer<Scope> onPage) {
        AppClock.runWith(Clock.offset(Clock.systemUTC(), later), () -> tick(10, onPage));
    }

    private static void edit(Long id, String content) {
        Tx.run(() -> {
            Message m = Message.findById(id);
            m.content = content;
            m.save();
        });
    }

    /** The start job a serving JVM runs, whose rebuild takes a thread of its own. */
    private static void startTheRebuildJob() throws Exception {
        new SearchIndexRebuildJob().startIn(SERVING);
    }

    private static void awaitPhase(Phase phase) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(phase, SearchIndexRebuild.state().phase()));
    }

    private static void awaitOpened(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "never released");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final String REPAIR_DUE_KEY = "search.lucene.repairDue";

    private static void assertGenerationsStored() {
        assertEquals("kstem-1", ConfigService.get(ANALYZER_KEY));
        assertEquals("operator-words-1", ConfigService.get(MESSAGE_TEXT_KEY));
    }

    /** The conversation messages a search for {@code token} finds, in id order. */
    private List<Long> found(String token) {
        try {
            return repo.searchIds(CONVERSATION_MESSAGE, token, 100).stream().sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Agent agent(String name) {
        var a = new Agent();
        a.name = name + "-" + System.nanoTime();
        a.modelProvider = "test-provider";
        a.modelId = "test-model";
        a.enabled = true;
        a.save();
        return a;
    }

    private static List<Long> seedMessages(int n, String token) {
        return Tx.run(() -> {
            var conv = ConversationService.create(agent("rebuild"), "web", "u-" + System.nanoTime());
            var ids = new ArrayList<Long>();
            IntStream.range(0, n).forEach(i -> {
                var m = new Message();
                m.conversation = conv;
                m.role = MessageRole.USER.value;
                m.content = token + " row" + i;
                m.save();
                ids.add(m.id);
            });
            return ids;
        });
    }

    private static Task task(String name) {
        var t = new Task();
        t.agent = agent("task");
        t.name = name;
        t.type = Task.Type.IMMEDIATE;
        t.status = Task.Status.PENDING;
        t.scheduledAt = Instant.now();
        t.nextRunAt = Instant.now();
        t.save();
        return t;
    }

    private static Long seedTaskNamed(String name) {
        return Tx.run(() -> task(name).id);
    }

    private static Long seedTranscript(String content) {
        return Tx.run(() -> {
            var run = new TaskRun();
            run.task = task("transcript");
            run.startedAt = Instant.now();
            run.status = TaskRun.Status.COMPLETED;
            run.save();
            var msg = new TaskRunMessage();
            msg.taskRun = run;
            msg.turnIndex = 0;
            msg.role = MessageRole.ASSISTANT;
            msg.content = content;
            msg.save();
            return msg.id;
        });
    }

    private static Long seedSubagentRun(String outcome) {
        return Tx.run(() -> {
            var parent = agent("parent");
            var child = agent("child");
            child.parentAgent = parent;
            child.save();
            Conversation parentConversation = ConversationService.create(parent, "web", "u-" + System.nanoTime());
            var childConversation = ConversationService.create(child, "subagent", null);
            childConversation.parentConversation = parentConversation;
            childConversation.save();
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = parentConversation;
            run.childConversation = childConversation;
            run.label = "run";
            run.outcome = outcome;
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.save();
            return run.id;
        });
    }

    private static void seedMemory(String text) {
        Tx.run(() -> {
            var m = new Memory();
            m.agent = agent("memory");
            m.text = text;
            m.category = "fact";
            m.importance = 0.5;
            m.save();
        });
    }
}
