package memory;

import org.jspecify.annotations.Nullable;

import services.ConfigService;
import services.search.LuceneIndexer;

/**
 * The vector-memory settings, read from the config store (JCLAW-930).
 *
 * <p>These were the last memory settings on {@code Play.configuration}, which made
 * {@code conf/application.conf} their only source and a JVM restart the only way to
 * change them. Everything else in the memory system already reads {@link ConfigService},
 * which is DB-backed, cached for 60s, seeds the cache on write for read-your-writes, and
 * is safe from {@code @OnApplicationStart} — {@code DefaultConfigJob} already depends
 * on that.
 *
 * <p>A change here does not reach {@link JpaMemoryStore} on its own: the store reads all
 * four in its constructor into final fields and {@link MemoryStoreFactory} caches the
 * instance, so {@code ConfigService.setWithSideEffects} resets that singleton when any of
 * these keys is written.
 */
public final class MemoryVectorSettings {

    private MemoryVectorSettings() {}

    /** Prefix the settings side-effect hook matches on to rebuild the store. */
    public static final String KEY_PREFIX = "memory.jpa.vector.";

    public static final String KEY_ENABLED = KEY_PREFIX + "enabled";
    public static final String KEY_PROVIDER = KEY_PREFIX + "provider";
    public static final String KEY_MODEL = KEY_PREFIX + "model";
    public static final String KEY_DIMENSIONS = KEY_PREFIX + "dimensions";

    /**
     * In-memory suppression for the duration of a load test (JCLAW-942). Deliberately not a
     * config write: {@code ConfigService.set} joins the caller's transaction, so a loadtest
     * that flipped the persisted key held a write lock on CONFIG for the whole run and the
     * next config write anywhere in the process timed out against it. It also meant a crash
     * mid-run left the persisted value switched off. Same shape as
     * {@code HttpFactories.setLlmDispatcherCapTransient}, which overrides the dispatcher caps
     * for a run without touching what the operator configured.
     */
    private static volatile @Nullable Boolean transientOverride;

    /**
     * Whether the vector leg runs: switched on, with a model to embed with. A fresh install
     * has neither, and no model is assumed, so recall stays on keywords until one is picked.
     */
    public static boolean enabled() {
        return switchedOn() && !model().isBlank();
    }

    /** The operator's switch alone, which {@link #enabled} also needs a model for. */
    public static boolean switchedOn() {
        var override = transientOverride;
        return override != null ? override : ConfigService.getBoolean(KEY_ENABLED, false);
    }

    /** {@code null} clears the override and returns to the persisted value. */
    public static void setTransientOverride(@Nullable Boolean value) {
        transientOverride = value;
    }

    /**
     * The provider serving embeddings, or blank to fall back to the registry primary.
     * Naming one matters — {@code getPrimary()} is only the alphabetically-first
     * configured provider unless {@code llm.primaryProvider} pins one, which on a
     * multi-provider host is readily a chat endpoint serving no embedding model.
     */
    public static String provider() {
        return ConfigService.get(KEY_PROVIDER, "").trim();
    }

    /** The embedding model, blank until an operator picks one. */
    public static String model() {
        return ConfigService.get(KEY_MODEL, "");
    }

    /**
     * Dimensions of {@link #model}, or {@code 0} until a probe records them. Sizes the
     * pgvector column DDL; on the Lucene backend the true dimension comes from the
     * embedding array itself. Authoritative values come from probing the model
     * (JCLAW-931), not from operator typing.
     */
    public static int dimensions() {
        return ConfigService.getInt(KEY_DIMENSIONS, 0);
    }

    /**
     * Largest embedding dimension the active vector backend can index (JCLAW-935), or
     * {@code 0} when there is no limit worth enforcing.
     *
     * <p>Only the Lucene backend has a cap low enough to hit by accident: it rejects
     * anything above {@link LuceneIndexer#maxVectorDimensions()} (1024 on
     * lucene-core 10.6.1). pgvector's ceiling is far higher and is not asserted here,
     * since it has not been verified against a live Postgres.
     */
    public static int maxDimensions(boolean isPostgres) {
        return isPostgres ? 0 : LuceneIndexer.maxVectorDimensions();
    }

    /** Whether {@code dimensions} is indexable by the active backend. */
    public static boolean dimensionsSupported(int dimensions, boolean isPostgres) {
        int max = maxDimensions(isPostgres);
        return max <= 0 || dimensions <= max;
    }
}
