package memory;

import memory.MemoryStore.EmbedOutcome;
import models.Memory;
import models.MemoryEmbeddingGap;
import org.jspecify.annotations.Nullable;
import services.ConfigService;
import services.EventLogger;
import services.Tx;
import services.search.LuceneIndexer;

import java.util.List;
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
 * reports false, and {@link #resume} at the next start embeds the due ones, without the wipe. Nothing else
 * retries, so a long outage costs one attempt a start.
 *
 * <p>A memory the model refuses while it embeds other texts is not due (JF-1793): trying it at every start would
 * never end, so it stays found by its words, and {@link Status#refused} counts it.
 */
public final class MemoryReembedService {

    private MemoryReembedService() {}

    private static final String EVENT_CATEGORY = "memory";

    /**
     * The model every memory has a vector from, those it refused aside, set only after a clean sweep; see
     * {@link #INCOMPLETE} and {@link #SOME_DUE}.
     */
    static final String MARKER = "memory.jpa.vector.backfilledForModel";

    /**
     * Before the model in {@link #MARKER}: the index holds no other model's vectors, but some memories lack one. So
     * the next start can embed without a wipe, which would drop the good ones each time one memory keeps failing.
     */
    private static final String INCOMPLETE = "incomplete:";

    /** As {@link #INCOMPLETE}, and the memories that lack a vector are the ones marked {@link MemoryEmbeddingGap#DUE}. */
    private static final String SOME_DUE = "due:";

    private enum Pass {
        /** Every memory, after wiping an index that may hold another model's vectors. */
        REBUILD,
        /** Every memory in place: some lack a vector, and nothing says which. */
        FILL_ALL,
        /** Only the memories marked as due, in place. */
        FILL_DUE
    }

    private static final String TRY_AGAIN = "JClaw tries again at its next start, or press Re-embed now.";

    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static final AtomicInteger processed = new AtomicInteger();
    private static final AtomicInteger total = new AtomicInteger();
    private static volatile String activeModel = "";
    private static volatile @Nullable String lastError;
    /** Whether {@link #invalidateBackfillMarker} was called while the current run went on. */
    private static volatile boolean lostMeanwhile;

    /**
     * What the UI polls. {@code upToDate} is false after a model switch or a failed embedding, which is
     * what turns into the prompt to re-embed — it is not derivable from {@code running}. {@code refused} is
     * how many memories the model now configured gives no vector for.
     */
    public record Status(boolean running, int processed, int total, String model,
                         @Nullable String error, boolean upToDate, long refused) {}

    public static Status status() {
        return new Status(running.get(), processed.get(), total.get(),
                activeModel, lastError, upToDate(), refused());
    }

    private static long refused() {
        // After a model switch, the marks on the memories are still the old model's.
        return nextPass() == Pass.REBUILD && !upToDate() ? 0
                : Tx.run(() -> Memory.countEmbeddingGap(MemoryEmbeddingGap.REFUSED));
    }

    /**
     * Start a rebuild on a virtual thread. Returns the reason it could not start, or
     * {@code null} when it did — single-flight, because two concurrent rebuilds would
     * wipe each other's work.
     */
    public static @Nullable String start() {
        return start(Pass.REBUILD);
    }

    /**
     * As {@link #start}, for a pass nobody asked for: it wipes the index only when that may hold another model's
     * vectors, so a memory that keeps failing never costs the others theirs, and otherwise tries only the memories
     * known to lack one.
     */
    public static @Nullable String resume() {
        return start(nextPass());
    }

    private static Pass nextPass() {
        var model = MemoryVectorSettings.model();
        var marker = ConfigService.get(MARKER, "");
        if (marker.equals(SOME_DUE + model)) return Pass.FILL_DUE;
        return marker.equals(INCOMPLETE + model) ? Pass.FILL_ALL : Pass.REBUILD;
    }

    private static @Nullable String start(Pass pass) {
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
        lostMeanwhile = false;
        processed.set(0);
        total.set(0);
        activeModel = MemoryVectorSettings.model();
        Thread.ofVirtual().name("memory-reembed").start(() -> run(pass));
        return null;
    }

    private static void run(Pass pass) {
        try {
            embedAll(pass);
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

    private static void embedAll(Pass pass) {
        var store = MemoryStoreFactory.get();
        boolean wipe = pass == Pass.REBUILD;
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

        var rows = Tx.run(() -> memoriesOf(pass)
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
        int refused = 0;
        int due = rows.size();
        for (var r : rows) {
            var id = String.valueOf(r.id());
            var outcome = store.embedStored(id);   // embeds outside any transaction
            processed.incrementAndGet();
            boolean settled = outcome == EmbedOutcome.EMBEDDED || outcome == EmbedOutcome.MISSING_ROW;
            // A text the model refuses must not end the run; an outage must, or every row left waits out the
            // provider's retries and timeouts.
            if (!settled && !answers(store)) {
                // In a pass over the due ones, the rows left are marked already, and the ids between them are not due.
                if (pass != Pass.FILL_DUE) Tx.run(() -> Memory.markEmbeddingDue(r.id(), rows.getLast().id()));
                break;
            }
            // The model may have been loading at the first try, so only a second one, now that it answers, proves a refusal.
            if (outcome == EmbedOutcome.NO_VECTOR) outcome = store.embedStored(id);
            switch (outcome) {
                case EMBEDDED -> {
                    embedded++;
                    due--;
                }
                case MISSING_ROW -> due--;
                case NO_VECTOR -> {
                    refuse(r.id());
                    refused++;
                    due--;
                }
                case VECTOR_DISABLED, FAILED -> { /* a vector that could not be saved is no refusal, so it stays due */ }
            }
        }
        finish(embedded, refused, due, rows.size());
    }

    private static List<Memory> memoriesOf(Pass pass) {
        return pass == Pass.FILL_DUE
                ? Memory.find("embeddingGap = ?1 AND supersededAt IS NULL ORDER BY id", MemoryEmbeddingGap.DUE).fetch()
                : Memory.find("supersededAt IS NULL ORDER BY id").fetch();
    }

    private static void refuse(Long id) {
        Tx.run(() -> Memory.setEmbeddingGap(id, MemoryEmbeddingGap.REFUSED));
        EventLogger.warn(EVENT_CATEGORY,
                "%s gives no vector for memory %d, so it is found by its words only".formatted(activeModel, id));
    }

    /** Whether the model embeds anything now, asked with a text no cache holds. */
    private static boolean answers(MemoryStore store) {
        return store.embedQuery("JClaw embedding check " + UUID.randomUUID()) != null;
    }

    /**
     * Synchronized with {@link #memoriesAreDue} and {@link #invalidateBackfillMarker}, so a failure reported as the
     * pass ends is not marked over.
     */
    private static synchronized void finish(int embedded, int refused, int due, int rows) {
        if (lostMeanwhile) {
            fail("Some memories may have lost their vectors during the run. " + TRY_AGAIN);
            return;
        }
        boolean someDue = Tx.run(() -> Memory.countEmbeddingGap(MemoryEmbeddingGap.DUE)) > 0;
        ConfigService.set(MARKER, someDue ? SOME_DUE + activeModel : activeModel);
        if (due > 0) {
            fail("%d of %d memories could not be embedded. %s".formatted(due, rows, TRY_AGAIN));
        } else if (someDue) {
            fail("A memory saved during the run could not be embedded. " + TRY_AGAIN);
        } else {
            EventLogger.info(EVENT_CATEGORY, "Memory re-embed complete: %d/%d memories embedded with %s, %d refused"
                    .formatted(embedded, rows, activeModel, refused));
        }
    }

    /** Fields carried out of the read transaction so the passes hold no connection. */
    private record Row(Long id, String text, String agentId) {}

    /**
     * Report that {@link MemoryStore#embedStored} left a memory due (JF-78), so {@link #upToDate()} reports
     * false, the Settings panel prompts for a re-embed and the next start runs {@link #resume}. Starts
     * nothing itself: the failure it follows is most often an outage, still going on.
     */
    public static synchronized void memoriesAreDue() {
        var marker = ConfigService.get(MARKER, "");
        // The other two markers already ask for as much as this would, or more.
        if (!marker.isBlank() && marker.equals(markedModel())) ConfigService.set(MARKER, SOME_DUE + marker);
    }

    /**
     * Whether the stored memories have their vectors from a model other than {@code model}, blank for none. A memory
     * saved then is due for the model they came from, which the operator may go back to (JF-1798).
     */
    static boolean expectsVectorsOtherThan(String model) {
        var marked = markedModel();
        return !marked.isBlank() && !marked.equals(model);
    }

    /** The model the marker names, whatever the marker says about its vectors, or blank when there is no marker. */
    private static String markedModel() {
        return ConfigService.get(MARKER, "").replaceFirst("^(" + INCOMPLETE + "|" + SOME_DUE + ")", "");
    }

    /**
     * As {@link #memoriesAreDue}, when nothing says which memories lack their vector: the next start then goes
     * through all of them.
     *
     * <p>Called when the MEMORY index is rebuilt from the database (JCLAW-961). That rebuild restores document
     * text but cannot restore KNN vectors — embedding is an HTTP round-trip per row and must not run before
     * JClaw answers — so without this the rebuilt index looks healthy, keyword recall works, and the
     * vector leg is silently gone for good.
     */
    public static synchronized void invalidateBackfillMarker() {
        lostMeanwhile = true;
        var model = markedModel();
        if (!model.isBlank()) ConfigService.set(MARKER, INCOMPLETE + model);
    }

    /**
     * Whether every stored memory has a vector from the model now configured, or was refused one. False after a
     * model switch or a failed embedding, which is what the Settings panel turns into a prompt to re-embed.
     */
    public static boolean upToDate() {
        return MemoryVectorSettings.model().equals(ConfigService.get(MARKER, ""));
    }
}
