package services;

import mcp.McpConnectionManager;
import models.Conversation;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import play.Play;
import utils.AppClock;
import utils.HandoffShell;
import utils.JvmShutdown;
import utils.OwnFolders;
import utils.RestartNarrator;
import utils.RetryScheduler;
import utils.TestJvm;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Reboots this JClaw instance at the request of the operator (the Settings → Restart button) or of the
 * main agent ({@code POST /api/system/restart} through {@code jclaw_api}, JF-350).
 *
 * <p>A JVM cannot restart itself: once {@code System.exit} runs there is no
 * code left to bring it back. So the restart is a <em>handoff</em> — we spawn a
 * helper that outlives this process, and the helper stops us and starts our
 * replacement.
 *
 * <p>The helper is {@code jclaw.sh restart} rather than a hand-rolled
 * stop/start, because that script already encodes the sequencing this has to
 * get right: {@code play stop} deletes {@code server.pid} immediately but the
 * JVM keeps running shutdown hooks for up to 30s, so the only sound liveness
 * probe is {@code kill -0}; a wedged shutdown needs SIGKILL escalation; a stale
 * H2 lock has to be reaped before the next boot; and {@code do_start_prod}
 * refuses to bind while the old port is held. Reimplementing that here would
 * duplicate an invariant that is already tested and already drifts hard when
 * duplicated.
 */
public final class RestartService {

    private static final String CATEGORY = "restart";

    /**
     * Seconds the helper waits before signaling this JVM. Exists so the HTTP
     * 202 reaches the browser first — without it the SIGTERM races the response
     * write and the operator sees a connection reset instead of an ack. Two
     * seconds is ~1000× the loopback write it is covering; the cost is paid
     * once per restart and buys an unambiguous UI transition.
     */
    static final int RESPONSE_FLUSH_DELAY_SECONDS = 2;

    /** Relative path of the helper log, under the application root. */
    static final String RESTART_LOG = "logs/restart.log";

    /**
     * Test seam: when non-null, {@link #requestRestart(String, Long, Set)} and {@link #requestMaintenance} hand the
     * plan here instead of spawning it. Lets tests assert the composed command without rebooting the test
     * JVM.
     */
    public static @Nullable Consumer<Plan> spawnerForTest;

    static final String TEST_MODE_REFUSAL = "Refusing to spawn the restart helper in test mode without spawnerForTest";
    /** Names no chat: a chat's name can be its sender's own words, and this is saved as the agent's. */
    static final String NOT_RESTARTED = "JClaw was not restarted: another chat was still writing a reply, which the "
            + "restart would have cut off. Ask again and I will say which one.";
    static final String HAND_OFF_UNDER_WAY = "A restart is already under way: JClaw is about to stop.";

    /**
     * How long one hand-off refuses the next. Two helpers would race each other's stop and start, and
     * {@code jclaw.sh} holds no lock; past the hold, a helper that died before stopping this JVM no longer
     * blocks the next restart.
     */
    static final Duration HAND_OFF_HOLD = Duration.ofMinutes(2);

    /**
     * How long an agent's restart waits for the turn that asked for it to end, so that turn's closing reply and its
     * usage are saved before JClaw stops (JF-1188). A turn still running then is cut off by the stop. Another chat still
     * replying, which nobody confirmed, gets the same time to finish, and then the restart is dropped instead (JF-1751).
     */
    static final Duration TURN_WAIT = Duration.ofSeconds(60);

    /** How often a waiting restart looks again: the hand-off starts within this of the asking turn's end. */
    private static final long TURN_POLL_MS = 200;

    private static final ScopedValue<Duration> TURN_WAIT_OVERRIDE = ScopedValue.newInstance();

    private static final ScopedValue<BooleanSupplier> STOP_PROBE_OVERRIDE = ScopedValue.newInstance();

    private static @Nullable Instant handedOffAt;

    /** The agent's restart waiting for its turn to end, or null; it holds the hand-off meanwhile. */
    private static @Nullable TurnWait waiting;

