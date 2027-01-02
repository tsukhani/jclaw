package services.search;

import memory.MemoryReembedService;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;
import services.scrape.ScrapePageText;
import utils.AppClock;
import utils.JvmShutdown;

import java.io.IOException;
import java.lang.ScopedValue.CallableOp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.ObjIntConsumer;

/**
 * Rebuilds, from the database, the parts of the search index a start finds short: after a wipe, a hard stop that lost
 * the last writes, or an analyzer change.
 *
 * <p>{@link #prepare} runs before JClaw answers. It opens the index, decides what is due, rebuilds the memory index
 * there and then, since the first turn recalls from it, and leaves the rest to {@link #start}, which runs once JClaw
 * answers: 400,000 messages take about 17 s to index, and that time counted against the 120 s a start has (JF-900).
 *
 * <p>While a part fills, searches answer from what it holds so far, and entity hooks index as always. A row written or
 * deleted meanwhile is newer than the page the rebuild read it on, so {@link LuceneIndexer#upsertUnlessWrittenLive}
 * leaves it alone. The rebuild's thread is never interrupted, because an interrupt inside H2 closes the database file:
 * a stop asks it to end, and the next start finds the index short and rebuilds it.
 */
public final class SearchIndexRebuild {

    private static final String CATEGORY = "search";

    /**
     * Where one part's rows come from: {@code pageJpql} selects a row's id first, then the fields it indexes, for the
     * ids below {@code :before} from the newest down; {@code content} and {@code owner} turn one such row into the
     * indexed text and the owner key.
     */
    private record Source(LuceneIndexer.Scope scope, String pageJpql, String countJpql,
                          Function<Object[], @Nullable String> content, @Nullable Function<Object[], String> owner) {
        /** Most scopes carry no per-owner filter field. */
        Source(LuceneIndexer.Scope scope, String pageJpql, String countJpql,
               Function<Object[], @Nullable String> content) {
            this(scope, pageJpql, countJpql, content, null);
        }
    }

    // JCLAW-966: superseded rows are deliberately absent from the index —
    // Memory.onIndexUpsert removes their document — so re-adding them here would
    // spend FTS/KNN top-k slots on facts a newer version has already replaced,
    // crowding the live version out of the k window entirely.
    private static final Source MEMORIES = new Source(LuceneIndexer.Scope.MEMORY,
            "SELECT m.id, m.text, m.agent.id FROM Memory m"
                    + " WHERE m.supersededAt IS NULL AND m.id < :before ORDER BY m.id DESC",
            "SELECT COUNT(m) FROM Memory m WHERE m.supersededAt IS NULL",
            row -> (String) row[1], row -> String.valueOf(row[2]));

    /** The pages {@code services.scrape.ScrapeIndex} has indexed: a scrape it has still to index has no version here. */
    private static final String INDEXED_PAGES = " FROM ScrapeJobPage p JOIN ScrapeJobIndex i ON i.job = p.job"
            + " AND i.version = p.runNumber WHERE p.file IS NOT NULL";

    /** The parts rebuilt after JClaw answers, small ones first, so all but the message search are whole again soonest. */
    private static final List<Source> AFTER_START = List.of(
            new Source(LuceneIndexer.Scope.TASK,
                    "SELECT t.id, t.name, t.description FROM Task t WHERE t.id < :before ORDER BY t.id DESC",
                    "SELECT COUNT(t) FROM Task t",
                    row -> joined((String) row[1], (String) row[2])),
            new Source(LuceneIndexer.Scope.SUBAGENT_RUN,
                    "SELECT r.id, r.label, r.outcome FROM SubagentRun r WHERE r.id < :before ORDER BY r.id DESC",
                    "SELECT COUNT(r) FROM SubagentRun r",
                    row -> joined((String) row[1], (String) row[2])),
            new Source(LuceneIndexer.Scope.TASK_RUN_MESSAGE,
                    "SELECT m.id, m.content FROM TaskRunMessage m WHERE m.id < :before ORDER BY m.id DESC",
                    "SELECT COUNT(m) FROM TaskRunMessage m",
                    row -> (String) row[1]),
            new Source(LuceneIndexer.Scope.SCRAPE_PAGE,
                    "SELECT p.id, p.job.id, p.job.agent.name, p.file" + INDEXED_PAGES
                            + " AND p.id < :before ORDER BY p.id DESC",
                    "SELECT COUNT(p)" + INDEXED_PAGES,
                    row -> ScrapePageText.ofIndexed((String) row[2], (String) row[3]),
                    row -> String.valueOf(row[1])),
            new Source(LuceneIndexer.Scope.CONVERSATION_MESSAGE,
                    "SELECT m.id, m.content, m.messageKind, m.metadata FROM Message m"
                            + " WHERE m.id < :before ORDER BY m.id DESC",
                    "SELECT COUNT(m) FROM Message m",
                    row -> ConversationService.searchText((String) row[1], (String) row[2], (String) row[3])));

