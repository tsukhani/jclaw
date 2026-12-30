package memory;

import models.Memory;
import org.jspecify.annotations.Nullable;
import services.ConfigService;
import services.EventLogger;
import services.Tx;
import services.search.LuceneIndexer;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Rebuilds every memory's embedding against the currently configured model
 * (JCLAW-933).
 *
 * <p>Switching embedding model strands the whole corpus: vectors produced by a
 * different model cannot be compared with the new one, and on the Lucene backend they
 * cannot even coexist — Lucene pins vector dimension to the field name across the
 * index, so the first write at a new dimension throws before it can replace anything.
 * Re-embedding in place is therefore impossible; the old vectors must be gone first.
 *
 * <p>Ordering, and why it is this shape:
 *
 * <ol>
 *   <li><b>Guard.</b> Refuse outright when the configured dimension exceeds what the
 *       backend can index (JCLAW-935) — otherwise the wipe succeeds and every rebuild
 *       write fails, leaving no memory index at all. For the same reason, stop there when
 *       the model embeds nothing at all (JF-78).</li>
 *   <li><b>Wipe.</b> Clear the MEMORY scope, which releases the dimension pin.</li>
 *   <li><b>Text pass.</b> Re-index every memory's text with no vector. Fast, no
 *       network, and it restores keyword recall in seconds rather than leaving it dark
 *       for the whole embedding pass — the wipe removes FTS documents too, not just
 *       vectors.</li>
 *   <li><b>Vector pass.</b> Embed row by row and upsert. Slow and network-bound; only
 *       vector recall is degraded while it runs.</li>
 * </ol>
 *
 * <p>Captures during a run are unaffected: memories are still stored, and once the wipe
 * has happened both this pass and live captures write at the new dimension. The row is
 * the durable artifact — blocking capture would lose facts permanently for a transient
 * reindex.
 *
 * <p>A memory whose embedding fails, in a run or a capture, stays due (JF-78): {@link #upToDate} then
 * reports false, and {@link #resume} at the next start embeds without the wipe. Nothing else retries, so
 * a long outage costs one attempt a start.
 */
public final class MemoryReembedService {

    private MemoryReembedService() {}

    private static final String EVENT_CATEGORY = "memory";

    /** The model every memory has a vector from, set only after a clean sweep; see {@link #INCOMPLETE}. */
    static final String MARKER = "memory.jpa.vector.backfilledForModel";

    /**
     * Before the model in {@link #MARKER}: the index holds no other model's vectors, but some memories lack one. So
     * the next start can embed without a wipe, which would drop the good ones each time one memory keeps failing.
     */
    private static final String INCOMPLETE = "incomplete:";

    private static final String TRY_AGAIN = "JClaw tries again at its next start, or press Re-embed now.";

    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static final AtomicInteger processed = new AtomicInteger();
    private static final AtomicInteger total = new AtomicInteger();
    private static volatile String activeModel = "";
    private static volatile @Nullable String lastError;
    /** Whether a memory written while the current run goes on was left without its vector. */
    private static volatile boolean failedMeanwhile;

    /**
     * What the UI polls. {@code upToDate} is false after a model switch or a failed embedding, which is
     * what turns into the prompt to re-embed — it is not derivable from {@code running}.
     */
    public record Status(boolean running, int processed, int total, String model,
                         @Nullable String error, boolean upToDate) {}

    public static Status status() {
        return new Status(running.get(), processed.get(), total.get(),
                activeModel, lastError, upToDate());
    }

    /**
     * Start a rebuild on a virtual thread. Returns the reason it could not start, or
     * {@code null} when it did — single-flight, because two concurrent rebuilds would
     * wipe each other's work.
     */
    public static @Nullable String start() {
        return start(true);
    }

    /**
     * As {@link #start}, for a pass nobody asked for: it wipes the index only when that may hold another model's
     * vectors, so a memory that keeps failing never costs the others theirs.
     */
    public static @Nullable String resume() {
        return start(!(INCOMPLETE + MemoryVectorSettings.model()).equals(ConfigService.get(MARKER)));
    }

    private static @Nullable String start(boolean wipe) {
        if (!MemoryVectorSettings.switchedOn()) {
            return "Vector memory is disabled — there is nothing to embed.";
        }
        if (!MemoryVectorSettings.enabled()) {
            return "No embedding model is selected, so there is nothing to embed.";
        }
        int dims = MemoryVectorSettings.dimensions();
        boolean pg = JpaMemoryStore.isPostgresDialect();
        if (!MemoryVectorSettings.dimensionsSupported(dims, pg)) {
            return "The configured model is %d-dimensional, above the %d the search index supports."
                    .formatted(dims, MemoryVectorSettings.maxDimensions(pg));
        }
        if (!running.compareAndSet(false, true)) {
            return "A re-embed is already running.";
        }
        lastError = null;
        failedMeanwhile = false;
        processed.set(0);
        total.set(0);
        activeModel = MemoryVectorSettings.model();
        Thread.ofVirtual().name("memory-reembed").start(() -> run(wipe));
        return null;
    }

    private static void run(boolean wipe) {
        try {
            embedAll(wipe);
        } catch (Exception e) {
            fail(Objects.requireNonNullElse(e.getMessage(), e.toString()));
        } finally {
            running.set(false);
        }
    }

    private static void fail(String reason) {
        lastError = reason;
        EventLogger.warn(EVENT_CATEGORY, "Memory re-embed failed: %s".formatted(reason));
    }

    private static void embedAll(boolean wipe) {
        var store = MemoryStoreFactory.get();
        if (wipe && !answers(store)) {
            fail("The embedding model returned no vector for a test text, so the stored memories were left as they were.");
            return;
        }
        // Wipe BEFORE snapshotting, not after. A memory stored between a snapshot and a
        // later wipe is absent from the snapshot but has already written its own index
        // document via @PostPersist, so the wipe deletes it and neither pass below puts
        // it back — it survives in the database but is permanently invisible to recall
        // and to dedup's retrieval leg. Wiping first makes every case safe: anything
        // written before the wipe is in the database and therefore in the snapshot,
        // anything written after it indexes itself, and a row caught in between is
        // covered twice, which is harmless because the upsert is idempotent.
        if (wipe) {
            LuceneIndexer.clear(LuceneIndexer.Scope.MEMORY);
            ConfigService.set(MARKER, INCOMPLETE + activeModel);
        }

        var rows = Tx.run(() -> Memory.find("supersededAt IS NULL ORDER BY id").<Memory>fetch()
                .stream().map(m -> new Row(m.id, m.text, String.valueOf(m.agent.id))).toList());
        total.set(rows.size());
        EventLogger.info(EVENT_CATEGORY,
                "Memory re-embed starting: %d memories, model %s".formatted(rows.size(), activeModel));

        if (wipe) {
            for (var r : rows) {
                LuceneIndexer.upsert(LuceneIndexer.Scope.MEMORY, r.id(), r.text(), r.agentId());
            }
        }

        int embedded = 0;
        int due = rows.size();
        boolean down = false;
        for (var r : rows) {
            if (down) break;
            var outcome = store.embedStored(String.valueOf(r.id()));   // embeds outside any transaction
            processed.incrementAndGet();
            switch (outcome) {
                case EMBEDDED -> {
                    embedded++;
                    due--;
                }
                case MISSING_ROW -> due--;
                // A text the model refuses must not end the run; an outage must, or every row left waits out the
                // provider's retries and timeouts.
                case VECTOR_DISABLED, FAILED -> down = !answers(store);
            }
        }
        finish(embedded, due, rows.size());
    }

    /** Whether the model embeds anything now, asked with a text no cache holds. */
    private static boolean answers(MemoryStore store) {
        return store.embedQuery("JClaw embedding check " + UUID.randomUUID()) != null;
    }

    /** Synchronized with {@link #invalidateBackfillMarker}, so a failure reported as the pass ends is not marked over. */
    private static synchronized void finish(int embedded, int due, int rows) {
        if (due > 0) {
            fail("%d of %d memories could not be embedded. %s".formatted(due, rows, TRY_AGAIN));
        } else if (failedMeanwhile) {
            fail("A memory saved during the run could not be embedded. " + TRY_AGAIN);
        } else {
            ConfigService.set(MARKER, activeModel);
            EventLogger.info(EVENT_CATEGORY,
                    "Memory re-embed complete: %d/%d memories embedded with %s".formatted(embedded, rows, activeModel));
        }
    }

    /** Fields carried out of the read transaction so the passes hold no connection. */
    private record Row(Long id, String text, String agentId) {}

    /**
     * Record that some memory lacks its vector, so {@link #upToDate()} reports false, the Settings
     * panel prompts for a re-embed and the next start runs {@link #resume}. Starts nothing itself:
     * the failure it follows is most often an outage, still going on.
     *
     * <p>Called for a memory whose {@link MemoryStore#embedStored} failed (JF-78), and when the
     * MEMORY index is rebuilt from the database (JCLAW-961). That rebuild restores document text but
     * cannot restore KNN vectors — embedding is an HTTP round-trip per row and must not run before
     * JClaw answers — so without this the rebuilt index looks healthy, keyword recall works, and the
     * vector leg is silently gone for good.
     */
    public static synchronized void invalidateBackfillMarker() {
        failedMeanwhile = true;
        var model = MemoryVectorSettings.model();
        // A marker that names another model, or none, already asks for more than this would.
        if (!model.isBlank() && upToDate()) ConfigService.set(MARKER, INCOMPLETE + model);
    }

    /**
     * Whether every stored memory has a vector from the model now configured. False after a model
     * switch or a failed embedding, which is what the Settings panel turns into a prompt to re-embed.
     */
    public static boolean upToDate() {
        return MemoryVectorSettings.model().equals(ConfigService.get(MARKER, ""));
    }
}
