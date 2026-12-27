package services;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import play.Play;
import utils.JsonArgs;
import utils.TestJvm;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Tailscale Funnel integration (JCLAW-84): expose JClaw's local HTTP port to the
 * public internet over HTTPS so webhook-mode channels (e.g. the Slack Events API)
 * get a reachable Request URL without a manually-configured tunnel.
 *
 * <p>There is no Java SDK for Tailscale — its only embeddable library, {@code tsnet},
 * is Go-only, and the local API socket is explicitly unstable. So, like OpenClaw's
 * implementation, this shells out to the {@code tailscale} CLI via {@link ProcessBuilder}.
 * The CLI drives a locally-running {@code tailscaled}; {@code funnel --bg} hands the
 * config to that daemon (it persists across this JVM), so callers must explicitly
 * {@link #disable()} it on teardown.
 *
 * <p>Commands used:
 * <ul>
 *   <li>{@code tailscale status --json} — preflight (is the node connected?) and to
 *       derive the public URL from {@code .Self.DNSName}.</li>
 *   <li>{@code tailscale funnel --bg --yes <port>} — start funneling the local port
 *       (public listener defaults to 443; Funnel only allows 443/8443/10000).</li>
 *   <li>{@code tailscale funnel reset} — stop funneling.</li>
 * </ul>
 *
 * <p>The command runner is injectable ({@link Runner}) so the parsing and dispatch
 * logic is unit-testable without a real {@code tailscale} binary.
 */
public final class TailscaleFunnel {

    private TailscaleFunnel() {}

    private static final String CATEGORY = "tailscale";
    private static final String FUNNEL = "funnel";
    private static final String HTTPS_SCHEME = "https://";
    private static final String TAILSCALE_IPS = "TailscaleIPs";
    private static final Duration EXEC_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(5);
    /** {@code funnel --bg} can return before the node's funnel capability has synced
     *  (e.g. right after a Tailscale reconnect), so confirm-and-retry (JCLAW-337). */
    private static final int ENABLE_ATTEMPTS = 3;
    private static final long ENABLE_RETRY_MILLIS = 2000;
    /** macOS GUI-app install location, checked when {@code tailscale} isn't on PATH. */
    private static final String MAC_APP_BINARY = "/Applications/Tailscale.app/Contents/MacOS/Tailscale";

    /** Runs an external command and returns its result. Injectable for tests. */
    @FunctionalInterface
    public interface Runner {
        ExecResult run(List<String> command, Duration timeout);
    }

    public record ExecResult(int exitCode, String stdout, String stderr, boolean timedOut) {
        /** The exit code of a program the operating system could not start, which a timeout shares. */
        public static final int NOT_STARTED = -1;

        public boolean ok() { return exitCode == 0 && !timedOut; }

        /** The program never ran: it is missing or not executable. */
        public boolean notStarted() { return exitCode == NOT_STARTED && !timedOut; }
    }

    /** Snapshot for the admin UI / API. {@code installed} is false only when no {@code tailscale} program was found
     *  or the one found could not be started. */
    public record Status(boolean available, @Nullable String publicUrl, @Nullable String error, boolean installed) {
        public Status(boolean available, @Nullable String publicUrl, @Nullable String error) {
            this(available, publicUrl, error, true);
        }
    }

    public static final String NOT_INSTALLED = "Tailscale is not installed on this computer.";

    private static final Runner PROCESS_RUNNER = TailscaleFunnel::execProcess;
    private static volatile @Nullable Runner runnerForTest;
    /** The program a runner found, kept only for that runner, so a test runner never answers for production. */
    private record FoundBinary(Runner runner, String path) {}
    private static volatile @Nullable FoundBinary foundBinary;

    /** Short-TTL cache for the real-process {@link #status()} read path: the probe
     *  shells out to {@code tailscale status --json} (~400ms) and the channel pages
     *  read it on every load. Funnel state changes are rare and explicitly drop the
     *  cache ({@link #invalidateStatusCache()} on enable/disable), so the TTL only
     *  bounds staleness from out-of-band changes (daemon down, manual CLI). */
    private static final Duration STATUS_CACHE_TTL = Duration.ofSeconds(10);
    private static volatile @Nullable CachedStatus statusCache;
    private record CachedStatus(Status status, long atNanos) {}

    // ===================== public API (real process runner) =====================

    /** Probe whether Funnel can be used here, and the node's public base URL.
     *  Cached for {@link #STATUS_CACHE_TTL} so repeated reads (channel pages load
     *  this on mount) don't each pay the ~400ms {@code tailscale status} shell-out. */
    public static Status status() {
        var cached = statusCache;
        if (cached != null && System.nanoTime() - cached.atNanos() < STATUS_CACHE_TTL.toNanos()) {
            return cached.status();
        }
        var fresh = status(runner());
        statusCache = new CachedStatus(fresh, System.nanoTime());
        return fresh;
    }

    /** {@link #status()} probed now rather than served from the cache, which then holds the new result (JF-1053). */
    public static Status statusNow() {
        invalidateStatusCache();
        return status();
    }

    /** The node's public HTTPS base URL (e.g. {@code https://host.tailnet.ts.net}), or null. */
    public static @Nullable String publicBaseUrl() { return publicBaseUrl(runner()); }

    /** True once this JVM has started a funnel, or taken over one a restart left on. Teardown consults
     *  this instead of the config table so shutdown needs no database (JCLAW-1143), and it is also the
     *  question teardown actually has: an operator who toggles the config off while a funnel is live
     *  would otherwise leave it running with nothing to tear it down. */
    private static volatile boolean funnelStartedHere = false;

    /** Serializes every funnel change: the boot reconcile runs after the port opens (JF-16), so a
     *  toggle or a stop can land mid-enable and must not finish before it. */
    private static final ReentrantLock MUTATION = new ReentrantLock();
    /** Set once teardown begins, so an enable still queued behind the lock cannot reopen the funnel. */
    private static volatile boolean stopping = false;

    /** Start funneling {@code localPort} to the public internet (idempotent). */
    public static boolean enable(int localPort) {
        boolean ok = enable(localPort, runner());
        invalidateStatusCache();
        return ok;
    }

    /** Stop funneling (idempotent — safe even when nothing is configured). */
    public static boolean disable() {
        boolean ok = disable(runner());
        invalidateStatusCache();
        return ok;
    }

    /** Visible for tests: the "this JVM started a funnel" latch that teardown reads. */
    public static boolean funnelStartedHere() { return funnelStartedHere; }

    /** Visible for tests: reset the started and stopping latches, the program found, and the runner
     *  {@link #setRunnerForTest} installed. */
    public static void resetForTest() {
        funnelStartedHere = false;
        stopping = false;
        foundBinary = null;
        setRunnerForTest(null);
    }

    /** Test seam: the no-runner methods run every command through {@code runner}, never a real tailscale, until set back to null. */
    public static void setRunnerForTest(@Nullable Runner runner) {
        runnerForTest = runner;
        invalidateStatusCache();
    }

    private static Runner runner() {
        var override = runnerForTest;
        return override != null ? override : PROCESS_RUNNER;
    }

    /** Drop the cached status so the next {@link #status()} re-probes immediately,
     *  rather than serving a pre-toggle snapshot for up to the TTL. */
    private static void invalidateStatusCache() { statusCache = null; }

    // ===================== config-driven orchestration =====================

    public static final String CFG_ENABLED = "tailscale.funnel.enabled";
    public static final String CFG_PORT = "tailscale.funnel.port";

    /** Whether the operator switched Funnel on for this JClaw instance. */
    public static boolean isFunnelEnabled() {
        return Boolean.parseBoolean(ConfigService.get(CFG_ENABLED, "false"));
    }

    /** What the Funnel card's switch does when turned off, which the WireGuard card's switch also does when turned on. */
    public static boolean switchOff() {
        ConfigService.set(CFG_ENABLED, "false");
        return disable();
    }

    /** Local port to funnel — the configured override, else JClaw's http.port (9000). */
    public static int configuredPort() {
        int fallback;
        try {
            fallback = Integer.parseInt(Play.configuration.getProperty("http.port", "9000"));
        } catch (NumberFormatException _) {
            fallback = 9000;
        }
        return ConfigService.getInt(CFG_PORT, fallback);
    }

    /**
     * Align the live funnel with config — called at boot and after a toggle-on.
     * No-op (no process spawned) when disabled, so the common "off" case is free.
     * When enabled and Tailscale is usable, (re)establishes the funnel; otherwise
     * returns the unavailable {@link Status} so the caller can surface why.
     */
    public static Status reconcile() {
        MUTATION.lock();
        try {
            if (stopping) {
                return new Status(false, null, "JClaw is stopping");
            }
            // Short transactions: the boot job calls this outside one, and the tailscale calls can take a minute.
            if (!Boolean.TRUE.equals(Tx.run(TailscaleFunnel::isFunnelEnabled))) {
                return new Status(false, null, "Tailscale Funnel is disabled");
            }
            var st = status();
            if (st.available()) {
                enable(Tx.run(TailscaleFunnel::configuredPort));
                return status();
            }
            return st;
        } finally {
            MUTATION.unlock();
        }
    }

    /** True once teardown has begun; nothing reopens the funnel after it. */
    public static boolean isStopping() {
        return stopping;
    }

    /** Tear down the funnel on shutdown, but only if this instance enabled it. */
    public static void disableIfEnabled() {
        disableIfEnabled(runner(), keptFile(), RestartService.restartInProgress());
        invalidateStatusCache();
    }

    /**
     * Waits for an enable in flight, so a stop during the boot reconcile still tears it down. A restart leaves
     * the funnel on, forwarding to the narrator that holds the port (JF-269), once {@code keptFile} records it
     * for the next boot to take over and for a failed restart's jclaw.sh to reset. A funnel it cannot record is
     * reset, as on any other stop.
     */
    public static void disableIfEnabled(Runner runner, Path keptFile, boolean restarting) {
        stopping = true;
        MUTATION.lock();
        try {
            if (!funnelStartedHere) return;
            if (restarting && recordKept(keptFile)) {
                EventLogger.info(CATEGORY, null, null, "Funnel left on for the restart");
                return;
            }
            disable(runner);
        } finally {
            MUTATION.unlock();
        }
    }

    /** Where a stop records the funnel it left on for a restart; jclaw.sh reads the same path. Each test JVM, which shares the checkout, keeps its own. */
    public static Path keptFile() {
        var root = Play.applicationPath.toPath();
        return Play.runningInTestMode()
                ? root.resolve("tmp/test-funnel").resolve(TestJvm.number()).resolve("tailscale-funnel.kept")
                : root.resolve("data/tailscale-funnel.kept");
    }

    private static boolean recordKept(Path keptFile) {
        try {
            var dir = keptFile.toAbsolutePath().getParent();
            if (dir != null) Files.createDirectories(dir);
            Files.writeString(keptFile, "");
            return true;
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, null, null, "Funnel reset rather than left on for the restart: " + e.getMessage());
            return false;
        }
    }

    /** At boot: takes over the funnel a restart left on, so this JVM's stop resets it. True when there was one. */
    public static boolean adoptKept() {
        return adoptKept(keptFile());
    }

    public static boolean adoptKept(Path keptFile) {
        MUTATION.lock();
        try {
            if (!Files.exists(keptFile)) return false;
            funnelStartedHere = true;
            try {
                Files.delete(keptFile);
            } catch (IOException e) {
                EventLogger.warn(CATEGORY, null, null, "Could not remove " + keptFile + ": " + e.getMessage());
            }
            EventLogger.info(CATEGORY, null, null, "Funnel kept on across the restart");
            return true;
        } finally {
            MUTATION.unlock();
        }
    }

    // ===================== command builders (pure) =====================

    public static List<String> statusCmd(String bin) { return List.of(bin, "status", "--json"); }

    public static List<String> enableCmd(String bin, int port) {
        return List.of(bin, FUNNEL, "--bg", "--yes", Integer.toString(port));
    }

    public static List<String> resetCmd(String bin) { return List.of(bin, FUNNEL, "reset"); }

    public static List<String> funnelStatusCmd(String bin) { return List.of(bin, FUNNEL, "status"); }

    // ===================== pure parsing =====================

    /**
     * Derive the public HTTPS base URL from {@code tailscale status --json}: the
     * MagicDNS name ({@code Self.DNSName}, trailing dot stripped), or the first
     * Tailscale IP as a fallback. Null when neither is present.
     */
    public static @Nullable String publicBaseUrlFrom(String statusJson) {
        var self = selfObject(statusJson);
        if (self == null) return null;
        var dns = JsonArgs.optString(self, "DNSName");
        if (dns != null && !dns.isBlank()) {
            return HTTPS_SCHEME + dns.replaceAll("\\.$", "");
        }
        if (self.has(TAILSCALE_IPS) && self.get(TAILSCALE_IPS).isJsonArray()) {
            var ips = self.getAsJsonArray(TAILSCALE_IPS);
            if (!ips.isEmpty()) return HTTPS_SCHEME + ips.get(0).getAsString();
        }
        return null;
    }

    public static @Nullable String backendStateFrom(String statusJson) {
        var obj = parseNoisyJson(statusJson);
        return obj != null ? JsonArgs.optString(obj, "BackendState") : null;
    }

    private static @Nullable JsonObject selfObject(String statusJson) {
        var obj = parseNoisyJson(statusJson);
        if (obj != null && obj.has("Self") && obj.get("Self").isJsonObject()) {
            return obj.getAsJsonObject("Self");
        }
        return null;
    }

    /** Parse a JSON object out of stdout that may carry leading/trailing noise. */
    static @Nullable JsonObject parseNoisyJson(String stdout) {
        if (stdout == null) return null;
        var s = stdout.strip();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) s = s.substring(start, end + 1);
        try {
            var el = JsonParser.parseString(s);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (RuntimeException _) {
            return null;
        }
    }

    private static String firstNonBlank(String... vals) {
        return Arrays.stream(vals).filter(v -> v != null && !v.isBlank()).findFirst().map(String::strip).orElse("");
    }

    // ===================== exec-driven (runner injected) =====================

    static String detectBinary(Runner runner) {
        var found = findBinary(runner, Path.of(MAC_APP_BINARY));
        return found != null ? found : "tailscale";
    }

    /** The {@code tailscale} program on {@code PATH}, else the macOS app's at {@code macApp}, else null. Only a found
     *  program is kept, so one installed while JClaw runs is found by the next call. */
    static @Nullable String findBinary(Runner runner, Path macApp) {
        var kept = foundBinary;
        if (kept != null && kept.runner() == runner) return kept.path();
        String found = null;
        var which = runner.run(List.of("which", "tailscale"), STATUS_TIMEOUT);
        var path = which.stdout() != null ? which.stdout().strip() : "";
        if (which.ok() && !path.isBlank()) {
            found = path;
        } else if (Files.isExecutable(macApp)) {
            found = macApp.toString();
        }
        if (found != null) foundBinary = new FoundBinary(runner, found);
        return found;
    }

    public static Status status(Runner runner) {
        return status(runner, Path.of(MAC_APP_BINARY));
    }

    /** {@link #status(Runner)} with the macOS app's program looked for at {@code macApp}. */
    public static Status status(Runner runner, Path macApp) {
        var bin = findBinary(runner, macApp);
        if (bin == null) return new Status(false, null, NOT_INSTALLED, false);
        var res = runner.run(statusCmd(bin), STATUS_TIMEOUT);
        if (res.notStarted()) {
            // Uninstalled after it was found: forget it, so the next call searches again.
            foundBinary = null;
            return new Status(false, null, NOT_INSTALLED, false);
        }
        if (!res.ok()) {
            return new Status(false, null, firstNonBlank(res.stderr(), res.stdout(),
                    "tailscale CLI not available or tailscaled not running"));
        }
        var state = backendStateFrom(res.stdout());
        if (!"Running".equals(state)) {
            return new Status(false, null,
                    "Tailscale is installed but not connected (state: " + (state != null ? state : "unknown") + ")");
        }
        return new Status(true, publicBaseUrlFrom(res.stdout()), null);
    }

    static @Nullable String publicBaseUrl(Runner runner) {
        var bin = detectBinary(runner);
        var res = runner.run(statusCmd(bin), STATUS_TIMEOUT);
        return res.ok() ? publicBaseUrlFrom(res.stdout()) : null;
    }

    public static boolean enable(int localPort, Runner runner) {
        return enable(localPort, runner, ENABLE_ATTEMPTS, ENABLE_RETRY_MILLIS);
    }

    /**
     * Enable Funnel and confirm it is actually serving (JCLAW-337). {@code funnel --bg}
     * can return without the funnel established — the node's funnel capability may still
     * be syncing right after a Tailscale reconnect, and the command can even exit 0 while
     * nothing is served — so we verify via {@code funnel status} and retry a few times
     * before giving up, reporting a clear error rather than a false success. {@code attempts}
     * and {@code retryMillis} are parameters so tests run without sleeping.
     */
    public static boolean enable(int localPort, Runner runner, int attempts, long retryMillis) {
        MUTATION.lock();
        try {
            if (stopping) return notEnabledWhileStopping(localPort);
            var bin = detectBinary(runner);
            String lastError = null;
            for (int attempt = 1; attempt <= attempts; attempt++) {
                if (stopping) return notEnabledWhileStopping(localPort);
                var res = runner.run(enableCmd(bin, localPort), EXEC_TIMEOUT);
                if (res.ok() && funnelServing(bin, runner)) {
                    EventLogger.info(CATEGORY, null, null, "Funnel enabled on local port " + localPort
                            + (attempt > 1 ? " (attempt " + attempt + ")" : ""));
                    funnelStartedHere = true;
                    return true;
                }
                lastError = res.ok()
                        ? "command exited 0 but funnel is not serving (node may be re-syncing)"
                        : firstNonBlank(res.stderr(), res.stdout(), "exit " + res.exitCode());
                if (attempt < attempts && retryMillis > 0) sleepQuietly(retryMillis);
            }
            EventLogger.warn(CATEGORY, null, null, "Funnel enable failed (port " + localPort
                    + ") after " + attempts + " attempt(s): " + lastError);
            return false;
        } finally {
            MUTATION.unlock();
        }
    }

    private static boolean notEnabledWhileStopping(int localPort) {
        EventLogger.info(CATEGORY, null, null, "Funnel not enabled on local port " + localPort + ": JClaw is stopping");
        return false;
    }

    /** True when {@code tailscale funnel status} reports an active funnel (vs "No serve config"). */
    private static boolean funnelServing(String bin, Runner runner) {
        var res = runner.run(funnelStatusCmd(bin), STATUS_TIMEOUT);
        if (!res.ok() || res.stdout() == null) return false;
        var out = res.stdout().strip().toLowerCase();
        return out.contains(HTTPS_SCHEME) && !out.contains("no serve config");
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(Duration.ofMillis(millis));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    public static boolean disable(Runner runner) {
        MUTATION.lock();
        try {
            var bin = detectBinary(runner);
            var res = runner.run(resetCmd(bin), EXEC_TIMEOUT);
            if (res.ok()) {
                EventLogger.info(CATEGORY, null, null, "Funnel reset");
                funnelStartedHere = false;
                return true;
            }
            EventLogger.warn(CATEGORY, null, null, "Funnel reset failed: "
                    + firstNonBlank(res.stderr(), res.stdout(), "exit " + res.exitCode()));
            return false;
        } finally {
            MUTATION.unlock();
        }
    }

    // ===================== real ProcessBuilder runner =====================

    private static ExecResult execProcess(List<String> command, Duration timeout) {
        Process proc;
        try {
            proc = new ProcessBuilder(command).start();
        } catch (IOException e) {
            // Binary not found / not executable — treated as "not available".
            return new ExecResult(ExecResult.NOT_STARTED, "", e.getMessage() != null ? e.getMessage() : "exec failed", false);
        }
        // AtomicReference (not a StringBuilder): the drain virtual threads write
        // concurrently with the waiter's read on the timeout path, where
        // joinQuietly's 2s cap can elapse before a wedged drainer finishes.
        // The volatile set, and toString()'s volatile read, close that data-race
        // window — without them the read is not guaranteed to see the write.
        var out = new AtomicReference<>("");
        var err = new AtomicReference<>("");
        var tOut = Thread.ofVirtual().start(() -> drain(proc.getInputStream(), out));
        var tErr = Thread.ofVirtual().start(() -> drain(proc.getErrorStream(), err));
        try {
            boolean finished = proc.waitFor(timeout);
            if (!finished) {
                // destroyForcibly closes the process's stdout/stderr, which
                // normally unblocks the drainers' readAllBytes(). Close them
                // explicitly too so a drainer can't stay parked on the pipe
                // holding an FD past joinQuietly's cap (best effort — drain's
                // try-with-resources also closes on its own exit).
                proc.destroyForcibly();
                closeQuietly(proc.getInputStream());
                closeQuietly(proc.getErrorStream());
                joinQuietly(tOut);
                joinQuietly(tErr);
                return new ExecResult(-1, out.toString(), err.toString(), true);
            }
            joinQuietly(tOut);
            joinQuietly(tErr);
            return new ExecResult(proc.exitValue(), out.toString(), err.toString(), false);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            closeQuietly(proc.getInputStream());
            closeQuietly(proc.getErrorStream());
            return new ExecResult(-1, out.toString(), err.toString(), true);
        }
    }

    private static void drain(InputStream in, AtomicReference<String> sink) {
        try (in) {
            sink.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException _) {
            // best effort — partial output is acceptable for diagnostics
        }
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException _) {
            // best effort — we're already tearing the process down
        }
    }

    private static void joinQuietly(Thread t) {
        try {
            if (!t.join(Duration.ofSeconds(2))) {
                // A drainer outliving the cap means the pipe never closed —
                // log so the FD/VT leak is observable rather than silent.
                EventLogger.warn(CATEGORY, null, null,
                        "tailscale drain thread did not finish within 2s; output may be truncated");
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
