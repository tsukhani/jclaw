package services;

import agents.BackgroundCompletion;
import agents.ContextWindowManager;
import agents.DangerousActionGate;
import agents.ToolResultPruner;
import channels.TelegramSettings;
import jakarta.persistence.PersistenceException;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jobs.CompressionMetricCleanupJob;
import jobs.EventLogCleanupJob;
import jobs.ToolRegistrationJob;
import llm.LlmResilience;
import llm.ProviderLabels;
import llm.ProviderLocality;
import llm.ProviderRegistry;
import llm.ProviderType;
import llm.ReportedWindows;
import llm.routing.ClassifierHealth;
import llm.routing.ModelRouter;
import llm.routing.RouterClassifier;
import llm.routing.RouterPolicy;
import mcp.McpConnectionManager;
import memory.JpaMemoryStore;
import memory.MemoryAutoCapture;
import memory.MemoryClusters;
import memory.MemoryReranker;
import memory.MemoryStoreFactory;
import memory.MemoryVectorSettings;
import models.Agent;
import models.Config;
import org.hibernate.Session;
import org.jspecify.annotations.Nullable;
import play.Play;
import play.cache.Cache;
import play.cache.CacheConfig;
import play.cache.Caches;
import play.db.jpa.JPA;
import services.browser.ScriptNode;
import services.database.DatabaseGrowth;
import services.database.DatabaseService;
import services.database.DatabaseSize;
import services.decision.BasetenDecision;
import services.decision.DecisionSettings;
import services.decision.LayaDecision;
import services.decision.OllamaDecision;
import services.telemetry.OtelConfig;
import services.telemetry.OtelRuntime;
import services.tts.TtsEngine;
import services.tts.TtsSidecarManager;
import services.voice.VoiceSettings;
import tools.AgentFolders;
import tools.DocumentsTool;
import tools.HarnessEffort;
import tools.HarnessSandbox;
import tools.SubagentSpawnTool;
import tools.jev.JevSettings;
import tools.scrape.WebScrapeSettings;
import utils.AppClock;
import utils.CredentialCipher;
import utils.ErrorRendering;
import utils.HttpFactories;
import utils.SsrfGuard;
import utils.StartupErrorTemplates;
import utils.UniqueViolations;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Month;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

public final class ConfigService {

    private ConfigService() {}

    private static final String EVENT_CATEGORY = "config";

    /** Namespace every per-provider config key lives under: {@code provider.<name>.<field>}. */
    private static final String PROVIDER_KEY_PREFIX = "provider.";

    /** The per-provider key whose value is an outbound destination. */
    private static final String BASE_URL_SUFFIX = ".baseUrl";
    public static final String PROVIDER_DISPLAY_NAME_SUFFIX = ".displayName";

    // Possessive: a repeated group that can backtrack recurses per character and can overflow the stack.
    private static final Pattern TESSERACT_LANGUAGES = Pattern.compile("\\w++(?:\\+\\w++)*+");
    private static final Set<String> PDF_STRATEGIES =
            Set.of("auto", "no_ocr", "ocr_only", "ocr_and_text_extraction");

    /** A key's value as readers see it. {@code unreadable} marks a credential that will not decrypt, which reads as unset. */
    private record Read(@Nullable String value, boolean unreadable) {}

    // Absence is cached as a value: the typed Caches.get(key, loader) returns null for a null
    // loader result instead of caching it.
    private static final Read ABSENT = new Read(null, false);

    // Holds plaintext, so a credential is decrypted once per key per TTL rather than on every read.
    private static final Cache<String, Read> cache = Caches.named(
            "config",
            CacheConfig.newBuilder()
                    .expireAfterWrite(Duration.ofSeconds(60))
                    .build());

    public static @Nullable String get(String key) {
        return read(key).value();
    }

    /** The display name the operator set for {@code provider}, trimmed, or null when it is unset or blank (JF-1471). */
    public static @Nullable String providerDisplayName(String provider) {
        var stored = get(PROVIDER_KEY_PREFIX + provider + PROVIDER_DISPLAY_NAME_SUFFIX);
        return stored == null || stored.isBlank() ? null : stored.trim();
    }

    /**
     * Whether {@code key} holds a credential that will not decrypt under this installation's secret. It reads as unset,
     * and only an operator's re-entry may replace it: restoring the right secret recovers the stored value.
     */
    public static boolean isUnreadable(String key) {
        return read(key).unreadable();
    }

    private static Read read(String key) {
        // get(key, loader) provides single-flight semantics — concurrent misses
        // for the same key invoke the loader at most once.
        return cache.get(key, k -> {
            var config = Tx.run(() -> Config.findByKey(k));
            var stored = opened(k, config != null ? config.value : null);
            // JCLAW-1022: privileged keys are capped by application.conf, which the config table
            // cannot reach. Applied inside the loader so the cost lands once per key rather than
            // per read, and here rather than at each sink because provider.*.baseUrl alone has
            // nine of them.
            return new Read(PrivilegedConfig.reconcile(k, stored.value()), stored.unreadable());
        });
    }

    /** The configured value, or {@code defaultValue} when the key is unset. Callers wanting
     *  "unset" to stay distinguishable use the single-argument {@link #get(String)}. */
    public static String get(String key, String defaultValue) {
        var value = get(key);
        return value != null ? value : defaultValue;
    }