    /** About 4 MB of text a page, and 200 pages, at the 2 KB a message averaged on a 400,000-message install (JF-899). */
    private static final int PAGE_SIZE = 2_000;

    /** Records which analyzer the on-disk index was written with. */
    private static final String ANALYZER_GENERATION_KEY = "search.lucene.analyzerGeneration";

    /**
     * Bumped whenever the text {@link LuceneIndexer.Scope#CONVERSATION_MESSAGE} indexes for a row changes. Stored in
     * config; a mismatch at boot rebuilds that scope alone, which the row-count check cannot see the need for. An
     * analyzer change rebuilds every scope, MEMORY's vectors lost with it, so a change to one scope's text does not
     * borrow its generation. {@code operator-words-1}: a steered Ask is indexed by the request it framed, not the
     * framing (JF-919).
     */
    private static final String MESSAGE_TEXT_GENERATION = "operator-words-1";

    private static final String MESSAGE_TEXT_GENERATION_KEY = "search.lucene.messageTextGeneration";

    private static final long LISTENING_POLL_MS = 100;

    /** A page takes about 85 ms; inside {@code ShutdownJob}'s 15 s for everything it stops. */
    private static final Duration STOP_WAIT = Duration.ofSeconds(5);

    private static final Duration EVENT_INTERVAL = Duration.ofSeconds(1);

    private static final Duration ESTIMATE_AFTER = Duration.ofSeconds(5);

    // Written by prepare(), then by the one thread that runs the rebuild; every value is immutable.
    @SuppressWarnings("java:S3077")
    private static volatile SearchIndexState state = SearchIndexState.IDLE;

    @SuppressWarnings("java:S3077") // a reference handoff: prepare() publishes it, start() and closeIndex() read it
    private static volatile @Nullable Run current;

    private SearchIndexRebuild() {}

    /** What this start did to the search index, and how far its rebuild has got. */
    public static SearchIndexState state() {
        return state;
    }

    // ─── Before JClaw answers ───

    /**
     * Opens the index, rebuilds the memory index if it is short, and marks the other short parts for {@link #start}.
     * Idempotent while no rebuild runs: over a whole index it reads counts alone.
     */
    static void prepare() throws IOException {
        current = null;
        state = SearchIndexState.IDLE;
        try {
            LuceneIndexer.open();
        } catch (IOException | RuntimeException e) {
            state = new SearchIndexState(SearchIndexState.Phase.NOT_OPENED, List.of(), null, null, null, null,
                    reason(e), null);
            throw e;
        }
        // JCLAW-1052: an analyzer change re-tokenizes every document, and the count
        // comparison below does not move. Without this the old index keeps answering
        // with the previous tokenization, so the new query terms match nothing and search
        // degrades silently instead of failing.
        boolean analyzerChanged = !LuceneIndexer.ANALYZER_GENERATION.equals(ConfigService.get(ANALYZER_GENERATION_KEY));
        boolean messageTextChanged = !MESSAGE_TEXT_GENERATION.equals(ConfigService.get(MESSAGE_TEXT_GENERATION_KEY));
        var probe = PROBE.isBound() ? PROBE.get() : Probe.NONE;
        var memoryError = rebuildMemories(analyzerChanged, probe);
        var due = new ArrayList<Source>();
        var parts = new ArrayList<SearchIndexState.Part>();
        for (var source : AFTER_START) {
            // JCLAW-961: a deficit rebuilds rather than gating on an empty index — a hard kill
            // loses up to one commit interval of writes, and those rows would otherwise sit in
            // the database and on the UI while being permanently invisible to search. Re-running
            // over already-indexed rows is harmless: upsert keys on the id term.
            // JCLAW-1064: a surplus is rows deleted without their doc evicted, because a
            // cascade delete never fires @PostRemove. An upsert only adds, so those docs
            // survive a rebuild and go on answering queries — clear and rebuild instead.
            long docs = LuceneIndexer.docCount(source.scope());
            long rows = rowCount(source);
            boolean textChanged = messageTextChanged && source.scope() == LuceneIndexer.Scope.CONVERSATION_MESSAGE;
            if (docs == rows && !analyzerChanged && !textChanged) continue;
            // Here and not in the rebuild, where it would wipe what turns have written since. One that fails is logged,
            // and the rebuild's own writes to the part then fail too, or make it good.
            if (docs > rows) LuceneIndexer.clear(source.scope());
            if (rows == 0) continue;
            LuceneIndexer.beginRebuild(source.scope());
            due.add(source);
            parts.add(new SearchIndexState.Part(source.scope(), rows, 0, false));
        }
        var run = new Run(List.copyOf(due), analyzerChanged && memoryError == null, messageTextChanged, probe);
        if (due.isEmpty()) {
            state = new SearchIndexState(SearchIndexState.Phase.IDLE, List.of(), null, null, null, null, null, memoryError);
            storeGenerations(run);
            return;
        }
        state = new SearchIndexState(SearchIndexState.Phase.REBUILDING, List.copyOf(parts), AppClock.now(), null, null,
                null, null, memoryError);
        current = run;
    }

