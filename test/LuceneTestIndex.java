import com.google.errorprone.annotations.MustBeClosed;
import services.search.LuceneIndexer;
import services.search.SearchIndexRebuild;

/**
 * Opens, wipes and closes the Lucene index around a test (JCLAW-428). The index is process-global, one
 * {@code IndexWriter} per scope at the {@code %test.jclaw.search.lucenePath} dir
 * ({@code data/jclaw-lucene-test/<test JVM>}), never the production index, and it stays as a test leaves it for
 * the classes its JVM runs after it:
 *
 * <ul>
 *   <li><b>Search tests</b> ({@link #openForTest()}) open the index and wipe it, so they search only what they
 *       seed.</li>
 *   <li><b>Closed-index tests</b> ({@link #closedForTest()}) exercise the {@code Memory.searchByText} DB-LIKE
 *       fallback, which runs only while the index is closed: an index an earlier test left open would put them on
 *       the Lucene path, where they find nothing (JCLAW-737).</li>
 * </ul>
 *
 * <p>{@link #release()} closes the index in {@code @AfterEach}, for both modes, and forgets any rebuild, whose state is
 * as global as the index.
 */
public final class LuceneTestIndex {

    private LuceneTestIndex() {}

    /** Search-test mode: open the (test) index and wipe it to a clean state. Call first in {@code @BeforeEach}. */
    public static void openForTest() {
        try {
            if (!LuceneIndexer.isOpen()) {
                LuceneIndexer.open();
            }
            LuceneIndexer.wipeForTest();
        } catch (Exception e) {
            throw new RuntimeException("LuceneTestIndex.openForTest failed", e);
        }
    }

    /** Closed-index mode: close the index, for a test that relies on the {@code Memory.searchByText} LIKE fallback. */
    public static void closedForTest() {
        if (LuceneIndexer.isOpen()) {
            LuceneIndexer.close();
        }
    }

    /**
     * Close the index. Call in {@code @AfterEach} for both modes — JUnit runs it even when the test or a later
     * {@code @BeforeEach} fails. Idempotent.
     */
    public static void release() {
        SearchIndexRebuild.resetForTest();
        if (LuceneIndexer.isOpen()) {
            LuceneIndexer.close();
        }
    }

    /**
     * An open or closed window, ended by {@link #close()}. Obtained only from {@link #openLease()} /
     * {@link #closedLease()}, both {@code @MustBeClosed}, so a test that opens the index inside a method body cannot
     * reach the closing brace and leave it open: a test mode JVM starts with it closed, and the tests that never
     * touch it, the memory recall of a turn among them, expect it so.
     *
     * <p>Tests whose Lucene window spans JUnit lifecycle hooks keep the
     * {@link #openForTest()} / {@link #release()} pair: {@code @MustBeClosed} accepts
     * only a resource variable or a return, never a field, so a hook pair cannot be
     * expressed as a lease. {@code ResourceLeakGateConformanceTest} covers those.
     */
    public static final class Lease implements AutoCloseable {
        private Lease() {}

        @Override
        public void close() {
            release();
        }
    }

    /** {@link #openForTest()} as a try-with-resources lease. */
    @MustBeClosed
    public static Lease openLease() {
        openForTest();
        return new Lease();
    }

    /** {@link #closedForTest()} as a try-with-resources lease. */
    @MustBeClosed
    public static Lease closedLease() {
        closedForTest();
        return new Lease();
    }
}