    /**
     * @param confirmed the other chats the restart may cut off
     * @param deadline the {@link System#nanoTime} past which the restart stops waiting
     * @param stopping whether JClaw is stopping, taken from the requesting thread: the checks run on the scheduler's
     *                 thread, which a test's binding never reaches
     */
    private record TurnWait(Plan plan, String warning, @Nullable String agent, Long conversationId, long turn,
                            Set<Long> confirmed, long deadline, BooleanSupplier stopping) {

        boolean turnRuns() {
            return Objects.equals(runningTurn(conversationId), turn);
        }

        boolean ranOut() {
            return System.nanoTime() - deadline >= 0;
        }
    }

    /**
     * A restart that has been resolved but not yet launched.
     *
     * @param command         argv handed to {@link ProcessBuilder}
     * @param mode            {@code "DEV"} or {@code "PROD"}
     * @param backendOnly     true when the Nuxt dev server is being spared
     * @param mayRebuild      true when the restart <em>may</em> recompile
     *                        sources and rebuild the SPA. Deliberately coarse:
     *                        it answers "is this a source tree?", not "is
     *                        anything stale?" — jclaw.sh gates both steps on
     *                        staleness, so an unchanged checkout restarts about
     *                        as fast as a packaged install. Its real job is
     *                        sizing the UI's reconnect budget, where erring
     *                        long costs nothing; the copy beside it is worded
     *                        conditionally to match.
     */
    public record Plan(List<String> command, String mode, boolean backendOnly, boolean mayRebuild) {

        /**
         * What the restart's caller is told, so an agent reports a request, not a finished restart. {@code jclaw.sh}'s
         * dev-mode restart records no phases, so progress answers {@code none} after it. An agent is also told that no
         * turn of its own runs once JClaw is back: told only that progress "also reports", it promised to check next
         * turn, a check nothing ever ran (JF-1496).
         *
         * @param afterTurn true for an agent's restart, which waits for the turn that asked to end
         */
        public String restartNote(boolean afterTurn) {
            var stop = afterTurn
                    ? "JClaw stops when the turn that asked for the restart ends, or " + TURN_WAIT.toSeconds()
                      + " s from now if it is still running, so that turn's closing reply is saved. Another chat "
                      + "that starts a reply before then has until those " + TURN_WAIT.toSeconds() + " s are over to "
                      + "finish it, or JClaw is not restarted and the conversation that asked gets a notice saying so"
                    : "JClaw stops within a few seconds, and the turn that asked for the restart ends with it";
            var back = stop + ". Once JClaw is back, the conversation that asked gets a notice that begins \""
                    + InboundRecoverySweep.RESTART_BACK_NOTE + "\" and says when JClaw went down and came back";
            var dev = "DEV".equals(mode);
            if (!afterTurn) {
                return dev
                        ? back + ". A dev-mode restart records no progress."
                        : back + " and how the restart went, which GET /api/system/restart/progress also reports.";
            }
            var noCheck = ". No turn of yours runs then, so never say you will check on the restart or report back: "
                    + "say the user can ask you how it went";
            return dev
                    ? back + noCheck + ". A dev-mode restart records no progress."
                    : back + " and how the restart went" + noCheck + ", which GET /api/system/restart/progress then "
                      + "reports.";
        }
    }

    private RestartService() {}

    /**
     * A chat whose reply a restart would cut off (JF-1751).
     *
     * @param name         the conversation's title, or null when it has none
     * @param channel      the conversation's channel ({@code web}, {@code slack}, …)
     * @param runningSince when the running turn took the chat (ISO-8601), or null while a notice holds it
     */
    public record LiveChat(long id, @Nullable String name, String channel, @Nullable String runningSince) {}