    /**
     * Rebuilds the memory index if it is short, on this thread; the reason it could not, or null.
     *
     * <p>A surplus is no reason to: the rebuild restores text but not KNN vectors, and an upsert-only pass can never
     * settle a surplus, so counting one would drop the vector leg and re-prompt on every boot (JCLAW-1064).
     */
    private static @Nullable String rebuildMemories(boolean analyzerChanged, Probe probe) throws IOException {
        if (!analyzerChanged && LuceneIndexer.docCount(LuceneIndexer.Scope.MEMORY) >= rowCount(MEMORIES)) return null;
        LuceneIndexer.beginRebuild(LuceneIndexer.Scope.MEMORY);
        try {
            index(MEMORIES, probe, () -> false, _ -> { });
            return null;
        } catch (IOException | RuntimeException e) {
            var reason = reason(e);
            EventLogger.error(CATEGORY, null, null, "Search index rebuild failed in MEMORY: %s".formatted(reason));
            return reason;
        } finally {
            LuceneIndexer.endRebuild(LuceneIndexer.Scope.MEMORY);
            MemoryReembedService.invalidateBackfillMarker();
        }
    }

    // ─── After JClaw answers ───

    /**
     * Runs the rebuild {@link #prepare} left, on a thread of its own, once {@code listening} is true. Not a thread of
     * Play's job scheduler, which interrupts its own at a stop. No thread starts when nothing is due.
     */
    public static void start(BooleanSupplier listening) {
        var run = current;
        if (run == null) return;
        var thread = Thread.ofPlatform().daemon().name("jclaw-search-rebuild").inheritInheritableThreadLocals(false)
                .unstarted(() -> {
                    if (run.awaitTrue(listening)) rebuild(run);
                });
        run.thread = thread;
        thread.start();
    }

    /** The rebuild {@link #start} runs, on the calling thread, so a test sees it end and can bind its seams around it. */
    public static void rebuildHereForTest() {
        var run = current;
        if (run != null) rebuild(run);
    }

    // An Error must end the state too, or it would say "rebuilding", and refuse deletes, until the next start.
    @SuppressWarnings("java:S1181")
    private static void rebuild(Run run) {
        if (!run.claimed.compareAndSet(false, true)) return;
        long began = run.probe.nanos().getAsLong();
        try {
            for (int i = 0; i < run.due.size(); i++) {
                if (!rebuildPart(run, i)) return;
            }
        } catch (Throwable e) {
            fail(run, e);
            return;
        }
        storeGenerations(run);
        long took = Duration.ofNanos(run.probe.nanos().getAsLong() - began).toSeconds();
        var done = state;
        state = new SearchIndexState(SearchIndexState.Phase.FINISHED, done.scopes(), done.startedAt(), AppClock.now(),
                took, null, null, done.memoryError());
        EventLogger.info(CATEGORY, null, null, "Search index rebuild finished: rows=%d in %d s"
                .formatted(done.scopes().stream().mapToLong(SearchIndexState.Part::rows).sum(), took));
        publish(run);
    }

    /** Indexes one part and marks it whole; false when a stop cut it short. */
    private static boolean rebuildPart(Run run, int at) throws IOException {
        var source = run.due.get(at);
        long rows = state.scopes().get(at).rows();
        boolean last = at == run.due.size() - 1;
        long began = run.probe.nanos().getAsLong();
        boolean whole = index(source, run.probe, run::stopping, soFar -> {
            var inPart = Duration.ofNanos(run.probe.nanos().getAsLong() - began);
            advance(at, new SearchIndexState.Part(source.scope(), rows, soFar, false),
                    last ? secondsLeft(inPart, soFar, rows) : null);
            if (run.eventDue()) publish(run);
        });
        if (!whole) return false;
        LuceneIndexer.endRebuild(source.scope());
        long through = state.scopes().get(at).indexed();
        advance(at, new SearchIndexState.Part(source.scope(), through, through, true), null);
        publish(run);
        return true;
    }

