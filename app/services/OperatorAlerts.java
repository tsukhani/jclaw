package services;

import llm.LlmResilience;
import models.Agent;
import models.Task;
import org.jspecify.annotations.Nullable;
import utils.AppClock;
import utils.CircuitBreaker;
import utils.SecretRedactor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Messages to the operator, on a channel they chose, when unattended work fails (JCLAW-1279): a
 * circuit breaker opening or recovering, a recurring task's occurrence failing for good or pausing the
 * task after too many in a row, an MCP server moved to the handshake protocol, stored credentials that
 * do not decrypt at boot, a persona file whose changes wait for the operator's approval, a Python
 * sidecar or the browser tool's Chromium failing to start, then starting again, and a host dependency
 * of a feature that is on stopping or working again ({@link DependencyHealth}).
 *
 * <p>{@link #KEY} holds the destination as a delivery spec ({@code telegram:<chat id>}), sent
 * through the main agent's bindings. Unset, nothing is decided and nothing is sent. The decision
 * is made on the caller's thread and the send on a virtual thread of its own, because a breaker
 * reports from inside a model call, which a slow channel must not hold up.
 *
 * <p>An alert to a web conversation marks it as having read outside content (JF-717) unless all it
 * names is JClaw's own or the operator's. An agent names its tasks, main names agents and MCP servers,
 * and an error quotes what JClaw was answered, so only the unreadable-credentials alert, a breaker
 * alert about a provider the operator configured, a sidecar's or the browser's start after an outage
 * and a host dependency working again leave the conversation unmarked.
 */
public final class OperatorAlerts {

    public static final String KEY = "alerts.delivery";

    /** Event-log category for an alert that could not be delivered. */
    public static final String CATEGORY = "OPERATOR_ALERT";

    /** A breaker that keeps reopening is announced at most once per window; an outage still running when it ends is announced then. */
    public static final Duration REPEAT_WINDOW = Duration.ofMinutes(15);

    private static final int MAX_ERROR_CHARS = 300;
    private static final DateTimeFormatter NEXT_RUN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z");

    /** One per breaker, from its opening until it closes. */
    private static final class Outage {
        boolean manual;
        boolean announced;
    }

    private static final Map<String, Outage> OUTAGES = new HashMap<>();
    private static final Map<String, Instant> LAST_ANNOUNCED = new HashMap<>();
    private static final List<Consumer<String>> LISTENERS = new CopyOnWriteArrayList<>();
    private static final List<Consumer<String>> PERSONA_LISTENERS = new CopyOnWriteArrayList<>();
    private static final List<Consumer<String>> TASK_LISTENERS = new CopyOnWriteArrayList<>();
    private static final List<Consumer<Sent>> SENT_LISTENERS = new CopyOnWriteArrayList<>();

    /** Each sidecar or browser whose failure to start was announced and that has not started since. */
    private static final Set<String> START_OUTAGES = ConcurrentHashMap.newKeySet();

    /** The SHA-256 of the pending text last reported per {@code agent/file}, cleared once no change waits. */
    private static final Map<String, String> PENDING_PERSONA_FILES = new ConcurrentHashMap<>();

    private OperatorAlerts() {}

    /** Called by {@link BreakerAlarms} for every transition of every breaker. */
    public static void onBreakerTransition(String name, String subject, CircuitBreaker.Transition transition) {
        if (destination() == null) return;
        var text = breakerAlert(name, subject, transition);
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
     * The alert {@code transition} warrants, or null, recording the outage it belongs to either way.
     * An outage is announced once: reopening after a failed probe is the same outage. One the operator
     * started by isolating the breaker is not announced, and neither is its end.
     */
    public static synchronized @Nullable String breakerAlert(
            String name, String subject, CircuitBreaker.Transition transition) {
        return switch (transition.to()) {
            case OPEN -> opened(name, subject, transition);
            case CLOSED -> closed(name, subject, transition);
            case HALF_OPEN -> null;
        };
    }

    private static @Nullable String opened(String name, String subject, CircuitBreaker.Transition transition) {
        var outage = OUTAGES.computeIfAbsent(name, _ -> new Outage());
        if (transition.reason() == CircuitBreaker.Reason.MANUAL_TRIP) outage.manual = true;
        if (outage.manual || outage.announced) return null;
        var now = AppClock.now();
        var last = LAST_ANNOUNCED.get(name);
        if (last != null && now.isBefore(last.plus(REPEAT_WINDOW))) return null;
        outage.announced = true;
        LAST_ANNOUNCED.put(name, now);
        return "JClaw alert: " + BreakerAlarms.describe(subject, transition);
    }

    private static @Nullable String closed(String name, String subject, CircuitBreaker.Transition transition) {
        var outage = OUTAGES.remove(name);
        if (outage == null || !outage.announced || transition.reason() == CircuitBreaker.Reason.MANUAL_RESET) {
            return null;
        }
        return "JClaw: " + BreakerAlarms.describe(subject, transition);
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
        var reason = failure.strip().replaceAll("\\s+", " ");
        if (reason.endsWith(".")) reason = reason.substring(0, reason.length() - 1);
        return "JClaw alert: %s stopped working: %s. %s will fail until it is fixed.".formatted(dependency,
                shorten(reason), feature.isEmpty() ? feature : Character.toUpperCase(feature.charAt(0)) + feature.substring(1));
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
                .formatted(taskName, agentLabel(agentName), reason, shorten(error), NEXT_RUN.format(next));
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
                        next != null ? NEXT_RUN.format(next) : "its next scheduled time");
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
            result = DeliveryDispatcher.DispatchResult.failedDelivery(String.valueOf(e.getMessage()));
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

    private static @Nullable String destination() {
        var spec = ConfigService.get(KEY);
        return spec == null || spec.isBlank() ? null : spec.trim();
    }
}