    /**
     * The chats still writing a reply, ordered by id: those the Conversations page marks Running for a turn or a
     * notice ({@link ConversationQueue#busyIds}) that {@link ConversationService#TOP_LEVEL} admits. A subagent's child
     * is left out, since the preflight's subagent count already covers it. Must run inside a JPA transaction.
     *
     * @param requesting the conversation asking for the restart, left out; null for none
     */
    public static List<LiveChat> liveChats(@Nullable Long requesting) {
        var ids = new HashSet<>(ConversationQueue.busyIds());
        if (requesting != null) ids.remove(requesting);
        if (ids.isEmpty()) return List.of();
        List<Conversation> chats = Conversation.find("FROM Conversation c WHERE c.id IN (?1) AND "
                + ConversationService.TOP_LEVEL + " ORDER BY c.id", ids).fetch();
        return chats.stream().map(RestartService::liveChat).toList();
    }

    /** The asking conversation as a {@link LiveChat} row, or null when there is none or its row is gone. */
    public static @Nullable LiveChat requestingChat(@Nullable Long id) {
        if (id == null) return null;
        Conversation conversation = Conversation.findById(id);
        return conversation == null ? null : liveChat(conversation);
    }

    private static LiveChat liveChat(Conversation c) {
        var since = ConversationQueue.runningSince(c.id);
        return new LiveChat(c.id, c.preview == null || c.preview.isBlank() ? null : c.preview, c.channelType,
                since == null ? null : since.toString());
    }

    /** The {@code jclaw.sh} that manages this installation. */
    public static File script() {
        return new File(Play.applicationPath, "jclaw.sh");
    }

    /**
     * Why this instance cannot restart itself, or null when it can. Single
     * source for both the preflight's {@code available} flag and
     * {@link #requestRestart(String, Long, Set)}'s pre-spawn guard, so the UI never offers a
     * button that the POST would refuse.
     */
    public static @Nullable String unavailableReason() {
        var script = script();
        if (!script.isFile()) {
            return "jclaw.sh not found at " + script.getAbsolutePath()
                    + " — this installation is not managed by jclaw.sh.";
        }
        if (!script.canExecute()) {
            return script.getAbsolutePath() + " is not executable.";
        }
        if (HandoffShell.locate() == null) {
            return "No shell was found to run jclaw.sh — " + HandoffShell.MISSING_SHELL_HINT;
        }
        return OwnFolders.changedLink();
    }

    /**
     * True when this tree carries sources, so a prod restart pays the
     * precompile + SPA-build passes. Mirrors {@code do_start_prod}'s own
     * {@code [[ -d app ]]} branch — a dist install has neither and boots
     * straight from {@code precompiled/}.
     */
    static boolean isDeveloperClone() {
        return new File(Play.applicationPath, "app").isDirectory();
    }

    /**
     * Resolve what a restart would run, without running it. Pure apart from
     * reading {@link Play} state and the filesystem, so the controller can use
     * it for its preflight response and tests can assert the argv.
     */
    public static Plan plan() {
        return planFor(script().getAbsolutePath(), Play.mode == Play.Mode.DEV, isDeveloperClone(), backendPort());
    }

    /**
     * The port this instance listens on, which every hand-off names: {@code jclaw.sh} starts the replacement on
     * 9000 unless told otherwise (JF-518). The launcher's {@code --http.port} reaches {@code http.port} through
     * {@code Play.extractHttpPort}.
     */
    public static int backendPort() {
        return Integer.parseInt(Play.configuration.getProperty("http.port", "9000").trim());
    }

    /**
     * The plan-composition rules, with every environment read passed in — so
     * both mode branches are assertable without a live Play in that mode.
     */
    public static Plan planFor(String scriptPath, boolean dev, boolean developerClone, int backendPort) {
        return planFor(scriptPath, dev, developerClone, backendPort, "restart", List.of());
    }