    /**
     * Indexes {@code source}'s rows a page at a time, one transaction a page, and commits the index once at the end;
     * false when {@code stopping} cut it short. {@code progress} hears after each page how many rows it has gone
     * through. An empty table logs nothing.
     *
     * <p>Pages of columns, never entities (JF-899): the whole table read as entities ran a 2 GB heap out of memory at
     * start, and the memories' transactions join the start job's, so a managed row would stay in the heap until the
     * start ends.
     */
    private static boolean index(Source source, Probe probe, BooleanSupplier stopping, LongConsumer progress)
            throws IOException {
        long before = Long.MAX_VALUE;
        long total = 0;
        List<Object[]> page;
        do {
            page = readPage(source, before, probe.pageSize());
            probe.onPage().accept(source.scope(), page.size());
            for (var row : page) {
                if (stopping.getAsBoolean()) return false;
                before = (Long) row[0];
                LuceneIndexer.upsertUnlessWrittenLive(source.scope(), before, source.content().apply(row),
                        source.owner() != null ? source.owner().apply(row) : null);
            }
            total += page.size();
            progress.accept(total);
        } while (page.size() == probe.pageSize());
        if (total > 0) {
            LuceneIndexer.commitOrThrow(source.scope());
            EventLogger.info(CATEGORY, null, null,
                    "Lucene index backfilled: scope=%s rows=%d".formatted(source.scope().name(), total));
        }
        return true;
    }

    private static List<Object[]> readPage(Source source, long before, int pageSize) {
        return Tx.run(() -> JPA.em().createQuery(source.pageJpql(), Object[].class)
                .setParameter("before", before)
                .setMaxResults(pageSize)
                .getResultList());
    }

    private static long rowCount(Source source) {
        return Tx.run(() -> (Long) JPA.em().createQuery(source.countJpql()).getSingleResult());
    }