    public static int getInt(String key, int defaultValue) {
        var raw = get(key);
        if (raw == null) return defaultValue;
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException _) {
            reportParseFailure(key, raw, "a whole number", String.valueOf(defaultValue));
            return defaultValue;
        }
    }

    public static long getLong(String key, long defaultValue) {
        var raw = get(key);
        if (raw == null) return defaultValue;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException _) {
            reportParseFailure(key, raw, "a whole number", String.valueOf(defaultValue));
            return defaultValue;
        }
    }

    public static boolean getBoolean(String key, boolean defaultValue) {
        var raw = get(key);
        if (raw == null) return defaultValue;
        return Boolean.parseBoolean(raw.trim());
    }

    public static double getDouble(String key, double defaultValue) {
        var raw = get(key);
        if (raw == null) return defaultValue;
        try {
            double parsed = Double.parseDouble(raw.trim());
            // parseDouble accepts "NaN"/"Infinity" without throwing, so the catch below never
            // sees them (JCLAW-1016) — and NaN passes any caller's own `v < lo || v > hi` check.
            if (Double.isFinite(parsed)) return parsed;
        } catch (NumberFormatException _) {
            // Reported below, with the non-finite case, so both reach the operator the same way.
        }
        reportParseFailure(key, raw, "a finite number", String.valueOf(defaultValue));
        return defaultValue;
    }

    // JCLAW-1136: one entry per key, holding the value last reported, so a key is bounded and a
    // corrected (or newly broken) value shouts again.
    private static final ConcurrentMap<String, String> reportedParseFailures = new ConcurrentHashMap<>();

    /**
     * Report a stored value its reader rejected, once per value — for readers that parse a key
     * themselves rather than through the getters above.
     */
    public static void reportParseFailure(String key, String raw, String expected, String fallback) {
        reportParseFailure(key, raw, expected, fallback, null);
    }

    /** The same, for a key whose fallback is another key's value rather than a built-in default. */
    public static void reportParseFailure(String key, String raw, String expected, String fallback,
                                          @Nullable String fallbackSource) {
        var report = parseFailureReport(key, raw, expected, fallback, fallbackSource);
        if (report != null) EventLogger.error(EVENT_CATEGORY, report);
    }

    /**
     * The three-part message for a value a numeric getter rejected, or null when this key has
     * already reported this same value.
     *
     * <p>Config is read on the request path, not just at boot — one key can be read thousands of
     * times a minute — so the first read of a given bad value shouts and the rest stay quiet
     * until the stored value changes. Rendered {@link ErrorRendering#PLAIN}: this goes to the log
     * and the console, neither of which parses markup.
     *
     * <p>Public because test sources are the default package. Calling it marks the value as
     * reported, so a test uses a key name of its own.
     */
    public static @Nullable String parseFailureReport(String key, String raw, String expected,
                                                      String fallback) {
        return parseFailureReport(key, raw, expected, fallback, null);
    }

    /** The same, naming the key {@code fallback} came from when it is not the built-in default. */
    public static @Nullable String parseFailureReport(String key, String raw, String expected,
                                                      String fallback, @Nullable String fallbackSource) {
        // A cleared field means "use the default", which is exactly what happens — shouting about
        // it would train the operator to ignore the message that matters.
        if (raw.isBlank()) return null;
        if (raw.equals(reportedParseFailures.put(key, raw))) return null;
        return ErrorRendering.PLAIN.render(
                StartupErrorTemplates.configParseFailure(key, raw, expected, fallback, fallbackSource));
    }

    private static volatile @Nullable String writesFailForTest;

    /**
     * Test seam: whether each {@link #set} of {@code key} fails inside the database ahead of its write, as when the
     * database cannot be written; null fails none. Process-wide, so it reaches a write made on a thread of its own.
     */
    public static void failWritesForTest(@Nullable String key) {
        writesFailForTest = key;
    }

    public static void set(String key, String value) {
        Tx.run(() -> {
            if (key.equals(writesFailForTest)) {
                JPA.em().createNativeQuery("SELECT * FROM config_unwritable_in_test").getResultList();
            }
            Config.upsert(key, storedForm(key, value));
        });
        if (encryptsAtRest(key)) Tx.afterCommit(CredentialMask::invalidate);
        // Read-your-writes: seed the cache immediately so a later reader on a
        // different connection sees the value before the surrounding transaction
        // commits — the FunctionalTest suite and real request flows depend on this.
        // Reconciled, not raw: the read path caps privileged keys, and seeding the cache with
        // the stored value would hand the next reader an uncapped one until the TTL (JCLAW-1022).
        cache.put(key, new Read(PrivilegedConfig.reconcile(key, value), false));
        // JCLAW-832: when set() joined an ambient (outer) transaction the upsert is
        // not durable yet. If that transaction rolls back, drop the eagerly-cached
        // entry so it can't serve a value the DB never kept for the 60s TTL. On the
        // owned-transaction path Tx.run already committed, so the entry stands.
        if (JPA.isInsideTransaction()) {
            scheduleRollbackEviction(JPA.em().unwrap(Session.class), key);
        }
    }

    /**
     * Register an {@code afterCompletion} synchronization on {@code session}'s
     * transaction that evicts {@code key} from the cache iff the transaction rolls
     * back; on commit the eagerly-cached value stands. One synchronization per
     * {@code set()}-in-a-transaction — config writes are rarely batched, so this is
     * simpler and more robust than deduping through thread-local state. Visible (public) for
     * {@code ConfigServiceTest} in the default package, which exercises it against a
     * fresh EntityManager without disturbing the UnitTest harness's ambient JPA context.
     */
    public static void scheduleRollbackEviction(Session session, String key) {
        session.getTransaction().registerSynchronization(new Synchronization() {
            @Override
            public void beforeCompletion() {
                // no-op: the evict/keep decision is made after completion
            }

            @Override
            public void afterCompletion(int status) {
                if (status == Status.STATUS_ROLLEDBACK) {
                    cache.invalidate(key);
                }
            }
        });
    }

    /**
     * Atomically create {@code key} with {@code value} iff no row exists yet.
     * Returns {@code true} when this call inserted the row, {@code false} when a
     * row was already present. Unlike {@link #set} (last-writer-wins via upsert),
     * this closes a check-then-write race: a losing concurrent insert trips the
     * {@code config_key} unique constraint and surfaces as {@code false}, not an
     * overwrite. Used by the first-install credential bootstrap (JCLAW-782).
     */
    public static boolean setIfAbsent(String key, String value) {
        boolean inserted;
        try {
            inserted = Tx.run(() -> {
                if (Config.findByKey(key) != null) return false;
                var config = new Config();
                config.key = key;
                config.value = storedForm(key, value);
                config.save(); // flushes; the unique index rejects a concurrent insert
                return true;
            });
        } catch (PersistenceException e) {
            // A concurrent setIfAbsent inserted the same key first, and its unique violation doomed the transaction;
            // any other database error is no answer to "is it set" and propagates. Caught outside Tx.run, which rolls
            // its own transaction back on the throw (JF-1084); a joined one stays its owner's to end.
            if (!UniqueViolations.causedBy(e)) throw e;
            inserted = false;
        }
        if (inserted) {
            // Mirror set(): seed the cache for read-your-writes, evicting the entry
            // if the surrounding (not-yet-committed) transaction rolls back (JCLAW-832).
            // Reconciled, not raw: the read path caps privileged keys, and seeding the cache with
        // the stored value would hand the next reader an uncapped one until the TTL (JCLAW-1022).
        cache.put(key, new Read(PrivilegedConfig.reconcile(key, value), false));
            if (JPA.isInsideTransaction()) {
                scheduleRollbackEviction(JPA.em().unwrap(Session.class), key);
            }
        }
        return inserted;
    }

    /**
     * Validate, persist, and trigger side effects for a config key/value.
     * Encapsulates the shell-privilege guard, provider sync, and tool re-registration.
     *
     * @return an error message if the key is rejected, or {@code null} on success
     */
    public static @Nullable String setWithSideEffects(String key, String value) {
        var rejection = rejectionFor(key, value);
        if (rejection != null) {
            return rejection;
        }

        var stored = normalized(key, value);
        set(key, stored);

        for (var effect : SIDE_EFFECTS) {
            effect.apply(key, stored);
        }
        return null;
    }

    /**
     * {@code value} as a write to {@code key} stores it: a boolean key's true or false trimmed and in lower case, since
     * some of its readers compare it with exactly {@code true}. A row stored before this rule is left as it is, or an
     * upgrade could switch on a setting, such as {@code shell.bypassAllowlist}, that has read as off.
     */
    public static String normalized(String key, String value) {
        if (ConfigKeyCatalog.booleanLine(key) == null) return value;
        var v = value.trim().toLowerCase(Locale.ROOT);
        return v.isEmpty() || v.equals("true") || v.equals("false") ? v : value;
    }

    /**
     * Store every row of {@code rows}, only while no key under {@code prefix} exists, in a transaction of their own that
     * has committed by the time this returns true; then run each row's side effects, as {@link #setWithSideEffects}
     * does. The caller checks each row with {@link #rejectionFor} first: nothing here refuses one. A row a concurrent
     * writer stored first under the prefix answers false rather than dooming the caller's transaction (JF-1084).
     *
     * @return whether the rows were stored
     */
    public static boolean setAllIfNoneUnder(String prefix, SequencedMap<String, String> rows) {
        var toStore = new LinkedHashMap<String, String>();
        rows.forEach((key, value) -> toStore.put(key, normalized(key, value)));
        boolean stored;
        try {
            stored = Tx.inOwnTransaction(() -> {
                if (!entriesUnder(prefix).isEmpty()) return false;
                toStore.forEach(ConfigService::set);
                return true;
            });
        } catch (PersistenceException e) {
            if (!UniqueViolations.causedBy(e)) throw e;
            stored = false;
        }
        // Some effects read and write through the caller's transaction, and a caller need not hold one.
        if (stored) Tx.run(() -> toStore.forEach((key, value) -> SIDE_EFFECTS.forEach(effect -> effect.apply(key, value))));
        return stored;
    }

    /**
     * The refusal {@link #setWithSideEffects} would answer for this write, without storing it or
     * running a side effect.
     *
     * @return the 403 message, or {@code null} when the write may proceed
     */
    public static @Nullable String rejectionFor(String key, String typed) {
        // Each rule judges the value that would be stored, not one that turns into another on the way in.
        var value = normalized(key, typed);
        var rejection = guardRejection(key, value);
        if (rejection != null) {
            return rejection;
        }
        for (var rule : NAMESPACE_RULES) {
            rejection = rule.rejectionFor(key, value);
            if (rejection != null) {
                return rejection;
            }
        }
        return null;
    }

    /** One namespace's write rule: the refusal for {@code value}, or null when the key is not its own or may be stored. */
    @FunctionalInterface
    private interface KeyRule {
        @Nullable String rejectionFor(String key, String value);
    }

    /** One namespace's reaction to a stored write; a no-op for a key outside it. */
    @FunctionalInterface
    private interface KeyEffect {
        void apply(String key, String value);
    }

    /** The guards every key passes before any namespace rule. */
    private static @Nullable String guardRejection(String key, String value) {
        // JCLAW-1022: a row that would loosen a conf-capped key is already inert at the read.
        // Refusing it here is for the operator: a save that cannot take effect would otherwise
        // answer 200 and then read back as something else.
        var capped = PrivilegedConfig.rejectionFor(key, value);
        if (capped != null) {
            return capped;
        }
        // JCLAW-1330: a secret reads back as its mask, so a client that saves what it read would
        // replace the secret with the mask. endsWith, because a mask read before JF-294 has the
        // secret's first four characters ahead of it.
        if (isSensitive(key) && value.endsWith(SECRET_MASK)) {
            return "That is the saved value's mask, not a new value. Enter the whole new value, or leave "
                    + key + " unchanged.";
        }
        return null;
    }

    // In today's precedence: where two rules match one key, the earlier one answers.
    private static final List<KeyRule> NAMESPACE_RULES = List.of(
            ConfigService::rejectShellPrivilege,
            AgentFolders::rejectionFor,
            // JCLAW-1279: a destination that cannot be dispatched would only surface when an alert fails.
            (key, value) -> key.equals(OperatorAlerts.KEY) ? OperatorAlerts.rejectionFor(value) : null,
            ConfigService::rejectTimezone,
            // Ahead of the reserved-name check, so a bad flag is answered as one whatever the provider is called.
            under(PROVIDER_KEY_PREFIX, ConfigService::rejectNonBoolean),
            ConfigService::rejectProviderKey,
            ConfigService::rejectMemoryProvider,
            // JCLAW-970: both keys are writable through POST /api/config, and a bad value is silent
            // at read — a negative rrfK pins one memory above every other, a non-finite minCosine
            // drops the vector leg entirely. Rejected here for the reason the timezone guard gives.
            atLeast(JpaMemoryStore.KEY_RRF_K, 0, " must be a non-negative integer."),
            (key, value) -> key.equals(JpaMemoryStore.KEY_RECALL_MIN_COSINE) && !isCosine(value)
                    ? "memory.recall.minCosine must be a finite number between -1.0 and 1.0." : null,
            // GH-15: a bad cluster size reads as the default, and a share of 0 or less shows the judge every row.
            atLeast(MemoryClusters.CLUSTER_MAX_KEY, 1, " must be a whole number of memories, at least 1."),
            (key, value) -> key.equals(MemoryAutoCapture.SHORTLIST_CONTAINMENT_KEY) && !isShare(value)
                    ? key + " must be a number above 0 and at most 1." : null,
            under(WebScrapeSettings.PREFIX, WebScrapeSettings::rejectionFor),
            ChromeBridgePolicy::rejectionFor,
            // JCLAW-1222: a model list naming what is not registered would route to nothing, and silently.
            under(RouterPolicy.PREFIX, RouterPolicy::rejectionFor),
            // Each of these readers falls back to its default on a bad value, so without a check
            // here a typo saves cleanly and silently changes nothing.
            ConfigService::rejectOcrKey,
            // No "off" for the event log: JCLAW-1269 kept this refusal, leaving 0 a separate decision.
            atLeast(EventLogCleanupJob.CONFIG_KEY, 1, " must be a whole number of days, at least 1."),
            (key, value) -> key.equals(CompressionMetricCleanupJob.CONFIG_KEY) && !isIntBetween(value, 0, 0)
                    && !isIntBetween(value, CompressionMetricCleanupJob.MIN_RETENTION_DAYS,
                            CompressionMetricCleanupJob.MAX_RETENTION_DAYS)
                    ? key + " must be 0, which keeps every event, or a whole number of days from 30 to 3650: below 30,"
                            + " the Dashboard's 30d compression window can miss events from its first hour." : null,
            atLeast(TaskFireDeadline.MAX_DURATION_KEY, 0, " must be a whole number of seconds; 0 turns the limit off."),
            atLeast(TaskFireDeadline.IDLE_KEY, 0, " must be a whole number of seconds; 0 turns the limit off."),
            atLeast(JClawFailureHandler.PAUSE_AFTER_KEY, 0, " must be a whole number of failed runs; 0 turns pausing off."),
            atLeast(McpConnectionManager.STOP_AFTER_KEY, 0,
                    " must be a whole number of failed connects; 0 never turns a server off."),
            atLeast(BackgroundProcesses.LIFETIME_KEY, 0, " must be a whole number of hours; 0 never stops a process."),
            atLeast(ScriptNode.HEAP_KEY, ScriptNode.MIN_HEAP_MB,
                    " must be a whole number of megabytes, at least " + ScriptNode.MIN_HEAP_MB + "."),
            configuredProvider(ProviderRegistry.PRIMARY_PROVIDER_KEY),
            under(VoiceSettings.PREFIX, VoiceSettings::rejectionFor),
            // A zero timeout expires an approval prompt before anyone can answer it.
            atLeast(DangerousActionGate.APPROVAL_TIMEOUT_KEY, 1, " must be a whole number of seconds, at least 1."),
            under(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX, ContextWindowManager::multiplierRejection),
            // A typo would read as the default without a word.
            atLeast(SessionCompactor.TRIGGER_TOKENS_KEY, 0, " must be a whole number of tokens; 0 turns the token cap off."),
            (key, value) -> key.equals(SessionCompactor.TRIGGER_PERCENT_KEY) && !isIntBetween(value, 0, 100)
                    ? key + " must be a whole number from 0 to 100; 0 turns the window share off." : null,
            (key, value) -> key.equals(SideThreads.LIMIT_KEY) && !isIntBetween(value, 1, SideThreads.MAX_LIMIT)
                    ? key + " must be a whole number of exchanges from 1 to " + SideThreads.MAX_LIMIT + "." : null,
            // Blank clears the override, and the budget follows the window again (JF-423).
            (key, value) -> key.equals(SessionCompactor.SUMMARY_BUDGET_KEY) && value != null && !value.isBlank()
                    && !isIntAtLeast(value, SessionCompactor.MIN_SUMMARY_BUDGET)
                    ? key + " must be a whole number of tokens, at least " + SessionCompactor.MIN_SUMMARY_BUDGET
                    + ", or empty to follow the window." : null,
            (key, value) -> key.equals(SessionCompactor.SUMMARY_BUDGET_PERCENT_KEY) && !isIntBetween(value, 1, 100)
                    ? key + " must be a whole number from 1 to 100." : null,
            (key, value) -> key.equals(SessionCompactor.FACTS_BUDGET_PERCENT_KEY) && !isIntBetween(value, 0, 100)
                    ? key + " must be a whole number from 0 to 100; 0 never caps the goals and facts a merge keeps."
                    : null,
            (key, value) -> key.equals(SessionCompactor.FACTS_CEILING_PERCENT_KEY) && !isIntBetween(value, 0, 100)
                    ? key + " must be a whole number from 0 to 100; 0 never rewrites a merge." : null,
            atLeast(SessionCompactor.TOOL_RESULT_CHARS_KEY, 0,
                    " must be a whole number of characters; 0 keeps only the length."),
            (key, value) -> (key.equals(SessionCompactor.KEEP_PERCENT_KEY)
                    || key.equals(SessionCompactor.FORCED_KEEP_PERCENT_KEY)) && !isIntBetween(value, 0, 100)
                    ? key + " must be a whole number from 0 to 100; 0 keeps only the latest message and what follows it."
                    : null,
            atLeast(SessionCompactor.MIN_SUMMARY_TOKENS_KEY, 0, " must be a whole number of tokens; 0 sets no minimum."),
            atLeast(SessionCompactor.FORCED_MIN_SUMMARY_TOKENS_KEY, 0,
                    " must be a whole number of tokens; 0 sets no minimum."),
            atLeast(SessionCompactor.VERBATIM_USER_TOKENS_KEY, 0,
                    " must be a whole number of tokens; 0 quotes none of the user's summarized messages."),
            atLeast(ToolResultPruner.EVERY_TURNS_KEY, 1, " must be a whole number of turns, at least 1."),
            (key, value) -> key.equals(ToolResultPruner.USER_PREVIEW_PERCENT_KEY) && !isIntBetween(value, 0, 100)
                    ? key + " must be a whole number from 0 to 100; 0 sends every earlier message whole." : null,
            under(TelegramSettings.PREFIX, TelegramSettings::rejectionFor),
            under(LlmResilience.BREAKER_KEY_PREFIX, LlmResilience::rejectionFor),
            // The coding harness is pointed at this provider's endpoint at spawn time; a name with
            // no provider behind it would only surface as a refused spawn much later.
            configuredProvider(SubagentSpawnTool.ACP_MODEL_PROVIDER_KEY),
            // JCLAW-1165: a schedule that never fires or a retention of zero is silent at read.
            under("db.backup.", DatabaseService::rejectionFor),
            under("db.compaction.", DatabaseSize::rejectionFor),
            under("db.sizeHistory.", DatabaseGrowth::rejectionFor),
            // JCLAW-34: a collector URL or sampler ratio that cannot take effect is refused
            // here, where the write happens, rather than logged at the next export.
            under(OtelConfig.KEY_PREFIX, OtelConfig::rejectionFor),
            // JCLAW-1274: an engine the browser tool does not know would read as Playwright without a word.
            under(JevSettings.KEY_PREFIX, JevSettings::rejectionFor),
            // JCLAW-1302, JCLAW-1336: the TypeSafe key rides an Authorization header, and the Ollama address is dialed.
            under(DecisionSettings.KEY_PREFIX, DecisionSettings::rejectionFor),
            // A typo in either sandbox key reads as off and confines less than intended.
            HarnessSandbox::rejectionFor,
            // An unknown mode silently falls back to batch.
            (key, value) -> key.equals(SubagentSpawnTool.ACP_MODE_KEY) ? SubagentSpawnTool.modeRejectionFor(value) : null,
            // An unknown level silently falls back to medium.
            (key, value) -> key.equals(HarnessEffort.APP_KEY) ? HarnessEffort.rejectionFor(value) : null,
            // A relative path would put coding runs under the server's own directory.
            (key, value) -> key.equals(SubagentSpawnTool.ACP_WORKDIR_KEY) ? CodingRunFolders.parentRejection(value) : null,
            // Funnel and WireGuard each give JClaw its public address, so only one may be on (JF-800).
            WireGuardAccess::rejectionFor,
            // Last, so a boolean whose owner has a rule above keeps the owner's answer.
            ConfigService::rejectNonBoolean);

    /** The booleans that refuse a blank as well, since each would read it as off. */
    private static final Set<String> BOOLEANS_REFUSING_BLANK = Set.of(SessionCompactor.ON_ROW_LIMIT_KEY,
            SessionCompactor.CHECK_SUMMARY_KEY, JavaRuntimePatchCheck.AUTO_DOWNLOAD_KEY, BackgroundCompletion.WAKE_KEY);

    /**
     * A key's reader takes a value that is neither for one of the two without a word, so a typo could turn a setting
     * off: a provider the operator declared local would read as remote and lose memory embeddings (JCLAW-1102).
     */
    private static @Nullable String rejectNonBoolean(String key, @Nullable String value) {
        var line = ConfigKeyCatalog.booleanLine(key);
        if (line == null) return null;
        var v = value == null ? "" : value.trim();
        if ("true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v)) return null;
        return v.isEmpty() && !BOOLEANS_REFUSING_BLANK.contains(key) ? null : line + " must be 'true' or 'false'.";
    }

    private static KeyRule under(String prefix, KeyRule rule) {
        return (key, value) -> key.startsWith(prefix) ? rule.rejectionFor(key, value) : null;
    }

    private static KeyRule atLeast(String ownKey, int min, String requirement) {
        return (key, value) -> key.equals(ownKey) && !isIntAtLeast(value, min) ? key + requirement : null;
    }

    private static KeyRule configuredProvider(String ownKey) {
        return (key, value) -> key.equals(ownKey) && value != null && !value.isBlank()
                && ProviderRegistry.get(value.trim()) == null ? unconfiguredProvider(key, value.trim()) : null;
    }

    // Shell exec privileges are restricted to the main agent
    private static @Nullable String rejectShellPrivilege(String key, String value) {
        if (!key.matches("agent\\..+\\.shell\\.(bypassAllowlist|allowGlobalPaths)")) {
            return null;
        }
        var agent = Agent.findByName(key.split("\\.")[1]);
        return agent == null || !agent.isMain() ? "Shell exec privileges can only be set for the main agent." : null;
    }

    // The operator's zone and the tasks' default zone must be IANA names, ones Settings lists. A typo would leave
    // TimezoneResolver silently on the next zone in its chain, and ZoneId.of alone also takes offsets such as UTC+8,
    // which follow no daylight saving and which the browser's Intl refuses (JF-1449, JF-1451).
    private static @Nullable String rejectTimezone(String key, String value) {
        return key.equals(TimezoneResolver.APP_CONFIG_KEY) || key.equals(TimezoneResolver.CONFIG_KEY)
                ? TimezoneResolver.rejectionFor(value) : null;
    }

    private static @Nullable String rejectProviderKey(String key, String value) {
        if (!key.startsWith(PROVIDER_KEY_PREFIX)) {
            return null;
        }
        var displayNameRejection = displayNameRejection(key, value);
        if (displayNameRejection != null) {
            return displayNameRejection;
        }
        // JF-1463: a type no client answers to reads as no type, so the provider would speak whatever its name implies.
        if (key.endsWith(ProviderType.KEY_SUFFIX) && value != null && !value.isBlank()
                && ProviderType.parse(value) == null) {
            return PROVIDER_KEY_PREFIX + "*" + ProviderType.KEY_SUFFIX + " must be " + ProviderType.allowedValues() + ".";
        }
        var reserved = reservedProviderRejection(key);
        if (reserved != null) {
            return reserved;
        }
        if (key.endsWith(ProviderRegistry.SUBSCRIPTION_STARTED_AT_SUFFIX) && value != null && !value.isBlank()) {
            return subscriptionStartRejection(key, value.trim());
        }
        // Chat Cost reads a value it does not know as the last reset, so a typo such as "start" would leave the
        // money's-worth verdicts where they were with no sign why.
        if (key.endsWith(ProviderRegistry.SUBSCRIPTION_MEASURE_FROM_SUFFIX)
                && SubscriptionValue.MeasureFrom.parse(value) == null) {
            return key + " must be 'reset' or 'start-date'.";
        }
        // JCLAW-1229: the chat path now dials through the provider-guarded client, so a base URL
        // in the metadata range fails at connect as an opaque DNS error on the operator's next
        // turn. Refused at the write, where the message can say which range and why.
        if (key.endsWith(BASE_URL_SUFFIX) && value != null && !value.isBlank()) {
            try {
                SsrfGuard.assertProviderUrlSafe(value.trim());
            } catch (SecurityException e) {
                return e.getMessage();
            }
        }
        return null;
    }

    /** The longest display name a provider may carry (JF-1471): it titles a card and labels every picker row. */
    public static final int MAX_PROVIDER_DISPLAY_NAME = 64;

    // JF-1471: a display name labels the provider wherever the web UI or Telegram shows it, so a line break or another
    // control character would break a picker row, and an unbounded one would push the card's controls out of view.
    private static @Nullable String displayNameRejection(String key, @Nullable String value) {
        if (!key.endsWith(PROVIDER_DISPLAY_NAME_SUFFIX) || value == null || value.isBlank()) return null;
        var name = value.trim();
        if (name.length() > MAX_PROVIDER_DISPLAY_NAME || name.chars().anyMatch(Character::isISOControl)) {
            return PROVIDER_KEY_PREFIX + "*" + PROVIDER_DISPLAY_NAME_SUFFIX + " must be at most "
                    + MAX_PROVIDER_DISPLAY_NAME + " characters, with no line breaks or other control characters.";
        }
        var provider = key.substring(PROVIDER_KEY_PREFIX.length(), key.length() - PROVIDER_DISPLAY_NAME_SUFFIX.length());
        var other = providerNamedBy(name, provider);
        return other == null ? null : "'" + name + "' already names the provider " + other + ": a display name must "
                + "differ from every other provider's name, built-in label and display name.";
    }

    /**
     * The provider other than {@code provider} that {@code name} already names, case ignored: by its own name, its
     * built-in label or its display name, or null when none does (JF-1471). A display name labels the provider in
     * every picker, so one matching another provider would pass the one off as the other.
     */
    private static @Nullable String providerNamedBy(String name, String provider) {
        var builtIn = ProviderLabels.BUILT_IN.entrySet().stream()
                .filter(e -> !e.getKey().equals(provider) && e.getValue().equalsIgnoreCase(name))
                .findFirst().map(Map.Entry::getKey).orElse(null);
        if (builtIn != null) return builtIn;
        for (var row : entriesUnder(PROVIDER_KEY_PREFIX)) {
            var rest = row.key().substring(PROVIDER_KEY_PREFIX.length());
            var dot = rest.indexOf('.');
            if (dot <= 0) continue;
            var other = rest.substring(0, dot);
            if (other.equals(provider)) continue;
            if (other.equalsIgnoreCase(name)) return other;
            if (row.key().endsWith(PROVIDER_DISPLAY_NAME_SUFFIX) && row.value() != null
                    && row.value().trim().equalsIgnoreCase(name)) {
                return other;
            }
        }
        return null;
    }

    // JF-1353: Chat Cost counts every window's subscription fee from this day, and ProviderRegistry reads a value that is
    // not a date as unset, so a typo would silently count from the first turn instead. A year such as 0226 parses, and
    // would bill centuries.
    private static @Nullable String subscriptionStartRejection(String key, String value) {
        LocalDate day;
        try {
            day = LocalDate.parse(value);
        } catch (DateTimeParseException _) {
            return key + " must be a date written YYYY-MM-DD, such as 2026-03-17.";
        }
        if (day.isBefore(EARLIEST_SUBSCRIPTION_START)) {
            return key + " must be " + EARLIEST_SUBSCRIPTION_START + " or later: " + day
                    + " is before it. Enter the day the subscription began.";
        }
        var today = LocalDate.ofInstant(AppClock.now(), TimezoneResolver.appZone());
        return day.isAfter(today)
                ? key + " cannot be a future date: " + day + " is after today, " + today
                        + ". Enter the day the subscription began."
                : null;
    }

    private static final LocalDate EARLIEST_SUBSCRIPTION_START = LocalDate.of(2020, Month.JANUARY, 1);

    private static @Nullable String reservedProviderRejection(String key) {
        // Every model picker lists the router under this name, so no real provider may take it.
        if (key.startsWith(PROVIDER_KEY_PREFIX + ModelRouter.PROVIDER + ".")) {
            return reservedProviderName(ModelRouter.PROVIDER, "the model router");
        }
        // The router's classifier names TypeSafe's judge by this provider name (JCLAW-1300).
        if (key.startsWith(PROVIDER_KEY_PREFIX + RouterPolicy.JEV + ".")) {
            return reservedProviderName(RouterPolicy.JEV, "the model router's JEV classifier");
        }
        if (key.startsWith(PROVIDER_KEY_PREFIX + OllamaDecision.PROVIDER + ".")) {
            return reservedProviderName(OllamaDecision.PROVIDER, "the model router's Ollama classifier");
        }
        if (key.startsWith(PROVIDER_KEY_PREFIX + LayaDecision.PROVIDER + ".")) {
            return reservedProviderName(LayaDecision.PROVIDER, "the model router's Laya classifier");
        }
        if (key.startsWith(PROVIDER_KEY_PREFIX + BasetenDecision.PROVIDER + ".")) {
            return reservedProviderName(BasetenDecision.PROVIDER, "the model router's Baseten classifier");
        }
        return null;
    }

    // JCLAW-939: embedding a memory ships its full text to the provider, so the vector
    // provider is restricted to one on the operator's own machine or network, or one they
    // classified as self-hosted (JCLAW-1102). Enforced here rather than only in the
    // Settings picker: this key is reachable through POST /api/config directly, and a
    // hidden option is not a disabled one.
    //
    // The reranker is held to the same rule for the same reason: it renders the whole
    // candidate shortlist into its prompt, so whatever serves it sees memory text.
    private static @Nullable String rejectMemoryProvider(String key, String value) {
        if (!(key.equals(MemoryVectorSettings.KEY_PROVIDER) || key.equals(MemoryReranker.KEY_PROVIDER))
                || value == null || value.isBlank() || ProviderLocality.isLocal(value)) {
            return null;
        }
        var feature = key.equals(MemoryReranker.KEY_PROVIDER) ? "reranking" : "embeddings";
        return "Provider '" + value + "' is not local. Memory " + feature + " must use a "
                + "provider classified as self-hosted in Settings > LLM Providers, so "
                + "memory text only goes where you allow it.";
    }

    private static @Nullable String rejectOcrKey(String key, String value) {
        if (key.equals(DocumentsTool.KEY_OCR_LANGUAGES)
                && (value == null || !TESSERACT_LANGUAGES.matcher(value.trim()).matches())) {
            return key + " must be Tesseract language codes joined by +, such as eng or eng+fra.";
        }
        if (key.equals(DocumentsTool.KEY_OCR_TIMEOUT) && !isIntAtLeast(value, 1)) {
            return key + " must be a whole number of seconds, at least 1.";
        }
        if (key.equals(DocumentsTool.KEY_OCR_PDF_STRATEGY)
                && (value == null || !PDF_STRATEGIES.contains(value.trim().toLowerCase(Locale.ROOT)))) {
            return key + " must be one of auto, no_ocr, ocr_only or ocr_and_text_extraction.";
        }
        return null;
    }

    // Run in this order after the write is stored, never for a refused one.
    private static final List<KeyEffect> SIDE_EFFECTS = List.of(
            (key, _) -> {
                if (key.startsWith(OtelConfig.KEY_PREFIX)) OtelRuntime.applyConfig();
            },
            ConfigService::prewarmTtsModel,
            // An agent on router/auto is enabled exactly while the router has models to route to.
            (key, _) -> {
                if (key.startsWith(PROVIDER_KEY_PREFIX) || key.startsWith(RouterPolicy.PREFIX)) {
                    AgentService.syncEnabledStates();
                }
            },
            ConfigService::settleOllamaClassifier,
            (key, _) -> publishClassifierHealth(key),
            // The registry otherwise re-reads the pin only once a minute.
            (key, _) -> {
                if (key.equals(ProviderRegistry.PRIMARY_PROVIDER_KEY)) ProviderRegistry.refresh();
            },
            (key, _) -> forgetReportedWindows(key),
            // A breaker keeps the tuning it was minted with until it is re-tuned.
            (key, _) -> {
                if (key.startsWith(LlmResilience.BREAKER_KEY_PREFIX)) LlmResilience.applyConfig();
            },
            // JCLAW-930: JpaMemoryStore reads the vector settings once into final fields and
            // MemoryStoreFactory caches the instance, so without this the singleton serves the
            // old provider/model for the life of the process and the settings change looks
            // like it did nothing. reset() only clears the reference — the rebuild happens on
            // next use, keeping pgvector re-provisioning off the settings-save path.
            (key, _) -> {
                if (key.startsWith(MemoryVectorSettings.KEY_PREFIX)) MemoryStoreFactory.reset();
            },
            // JCLAW-172: shell.enabled / playwright.enabled are gone — the tools
            // register unconditionally now. Only the loadtest mock provider still
            // toggles a tool registration via this side effect.
            (key, _) -> {
                if (key.equals("provider.loadtest-mock.enabled")) ToolRegistrationJob.registerAll();
            },
            // Live-apply LLM dispatcher cap changes from Settings without
            // requiring a restart. HttpFactories.applyDispatcherConfig reads
            // both keys and pushes them into the live OkHttp dispatcher, so
            // the next outbound LLM call uses the new cap.
            (key, _) -> {
                if (isDispatcherCapKey(key)) HttpFactories.applyDispatcherConfig();
            },
            // Per-logger level overrides apply live: the next log statement on the
            // affected logger uses the new level. The override is layered on top of
            // the file config, so it wins. See LoggerLevelService.
            (key, value) -> {
                if (key.startsWith(LoggerLevelService.PREFIX)) {
                    LoggerLevelService.apply(key.substring(LoggerLevelService.PREFIX.length()), value);
                }
            },
            ConfigService::mirrorOllamaCloudKeyToSearch,
            (key, _) -> {
                if (WireGuardAccess.isOwnKey(key)) WireGuardAccess.settingChanged();
            });

    // JCLAW-863: switching the sidecar TTS model is the moment the operator
    // declares intent to use it, and the one moment they aren't waiting on a
    // turn — so pay the load now rather than on their first utterance. Gated
    // on the sidecar already running: a Settings change should not spawn a
    // Python process, and a later spawn prewarms on its own.
    private static void prewarmTtsModel(String key, String value) {
        if (key.equals("tts." + TtsEngine.SIDECAR.id() + ".model") && TtsSidecarManager.isRunning()) {
            TtsSidecarManager.prewarmModelAsync();
        }
    }

    /** A settings write can change which classifier routes, and with it whether an alert stands. */
    private static void publishClassifierHealth(String key) {
        if (!key.equals(RouterPolicy.CLASSIFIER_PROVIDER) && !key.equals(RouterPolicy.CLASSIFIER_MODEL)) return;
        var classifier = RouterPolicy.load().classifier();
        ClassifierHealth.publishCurrent(classifier != null ? classifier.describe() : null);
    }

    // Choosing an Ollama classifier starts its load now, not at the first routed turn's timeout (JCLAW-1338),
    // and unloads the decision models it replaced (JCLAW-1339).
    // Tests point at canned transports, so a write there must never dial a real server.
    private static void settleOllamaClassifier(String key, String value) {
        if (isOllamaClassifierKey(key) && !Play.runningInTestMode()) {
            RouterClassifier.settleOllamaModelsInBackground();
        } else if (key.equals(OllamaDecision.KEEP_ALIVE_KEY) && !Play.runningInTestMode()) {
            RouterClassifier.keepOllamaModelLoaded(RouterPolicy.load());
        }
    }

    // The first Ollama Cloud LLM key also fills an empty Ollama search key and enables search:
    // both authenticate against the same account. Once the search key holds any value this is a
    // no-op, so rotating the LLM key never drags the search key along.
    private static void mirrorOllamaCloudKeyToSearch(String key, String value) {
        if (!key.equals("provider.ollama-cloud.apiKey") || value == null || value.isBlank()) {
            return;
        }
        String existingSearchKey = get("search.ollama.apiKey");
        if ((existingSearchKey == null || existingSearchKey.isBlank()) && !isUnreadable("search.ollama.apiKey")) {
            set("search.ollama.apiKey", value);
            set("search.ollama.enabled", "true");
            EventLogger.info(EVENT_CATEGORY,
                    "Mirrored ollama-cloud LLM apiKey into search.ollama.apiKey "
                            + "and enabled web search (search key was empty)");
        }
    }

    private static String unconfiguredProvider(String key, String name) {
        return "Provider '" + name + "' is not configured. " + key
                + " must name a provider from Settings > LLM Providers.";
    }

    private static String reservedProviderName(String name, String owner) {
        return "The provider name '" + name + "' is reserved for " + owner + ".";
    }

    private static boolean isIntAtLeast(String value, int min) {
        try {
            return Integer.parseInt(value == null ? "" : value.trim()) >= min;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    private static boolean isIntBetween(String value, int min, int max) {
        return isIntAtLeast(value, min) && !isIntAtLeast(value, max + 1);
    }

    /** A cosine similarity: finite and within [-1.0, 1.0]. Rejects the NaN and Infinity
     *  literals {@code Double.parseDouble} accepts without throwing. */
    private static boolean isCosine(String value) {
        try {
            double v = Double.parseDouble(value == null ? "" : value.trim());
            return Double.isFinite(v) && v >= -1.0 && v <= 1.0;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    /** A share of words: finite, above 0 and at most 1. */
    private static boolean isShare(String value) {
        try {
            double v = Double.parseDouble(value == null ? "" : value.trim());
            return Double.isFinite(v) && v > 0 && v <= 1.0;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    public static void delete(String key) {
        Tx.run(() -> {
            var config = Config.findByKey(key);
            if (config != null) {
                config.delete();
            }
        });
        if (encryptsAtRest(key)) Tx.afterCommit(CredentialMask::invalidate);
        // JCLAW-1042 (VULN-100): an invalidate here runs before the commit whenever Tx.run
        // joined an ambient transaction, and a racing login then missed the cache, read the
        // not-yet-deleted row and re-cached the password hash for the full 60s TTL — so the
        // old password kept working. Caching the absence instead makes that read a HIT: it
        // returns null without reaching the DB, so there is nothing stale to re-cache. Mirrors
        // the eager put set() makes for JCLAW-832; a plain deferral would not, because it would
        // leave delete() unable to honor deleteEvictsCacheSoSubsequentGetReturnsNull.
        cache.put(key, ABSENT);
        if (JPA.isInsideTransaction()) {
            // Same rollback contract as set(): an uncommitted delete must not leave the cache
            // asserting an absence the database never accepted.
            scheduleRollbackEviction(JPA.em().unwrap(Session.class), key);
        }
        // Closes the window between the delete and the put above, where a reader that had
        // already loaded the row could still land its stale write after ours.
        Tx.afterCommit(() -> cache.invalidate(key));
    }

    /**
     * A provider's base URL, saved or cleared, may now name another server, which the windows the old one reported
     * (JF-1275) say nothing about.
     */
    private static void forgetReportedWindows(String key) {
        if (key.startsWith(PROVIDER_KEY_PREFIX) && key.endsWith(BASE_URL_SUFFIX)) {
            ReportedWindows.forget(key.substring(PROVIDER_KEY_PREFIX.length(), key.length() - BASE_URL_SUFFIX.length()));
        }
    }

    /**
     * Delete a config key and trigger the same side effects as {@link #setWithSideEffects}.
     * Mirrors save-with-side-effects so controller delete and save stay in sync.
     */
    public static void deleteWithSideEffects(String key) {
        delete(key);
        if (key.startsWith(PROVIDER_KEY_PREFIX) || key.startsWith(RouterPolicy.PREFIX)) {
            AgentService.syncEnabledStates();
        }
        if (key.equals(ProviderRegistry.PRIMARY_PROVIDER_KEY)) {
            ProviderRegistry.refresh();
        }
        forgetReportedWindows(key);
        if (key.startsWith(LlmResilience.BREAKER_KEY_PREFIX)) {
            LlmResilience.applyConfig();
        }
        // JCLAW-930: see SIDE_EFFECTS — clearing a vector key changes the
        // effective setting just as writing one does, so the store must rebuild too.
        if (key.startsWith(MemoryVectorSettings.KEY_PREFIX)) {
            MemoryStoreFactory.reset();
        }
        // JCLAW-172: see SIDE_EFFECTS for the rationale — only the
        // loadtest mock still triggers a tool re-registration on toggle.
        if (key.equals("provider.loadtest-mock.enabled")) {
            ToolRegistrationJob.registerAll();
        }
        // Deleting a logger override reverts that logger to its inherited level
        // (root → its captured file baseline). See LoggerLevelService.
        if (key.startsWith(LoggerLevelService.PREFIX)) {
            LoggerLevelService.revert(key.substring(LoggerLevelService.PREFIX.length()));
        }
        if (key.startsWith(OtelConfig.KEY_PREFIX)) {
            OtelRuntime.applyConfig();
        }
        // JCLAW-1231: a cleared cap's compiled default reaches the live dispatcher only here;
        // without this the deleted cap stays in force until restart.
        if (isDispatcherCapKey(key)) {
            HttpFactories.applyDispatcherConfig();
        }
        // Settings deletes the classifier model before writing the pair; see setWithSideEffects.
        if (isOllamaClassifierKey(key) && !Play.runningInTestMode()) {
            RouterClassifier.settleOllamaModelsInBackground();
        }
        publishClassifierHealth(key);
        if (WireGuardAccess.isOwnKey(key)) {
            WireGuardAccess.settingChanged();
        }
    }

    /** The keys that decide which Ollama decision model, on which server, the router keeps loaded. */
    private static boolean isOllamaClassifierKey(String key) {
        return key.equals(RouterPolicy.CLASSIFIER_PROVIDER) || key.equals(RouterPolicy.CLASSIFIER_MODEL)
                || key.equals(OllamaDecision.BASE_URL_KEY);
    }

    /** The two keys {@link HttpFactories#applyDispatcherConfig} reads. */
    private static boolean isDispatcherCapKey(String key) {
        return key.equals("dispatcher.llm.maxRequestsPerHost") || key.equals("dispatcher.llm.maxRequests");
    }

    /** A config row as readers see it: a credential decrypted, or a null value and {@code unreadable} when it will not decrypt. */
    public record Entry(String key, @Nullable String value, Instant updatedAt, boolean unreadable) {}

    public static List<Entry> listAll() {
        return Tx.run(() -> Config.<Config>findAll().stream().map(ConfigService::entryOf).toList());
    }

    /** The row for {@code key} as readers see it, read from the database rather than the cache; null when absent. */
    public static @Nullable Entry entry(String key) {
        return Tx.run(() -> {
            var row = Config.findByKey(key);
            return row == null ? null : entryOf(row);
        });
    }

    /** The rows whose keys start with {@code prefix}, as readers see them, read from the database rather than the cache. */
    public static List<Entry> entriesUnder(String prefix) {
        return Tx.run(() -> {
            List<Config> rows = Config.find("key like ?1", prefix + "%").fetch();
            // A '_' or '%' in the prefix is a LIKE wildcard, so the query can match more than the prefix.
            return rows.stream().filter(row -> row.key.startsWith(prefix)).map(ConfigService::entryOf).toList();
        });
    }

    private static Entry entryOf(Config row) {
        var read = opened(row.key, row.value);
        return new Entry(row.key, read.value(), row.updatedAt, read.unreadable());
    }

    /**
     * Move {@code oldKey}'s value to {@code newKey} unless {@code newKey} already holds one, then drop {@code oldKey}. A
     * credential is re-encrypted for its new name; one that will not decrypt cannot be, so both rows stay as they are.
     *
     * @return whether the value moved
     */
    public static boolean renameIfPresent(String oldKey, String newKey) {
        boolean moved = Tx.run(() -> {
            var oldRow = Config.findByKey(oldKey);
            if (oldRow == null) return false;
            boolean copy = Config.findByKey(newKey) == null;
            if (copy) {
                var value = storedUnder(oldKey, newKey, oldRow.value);
                if (value == null) return false;
                Config.upsert(newKey, value);
            }
            oldRow.delete();
            return copy;
        });
        clearCache();
        return moved;
    }

    /**
     * Rename every key under {@code oldPrefix} to the same key under {@code newPrefix}, in the caller's transaction. A
     * credential is re-encrypted for its new name; one that will not decrypt stays under its old one.
     */
    public static void renamePrefix(String oldPrefix, String newPrefix) {
        // findAll + Java filter rather than a "key LIKE ?" query: `key` is a JPQL
        // reserved word and the config table is tiny. Each per-row save is an
        // UPDATE on the config_key column by id — no id-table, no reserved word. A bulk HQL
        // UPDATE would provision an HTE_config id-table whose DDL emits `key` unquoted
        // (see the note in AgentDeletionCascade#delete).
        boolean any = false;
        for (Config c : Config.<Config>findAll()) {
            if (!c.key.startsWith(oldPrefix)) continue;
            var newKey = newPrefix + c.key.substring(oldPrefix.length());
            var value = storedUnder(c.key, newKey, c.value);
            if (value == null) continue;
            c.value = value;
            c.key = newKey;
            c.save();
            any = true;
        }
        if (any) clearCache();
    }

    public static void clearCache() {
        cache.invalidateAll();
    }

    /** What a saved secret reads back as: none of its characters, whatever its length (JF-294). */
    public static final String SECRET_MASK = "****";

    private static final Pattern WORD_BREAK = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|[^A-Za-z0-9]+");

    /**
     * Whether a key names a credential, read from the words of its last segment: the last word ends in
     * key, keys or token, or any word contains secret or password. A substring match (JCLAW-1332) took
     * {@code keyboardScope} and {@code maxTokens} for secrets. Also decides which MCP env values are masked.
     */
    public static boolean isSensitive(String key) {
        var words = Arrays.stream(WORD_BREAK.split(key.substring(key.lastIndexOf('.') + 1)))
                .filter(w -> !w.isEmpty())
                .map(w -> w.toLowerCase(Locale.ROOT))
                .toList();
        if (words.isEmpty()) return false;
        var last = words.getLast();
        return last.endsWith("key") || last.endsWith("keys") || last.endsWith("token")
                || words.stream().anyMatch(w -> w.contains("secret") || w.contains("password"));
    }

    /** {@code value} as a read shows it: {@link #SECRET_MASK} for a secret that is set, and an unset one as empty. */
    public static @Nullable String maskValue(String key, String value) {
        if (value == null) return null;
        return isSensitive(key) && !value.isEmpty() ? SECRET_MASK : value;
    }

    private static final String AUTH_KEY_PREFIX = "auth.";

    /**
     * Whether {@code key}'s value is stored encrypted (JCLAW-1455): every key {@link #isSensitive} flags but those under
     * {@code auth.}, which hold a password hash and session state rather than a third-party credential. A password hash
     * that would not decrypt would lock the operator out.
     */
    public static boolean encryptsAtRest(String key) {
        return isSensitive(key) && !key.startsWith(AUTH_KEY_PREFIX);
    }

    /** {@code value} in the form {@code key} stores it. An empty or null value (test/, outside NullAway, writes one)
     *  holds no secret and stays as it is. */
    private static @Nullable String storedForm(String key, @Nullable String value) {
        if (value == null || value.isEmpty() || !encryptsAtRest(key)) return value;
        return CredentialCipher.current().encrypt(fieldName(key), value);
    }

    // Any key's ciphertext is opened, not only an encryptsAtRest one: a key isSensitive stops flagging keeps its value.
    private static Read opened(String key, @Nullable String stored) {
        if (stored == null || !CredentialCipher.isEncrypted(stored)) return new Read(stored, false);
        var opened = CredentialCipher.current().open(fieldName(key), stored);
        return new Read(opened.plaintext(), !opened.readable());
    }

    /**
     * The Config part of the boot pass (JCLAW-1455): every credential sealed under {@code pass}'s current secret, on the
     * pass's connection, which commits it. The cache needs no eviction: no value a reader sees changes.
     */
    public static void resealStored(Connection conn, CredentialCipher.Reseal pass) throws SQLException {
        try (var select = conn.prepareStatement("SELECT id, config_key, config_value FROM config");
             var update = conn.prepareStatement("UPDATE config SET config_value = ? WHERE id = ?");
             var rows = select.executeQuery()) {
            while (rows.next()) {
                var key = rows.getString(2);
                var stored = rows.getString(3);
                if (stored == null || (!encryptsAtRest(key) && !CredentialCipher.isEncrypted(stored))) continue;
                var resealed = pass.reseal(fieldName(key), stored);
                if (resealed == null) continue;
                update.setString(1, resealed);
                update.setLong(2, rows.getLong(1));
                update.executeUpdate();
            }
        }
    }

    /** {@code stored}, read under {@code oldKey}, in the form {@code newKey} stores it; null when it will not decrypt. */
    private static @Nullable String storedUnder(String oldKey, String newKey, @Nullable String stored) {
        var value = opened(oldKey, stored).value();
        return value == null ? null : storedForm(newKey, value);
    }

    /** The additional authenticated data for {@code key}'s ciphertext: it opens under that key and no other. */
    private static String fieldName(String key) {
        return "config." + key;
    }
}