    /**
     * The same composition for any subcommand that stops and starts the instance —
     * {@code restore} and {@code repair} (JCLAW-1165) as well as {@code restart}.
     */
    public static Plan planFor(String scriptPath, boolean dev, boolean developerClone, int backendPort,
                               String subcommand, List<String> extraArgs) {
        var args = new ArrayList<String>();
        args.add(scriptPath);
        args.add("--backend-port");
        args.add(Integer.toString(backendPort));
        if (dev) {
            // Dev runs two processes; only the Play backend is ours to bounce.
            // Restarting Nuxt would tear down the dev server that served the
            // page making this request, so the browser could never observe the
            // result. Prod has no second process — one JVM serves the SPA too.
            args.add("--dev");
            args.add(subcommand);
            args.addAll(extraArgs);
            args.add("--backend-only");
        } else {
            args.add(subcommand);
            args.addAll(extraArgs);
        }

        return new Plan(List.copyOf(args), dev ? "DEV" : "PROD", dev,
                !dev && developerClone);
    }

    /**
     * Launch the restart. The operator's spawns the helper before returning — this JVM keeps serving until the
     * helper's {@code play stop} arrives a couple of seconds later. An agent's, while the turn that asked still runs
     * in {@code askingConversationId}, returns at once and spawns it when that turn ends, or after
     * {@link #TURN_WAIT}; it holds the hand-off meanwhile, so a second restart is refused. A JClaw stop that begins during
     * that wait drops the restart, so JClaw stays stopped. That turn's end holds its conversation, so what waits there
     * stays in line for the next boot. Another chat that starts replying during the wait, after the
     * caller looked at {@link #liveChats}, is waited for as long, then drops the restart and has the asker told.
     *
     * @param agent the agent whose turn asked, by name, or null for the operator; the WARN line the old JVM writes
     *              last names who asked
     * @param askingConversationId the conversation whose turn asked, told once JClaw is back; null for the operator
     * @param confirmed the other chats the restart may cut off, by conversation id; an agent's restart alone reads it,
     *                  since only that one waits
     * @return the plan that was launched, or that will be once the asking turn ends
     * @throws IllegalStateException if {@code jclaw.sh} is missing or not
     *         executable, checked <em>before</em> anything is spawned so a
     *         broken install fails loudly with the app still up; if another
     *         hand-off is under way; or in test mode without {@link #spawnerForTest}
     * @throws IOException if the helper process cannot be started
     */
    public static Plan requestRestart(@Nullable String agent, @Nullable Long askingConversationId, Set<Long> confirmed)
            throws IOException {
        var unavailable = unavailableReason();
        if (unavailable != null) {
            throw new IllegalStateException("Cannot restart: " + unavailable);
        }

        var requestedBy = agent == null ? "the operator" : "agent " + agent;
        // WARN, not INFO: this is the last line the old JVM writes before it is
        // taken down, and it is the anchor an operator looks for when working
        // out why the instance went away.
        var warning = "Restarting at the request of " + requestedBy + " — handing off to jclaw.sh";
        var plan = plan();
        if (askingConversationId == null || runningTurn(askingConversationId) == null) {
            return handOff(plan, warning, SystemEvents.Kind.RESTART, agent, askingConversationId, null);
        }
        if (spawnerForTest == null && Play.runningInTestMode()) throw new IllegalStateException(TEST_MODE_REFUSAL);
        claimHandOff();
        var turn = ConversationQueue.holdAtTurnEnd(askingConversationId);
        if (turn == null) {
            // The turn ended since it was read: hand off now, under the hold just claimed.
            launch(plan, warning, SystemEvents.Kind.RESTART, agent, askingConversationId, null);
            return plan;
        }
        var wait = new TurnWait(plan, warning, agent, askingConversationId, turn, Set.copyOf(confirmed),
                System.nanoTime() + TURN_WAIT_OVERRIDE.orElse(TURN_WAIT).toNanos(),
                STOP_PROBE_OVERRIDE.orElse(JvmShutdown::inProgress));
        startWaiting(wait);
        EventLogger.info(CATEGORY, "A restart asked for by " + requestedBy + " starts once the turn that asked for "
                + "it ends, or in " + TURN_WAIT_OVERRIDE.orElse(TURN_WAIT).toSeconds() + " s");
        scheduleCheck(wait);
        return plan;
    }