    /**
     * What a start compares with the generations it was built for, so it is written only once every part is whole:
     * written at a stop or a failure half way, it would keep the next start from the rebuild still due. The analyzer's
     * covers the memory index too.
     */
    private static void storeGenerations(Run run) {
        try {
            if (run.storesAnalyzer) {
                ConfigService.set(ANALYZER_GENERATION_KEY, LuceneIndexer.ANALYZER_GENERATION);
                EventLogger.info(CATEGORY, null, null,
                        "Search index rebuilt for analyzer generation %s".formatted(LuceneIndexer.ANALYZER_GENERATION));
            }
            if (run.storesMessageText) ConfigService.set(MESSAGE_TEXT_GENERATION_KEY, MESSAGE_TEXT_GENERATION);
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, null, null, "The rebuilt search index's generation was not saved, so the next start "
                    + "rebuilds it again: %s".formatted(reason(e)));
        }
    }

    private static void fail(Run run, Throwable e) {
        // H2 can close the database before anything asks the rebuild to stop, and that is no failure of the rebuild's.
        if (run.stopping() || JvmShutdown.inProgress()) {
            EventLogger.info(CATEGORY, null, null, "Search index rebuild cut short by the shutdown: %s".formatted(reason(e)));
            return;
        }
        for (var source : run.due) LuceneIndexer.endRebuild(source.scope());
        var at = state;
        var where = at.scopes().stream().filter(part -> !part.done()).findFirst().map(part -> part.scope().name())
                .orElse("its last step");
        state = new SearchIndexState(SearchIndexState.Phase.FAILED, at.scopes(), at.startedAt(), null, null, null,
                reason(e), at.memoryError());
        EventLogger.error(CATEGORY, null, null,
                "Search index rebuild failed in %s; searches can miss matches until the next start rebuilds it: %s"
                        .formatted(where, reason(e)));
        publish(run);
    }

    /** The bottom of the chain: Lucene closes a writer on a full disk, and every later write says only that it is closed. */
    private static String reason(Throwable e) {
        var root = EventLogger.rootCause(e);
        return Objects.requireNonNullElse(root.getMessage(), root.getClass().getSimpleName());
    }

    // ─── Progress ───

    private static void advance(int at, SearchIndexState.Part part, @Nullable Long secondsLeft) {
        var was = state;
        var parts = new ArrayList<>(was.scopes());
        parts.set(at, part);
        state = new SearchIndexState(was.phase(), List.copyOf(parts), was.startedAt(), null, null, secondsLeft, null,
                was.memoryError());
    }

    /**
     * Whole seconds until {@code rows} are done at the rate {@code indexed} went in {@code inPart}, rounded up; null in
     * the part's first 5 seconds. Only the last part gets one: a task's name and a long message cost so different
     * amounts to index that one part's rate says little about the next one's.
     */
    public static @Nullable Long secondsLeft(Duration inPart, long indexed, long rows) {
        if (inPart.compareTo(ESTIMATE_AFTER) < 0 || indexed <= 0) return null;
        return (long) Math.ceil(Math.max(0, rows - indexed) * (inPart.toNanos() / 1e9) / indexed);
    }

    private static void publish(Run run) {
        run.publishedAt = run.probe.nanos().getAsLong();
        NotificationBus.publishDetached(NotificationBus.BUS_SEARCH_INDEX, state.asEvent());
    }

    // ─── At a stop ───

    /** Ends a rebuild still running, then closes the index: closed under it, every write left would fail and be logged. */
    public static void closeIndex() {
        stop();
        LuceneIndexer.close();
    }

    private static void stop() {
        var run = current;
        if (run == null) return;
        run.stop.countDown();
        var thread = run.thread;
        if (thread == null) return;
        try {
            if (!thread.join(STOP_WAIT)) {
                EventLogger.warn(CATEGORY, null, null, "The search index rebuild did not end within %d s of the stop"
                        .formatted(STOP_WAIT.toSeconds()));
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** Ends any rebuild and forgets the last one, so a test leaves the state as a start with nothing due does. */
    public static void resetForTest() {
        stop();
        current = null;
        state = SearchIndexState.IDLE;
        for (var scope : LuceneIndexer.Scope.values()) LuceneIndexer.endRebuild(scope);
    }

    /** One start's rebuild. */
    private static final class Run {
        private final List<Source> due;
        private final boolean storesAnalyzer;
        private final boolean storesMessageText;
        private final Probe probe;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final CountDownLatch stop = new CountDownLatch(1);
        @SuppressWarnings("java:S3077") // set once, by the start that claims the run, then only read
        private volatile @Nullable Thread thread;
        private @Nullable Long publishedAt;

        Run(List<Source> due, boolean storesAnalyzer, boolean storesMessageText, Probe probe) {
            this.due = due;
            this.storesAnalyzer = storesAnalyzer;
            this.storesMessageText = storesMessageText;
            this.probe = probe;
        }

        boolean stopping() {
            return stop.getCount() == 0;
        }

        /** Waits for {@code condition}; false when a stop came first. */
        boolean awaitTrue(BooleanSupplier condition) {
            try {
                while (!condition.getAsBoolean()) {
                    if (stop.await(LISTENING_POLL_MS, TimeUnit.MILLISECONDS)) return false;
                }
                return !stopping();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        boolean eventDue() {
            return publishedAt == null || probe.nanos().getAsLong() - publishedAt >= EVENT_INTERVAL.toNanos();
        }
    }

    // ─── Test seam ───

    /** How a rebuild reads its pages and its clock; {@link #NONE} is production's. */
    private record Probe(int pageSize, LongSupplier nanos, ObjIntConsumer<LuceneIndexer.Scope> onPage) {
        static final Probe NONE = new Probe(PAGE_SIZE, System::nanoTime, (_, _) -> { });

        Probe {
            if (pageSize <= 0) throw new IllegalArgumentException("pageSize must be positive: " + pageSize);
        }
    }

    private static final ScopedValue<Probe> PROBE = ScopedValue.newInstance();

    /** {@link #callWithBackfillPagesForTest(int, LongSupplier, ObjIntConsumer, CallableOp)} on the real clock. */
    public static <T, X extends Throwable> T callWithBackfillPagesForTest(
            int pageSize, ObjIntConsumer<LuceneIndexer.Scope> onPage, CallableOp<T, X> body) throws X {
        return ScopedValue.where(PROBE, new Probe(pageSize, System::nanoTime, onPage)).call(body);
    }

    /**
     * Test seam: a rebuild prepared inside {@code body}, on whichever thread it then runs, reads {@code pageSize} rows a
     * query, hands {@code onPage} each query's scope and row count before it indexes them, and times itself by
     * {@code nanos}. {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T, X extends Throwable> T callWithBackfillPagesForTest(
            int pageSize, LongSupplier nanos, ObjIntConsumer<LuceneIndexer.Scope> onPage, CallableOp<T, X> body) throws X {
        return ScopedValue.where(PROBE, new Probe(pageSize, nanos, onPage)).call(body);
    }

    /** Two free-text fields as one text; the space keeps the last word of one from joining the first of the other. */
    private static String joined(@Nullable String first, @Nullable String second) {
        return (first != null ? first : "") + " " + (second != null ? second : "");
    }
}
