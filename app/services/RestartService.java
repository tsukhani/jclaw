package services;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.McpConnectionManager;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import play.Play;
import utils.AppClock;
import utils.HandoffShell;
import utils.RestartNarrator;
import utils.TestJvm;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
     * Test seam: when non-null, {@link #requestRestart(String, Long)} and {@link #requestMaintenance} hand the
     * plan here instead of spawning it. Lets tests assert the composed command without rebooting the test
     * JVM.
     */
    public static @Nullable Consumer<Plan> spawnerForTest;

    static final String TEST_MODE_REFUSAL = "Refusing to spawn the restart helper in test mode without spawnerForTest";
    static final String HAND_OFF_UNDER_WAY = "A restart is already under way: JClaw is about to stop.";

    /**
     * How long one hand-off refuses the next. Two helpers would race each other's stop and start, and
     * {@code jclaw.sh} holds no lock; past the hold, a helper that died before stopping this JVM no longer
     * blocks the next restart.
     */
    static final Duration HAND_OFF_HOLD = Duration.ofMinutes(2);

    private static @Nullable Instant handedOffAt;

    /**
     * A restart that has been resolved but not yet launched.
     *
     * @param command         argv handed to {@link ProcessBuilder}
     * @param mode            {@code "DEV"} or {@code "PROD"}
     * @param backendOnly     true when the Nuxt dev server is being spared
     * @param rebuildExpected true when the restart <em>may</em> recompile
     *                        sources and rebuild the SPA. Deliberately coarse:
     *                        it answers "is this a source tree?", not "is
     *                        anything stale?" — jclaw.sh gates both steps on
     *                        staleness, so an unchanged checkout restarts about
     *                        as fast as a packaged install. Its real job is
     *                        sizing the UI's reconnect budget, where erring
     *                        long costs nothing; the copy beside it is worded
     *                        conditionally to match.
     */
    public record Plan(List<String> command, String mode, boolean backendOnly, boolean rebuildExpected) {

        /**
         * What the restart's caller is told, so an agent reports a request, not a finished restart: its own
         * turn ends with this JVM. {@code jclaw.sh}'s dev-mode restart records no phases, so progress answers
         * {@code none} after it.
         */
        public String restartNote() {
            var back = "JClaw stops within a few seconds, and the turn that asked for the restart ends with it. Once "
                    + "JClaw is back, the conversation that asked gets \"" + InboundRecoverySweep.RESTART_BACK_NOTE + "\"";
            return "DEV".equals(mode)
                    ? back + " A dev-mode restart records no progress."
                    : back + ", and GET /api/system/restart/progress reports how the restart went.";
        }
    }

    private RestartService() {}

    /** The {@code jclaw.sh} that manages this installation. */
    public static File script() {
        return new File(Play.applicationPath, "jclaw.sh");
    }

    /**
     * Why this instance cannot restart itself, or null when it can. Single
     * source for both the preflight's {@code available} flag and
     * {@link #requestRestart(String, Long)}'s pre-spawn guard, so the UI never offers a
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
        return null;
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
     * Launch the restart. Returns as soon as the helper is spawned — this JVM
     * keeps serving until the helper's {@code play stop} arrives a couple of
     * seconds later.
     *
     * @param requestedBy who asked, named in the WARN line the old JVM writes last
     * @param askingConversationId the conversation whose turn asked, told once JClaw is back; null for the operator
     * @return the plan that was launched
     * @throws IllegalStateException if {@code jclaw.sh} is missing or not
     *         executable, checked <em>before</em> anything is spawned so a
     *         broken install fails loudly with the app still up; if another
     *         hand-off is under way; or in test mode without {@link #spawnerForTest}
     * @throws IOException if the helper process cannot be started
     */
    public static Plan requestRestart(String requestedBy, @Nullable Long askingConversationId) throws IOException {
        var unavailable = unavailableReason();
        if (unavailable != null) {
            throw new IllegalStateException("Cannot restart: " + unavailable);
        }

        // WARN, not INFO: this is the last line the old JVM writes before it is
        // taken down, and it is the anchor an operator looks for when working
        // out why the instance went away.
        return handOff(plan(), "Restarting at the request of " + requestedBy + " — handing off to jclaw.sh",
                askingConversationId);
    }

    /**
     * Hand off a database subcommand that must run with this JVM down — the same guards,
     * the same helper, the same log as a restart. The caller has already logged why.
     */
    public static Plan requestMaintenance(String subcommand, List<String> extraArgs) throws IOException {
        var unavailable = unavailableReason();
        if (unavailable != null) {
            throw new IllegalStateException("Cannot run " + subcommand + ": " + unavailable);
        }
        var plan = planFor(script().getAbsolutePath(), Play.mode == Play.Mode.DEV, isDeveloperClone(), backendPort(),
                subcommand, extraArgs);
        return handOff(plan, "Handing off to jclaw.sh " + subcommand, null);
    }

    private static Plan handOff(Plan plan, String warning, @Nullable Long askingConversationId) throws IOException {
        claimHandOff();
        try {
            var spawner = spawnerForTest;
            if (spawner == null && Play.runningInTestMode()) {
                // A test that forgot the stub would launch the real helper against this checkout.
                throw new IllegalStateException(TEST_MODE_REFUSAL);
            }
            recordRequest(askingConversationId);
            EventLogger.warn(CATEGORY, warning, String.join(" ", plan.command()));
            if (spawner != null) {
                spawner.accept(plan);
            } else {
                spawn(plan);
            }
            return plan;
        } catch (RuntimeException | IOException e) {
            releaseHandOff();
            if (askingConversationId != null) clearRequest();
            throw e;
        }
    }

    /**
     * Written before the helper is spawned, since nothing of this JVM runs after. A hand-off no conversation asked
     * for clears it, as {@code UpgradeService}'s does; past that, only the sweep's window guards against a stale one.
     * Best effort: a restart is never refused for the notice's sake.
     */
    private static void recordRequest(@Nullable Long askingConversationId) {
        if (askingConversationId == null) {
            clearRequest();
            return;
        }
        var json = new JsonObject();
        json.addProperty("conversationId", askingConversationId);
        json.addProperty("requestedAt", AppClock.now().toEpochMilli());
        var file = requestFile();
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, json.toString());
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "The record of who asked for the restart could not be written, so nobody will "
                    + "be told JClaw is back", e.toString());
        }
    }

    /** Removes an earlier asker's record, so the next boot does not tell it about a restart it did not ask for. */
    public static void clearRequest() {
        try {
            Files.deleteIfExists(requestFile());
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "An earlier record of who asked for a restart could not be cleared", e.toString());
        }
    }

    private static synchronized void claimHandOff() {
        var now = AppClock.now();
        if (handedOffAt != null && now.isBefore(handedOffAt.plus(HAND_OFF_HOLD))) {
            throw new IllegalStateException(HAND_OFF_UNDER_WAY);
        }
        handedOffAt = now;
    }

    private static synchronized void releaseHandOff() {
        handedOffAt = null;
    }

    /** The conversation whose turn asked for the restart, and when: what the next boot tells "JClaw is back". */
    public record RestartRequest(long conversationId, Instant requestedAt) {}

    static final String REQUEST_FILE = "logs/restart-request.json";

    /** {@link #REQUEST_FILE}; each test JVM, which shares the checkout, keeps its own. */
    public static Path requestFile() {
        return restartFile("restart-request.json");
    }

    /** Under {@code logs/}, or {@code logs/restart-test/<test JVM>/} for a test JVM, which shares the checkout. */
    private static Path restartFile(String name) {
        var root = Play.applicationPath.toPath();
        return Play.runningInTestMode()
                ? root.resolve("logs/restart-test").resolve(TestJvm.number()).resolve(name)
                : root.resolve("logs").resolve(name);
    }

    /**
     * The recorded asker of a restart from before {@code bootCutoff}, deleted as it is read so a second boot tells
     * nobody; null when there is none. A record from this JVM's own run, as a dev-mode reload re-running the boot
     * jobs finds, is left for the boot it belongs to.
     */
    public static @Nullable RestartRequest takeRequestBefore(Instant bootCutoff) {
        var file = requestFile();
        RestartRequest request;
        try {
            if (!Files.exists(file)) return null;
            var json = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            request = new RestartRequest(json.get("conversationId").getAsLong(),
                    Instant.ofEpochMilli(json.get("requestedAt").getAsLong()));
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(CATEGORY, "The record of who asked for the restart could not be read, so nobody is told "
                    + "JClaw is back", e.toString());
            clearRequest();
            return null;
        }
        if (!request.requestedAt().isBefore(bootCutoff)) return null;
        try {
            Files.delete(file);
        } catch (IOException e) {
            // Told once at most: a record that stays would tell the asker again at every boot.
            EventLogger.warn(CATEGORY, "The record of who asked for the restart could not be removed, so nobody is "
                    + "told JClaw is back", e.toString());
            return null;
        }
        return request;
    }

    /** Ends the hold a stubbed hand-off left, so the next test's restart is not refused as under way. */
    public static void resetHandOffForTest() {
        releaseHandOff();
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

    /** {@link #STATUS_FILE}; the autotest server, which shares the checkout, reads its own. */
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
        var progress = read.get();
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