    /**
     * Test seam: an agent's restart asked inside {@code body} on this thread waits at most {@code wait} for its turn
     * to end, in place of {@link #TURN_WAIT}. {@code CapabilityRulesTest} fails the build if anything in {@code app/}
     * calls it.
     */
    public static <R, X extends Throwable> R callWithTurnWaitForTest(Duration wait, ScopedValue.CallableOp<R, X> body)
            throws X {
        if (wait.isZero() || wait.isNegative()) throw new IllegalArgumentException("wait must be positive: " + wait);
        return ScopedValue.where(TURN_WAIT_OVERRIDE, wait).call(body);
    }

    /**
     * Test seam: an agent's restart asked inside {@code body} on this thread asks {@code stopping}, in place of
     * {@link JvmShutdown#inProgress}, whether JClaw is stopping each time it looks at its turn, so a test can begin a
     * stop while the restart waits. {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <R, X extends Throwable> R callWithStopProbeForTest(BooleanSupplier stopping,
                                                                      ScopedValue.CallableOp<R, X> body) throws X {
        return ScopedValue.where(STOP_PROBE_OVERRIDE, Objects.requireNonNull(stopping, "stopping")).call(body);
    }

    /**
     * The id of the turn running in {@code conversationId}, or null when none is. The marked turn's end, which comes
     * only once its reply is saved, leaves the conversation held by no turn ({@link ConversationQueue#holdAtTurnEnd}).
     */
    private static @Nullable Long runningTurn(Long conversationId) {
        return ConversationQueue.ownerTurn(conversationId, ConversationQueue.currentGeneration(conversationId));
    }

    // The scheduler's one platform thread times each look, so the wait parks no virtual thread (JDK-8373224).
    private static void scheduleCheck(TurnWait wait) {
        RetryScheduler.schedule(() -> {
            checkTurn(wait);
            return null;
        }, TURN_POLL_MS);
    }

    private static void checkTurn(TurnWait wait) {
        if (droppedByAStop(wait)) return;
        if (wait.turnRuns() && !wait.ranOut()) {
            if (isWaiting(wait)) scheduleCheck(wait);
            return;
        }
        // Off the scheduler's thread: this reads the database, writes the event file and starts a process.
        Thread.ofVirtual().inheritInheritableThreadLocals(false).name("restart-after-turn")
                .start(() -> launchUnlessAChatReplies(wait));
    }

    /** Drops the restart once JClaw is stopping: that ends the asking turn too, and a helper would start JClaw again against it. */
    private static boolean droppedByAStop(TurnWait wait) {
        if (!wait.stopping().getAsBoolean()) return false;
        if (stopWaiting(wait)) {
            EventLogger.info(CATEGORY, "JClaw is stopping, so the restart that waited for its turn is dropped");
        }
        return true;
    }

    private static void launchUnlessAChatReplies(TurnWait wait) {
        try {
            boolean blocked = Tx.run(() -> liveChats(wait.conversationId())).stream()
                    .anyMatch(chat -> !wait.confirmed().contains(chat.id()));
            if (blocked && !wait.ranOut()) {
                if (isWaiting(wait)) scheduleCheck(wait);
                return;
            }
            // Asked again, since the read took time in which a stop can begin.
            if (droppedByAStop(wait) || !stopWaiting(wait)) return;
            if (blocked) {
                releaseHandOff();
                EventLogger.warn(CATEGORY, "The restart asked for by agent " + wait.agent() + " is dropped: a chat nobody "
                        + "confirmed was still writing a reply when its wait ran out");
                tellNotRestarted(wait);
            } else {
                launch(wait.plan(), wait.warning(), SystemEvents.Kind.RESTART, wait.agent(), wait.conversationId(),
                        null);
            }
        } catch (IOException | RuntimeException e) {
            // A launch that failed released the hand-off already; a failed read of the chats did not.
            if (stopWaiting(wait)) releaseHandOff();
            ConversationQueue.releaseTurnEndHold(wait.conversationId());
            EventLogger.error(CATEGORY, "The restart could not start after the turn that asked for it ended, so "
                    + "JClaw stays up", e.toString());
        }
    }

