package services;

import com.google.gson.JsonParser;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.Play;
import utils.HttpFactories;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Shared lifecycle mechanism for jclaw's local Python sidecars — one instance per
 * manager under {@code sidecar/} (image, video, ASR, diarization, TTS, fetch, stealth). All
 * spawn {@code uv run serve.py}, drain its streams on virtual threads, poll
 * {@code /health}, and stop with a {@code destroy()} → {@code destroyForcibly()}
 * discipline; only the directories, config keys, labels, and exception type
 * differ — captured in {@link Config}. The closest precedent for the
 * start/drain/graceful-close discipline is {@code mcp.transport.McpStdioTransport}.
 *
 * <p>One instance per managed daemon, held as a static field by the per-domain
 * manager facade. Concurrency (JCLAW-830) splits the two jobs the old coarse
 * monitor conflated:
 * <ul>
 *   <li><b>Single-flight</b> — {@link #singleFlight(Supplier)} runs a
 *       spawn + {@link #awaitHealthy()} sequence under {@code startLock} so at
 *       most one thread spawns on the fixed port at a time. A second concurrent
 *       starter blocks there, then its own health re-check short-circuits it to a
 *       no-op (a double-spawn on the fixed port would poison the
 *       {@link #spawnFailedUntil} cooldown for the healthy sidecar).</li>
 *   <li><b>Safe publication</b> — {@link #process} and the drain threads are
 *       {@code volatile} and every compound read/write is guarded by the
 *       short-held {@code procLock}, never across the blocking startup poll. So
 *       {@link #stop()} can observe and terminate a process another thread is
 *       still spawning without stalling behind the multi-second (minutes on first
 *       launch) health-await.</li>
 * </ul>
 *
 * <p>{@link #stop()} deliberately does <em>not</em> take {@code startLock}: an
 * idle-respawn, shutdown, or engine-switch stop never waits on an in-flight
 * spawn. A stop that races a spawn is made orphan-free by the {@code stopGeneration}
 * hand-off (see {@code spawnNow} and {@link #stop()}).
 */
public final class LocalSidecarDaemon {

    /**
     * Per-domain configuration. {@code fail} builds the domain's runtime
     * exception (e.g. {@code ImageGenerationException::new}); {@code displayName}
     * and {@code startupHint} template the operator-facing messages verbatim, and
     * {@code feature} names, lowercase, what fails while the sidecar cannot start.
     */
    public record Config(
            String sidecarSubdir,
            String cacheSubdir,
            String configPrefix,
            int defaultPort,
            int defaultStartupTimeoutS,
            String logChannel,
            String threadPrefix,
            String displayName,
            String feature,
            String startupHint,
            BiFunction<String, Throwable, RuntimeException> fail) {}

    private final Config cfg;

    /** Guards the {@link #authToken} derivation only — never held across a spawn. */
    private final Object tokenLock = new Object();

    /** JCLAW-830 single-flight lock, held across spawn + {@link #awaitHealthy()}; see
     *  {@link #singleFlight(Supplier)}. Deliberately NOT the lock {@link #stop()} uses. */
    private final ReentrantLock startLock = new ReentrantLock();

    /** JCLAW-830 short-held publication guard for {@link #process} and the drain
     *  threads: held only around field access, never across the spawn or the
     *  health poll, so {@link #stop()} can observe/terminate a spawning process
     *  without blocking on startup. */
    private final Object procLock = new Object();

    /** JCLAW-830: bumped by {@link #stop()} under {@link #procLock}. A spawn whose
     *  generation changed between launching its child and publishing it aborts
     *  (kills the just-launched orphan) — closing the stop-before-publish race.
     *  Volatile so the {@link #awaitHealthy()} poll can read it lock-free. */
    private volatile long stopGeneration;

    /** The sidecar entry point. Shared so the spawn command and
     *  {@link #argvIdentifiesSidecar} cannot drift apart — a rename that missed the
     *  matcher would leave the reaper silently never matching anything again. */
    private static final String SERVE_SCRIPT = "serve.py";

    /** Header carrying {@link #authToken()} on every sidecar request. A custom header is
     *  deliberately not CORS-simple, so a page the operator visits cannot reach a warm
     *  sidecar even though it listens on loopback. */
    public static final String AUTH_HEADER = "X-Sidecar-Token";

    /** Derived once per daemon; see {@link #authTokenFor()} for why it is not random. */
    private volatile @Nullable String authToken;

    private volatile @Nullable Process process;
    private volatile @Nullable Thread outDrain;
    private volatile @Nullable Thread errDrain;
    @SuppressWarnings("java:S3077") // replaced whole per child; its one field is itself volatile
    private volatile @Nullable StderrTail stderrTail;

    /** One per spawned child, so a drain still emptying a stopped child's pipe cannot write into its successor's. */
    private static final class StderrTail {
        volatile @Nullable String lastLine;
    }

    /** How long a child that exited may take to hand its last stderr lines to the drain. */
    private static final Duration STDERR_FLUSH = Duration.ofSeconds(1);

    private static final Duration POLL = Duration.ofMillis(100);

    /** A stand-in's command, and variables its environment starts with as if the JVM's own carried them. */
    private record LaunchForTest(List<String> command, Map<String, String> inherited) {}

    /** Bound only by {@link #callWithLaunchCommandForTest}. */
    private static final ScopedValue<LaunchForTest> LAUNCH_COMMAND_FOR_TEST = ScopedValue.newInstance();

    public LocalSidecarDaemon(Config cfg) {
        this.cfg = cfg;
    }

    /**
     * Run {@code action} — a health re-check + spawn + {@link #awaitHealthy()}
     * sequence — under the single-flight {@code startLock} (JCLAW-830). At most
     * one thread spawns on the fixed port at a time; a second concurrent caller
     * blocks here until the in-flight spawn finishes, then {@code action}'s own
     * health re-check short-circuits it to a no-op. {@link #stop()} does not take
     * {@code startLock}, so it never stalls behind the startup poll.
     */
    public <T> T singleFlight(Supplier<T> action) {
        startLock.lock();
        try {
            return action.get();
        } finally {
            startLock.unlock();
        }
    }

    /**
     * The base URL of a sidecar that serves {@code model}, or of any that answers when it is null, started through
     * {@code spawn} when there is none. Throws the domain's exception when {@code uv} is missing or it does not come up.
     */
    public String ensureRunning(@Nullable String model, Runnable spawn) {
        if (isServing(model)) return baseUrl();
        return singleFlight(() -> {
            if (isServing(model)) return baseUrl();
            var uv = UvProbe.current();
            if (!uv.available()) {
                throw cfg.fail().apply("the %s requires 'uv' on PATH: %s".formatted(cfg.displayName(), uv.reason()), null);
            }
            spawn.run();
            awaitHealthy(model);
            return baseUrl();
        });
    }

    public int port() {
        return ConfigService.getInt(cfg.configPrefix() + ".port", cfg.defaultPort());
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    /** The shared secret every request to this daemon's sidecar must carry in {@link #AUTH_HEADER}. */
    public String authToken() {
        var t = authToken;
        if (t == null) {
            synchronized (tokenLock) {
                t = authToken;
                if (t == null) authToken = t = authTokenFor();
            }
        }
        return t;
    }

    /**
     * Derived, not random, and that is the whole design.
     *
     * <p>A per-spawn random token is unknowable to any JVM that did not do the spawning,
     * so every {@code /health} from a restarted JVM answers 401: orphan adoption
     * (JCLAW-637) stops working, {@link #evict()} becomes unreachable, and a second JVM
     * on the same clone — {@code play autotest} beside a running app — can no longer
     * share a warm sidecar and collides on the port instead.
     *
     * <p>Deriving it from {@code application.secret} keyed by the sidecar's name gives
     * every JVM on this installation the same answer while still defeating what the
     * token is for: a browser cannot send a custom header cross-origin, and another
     * user on the host does not have the secret.
     */
    private String authTokenFor() {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    Play.secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(
                            ("sidecar:" + cfg.displayName()).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot derive the sidecar auth token", e);
        }
    }

    /** Whether a process handle exists (alive or not) — drives the engine-switch
     *  restart. Volatile read; safe without a lock (JCLAW-830). */
    public boolean hasProcess() {
        return process != null;
    }

    /** JCLAW-626: after a spawn failure, fail fast for a cooldown instead
     *  of letting every caller pay the full startup timeout in a row.
     *  Cleared by a successful spawn or config change won't rescue it —
     *  the memo simply expires. */
    private volatile long spawnFailedUntil;
    private volatile @Nullable String spawnFailureMessage;
    private static final long SPAWN_FAILURE_COOLDOWN_MS = 60_000;

    /** As {@link #spawn(String, String)}, reading the HF token from the
     *  domain's own {@code <prefix>.hfToken} config key. */
    public void spawn(@Nullable String model) {
        spawn(model, ConfigService.get(cfg.configPrefix() + ".hfToken"));
    }

    /**
     * Spawn the sidecar serving {@code model}, passing {@code hfToken} (when
     * non-blank) to the child as {@code HF_TOKEN}. The token parameter exists
     * so a facade can pass an explicit value (or null to force no token —
     * the ASR sidecar's weights are ungated and need none). Invoke inside
     * {@link #singleFlight(Supplier)} so only one spawn runs on the fixed port at a time.
     * A sidecar on the port that serves another model is asked to stop first, and has stopped
     * answering before the launch.
     */
    public void spawn(@Nullable String model, @Nullable String hfToken) {
        if (System.currentTimeMillis() < spawnFailedUntil) {
            var cooldown = "%s recently failed to start (%s) — retrying automatically in under a minute"
                    .formatted(cfg.displayName(), spawnFailureMessage);
            alertStartFailed(cooldown);
            throw cfg.fail().apply(cooldown, null);
        }
        long genAtLaunch = stopGeneration;
        // Outside the try: a sidecar that is still busy is no failed start, so it begins no cooldown.
        if (model != null) evictOther(model);
        // The eviction can wait 5 s, and spawnNow reads the generation only after it.
        if (stopGeneration != genAtLaunch) throw startupCanceled();
        try {
            spawnNow(model, hfToken);
            spawnFailedUntil = 0;
            spawnFailureMessage = null;
        } catch (StartCancelledException e) {
            // JCLAW-830: a concurrent stop() canceled this launch — that is a
            // deliberate cancellation, not a startup failure, so do NOT poison the
            // cooldown. Surface it as the domain exception for the caller.
            throw cfg.fail().apply(e.getMessage(), null);
        } catch (RuntimeException e) {
            spawnFailedUntil = System.currentTimeMillis() + SPAWN_FAILURE_COOLDOWN_MS;
            var thrown = e.getMessage();
            var message = thrown != null ? thrown : e.toString();
            spawnFailureMessage = message;
            alertStartFailed(message);
            throw e;
        }
    }

    private void alertStartFailed(String reason) {
        OperatorAlerts.onStartFailed(cfg.displayName(), cfg.feature(), reason);
    }

    /**
     * Test seam (JF-1054): run {@code body} with every sidecar it spawns launched as {@code command} in place of
     * {@code uv run serve.py ...}, in the same directory and environment, so a test can start a stand-in that exits,
     * hangs or stays up. Bound on this thread only, the one that calls {@link #spawn(String, String)}.
     * {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T> T callWithLaunchCommandForTest(List<String> command, Supplier<T> body) {
        return ScopedValue.where(LAUNCH_COMMAND_FOR_TEST, new LaunchForTest(List.copyOf(command), Map.of()))
                .call(body::get);
    }

    /**
     * As {@link #callWithLaunchCommandForTest(List, Supplier)}, with {@code inherited} added to the environment the
     * stand-in starts from, as if the JVM's own environment carried them, so a test can see what a sidecar keeps
     * and what it is not handed.
     */
    public static <T> T callWithLaunchCommandForTest(List<String> command, Map<String, String> inherited,
                                                     Supplier<T> body) {
        return ScopedValue.where(LAUNCH_COMMAND_FOR_TEST, new LaunchForTest(List.copyOf(command), Map.copyOf(inherited)))
                .call(body::get);
    }

    /** JCLAW-830: internal marker that {@code spawnNow} raced a {@link #stop()}
     *  and abandoned its just-launched child. Distinct from a real launch failure
     *  so {@link #spawn(String, String)} skips the {@code spawnFailedUntil} cooldown. */
    private static final class StartCancelledException extends RuntimeException {
        StartCancelledException(String message) {
            super(message);
        }
    }

    private void spawnNow(@Nullable String model, @Nullable String hfToken) {
        // JCLAW-830: snapshot the stop generation before launching, and before the reap below, which can
        // wait too. If stop() bumps it from here on, the publish below aborts and kills the orphan so
        // stop()'s "no running process" intent holds.
        long genAtLaunch = stopGeneration;
        var sidecarDir = new File(Play.applicationPath, cfg.sidecarSubdir());
        var serve = new File(sidecarDir, SERVE_SCRIPT);
        if (!serve.isFile()) {
            throw cfg.fail().apply(
                    "%s script not found at %s".formatted(cfg.displayName(), serve.getAbsolutePath()), null);
        }
        reapOrphanedSquatter();
        int idleMin = ConfigService.getInt(cfg.configPrefix() + ".idleTimeoutMinutes", 15);
        var cmd = LAUNCH_COMMAND_FOR_TEST.isBound() ? LAUNCH_COMMAND_FOR_TEST.get().command() : List.of("uv", "run", SERVE_SCRIPT,
                "--host", "127.0.0.1",
                "--port", String.valueOf(port()),
                "--model", model,
                "--cache-dir", cacheDir(),
                "--idle-timeout-min", String.valueOf(idleMin));

        Process proc;
        try {
            var pb = new ProcessBuilder(cmd).directory(sidecarDir);
            if (LAUNCH_COMMAND_FOR_TEST.isBound()) pb.environment().putAll(LAUNCH_COMMAND_FOR_TEST.get().inherited());
            // The JVM's malloc arena cap (JF-1505) is for its own native memory: a sidecar gained none
            // from it, and one of two large-turbo transcription rounds ran 14% slower, so a sidecar
            // starts with glibc's default.
            pb.environment().remove("MALLOC_ARENA_MAX");
            pb.environment().putAll(HelperHome.settings());
            pb.environment().putAll(UvProbe.settings());
            // JCLAW-641: the sidecar's subprocess ceilings derive from the
            // JVM's timeout knob (minus a margin so the sidecar errors
            // before the JVM's socket gives up). Sidecars without the
            // concept ignore the env var.
            int jvmTimeout = ConfigService.getInt(cfg.configPrefix() + ".timeoutSeconds", 1800);
            pb.environment().put("SIDECAR_REQUEST_TIMEOUT_SEC",
                    String.valueOf(Math.max(60, jvmTimeout - 60)));
            // Optional HF token → HF_TOKEN env. huggingface_hub reads it automatically,
            // so the sidecar needs no change; the secret stays scoped to the child
            // process and is never written to a token file under data/.
            if (hfToken != null && !hfToken.isBlank()) {
                pb.environment().put("HF_TOKEN", hfToken);
            }
            // Via the environment, not argv: argv is world-readable through ps, and this
            // daemon's own reaper reads other processes' argv.
            pb.environment().put("SIDECAR_TOKEN", authToken());
            proc = pb.start();
        } catch (IOException e) {
            throw cfg.fail().apply("failed to launch %s: %s".formatted(cfg.displayName(), e.getMessage()), e);
        }

        // Publish the child (and start its drains) atomically w.r.t. stop(). If a
        // stop() slipped in between the snapshot and here, abandon and kill the
        // just-launched process instead of publishing it — otherwise stop() would
        // have returned seeing no process while this leaves one running.
        synchronized (procLock) {
            if (stopGeneration != genAtLaunch) {
                proc.destroyForcibly();
                throw new StartCancelledException(
                        "%s start was canceled by a concurrent stop".formatted(cfg.displayName()));
            }
            process = proc;
            var tail = new StderrTail();
            stderrTail = tail;
            // The sidecar writes operational lines (listening, request logs, idle-exit)
            // to stderr; stdout carries nothing (payloads go over the HTTP socket). Drain
            // both on VTs so a full pipe never blocks the child.
            outDrain = Thread.ofVirtual().name(cfg.threadPrefix() + "-stdout")
                    .start(() -> drain(proc.getInputStream(), null));
            errDrain = Thread.ofVirtual().name(cfg.threadPrefix() + "-stderr")
                    .start(() -> drain(proc.getErrorStream(), tail));
        }
        EventLogger.info(cfg.logChannel(),
                "%s starting (model=%s port=%d)".formatted(cfg.displayName(), model, port()));
    }

    /** Block until {@code /health} responds or the startup deadline elapses, or end at once
     *  when a {@link #stop()} cancels the start. Runs without holding any monitor
     *  {@link #stop()} needs; invoke from inside the single-flight section that launched
     *  the process ({@link #singleFlight(Supplier)}). */
    public void awaitHealthy() {
        awaitHealthy(null);
    }

    /** As {@link #awaitHealthy()}, not taking an answer from a sidecar that serves a model other than
     *  {@code expectedModel}: that is another process holding the port, not the one just launched. */
    public void awaitHealthy(@Nullable String expectedModel) {
        int timeoutS = ConfigService.getInt(cfg.configPrefix() + ".startupTimeoutSeconds", cfg.defaultStartupTimeoutS());
        // JCLAW-830: if stop() intervenes while we poll, abort promptly instead of
        // burning the full timeout on a process it already terminated.
        long genAtStart = stopGeneration;
        long deadline = System.nanoTime() + timeoutS * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (stopGeneration != genAtStart) throw startupCanceled();
            Process p = process; // volatile snapshot — stop() may null it under us
            // Only stop() unpublishes the child spawn() published, and it may have run before genAtStart was read.
            if (p == null) throw startupCanceled();
            if (!p.isAlive()) {
                // A stop() since the generation check above killed it: a cancellation, not a failed start.
                if (stopGeneration != genAtStart) throw startupCanceled();
                var message = startupExitMessage(p.exitValue());
                alertStartupExit(message);
                throw cfg.fail().apply(message, null);
            }
            if (isServing(expectedModel)) return;
            try {
                Thread.sleep(POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw cfg.fail().apply("interrupted while waiting for " + cfg.displayName(), e);
            }
        }
        if (stopGeneration != genAtStart) throw startupCanceled();
        var timedOut = "%s did not become healthy within %ds — %s"
                .formatted(cfg.displayName(), timeoutS, cfg.startupHint());
        alertStartFailed(timedOut);
        throw cfg.fail().apply(timedOut, null);
    }

    private RuntimeException startupCanceled() {
        return cfg.fail().apply("%s startup was canceled by a concurrent stop".formatted(cfg.displayName()), null);
    }

    /** Alert {@code message} plus the last non-blank line the exited child wrote to stderr, which usually names the cause. */
    @SuppressWarnings("java:S2142") // the interrupt is re-asserted below, once the alert, which can reach H2, has run
    private void alertStartupExit(String message) {
        var drain = errDrain;
        var tail = stderrTail;
        boolean interrupted = false;
        if (drain != null) {
            try {
                drain.join(STDERR_FLUSH);
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        var line = tail == null ? null : tail.lastLine;
        alertStartFailed(line == null ? message : message + "; its last stderr line: " + line.strip());
        // Only now: the alert reads ConfigService, which can reach H2, and an interrupt closes its file channel.
        if (interrupted) Thread.currentThread().interrupt();
    }

    /**
     * JCLAW-989: name the real cause when the child died because the port was taken —
     * an unresponsive squatter is the one startup failure whose fix is not in the logs.
     * Reports rather than evicting: on the fixed port the squatter may be a sibling
     * worktree's healthy-but-busy sidecar, and killing that is worse than failing.
     */
    public String startupExitMessage(int exitValue) {
        if (!portOccupied(port())) {
            return "%s exited during startup (exit %d) — check the logs"
                    .formatted(cfg.displayName(), exitValue);
        }
        return ("%s exited during startup (exit %d): port %d is already held by a process that is not "
                + "answering /health — stop that process and retry")
                .formatted(cfg.displayName(), exitValue, port());
    }

    /** Whether loopback {@code port} is already bound — the EADDRINUSE the child would have hit. */
    public static boolean portOccupied(int port) {
        try (var probe = new ServerSocket()) {
            probe.setReuseAddress(false); // a live listener and a lingering TIME_WAIT must both read as occupied
            probe.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1);
            return false;
        } catch (IOException _) {
            return true;
        }
    }

    /** JCLAW-990: SIGTERM grace, then the bound on waiting for the socket to actually clear. */
    private static final long REAP_GRACE_MS = 2_000;
    private static final long REAP_RELEASE_MS = 5_000;

    /** How long a sidecar that accepted {@code /shutdown} may go on answering {@code /health}. */
    private static final long EVICT_RELEASE_MS = 5_000;
    private static final int NO_ANSWER = 0;

    /** The absolute cache directory handed to the child — and the argv token that pins a
     *  running sidecar to this application and this domain. Shared with {@link #spawnNow}
     *  so the spawn command and the match predicate cannot drift apart. */
    private String cacheDir() {
        return new File(Play.applicationPath, cfg.cacheSubdir()).getAbsolutePath();
    }

    /**
     * JCLAW-990: terminate a sidecar of ours that is squatting {@link #port()} with no live
     * owner and no answer on {@code /health}. JCLAW-989 removed the one known way to reach
     * that state; this recovers from any other wedge without an operator running kill(1).
     *
     * <p>Runs inside the single-flight section, immediately before the launch that would
     * otherwise die of EADDRINUSE — so the first attempt after a wedge succeeds rather than
     * poisoning the {@code spawnFailedUntil} cooldown.
     *
     * <p>Never touches a process that answers {@code /health}: that is either an adopted
     * sidecar (JCLAW-637) or one busy with a long inference, which still answers because
     * {@code /health} does not take the sidecar's run lock.
     *
     * @return whether anything was reaped
     */
    public boolean reapOrphanedSquatter() {
        if (!portOccupied(port()) || isHealthy()) return false;
        var doomed = orphanedSquatterProcesses();
        if (doomed.isEmpty()) return false;
        EventLogger.warn(cfg.logChannel(),
                "%s: reaping orphaned sidecar squatting port %d".formatted(cfg.displayName(), port()),
                doomed.stream()
                        .map(h -> "pid=%d %s".formatted(h.pid(), h.info().commandLine().orElse("<argv unavailable>")))
                        .collect(Collectors.joining("\n")));
        doomed.forEach(ProcessHandle::destroy);
        if (!awaitPortRelease(REAP_GRACE_MS)) {
            doomed.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            awaitPortRelease(REAP_RELEASE_MS);
        }
        return true;
    }

    /**
     * Every process to kill so the port is actually released: each ownerless sidecar of ours
     * plus its descendants. The descendants matter — the daemon launches {@code uv run
     * serve.py}, which forks the python that holds the socket, and killing only the launcher
     * leaves that child reparented and still listening.
     */
    private List<ProcessHandle> orphanedSquatterProcesses() {
        var doomed = new LinkedHashSet<ProcessHandle>();
        ProcessHandle.allProcesses()
                .filter(this::matchesThisSidecar)
                .filter(LocalSidecarDaemon::hasNoLiveOwner)
                .forEach(root -> {
                    doomed.add(root);
                    root.descendants().forEach(doomed::add); // snapshot before any kill
                });
        return List.copyOf(doomed);
    }

    /** Whether {@code h} is unambiguously this daemon's sidecar. Reads {@code arguments()},
     *  never {@code command()}: for a process launched through a shim the latter is the shim. */
    private boolean matchesThisSidecar(ProcessHandle h) {
        // unreadable argv — never kill what cannot be identified
        return h.info().arguments().filter(args -> argvIdentifiesSidecar(args, port(), cacheDir())).isPresent();
    }

    /**
     * Whether {@code args} identifies a sidecar serving {@code port} out of {@code cacheDir}.
     * The cache directory is what pins the match to one application and one domain, so a
     * sibling clone's sidecar on the same fixed port never matches.
     */
    public static boolean argvIdentifiesSidecar(String[] args, int port, String cacheDir) {
        boolean serve = false;
        boolean onPort = false;
        boolean ourCache = false;
        for (int i = 0; i < args.length; i++) {
            if (args[i].endsWith(SERVE_SCRIPT)) {
                serve = true;
            } else if ("--port".equals(args[i]) && i + 1 < args.length) {
                onPort |= args[i + 1].equals(String.valueOf(port));
            } else if ("--cache-dir".equals(args[i]) && i + 1 < args.length) {
                ourCache |= args[i + 1].equals(cacheDir);
            }
        }
        return serve && onPort && ourCache;
    }

    /** No live owner: reparented to init or gone entirely. A sidecar whose parent is a running
     *  process belongs to that JVM — possibly a sibling worktree's — and is never ours to kill. */
    public static boolean hasNoLiveOwner(ProcessHandle h) {
        return h.parent().map(p -> p.pid() == 1).orElse(true);
    }

    /** Poll until the port clears — a kill is asynchronous and the socket outlives the process. */
    private boolean awaitPortRelease(long budgetMs) {
        return pollUntil(budgetMs, () -> !portOccupied(port()));
    }

    private static boolean pollUntil(long budgetMs, BooleanSupplier done) {
        long deadline = System.nanoTime() + budgetMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (done.getAsBoolean()) return true;
            try {
                Thread.sleep(POLL);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return done.getAsBoolean();
    }

    /** Cheap liveness check: GET /health with a short per-call deadline. */
    public boolean isHealthy() {
        return isServing(null);
    }

    /**
     * As {@link #isHealthy()}, and that it serves {@code model} (JCLAW-637): a sidecar that survived a JVM crash is
     * adopted by the restarted JVM, and one on an earlier model would have its results cached under the new model's
     * name. It leaves that sidecar running, so it is safe outside {@link #singleFlight(Supplier)}, where an eviction
     * could end the sidecar another caller is starting; {@link #spawn(String, String)} replaces it.
     */
    public boolean isServing(@Nullable String model) {
        var health = healthBody();
        return health != null && otherModel(health, model) == null && started();
    }

    /**
     * Ask a sidecar that serves a model other than {@code model} to shut down, and return once it no longer answers.
     * Throws, leaving it running, when it is busy with a job (409), has no {@code /shutdown} route or goes on
     * answering, as one that finishes its work first does, so a job for {@code model} never reaches it. Invoke inside
     * {@link #singleFlight(Supplier)}.
     */
    public void evictOther(String model) {
        var health = healthBody();
        var other = health == null ? null : otherModel(health, model);
        if (other == null) return;
        EventLogger.warn(cfg.logChannel(), "%s: asking the sidecar on port %d to shut down, it serves '%s' and '%s' is wanted"
                .formatted(cfg.displayName(), port(), other, model));
        int status = evict();
        if (status == 409) {
            throw cfg.fail().apply("%s is busy with a job on '%s' — retry on '%s' once it finishes"
                    .formatted(cfg.displayName(), other, model), null);
        }
        // Not awaitPortRelease: a connection the exited sidecar closed keeps the port "occupied" in TIME_WAIT, which
        // does not stop the next sidecar from binding it.
        boolean asked = status == 200 || status == NO_ANSWER;
        if (asked && pollUntil(EVICT_RELEASE_MS, () -> healthBody() == null)) return;
        if (status == 200) {
            throw cfg.fail().apply(("%s on port %d serves '%s', not '%s', and is still finishing its work after it was "
                    + "asked to stop — retry shortly, or stop that process").formatted(cfg.displayName(), port(), other, model), null);
        }
        throw cfg.fail().apply(("%s on port %d serves '%s', not '%s', and did not stop when asked — stop that process, "
                + "or retry once its idle timeout has ended it").formatted(cfg.displayName(), port(), other, model), null);
    }

    /** The body of a 200 from {@code /health}, or null when nothing healthy answers. */
    private @Nullable String healthBody() {
        var call = HttpFactories.general().newCall(
                new Request.Builder().url(baseUrl() + "/health").header(AUTH_HEADER, authToken()).get().build());
        call.timeout().timeout(5, TimeUnit.SECONDS);
        try (var resp = call.execute()) {
            // Drain the body so the sidecar finishes its write — closing the connection
            // early races its socket write and spams its stderr with BrokenPipe tracebacks
            // (the body is tiny, so this is cheap).
            var body = new String(resp.body().bytes(), StandardCharsets.UTF_8);
            return resp.isSuccessful() ? body : null;
        } catch (IOException _) {
            return null;
        }
    }

    /** The model {@code healthJson} names when it is not {@code expected}; null when it is, or when either is unknown. */
    private static @Nullable String otherModel(String healthJson, @Nullable String expected) {
        if (expected == null || expected.isBlank()) return null;
        var served = healthModel(healthJson);
        return expected.equals(served) ? null : served;
    }

    /** Every check that finds the sidecar up ends an announced outage: a start that timed out may come up later and
     *  be found only by a manager's fast path, which then never spawns or awaits it. */
    private boolean started() {
        OperatorAlerts.onStarted(cfg.displayName(), cfg.feature());
        return true;
    }

    /** The "model" field of a /health JSON body, or null if unparseable. */
    public static @Nullable String healthModel(String healthJson) {
        try {
            var root = JsonParser.parseString(healthJson).getAsJsonObject();
            return root.has("model") ? root.get("model").getAsString() : null;
        } catch (RuntimeException _) {
            return null;
        }
    }

    /** Best-effort POST /shutdown for a process we hold no handle to. Returns the status, or {@link #NO_ANSWER}. */
    private int evict() {
        var call = HttpFactories.general().newCall(new Request.Builder()
                .url(baseUrl() + "/shutdown")
                .header(AUTH_HEADER, authToken())
                .post(RequestBody.create(new byte[0]))
                .build());
        call.timeout().timeout(5, TimeUnit.SECONDS);
        try (var resp = call.execute()) {
            resp.body().bytes();
            return resp.code();
        } catch (IOException _) {
            return NO_ANSWER; // it may have died mid-response; the respawn path handles the rest
        }
    }

    /** Drain {@code in}, the child's stderr when {@code stderrTail} is given, which then keeps its last non-blank line. */
    private static void drain(InputStream in, @Nullable StderrTail stderrTail) {
        try (var r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                // The sidecar (and uv/torch/http.server) write normal operational logs to
                // stderr by convention — it's not an error stream here — so drain stderr at
                // INFO and stdout at DEBUG. The thread name is the attribution.
                if (stderrTail != null) {
                    if (!line.isBlank()) stderrTail.lastLine = line;
                    Logger.info("%s", line);
                } else {
                    Logger.debug("%s", line);
                }
            }
        } catch (IOException _) {
            /* process closed — normal on stop/idle-exit */
        }
    }

    /**
     * Stop the sidecar if running. {@code destroy()} for a clean exit,
     * {@code destroyForcibly()} if it doesn't go within 2s.
     *
     * <p>JCLAW-830: takes only the short {@link #procLock} to bump
     * {@code stopGeneration} and unpublish the process fields, then does the
     * (up-to-2s) terminate <em>outside</em> the lock. It never touches
     * {@code startLock}, so it never stalls behind an in-flight spawn's health
     * poll. The generation bump makes a spawn racing this stop orphan-free: a
     * spawn that has not yet published sees the changed generation and kills its
     * own child; one that has published is the process we terminate here.
     */
    public void stop() {
        Process p;
        Thread out;
        Thread err;
        synchronized (procLock) {
            stopGeneration++;
            p = process;
            out = outDrain;
            err = errDrain;
            process = null;
            outDrain = null;
            errDrain = null;
        }
        // p == null: nothing published. Either nothing was running, or a spawn is
        // mid-launch — the generation bump above makes it abort and kill its child.
        if (p == null) return;
        p.destroy();
        try {
            if (!p.waitFor(Duration.ofSeconds(2))) {
                p.destroyForcibly();
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
        if (out != null) out.interrupt();
        if (err != null) err.interrupt();
    }
}
