package services;

import llm.LlmResilience;
import mcp.McpConnectionManager;
import models.Agent;
import models.McpServer;
import models.Task;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import utils.AppClock;
import utils.CircuitBreaker;
import utils.SecretRedactor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Messages to the operator, on a channel they chose, when unattended work fails (JCLAW-1279): a
 * circuit breaker opening or recovering, a recurring task's occurrence failing for good or pausing the
 * task after too many in a row, an MCP server moved to the handshake protocol, stored credentials that
 * do not decrypt at boot, a persona file whose changes wait for the operator's approval, a Python
 * sidecar or the browser tool's Chromium failing to start, then starting again, a host dependency
 * of a feature that is on stopping or working again ({@link DependencyHealth}), an agent's Telegram or Slack bot that
 * JClaw cannot connect, then its connection ({@code channels.BotConnector}), and a model its provider has stopped
 * listing that is still in use, or was removed while chats had chosen it ({@link PricingRefreshService}).
 *
 * <p>{@link #KEY} holds the destination as a delivery spec ({@code telegram:<chat id>}), sent
 * through the main agent's bindings. Unset, nothing is decided and nothing is sent. The decision
 * is made on the caller's thread and the send on a virtual thread of its own, because a breaker
 * reports from inside a model call, which a slow channel must not hold up.
 *
 * <p>An announced breaker outage is also kept in {@code alerts.breaker.<name>}, holding the breaker's subject, until
 * it ends. A restart forgets the outage and starts the breaker closed, so no transition would ever end it: each
 * standing record is taken back at application start as the same announced outage, and the first sign the provider
 * works ends it with one message (JF-1074). The record's write time, when the outage was announced, carries its
 * {@link #REPEAT_WINDOW} over the restart, so an outage that ends after it and reopens is not announced again within
 * the window (JF-1085); one that ended before the restart keeps no window. A record that fails to save leaves the
 * outage announced without one, so a restart forgets it (JF-1088).
 *
 * <p>An alert to a web conversation marks it as having read outside content (JF-717) unless all it
 * names is JClaw's own or the operator's. An agent names its tasks, main names agents and MCP servers,
 * and an error quotes what JClaw was answered, so only the unreadable-credentials alert, a breaker
 * alert about a provider the operator configured, a sidecar's or the browser's start after an outage,
 * a host dependency working again and a removed model, named by its provider and id, leave the conversation unmarked.
 */
public final class OperatorAlerts {

    public static final String KEY = "alerts.delivery";

    /** Event-log category for an alert that could not be delivered, or an outage record not saved or deleted. */
    public static final String CATEGORY = "OPERATOR_ALERT";

    /** Prefix of the record each announced breaker outage keeps until it ends; the rest is the breaker's name. */
    public static final String BREAKER_KEY_PREFIX = "alerts.breaker.";

    /** A breaker that keeps reopening is announced at most once per window; an outage still running when it ends is announced then. */
    public static final Duration REPEAT_WINDOW = Duration.ofMinutes(15);

    private static final int MAX_ERROR_CHARS = 300;
    private static final DateTimeFormatter TO_THE_MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z", Locale.ENGLISH);

    /** One per breaker, from its opening, or its record's restore, until it ends. */
    private static final class Outage {
        boolean manual;
        boolean announced;
    }

    private static final Map<String, Outage> OUTAGES = new HashMap<>();
    private static final Map<String, Instant> LAST_ANNOUNCED = new HashMap<>();

    /**
     * The subject of each outage restored from its record whose breaker has not moved since, by breaker name. Every
     * successful call reads it without the lock; once the breaker opens, its closing ends the outage instead.
     */
    private static final Map<String, String> RESTORED = new ConcurrentHashMap<>();
    private static volatile boolean recordsRestored;
    private static volatile boolean recordReadsFailForTest;
    private static volatile boolean recordWritesFailForTest;
    private static volatile boolean destinationReadsFailForTest;

    private static final List<Consumer<String>> LISTENERS = new CopyOnWriteArrayList<>();
    private static final List<Consumer<String>> PERSONA_LISTENERS = new CopyOnWriteArrayList<>();
    private static final List<Consumer<String>> TASK_LISTENERS = new CopyOnWriteArrayList<>();
    private static final List<Consumer<Sent>> SENT_LISTENERS = new CopyOnWriteArrayList<>();

    /** Each sidecar or browser whose failure to start was announced and that has not started since. */
    private static final Set<String> START_OUTAGES = ConcurrentHashMap.newKeySet();

    /** The SHA-256 of the pending text last reported per {@code agent/file}, cleared once no change waits. */
    private static final Map<String, String> PENDING_PERSONA_FILES = new ConcurrentHashMap<>();

    private OperatorAlerts() {}

    /**
     * Called by {@link BreakerAlarms} for every transition of every breaker. An outage ends whether or not a
     * destination is set; only an opening needs one, to be announced and recorded.
     */
    public static void onBreakerTransition(String name, String subject, CircuitBreaker.Transition transition) {
        var text = decide(name, subject, transition, destination() != null);
        if (text != null) send(text, !namesOperatorSetProvider(name));
    }

    /**
     * Whether breaker {@code name} is a provider's whose name only the operator sets: an LLM provider is named by
     * its config keys, which only the operator writes, and a decision provider in code. An MCP server's is not,
     * since main adds servers, and neither is a breaker of any kind added later until it is listed here.
     */
    private static boolean namesOperatorSetProvider(String name) {
        return name.startsWith(LlmResilience.breakerName("")) || name.startsWith("decision:");
    }

    /**
     * The alert {@code transition} warrants with a destination set, or null, recording the outage it belongs to
     * either way. An outage is announced once: reopening after a failed probe is the same outage. One the operator
     * started by isolating the breaker is not announced, and neither is its end; one isolated after it was announced
     * is still announced when its probes close it. A hand restore ends any silently. An announced outage keeps its
     * record until it ends, unless the record fails to save: the outage is announced without one, so a restart forgets
     * it (JF-1088).
     */
    public static @Nullable String breakerAlert(String name, String subject, CircuitBreaker.Transition transition) {
        return decide(name, subject, transition, true);
    }

    private static synchronized @Nullable String decide(
            String name, String subject, CircuitBreaker.Transition transition, boolean canAnnounce) {
        restoreOnce();
        // A restored outage whose breaker has moved ends on the breaker's own transitions, as any other does.
        RESTORED.remove(name);
        return switch (transition.to()) {
            case OPEN -> opened(name, subject, transition, canAnnounce);
            case CLOSED -> closed(name, subject, transition);
            case HALF_OPEN -> null;
        };
    }

    private static @Nullable String opened(String name, String subject, CircuitBreaker.Transition transition,
                                           boolean canAnnounce) {
        var outage = OUTAGES.get(name);
        if (outage == null) {
            if (!canAnnounce) return null;
            outage = new Outage();
            OUTAGES.put(name, outage);
        }
        if (transition.reason() == CircuitBreaker.Reason.MANUAL_TRIP) outage.manual = true;
        if (!canAnnounce || outage.manual || outage.announced) return null;
        var now = AppClock.now();
        var last = LAST_ANNOUNCED.get(name);
        if (last != null && now.isBefore(last.plus(REPEAT_WINDOW))) return null;
        // A failed save costs only what a restart remembers of the outage, never the alert (JF-1088).
        try {
            writeRecord(name, subject);
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, ("The outage record of %s was not saved, so a restart before it ends sends no"
                    + " recovery: %s").formatted(name, e));
        }
        outage.announced = true;
        LAST_ANNOUNCED.put(name, now);
        return "JClaw alert: " + BreakerAlarms.describe(subject, transition);
    }

    private static @Nullable String closed(String name, String subject, CircuitBreaker.Transition transition) {
        var outage = OUTAGES.remove(name);
        if (outage == null || !outage.announced) return null;
        deleteRecordOrLog(name, "a restart may announce its recovery again");
        if (transition.reason() == CircuitBreaker.Reason.MANUAL_RESET) return null;
        return "JClaw: " + BreakerAlarms.describe(subject, transition);
    }

    /**
     * Called by {@link BreakerAlarms} after each success breaker {@code name} records while closed. Only an outage
     * restored from its record ends here, so with none standing for {@code name} this is one in-memory check.
     */
    public static void onBreakerSucceeded(String name) {
        endRestoredOutage(name, OperatorAlerts::restartRecoveryAlert);
    }

    /** Called by {@link DependencyHealth} when its check reaches the local provider that breaker {@code name} guards. */
    public static void onRecheckWorked(String name) {
        endRestoredOutage(name, OperatorAlerts::restartRecoveryAlert);
    }

    /**
     * Called by {@link McpConnectionManager#onConnected} after a connect whose client is READY. The breaker of an
     * outage restored after a restart starts closed, so the connect moves it nowhere and no transition ends that
     * outage: this does, as a call that works would.
     */
    public static void onMcpServerConnected(String serverName) {
        endRestoredOutage(McpConnectionManager.BREAKER_PREFIX + serverName, OperatorAlerts::restartReconnectAlert);
    }

    /**
     * Called when breaker {@code name} leaves the registry with no transition, because the operator or JClaw is done
     * with what it guards. Its outage ends there, silently, as one the operator handles does: left standing, it would
     * silence the next outage under that name and send a false recovery after a restart.
     */
    public static synchronized void onBreakerForgotten(String name) {
        restoreOnce();
        RESTORED.remove(name);
        var outage = OUTAGES.remove(name);
        if (outage != null && outage.announced) deleteRecordOrLog(name, "a restart may announce its recovery");
    }

    /**
     * Whether an announced outage of breaker {@code name} stands, restored from its record or not, so that its alerts
     * are the only ones about it.
     */
    public static synchronized boolean outageAnnounced(String name) {
        restoreOnce();
        var outage = OUTAGES.get(name);
        return outage != null && outage.announced;
    }

    private static void endRestoredOutage(String name, UnaryOperator<String> alert) {
        if (recordsRestored && !RESTORED.containsKey(name)) return;
        String subject;
        synchronized (OperatorAlerts.class) {
            restoreOnce();
            subject = RESTORED.get(name);
            if (subject == null) return;
            // Deleted first: a delete that fails keeps the outage, to end at its next sign of life, where a record left
            // behind on its own would be restored and ended a second time after the next restart.
            if (!deleteRecordOrLog(name, "its recovery waits for the next sign that it works")) return;
            RESTORED.remove(name);
            OUTAGES.remove(name);
        }
        send(alert.apply(subject), !namesOperatorSetProvider(name));
    }

    public static String restartRecoveryAlert(String subject) {
        return "JClaw: %s works again after JClaw restarted: calls are flowing again.".formatted(subject);
    }

    /**
     * Says what a connect proves, that the server answers again, and that JClaw restarted since the outage was
     * announced.
     */
    public static String restartReconnectAlert(String subject) {
        return "JClaw: %s reconnected after JClaw restarted: calls to it are allowed again".formatted(subject);
    }

    /**
     * Called once at application start, so that a call that works finds the restored outages without taking the lock
     * or reading the database. Until it has run, or after it failed to read the records, the next breaker event,
     * success, check or connect restores them instead.
     */
    public static synchronized void restoreBreakerOutages() {
        restoreOnce();
    }

    /**
     * Take back each standing record as an announced outage, once per JVM, dropping one whose provider is gone. A
     * read that fails leaves the restore to the next caller. The caller holds the lock.
     */
    private static void restoreOnce() {
        if (recordsRestored) return;
        List<ConfigService.Entry> records;
        try {
            records = Tx.inOwnTransaction(OperatorAlerts::readRecords);
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Breaker outages announced before the restart were not restored yet: " + e);
            return;
        }
        for (var record : records) {
            var name = record.key().substring(BREAKER_KEY_PREFIX.length());
            try {
                restore(name, record.value(), record.updatedAt());
            } catch (RuntimeException e) {
                EventLogger.warn(CATEGORY, "The record of %s's outage was not restored: %s".formatted(name, e));
            }
        }
        // Set once the map is whole, so a call that succeeds meanwhile waits on the lock rather than missing it.
        recordsRestored = true;
    }

    private static void restore(String name, @Nullable String subject, Instant announcedAt) {
        // Used as is, a write time ahead of this clock would hold back every reopening for as long as the clock runs
        // behind; an alert this JVM sent since is the newer one.
        var now = AppClock.now();
        LAST_ANNOUNCED.merge(name, announcedAt.isAfter(now) ? now : announcedAt,
                (held, seeded) -> held.isAfter(seeded) ? held : seeded);
        // Tracked already, after a read that failed: this JVM's own state is the newer.
        if (OUTAGES.containsKey(name)) return;
        if (subject == null || subject.isBlank() || providerGone(name)) {
            deleteRecord(name);
            return;
        }
        var outage = new Outage();
        outage.announced = true;
        OUTAGES.put(name, outage);
        RESTORED.put(name, subject);
        // As when its breaker opens: a stored DOWN would announce a second recovery after the breaker's.
        // DependencyHealth never calls in here holding its own lock, so taking it while this one waits cannot deadlock.
        var llm = LlmResilience.breakerName("");
        if (name.startsWith(llm)) {
            Tx.inOwnTransaction(() -> DependencyHealth.leaveProviderToBreaker(name.substring(llm.length())));
        }
    }

    /**
     * Whether the provider breaker {@code name} guards no longer exists; a decision provider always does. One whose
     * check fails is kept: a gone provider's outage never ends, while a dropped live one's would end unannounced.
     */
    private static boolean providerGone(String name) {
        try {
            var llm = LlmResilience.breakerName("");
            // The base URL, not ProviderRegistry, which leaves out a provider whose key is blank or will not decrypt.
            if (name.startsWith(llm)) {
                return Tx.inOwnTransaction(
                        () -> ConfigService.get("provider." + name.substring(llm.length()) + ".baseUrl") == null);
            }
            if (name.startsWith(McpConnectionManager.BREAKER_PREFIX)) {
                var server = name.substring(McpConnectionManager.BREAKER_PREFIX.length());
                return Tx.inOwnTransaction(() -> Tx.run(() -> McpServer.findByName(server)) == null);
            }
            return false;
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Whether %s still exists was not checked, so its outage is kept: %s"
                    .formatted(name, e));
            return false;
        }
    }

    private static List<ConfigService.Entry> readRecords() {
        if (recordReadsFailForTest) {
            Tx.run(() -> JPA.em().createNativeQuery("SELECT * FROM breaker_records_unreadable_in_test").getResultList());
        }
        return ConfigService.entriesUnder(BREAKER_KEY_PREFIX);
    }

    private static void writeRecord(String name, String subject) {
        Tx.inOwnTransaction(() -> {
            if (recordWritesFailForTest) throw new IllegalStateException("the record was not written (test)");
            // Replaced, not updated: an update to the same subject keeps the old write time, which a restart takes as
            // when this outage was announced. The set's lookup flushes the delete, so its insert meets no old row.
            ConfigService.delete(BREAKER_KEY_PREFIX + name);
            ConfigService.set(BREAKER_KEY_PREFIX + name, subject);
        });
    }

    private static void deleteRecord(String name) {
        Tx.inOwnTransaction(() -> {
            if (recordWritesFailForTest) throw new IllegalStateException("the record was not deleted (test)");
            ConfigService.delete(BREAKER_KEY_PREFIX + name);
        });
    }

    /**
     * Delete breaker {@code name}'s record, logging a delete that fails with {@code cost}, what the record left
     * standing may do: thrown, it would cost a recovery message, a caller's MCP stop (JF-1088) or the dependency checks
     * after it (JF-1096). The catch sits outside the delete's own transaction, so a database error dooms none of the
     * caller's.
     *
     * @return whether the record was deleted
     */
    private static boolean deleteRecordOrLog(String name, String cost) {
        try {
            deleteRecord(name);
            return true;
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "The outage record of %s was not deleted, so %s: %s".formatted(name, cost, e));
            return false;
        }
    }

    /**
     * Test seam: forget what a restart forgets of breaker outages, those held in memory and the repeat window, so the
     * next breaker event, success, check or connect restores the standing records.
     */
    public static synchronized void restartForTest() {
        OUTAGES.clear();
        LAST_ANNOUNCED.clear();
        RESTORED.clear();
        recordsRestored = false;
        recordReadsFailForTest = false;
        recordWritesFailForTest = false;
        destinationReadsFailForTest = false;
    }

    /**
     * Test seam: whether each restore fails to read the records, as when the database cannot be read: the read fails
     * inside the database, so a transaction it joins is marked to roll back.
     */
    public static void failRecordReadsForTest(boolean fail) {
        recordReadsFailForTest = fail;
    }

    /**
     * Test seam: whether each write or delete of an outage record throws, as when the database cannot be written.
     * Process-wide, so it reaches a connect's or a call's own thread.
     */
    public static void failRecordWritesForTest(boolean fail) {
        recordWritesFailForTest = fail;
    }

    /**
     * Test seam: whether each read of the alert destination fails inside the database, as when it cannot be read.
     * Process-wide, so it reaches a read made on a thread of its own.
     */
    public static void failDestinationReadsForTest(boolean fail) {
        destinationReadsFailForTest = fail;
    }

    /**
     * Called when JClaw moves an MCP server from Automatic to Handshake because it failed protocol
     * 2026-07-28 while the handshake still worked (JCLAW-1443).
     */
    public static void onMcpProtocolSwitched(String serverName, String reason) {
        var text = mcpProtocolSwitchAlert(serverName, reason);
        for (var listener : LISTENERS) listener.accept(text);
        if (destination() == null) return;
        send(text, true);
    }

    public static String mcpProtocolSwitchAlert(String serverName, String reason) {
        return ("JClaw alert: MCP server '%s' was moved to the Handshake protocol: %s. It stays there until its"
                + " Protocol is set back to Automatic on the MCP Servers page.").formatted(serverName, shorten(reason));
    }

    /**
     * Called when an MCP server has failed {@code failedConnects} connects in a row, the limit at which JClaw turns it
     * off (JF-1063). Unlike the other alerts, this one is delivered before its caller acts, since the server is turned
     * off only once the operator has been told.
     *
     * @return whether the server may be turned off: the alert was delivered, or no destination is set
     */
    public static boolean onMcpServerTurnedOff(String serverName, int failedConnects, String error) {
        var text = mcpServerTurnedOffAlert(serverName, failedConnects, error);
        for (var listener : LISTENERS) listener.accept(text);
        var spec = destination();
        if (spec == null) return true;
        var alert = new Sent(text, true);
        for (var listener : SENT_LISTENERS) listener.accept(alert);
        return deliverThroughMain(spec, alert);
    }

    /** The end of {@code error} is kept: a STDIO server's ends in the lines it wrote to stderr (JF-1061). */
    public static String mcpServerTurnedOffAlert(String serverName, int failedConnects, String error) {
        var shown = error.length() > MAX_ERROR_CHARS ? "…" + error.substring(error.length() - MAX_ERROR_CHARS) : error;
        return ("JClaw alert: MCP server '%s' failed %s (last error: %s), so it is turned off until it is turned back"
                + " on on the MCP Servers page.").formatted(serverName, failedConnects(failedConnects), shown);
    }

    /** "1 connect", or "20 connects in a row". */
    public static String failedConnects(int count) {
        return count == 1 ? "1 connect" : count + " connects in a row";
    }

    /**
     * Test-only: the MCP alerts, protocol switches and servers turned off, that any thread decides while {@code body}
     * runs, whether or not a destination is set. Listener-based, so a connect thread's alert is seen.
     */
    public static List<String> captureMcpAlertsForTest(Runnable body) {
        return capture(LISTENERS, body);
    }

    private static <T> List<T> capture(List<Consumer<T>> listeners, Runnable body) {
        var seen = new CopyOnWriteArrayList<T>();
        Consumer<T> listener = seen::add;
        listeners.add(listener);
        try {
            body.run();
        } finally {
            listeners.remove(listener);
        }
        return List.copyOf(seen);
    }

    /**
     * Called each time a prompt meets a persona file whose text on disk waits for the operator's approval (JF-136).
     * Alerts once per text of that file, so a change left waiting does not alert on every turn.
     *
     * @return whether this text had not been reported for the file before
     */
    public static boolean onPersonaFilePending(String agentName, String filename, String content, @Nullable String rule) {
        var hash = sha256(content);
        if (hash.equals(PENDING_PERSONA_FILES.put(agentName + "/" + filename, hash))) return false;
        var text = pendingPersonaFileAlert(agentName, filename, rule);
        for (var listener : PERSONA_LISTENERS) listener.accept(text);
        send(text, true);
        return true;
    }

    /** Called each time a persona file has no change waiting, so a change that waits again later is reported again. */
    public static void onPersonaFileSettled(String agentName, String filename) {
        PENDING_PERSONA_FILES.remove(agentName + "/" + filename);
    }

    public static String pendingPersonaFileAlert(String agentName, String filename, @Nullable String rule) {
        return ("JClaw alert: %s of agent '%s' has changes that wait for your approval on the agent's page. Until"
                + " then the agent keeps the approved version.%s")
                .formatted(filename, agentName,
                        rule == null ? "" : " The changes match the prompt-injection rule \"%s\".".formatted(rule));
    }

    /** Test-only: the persona-file alerts any thread decides while {@code body} runs, whether or not a destination is set. */
    public static List<String> capturePersonaAlertsForTest(Runnable body) {
        return capture(PERSONA_LISTENERS, body);
    }

    /**
     * Called when the price refresh would remove a model its provider has stopped listing, but an agent, a live task
     * or a setting still names it (JF-1268): the model stays until nothing does. The refresh calls this once per spell
     * of the model not being listed, which the stored model records.
     */
    public static void onUnlistedModelInUse(String provider, String modelId, Instant unlistedSince,
                                            List<ProviderModelReferences.Reference> uses) {
        send(unlistedModelInUseAlert(provider, modelId, LocalDate.ofInstant(unlistedSince, TimezoneResolver.appZone()),
                uses), true);
    }

    public static String unlistedModelInUseAlert(String provider, String modelId, LocalDate since,
                                                 List<ProviderModelReferences.Reference> uses) {
        var one = uses.size() == 1;
        return ("JClaw alert: %s has not listed model '%s' since %s, so the model looks retired, but %s still %s it."
                + " Point %s at another model; the nightly price refresh removes the model once nothing uses it.")
                .formatted(provider, modelId, since, describeUses(uses), one ? "uses" : "use", one ? "it" : "each");
    }

    /**
     * Called when the price refresh removed a model its provider has stopped listing and {@code chats} chats that had
     * chosen it went back to their agents' models (JF-1268).
     */
    public static void onUnlistedModelRemoved(String provider, String modelId, Instant unlistedSince, int chats) {
        send(unlistedModelRemovedAlert(provider, modelId,
                LocalDate.ofInstant(unlistedSince, TimezoneResolver.appZone()),
                chats), false);
    }

    public static String unlistedModelRemovedAlert(String provider, String modelId, LocalDate since, int chats) {
        return "JClaw alert: %s has not listed model '%s' since %s, so JClaw removed it. %s"
                .formatted(provider, modelId, since, chats == 1
                        ? "1 chat that had chosen it now uses its agent's model."
                        : chats + " chats that had chosen it now use their agents' models.");
    }

    /** "agent 'main' as its model, task 'digest' and setting caption.model". */
    private static String describeUses(List<ProviderModelReferences.Reference> uses) {
        var named = uses.stream().map(use -> switch (use.kind()) {
            case "agent" -> "agent '%s' as its %s".formatted(use.name(), AGENT_SLOTS.getOrDefault(use.field(), "model"));
            case "task" -> "task '%s'".formatted(use.name());
            default -> "setting " + use.id();
        }).toList();
        return named.size() == 1 ? named.getFirst()
                : String.join(", ", named.subList(0, named.size() - 1)) + " and " + named.getLast();
    }

    private static final Map<String, String> AGENT_SLOTS = Map.of(
            "modelId", "model",
            "fallbackModelId", "fallback model",
            "compactionModel", "compaction model",
            "memoryAutocaptureModel", "memory capture model");

    /**
     * Called each time {@code name}, a sidecar or the browser tool's Chromium, fails to start (JF-1054). Only the first
     * failure of an outage is announced: every later one, a cooldown refusal included, belongs to the same outage.
     */
    public static void onStartFailed(String name, String feature, String reason) {
        if (destination() == null || !START_OUTAGES.add(name)) return;
        send(startFailedAlert(name, feature, reason), true);
    }

    /** Called each time {@code name} starts, so an announced outage ends with one message. */
    public static void onStarted(String name, String feature) {
        if (START_OUTAGES.remove(name)) send(startedAgainAlert(name, feature), false);
    }

    public static String startFailedAlert(String name, String feature, String reason) {
        return "JClaw alert: the %s failed to start: %s. %s will fail until it starts."
                .formatted(name, shorten(SecretRedactor.redact(reason)),
                        Character.toUpperCase(feature.charAt(0)) + feature.substring(1));
    }

    public static String startedAgainAlert(String name, String feature) {
        return "JClaw: the %s started again; %s will no longer fail.".formatted(name, feature);
    }

    /**
     * Called by {@link DependencyHealth} when a host dependency stops working, {@code failure} saying why, or works
     * again after its outage was announced, {@code failure} null (JF-1053). The outage's reason quotes the dependency's
     * own output; the recovery holds only JClaw's text and the operator's settings.
     */
    public static void onDependencyChanged(String dependency, String feature, @Nullable String failure) {
        send(dependencyAlert(dependency, feature, failure), failure != null);
    }

    /**
     * The outage text when {@code failure} says why {@code dependency} failed, the recovery text when it is null;
     * {@code feature} names what fails without the dependency.
     */
    public static String dependencyAlert(String dependency, String feature, @Nullable String failure) {
        if (failure == null) return "JClaw: %s works again; %s will no longer fail.".formatted(dependency, feature);
        return "JClaw alert: %s stopped working: %s. %s will fail until it is fixed.".formatted(dependency,
                clause(failure), feature.isEmpty() ? feature : Character.toUpperCase(feature.charAt(0)) + feature.substring(1));
    }

    /**
     * Called while the {@code channel} bot of {@code agentName} stays offline because JClaw cannot connect it (JF-1547).
     *
     * @return whether the outage was announced, which takes a destination
     */
    public static boolean onBotOffline(String channel, String agentName, Instant since, String reason, boolean retrying) {
        if (destination() == null) return false;
        send(botOfflineAlert(channel, agentName, since.atZone(TimezoneResolver.appZone()), reason, retrying), true);
        return true;
    }

    /**
     * Called when a bot whose outage was announced connects. It says since when the bot was offline, because the alert
     * before it may not have arrived: the channel that was down can be the one alerts go to.
     */
    public static void onBotOnline(String channel, String agentName, Instant since) {
        send(botOnlineAlert(channel, agentName, since.atZone(TimezoneResolver.appZone())), true);
    }

    public static String botOfflineAlert(String channel, String agentName, ZonedDateTime since, String reason,
                                         boolean retrying) {
        return "JClaw alert: the %s bot of agent '%s' has been offline since %s: %s. %s"
                .formatted(channel, agentName, TO_THE_MINUTE.format(since), clause(reason), retrying
                        ? "JClaw keeps trying to connect it."
                        : "JClaw does not try again: check the bot's settings on the Channels page.");
    }

    public static String botOnlineAlert(String channel, String agentName, ZonedDateTime since) {
        return "JClaw: the %s bot of agent '%s' is online again. It had been offline since %s."
                .formatted(channel, agentName, TO_THE_MINUTE.format(since));
    }

    /** Called once a boot when stored credentials do not decrypt under this installation's secret (JCLAW-1455). */
    public static void onUnreadableCredentials(int count) {
        if (destination() == null) return;
        send(unreadableCredentialsAlert(count), false);
    }

    public static String unreadableCredentialsAlert(int count) {
        return ("JClaw alert: %d stored credential(s) did not decrypt under this installation's secret (PLAY_SECRET in"
                + " certs/.env), so each reads as missing. Restore the certs/.env they were saved under and restart,"
                + " or enter them again in Settings.").formatted(count);
    }

    /** Called when an occurrence of a recurring task fails for good and the task moves on to {@code next}. */
    public static void onOccurrenceFailed(Task task, @Nullable String agentName, String reason, String error,
                                          Instant next) {
        announceTask(occurrenceAlert(task.name, agentName, reason, error, next.atZone(TimezoneResolver.resolve(task))));
    }

    public static String occurrenceAlert(String taskName, @Nullable String agentName, String reason, String error,
                                         ZonedDateTime next) {
        return "JClaw alert: task '%s'%s failed (%s): %s. It runs again at %s."
                .formatted(taskName, agentLabel(agentName), reason, shorten(error), TO_THE_MINUTE.format(next));
    }

    /** Called when a restart cut off a one-shot task's run, which then never runs again (JF-355). */
    public static void onTaskCutOff(Task task, @Nullable String agentName) {
        announceTask(cutOffAlert(task.name, agentName));
    }

    public static String cutOffAlert(String taskName, @Nullable String agentName) {
        return ("JClaw alert: task '%s'%s was cut off when JClaw stopped, before its run finished. It does not run again"
                + " on its own, so nothing it already did is repeated. Retry it from the Tasks page to run it again.")
                .formatted(taskName, agentLabel(agentName));
    }

    /** Called when a restart cut off one run of a recurring task, which waits for its next occurrence (JF-355). */
    public static void onOccurrenceCutOff(Task task, @Nullable String agentName, @Nullable Instant next) {
        announceTask(occurrenceCutOffAlert(task.name, agentName,
                next != null ? next.atZone(TimezoneResolver.resolve(task)) : null));
    }

    public static String occurrenceCutOffAlert(String taskName, @Nullable String agentName,
                                               @Nullable ZonedDateTime next) {
        return ("JClaw alert: task '%s'%s was cut off when JClaw stopped, before its run finished. That run is not"
                + " repeated, so nothing it already did happens twice. It runs again at %s.")
                .formatted(taskName, agentLabel(agentName),
                        next != null ? TO_THE_MINUTE.format(next) : "its next scheduled time");
    }

    /** Sent in place of {@link #onOccurrenceFailed} when the failed occurrence paused the task. */
    public static void onTaskPaused(Task task, @Nullable String agentName, int failedRuns, String reason, String error) {
        announceTask(pauseAlert(task.name, agentName, failedRuns, reason, error));
    }

    public static String pauseAlert(String taskName, @Nullable String agentName, int failedRuns, String reason,
                                    String error) {
        return ("JClaw alert: task '%s'%s failed (%s): %s. It has failed %d scheduled runs in a row, so it is paused"
                + " until it is resumed on the Tasks page.")
                .formatted(taskName, agentLabel(agentName), reason, shorten(error), failedRuns);
    }

    /** Test-only: the task alerts any thread decides while {@code body} runs, whether or not a destination is set. */
    public static List<String> captureTaskAlertsForTest(Runnable body) {
        return capture(TASK_LISTENERS, body);
    }

    /** Every task alert names the task, which the agent that made it named. */
    private static void announceTask(String text) {
        for (var listener : TASK_LISTENERS) listener.accept(text);
        send(text, true);
    }

    private static String agentLabel(@Nullable String agentName) {
        return agentName != null ? " (agent " + agentName + ")" : "";
    }

    /** {@code reason} on one line, shortened, to go before a full stop. */
    private static String clause(String reason) {
        var line = reason.strip().replaceAll("\\s+", " ");
        return shorten(line.endsWith(".") ? line.substring(0, line.length() - 1) : line);
    }

    private static String shorten(String text) {
        return text.length() > MAX_ERROR_CHARS ? text.substring(0, MAX_ERROR_CHARS) + "…" : text;
    }

    /** Why {@code value} cannot be the alert destination, or null when it can. Blank turns alerts off. */
    public static @Nullable String rejectionFor(@Nullable String value) {
        if (value == null || value.isBlank()) return null;
        var spec = DeliverySpec.parse(value);
        var target = spec.target();
        if (!spec.isDispatchChannel() || target == null || target.isBlank()) {
            return KEY + " must be channel:target, with a channel of telegram, slack, whatsapp or web (got '"
                    + value.trim() + "').";
        }
        return null;
    }

    /**
     * Deliver {@code alert} to {@code spec} through {@code via}'s bindings. A failure is logged and
     * returned, never thrown: an alert must not break the breaker, the task or the turn behind it.
     */
    public static DeliveryDispatcher.DispatchResult deliver(Agent via, String spec, Sent alert) {
        DeliveryDispatcher.DispatchResult result;
        try {
            result = Tx.run(() -> alert.carriesOutsideOrAgentText()
                    ? DeliveryDispatcher.dispatchSpec(via, spec, alert.text())
                    : DeliveryDispatcher.dispatchOwnText(via, spec, alert.text()));
        } catch (RuntimeException e) {
            result = DeliveryDispatcher.DispatchResult.failedDelivery(Objects.toString(e.getMessage()));
        }
        if (!result.ok()) {
            EventLogger.warn(CATEGORY, "Operator alert not delivered to %s: %s".formatted(spec, result.reason()));
        }
        return result;
    }

    /**
     * An alert on its way to the destination.
     *
     * @param carriesOutsideOrAgentText whether {@code text} names a value an agent can set or quotes an error from
     *                    outside JClaw, which marks a web conversation it lands in as having read outside content
     *                    (JF-717)
     */
    public record Sent(String text, boolean carriesOutsideOrAgentText) {}

    /** Test-only: the alerts any thread sends while {@code body} runs; with no destination set, none is sent. */
    public static List<Sent> captureSentForTest(Runnable body) {
        return capture(SENT_LISTENERS, body);
    }

    private static void send(String text, boolean carriesOutsideOrAgentText) {
        var spec = destination();
        if (spec == null) return;
        // The listeners get the very value the send delivers, so a test of what they saw covers the delivery too.
        var alert = new Sent(text, carriesOutsideOrAgentText);
        for (var listener : SENT_LISTENERS) listener.accept(alert);
        Thread.ofVirtual().name("operator-alert").inheritInheritableThreadLocals(false)
                .start(() -> deliverThroughMain(spec, alert));
    }

    private static boolean deliverThroughMain(String spec, Sent alert) {
        var main = Tx.run(() -> Agent.findByName(Agent.MAIN_AGENT_NAME));
        if (main == null) {
            EventLogger.warn(CATEGORY, "Operator alert not delivered: there is no main agent to send it through.");
            return false;
        }
        return deliver(main, spec, alert).ok();
    }

    private static String sha256(String content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Read in a transaction of its own, so a read that fails inside the database leaves a caller's to commit. */
    private static @Nullable String destination() {
        var spec = Tx.inOwnTransaction(() -> {
            if (destinationReadsFailForTest) {
                JPA.em().createNativeQuery("SELECT * FROM alert_destination_unreadable_in_test").getResultList();
            }
            return ConfigService.get(KEY);
        });
        return spec == null || spec.isBlank() ? null : spec.trim();
    }
}