    /**
     * Says {@link #NOT_RESTARTED} in the conversation that asked, then lets it go, so what waits there runs after the
     * notice. Not before its turn ends: a row saved while it runs would land among that turn's own.
     */
    private static void tellNotRestarted(TurnWait wait) {
        if (wait.turnRuns()) {
            RetryScheduler.schedule(() -> {
                Thread.ofVirtual().inheritInheritableThreadLocals(false).name("restart-dropped-notice")
                        .start(() -> tellNotRestarted(wait));
                return null;
            }, TURN_POLL_MS);
            return;
        }
        try {
            var reply = Tx.run(() -> {
                Conversation asking = Conversation.findById(wait.conversationId());
                if (asking == null) return null;
                ConversationService.appendAssistantMessage(asking, NOT_RESTARTED, null);
                ConversationTurnStream.rowsSaved(wait.conversationId());
                return ConversationQueue.replyTarget(asking.agent, asking.channelType, asking.peerId);
            });
            if (reply != null) reply.accept(NOT_RESTARTED);
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Conversation %d was not told that the restart it asked for is dropped"
                    .formatted(wait.conversationId()), e.toString());
        } finally {
            ConversationQueue.releaseTurnEndHold(wait.conversationId());
        }
    }

    /**
     * Hand off a database subcommand that must run with this JVM down — the same guards,
     * the same helper, the same log as a restart. The caller has already logged why. Only
     * the operator asks for one: the database routes are theirs alone.
     */
    public static Plan requestMaintenance(String subcommand, List<String> extraArgs) throws IOException {
        var unavailable = unavailableReason();
        if (unavailable != null) {
            throw new IllegalStateException("Cannot run " + subcommand + ": " + unavailable);
        }
        var plan = planFor(script().getAbsolutePath(), Play.mode == Play.Mode.DEV, isDeveloperClone(), backendPort(),
                subcommand, extraArgs);
        var kind = SystemEvents.Kind.forSubcommand(subcommand);
        var detail = kind == SystemEvents.Kind.RESTORE && !extraArgs.isEmpty() ? extraArgs.getFirst() : null;
        return handOff(plan, "Handing off to jclaw.sh " + subcommand, kind, null, null, detail);
    }

    /**
     * @param kind the event the next boot reports, or null for a subcommand that has none
     */
    private static Plan handOff(Plan plan, String warning, SystemEvents.@Nullable Kind kind, @Nullable String agent,
                                @Nullable Long askingConversationId, @Nullable String detail) throws IOException {
        claimHandOff();
        launch(plan, warning, kind, agent, askingConversationId, detail);
        return plan;
    }

    /** Records the event and spawns the helper under a claimed hold; a failure releases the hold and the event. */
    private static void launch(Plan plan, String warning, SystemEvents.@Nullable Kind kind, @Nullable String agent,
                               @Nullable Long askingConversationId, @Nullable String detail) throws IOException {
        SystemEvents.@Nullable SystemEvent event = null;
        try {
            var spawner = spawnerForTest;
            if (spawner == null && Play.runningInTestMode()) {
                // A test that forgot the stub would launch the real helper against this checkout.
                throw new IllegalStateException(TEST_MODE_REFUSAL);
            }
            // Asked again, since the turn that asked may have run commands before it ended.
            var changed = OwnFolders.changedLink();
            if (changed != null) throw new IllegalStateException(changed);
            // Before the helper is spawned, since nothing of this JVM runs after.
            if (kind != null) event = SystemEvents.record(kind, agent, askingConversationId, detail);
            EventLogger.warn(CATEGORY, warning, String.join(" ", plan.command()));
            if (spawner != null) {
                spawner.accept(plan);
            } else {
                spawn(plan);
            }
        } catch (RuntimeException | IOException e) {
            releaseHandOff();
            if (event != null) SystemEvents.forget(event.id());
            throw e;
        }
    }

    private static synchronized void claimHandOff() {
        var now = AppClock.now();
        if (handedOffAt != null && now.isBefore(handedOffAt.plus(HAND_OFF_HOLD))) {
            throw new IllegalStateException(HAND_OFF_UNDER_WAY);
        }
        handedOffAt = now;
    }

    private static synchronized void startWaiting(TurnWait wait) {
        waiting = wait;
    }

    private static synchronized boolean isWaiting(TurnWait wait) {
        return waiting == wait;
    }

    /** Ends {@code wait}'s wait, false once a release already ended it; the hold then runs from its hand-off. */
    private static synchronized boolean stopWaiting(TurnWait wait) {
        if (waiting != wait) return false;
        waiting = null;
        handedOffAt = AppClock.now();
        return true;
    }

    private static synchronized void releaseHandOff() {
        handedOffAt = null;
        waiting = null;
    }

    /**
     * Under {@code logs/}, or {@code logs/restart-test/<test JVM>/} for a test JVM, which shares the checkout: the
     * files jclaw.sh writes about a hand-off, and the {@link SystemEvents} that outlive it.
     */
    public static Path restartFile(String name) {
        var root = Play.applicationPath.toPath();
        return Play.runningInTestMode()
                ? root.resolve("logs/restart-test").resolve(TestJvm.number()).resolve(name)
                : root.resolve("logs").resolve(name);
    }

    /**
     * Ends the hold a stubbed hand-off left, so the next test's restart is not refused as under way, and drops a
     * restart still waiting for its turn, so it never hands off into a later test, and lets its conversation go.
     */
    public static void resetHandOffForTest() {
        @Nullable TurnWait dropped;
        synchronized (RestartService.class) {
            dropped = waiting;
        }
        releaseHandOff();
        if (dropped != null) ConversationQueue.releaseTurnEndHold(dropped.conversationId());
    }

    /**
     * Spawn the helper so it survives this JVM's death.
     *
     * <p>{@code sh -c 'sleep N; exec …'} is the whole trick. The helper is a
     * child of this JVM, but POSIX reparents orphans to init rather than
     * killing them, and Java does not destroy children on exit — so once we
     * die it simply keeps running under PID 1. {@code exec} then replaces the
     * shell with {@code jclaw.sh}, leaving no idle shell behind.
     *
     * <p>Deliberately not {@code setsid}: it is absent on macOS, and it buys
     * nothing here. Both start paths already daemonize the JVM away from any
     * controlling terminal, so there is no SIGHUP to shield against; and
     * {@code play stop} signals {@code server.pid} specifically, never the
     * process group, so the helper is not in the blast radius of its own stop.
     */
    private static void spawn(Plan plan) throws IOException {
        var log = new File(Play.applicationPath, RESTART_LOG);
        //noinspection ResultOfMethodCallIgnored
        log.getParentFile().mkdirs();

        new ProcessBuilder(HandoffShell.detached(plan.command(), RESPONSE_FLUSH_DELAY_SECONDS))
                .directory(Play.applicationPath)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                .redirectErrorStream(true)
                .start();
    }

    /** Where {@code jclaw.sh restart} records its phases, under the application root. */
    static final String STATUS_FILE = "logs/restart-status.json";

    /** {@link #STATUS_FILE}; each test JVM, which shares the checkout, reads its own. */
    public static Path statusFile() {
        return restartFile("restart-status.json");
    }

    private static final RestartNarrator.Progress NO_RESTART = new RestartNarrator.Progress("none", "", List.of(), 0);

    /**
     * The restart in progress, or the one that brought this JVM up: what the narrator served before it, read from
     * the same file. A restart that ended before this JVM started is an earlier one, and reads as {@code none}.
     */
    public static RestartNarrator.Progress progress() {
        var read = RestartNarrator.readProgress(statusFile(), AppClock.now().getEpochSecond());
        if (read.isEmpty()) return NO_RESTART;
        var progress = read.orElseThrow();
        if (!"running".equals(progress.state()) && progress.finishedAt() < Play.startedAt / 1000) return NO_RESTART;
        return progress;
    }

    /** True while a {@code jclaw.sh restart} that began after this JVM started is under way, so the stop now running is that restart's. */
    public static boolean restartInProgress() {
        return RestartNarrator.runningSince(statusFile(), Play.startedAt / 1000);
    }

    /**
     * What a fresh JVM is still bringing up when it first answers.
     *
     * @param channels      the channel types running, as the dashboard counts them
     * @param mcpConnected  MCP servers whose handshake has completed
     * @param mcpConfigured MCP servers enabled
     * @param settled       true once every server's first connect since boot has resolved, connected or not
     */
    public record Services(Set<String> channels, int mcpConnected, int mcpConfigured, boolean settled) {}

    public static Services services() {
        int configured = Tx.run(() -> (int) McpServer.count("enabled = true"));
        int connected = McpConnectionManager.connectedCount();
        return new Services(ChannelStatusService.activeChannelTypes(), connected, configured,
                servicesSettled(connected, configured, McpConnectionManager.startupConnectsSettled()));
    }

    /** Settled once every enabled server is connected, or every first connect since boot has resolved. */
    public static boolean servicesSettled(int connected, int configured, boolean firstConnectsSettled) {
        return connected >= configured || firstConnectsSettled;
    }

    /** While this file exists, jclaw.sh starts the JVM without the JDK's AOT cache. */
    static final String AOT_OFF_FILE = "aot-cache.off";

    /** The line jclaw.sh writes about how the last start used the AOT cache. */
    static final String AOT_STATUS_FILE = "aot-cache.status";

    private static final int AOT_STATUS_MAX_CHARS = 300;

    /**
     * The AOT cache switch and what the last start did with the cache.
     *
     * @param enabled      whether the next production start uses the cache
     * @param lastStatus   jclaw.sh's line about the last start, or null before any start wrote one
     * @param lastStatusAt when that line was written, or null with it
     */
    public record AotCacheState(boolean enabled, @Nullable String lastStatus, @Nullable Instant lastStatusAt) {}

    /**
     * Where jclaw.sh keeps the switch and the status line: {@code data/}, beside the database. A test
     * JVM shares this checkout's {@code data/}, so in test mode each has a directory of its own.
     */
    public static Path aotDir() {
        var data = Play.applicationPath.toPath().resolve("data");
        return Play.runningInTestMode() ? data.resolve("aot-test").resolve(TestJvm.number()) : data;
    }

    public static AotCacheState aotCacheState() {
        var dir = aotDir();
        boolean enabled = !Files.exists(dir.resolve(AOT_OFF_FILE));
        var status = dir.resolve(AOT_STATUS_FILE);
        try {
            if (!Files.isRegularFile(status)) return new AotCacheState(enabled, null, null);
            var line = Files.readAllLines(status).stream().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse(null);
            if (line == null) return new AotCacheState(enabled, null, null);
            if (line.length() > AOT_STATUS_MAX_CHARS) line = line.substring(0, AOT_STATUS_MAX_CHARS);
            return new AotCacheState(enabled, line, Files.getLastModifiedTime(status).toInstant());
        } catch (IOException _) {
            return new AotCacheState(enabled, null, null);
        }
    }

    /** Takes effect at the next start or restart: jclaw.sh reads the switch before it launches the JVM. */
    public static void setAotCacheEnabled(boolean enabled) throws IOException {
        var dir = aotDir();
        var off = dir.resolve(AOT_OFF_FILE);
        if (enabled) {
            Files.deleteIfExists(off);
        } else {
            Files.createDirectories(dir);
            Files.writeString(off, "Settings > Maintenance > Restart switched the AOT cache off. "
                    + "jclaw.sh starts without it while this file exists.\n");
        }
        EventLogger.info(CATEGORY, "AOT cache switched " + (enabled ? "on" : "off") + " from the next start");
    }
}
