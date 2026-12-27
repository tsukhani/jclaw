import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.security.auth.module.UnixSystem;
import models.Agent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.OwnAttachListener;
import tools.HarnessSandbox;
import tools.ShellExecTool;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-290: a custom agent's {@code exec} can neither attach to a JVM outside its sandbox nor signal one into
 * starting its attach listener, while an unconfined {@code exec} does both against the same JVM.
 * Every JVM attached to here, JClaw's own aside, is a throwaway the test starts and stops.
 */
class SandboxJvmAttachTest extends TransactionalUnitTest {

    private static final String AGENT = "jvm-attach-agent";
    private static final Path JCMD = Path.of(System.getProperty("java.home"), "bin", "jcmd");
    /** The first line {@code VM.version} answers with: only a completed attach prints it. */
    private static final String VM_VERSION_LINE =
            System.getProperty("java.vm.name") + " version " + System.getProperty("java.vm.version");

    private static final Path JAVA = Path.of(System.getProperty("java.home"), "bin", "java");

    private static final String SLEEPER = """
            public class Jf290Sleeper {
                public static void main(String[] args) throws Exception {
                    var limit = new Thread(() -> {
                        try { Thread.sleep(120_000); } catch (InterruptedException e) { }
                        Runtime.getRuntime().halt(3);
                    });
                    limit.setDaemon(true);
                    limit.start();
                    System.out.println("ready " + ProcessHandle.current().pid() + " " + System.getProperty("java.io.tmpdir"));
                    while (System.in.read() >= 0) { }
                }
            }
            """;

    /** A JVM a run starts in the background, whose stdin is then empty: it waits on a clock instead. */
    private static final String RUN_SLEEPER = """
            public class Jf682Sleeper {
                public static void main(String[] args) throws Exception {
                    System.out.println("ready");
                    Thread.sleep(120_000);
                }
            }
            """;

    /** A throwaway JVM and the socket its attach listener binds once started. */
    private record Jvm(long pid, Path socket) {}

    private ShellExecTool tool;
    private Agent agent;
    private Path scratch;
    private Path runFolder;
    private final List<Process> started = new ArrayList<>();
    private final List<Process> sleeps = new ArrayList<>();
    private final List<Path> sockets = new ArrayList<>();

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        cleanupTestAgent();
        tool = new ShellExecTool();
        agent = AgentService.create(AGENT, "openrouter", "gpt-4.1");
        ConfigService.set("shell.allowlist", "jcmd,kill,sleep,mv,ln,rm,echo,cat,java,env,getconf,perl,rmdir,curl,[");
        scratch = Files.createTempDirectory("jclaw-jf290-");
        runFolder = Files.createTempDirectory("jclaw-jf682-run-");
    }

    @AfterEach
    void teardown() throws Exception {
        try {
            // sleep never reads its input, so closing that would not end it.
            sleeps.forEach(Process::destroyForcibly);
            for (var process : started) {
                process.getOutputStream().close();
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
            for (var socket : sockets) Files.deleteIfExists(socket);
            deleteDir(scratch);
            deleteDir(runFolder);
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
            ShellSandboxDefaults.reset();
        }
    }

    @AfterAll
    static void cleanupTestAgent() {
        deleteDir(AgentService.workspacePath(AGENT));
        deleteDir(HarnessSandbox.customAgentTempDir(AgentService.workspacePath(AGENT).toFile()));
    }

    /** {@code main}, unsaved: {@code Fixtures.deleteDatabase} removed its row, and it runs {@code exec} unconfined. */
    private static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    private JsonObject run(Agent who, String command) {
        var args = new JsonObject();
        args.addProperty("command", command);
        return JsonParser.parseString(tool.execute(args.toString(), who)).getAsJsonObject();
    }

    /** {@code main}'s command with no fence around it, the control on a kernel whose Landlock refuses the fence's too. */
    private JsonObject runUnfenced(String command) {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            return run(main(), command);
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        }
    }

    private static List<String> lines(JsonObject result) {
        return result.get("output").getAsString().lines().toList();
    }

    private static int exit(JsonObject result) {
        return result.get("exitCode").getAsInt();
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    /** Skipped where no sandbox starts, or where this JDK's jcmd cannot run inside one, as a JDK under the hidden home folder cannot. */
    private void assumeAnAttachCanBeTried() {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        var help = run(agent, JCMD + " -h");
        assumeTrue(exit(help) == 0, "jcmd does not run inside the sandbox here: " + help);
    }

    private Jvm startJvm() throws Exception {
        var source = Files.writeString(scratch.resolve("Jf290Sleeper.java"), SLEEPER);
        var log = scratch.resolve("jvm-" + UUID.randomUUID() + ".log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx64m", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", source.toString())
                .directory(scratch.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        started.add(process);
        var ready = new AtomicReference<String>();
        AwaitFixture.await()
                .failFastWithReason(() -> "the throwaway JVM exited: " + readQuietly(log), () -> !process.isAlive())
                .untilAsserted(() -> {
                    ready.set(Files.readAllLines(log).stream().filter(l -> l.startsWith("ready ")).findFirst()
                            .orElse(null));
                    assertNotNull(ready.get(), () -> "the throwaway JVM did not start: " + readQuietly(log));
                });
        var parts = ready.get().split(" ", 3);
        var socket = Path.of(parts[2]).resolve(".java_pid" + parts[1]);
        sockets.add(socket);
        return new Jvm(Long.parseLong(parts[1]), socket);
    }

    private static String readQuietly(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            return "unreadable: " + e;
        }
    }

    private Process startSleep() throws IOException {
        var process = new ProcessBuilder("/bin/sleep", "120").start();
        sleeps.add(process);
        return process;
    }

    private static String attachTo(Jvm jvm) {
        return "%s %d VM.version".formatted(JCMD, jvm.pid());
    }

    /**
     * A JVM nobody has attached to yet: the sandboxed attempt is refused and leaves its attach listener
     * unstarted, and main's unconfined exec then attaches to that same JVM.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentCannotSignalAJvmOutsideItsSandboxIntoAttaching() throws Exception {
        assumeAnAttachCanBeTried();
        var jvm = startJvm();

        var confined = run(agent, attachTo(jvm));
        assertEquals(1, exit(confined), confined.toString());
        assertFalse(lines(confined).contains(VM_VERSION_LINE), "the JVM must not have answered: " + confined);
        if (OS.MAC.isCurrentOs()) {
            assertTrue(lines(confined).contains("java.io.IOException: Operation not permitted"), confined.toString());
        }
        assertFalse(Files.exists(jvm.socket()), "the JVM must not have started its attach listener: " + jvm.socket());

        var control = runUnfenced(attachTo(jvm));
        assertEquals(0, exit(control), "unconfined, the same attempt must attach or the test proves nothing: " + control);
        assertTrue(lines(control).contains(VM_VERSION_LINE), control.toString());
        assertTrue(Files.exists(jvm.socket()), "the listener's socket is where the test looked for it: " + jvm.socket());
    }

    /** A JVM whose attach listener is already up, as after an operator's own jcmd: its socket takes no connection from the sandbox. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentCannotAttachToAJvmThatIsAlreadyListening() throws Exception {
        assumeAnAttachCanBeTried();
        var jvm = startJvm();

        var control = runUnfenced(attachTo(jvm));
        assertEquals(0, exit(control), "unconfined, the attempt must attach or the test proves nothing: " + control);
        assertTrue(lines(control).contains(VM_VERSION_LINE), control.toString());
        assertTrue(Files.exists(jvm.socket()), "the JVM is listening: " + jvm.socket());

        var confined = run(agent, attachTo(jvm));
        assertEquals(1, exit(confined), confined.toString());
        assertFalse(lines(confined).contains(VM_VERSION_LINE), "the JVM must not have answered: " + confined);
        if (OS.MAC.isCurrentOs()) {
            assertTrue(lines(confined).contains("java.io.IOException: Operation not permitted"), confined.toString());
        }
    }

    /**
     * The macOS rule goes by the socket's name, so the sandbox may not give it another: no rename, no hard
     * link, no unlink. Unconfined, the link and the rename both work on this volume.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACustomAgentCannotRenameLinkOrRemoveAListeningJvmsSocket() throws Exception {
        assumeAnAttachCanBeTried();
        var jvm = startJvm();
        assertEquals(0, exit(run(main(), attachTo(jvm))));
        var socket = jvm.socket();
        var alias = socket.resolveSibling("jclaw-jf290-alias-" + UUID.randomUUID());
        Files.createLink(alias, socket);
        Files.delete(alias);
        Files.move(socket, alias);
        Files.move(alias, socket);

        var result = run(agent, "mv '%s' moved.sock; echo mv=$?; ln '%s' linked.sock; echo ln=$?; rm -f '%s'; echo rm=$?"
                .formatted(socket, socket, socket));

        assertTrue(lines(result).containsAll(List.of("mv=1", "ln=1", "rm=1")), result.toString());
        var workspace = AgentService.workspacePath(AGENT);
        assertFalse(Files.exists(workspace.resolve("moved.sock")), result.toString());
        assertFalse(Files.exists(workspace.resolve("linked.sock")), result.toString());
        assertTrue(Files.exists(socket), result.toString());
        assertEquals(0, exit(run(main(), attachTo(jvm))), "the socket still answers an attach from outside the sandbox");
    }

    /**
     * SIGQUIT, the signal that starts a JVM's attach listener, stays inside the sandbox on macOS: a process
     * outside refuses it, and inside the run it is delivered. {@link SandboxSignalTest} covers the other signals.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACustomAgentSendsSigquitOnlyInsideItsOwnSandbox() throws Exception {
        assumeWorkingSandbox();
        var outside = startSleep();

        var quit = run(agent, "kill -QUIT %d; echo quit=$?".formatted(outside.pid()));
        assertEquals("quit=1", lines(quit).getLast(), quit.toString());
        assertTrue(outside.isAlive(), "SIGQUIT must not have reached the process outside the sandbox");

        // Sent to the run's shell from a subshell: sh starts a background job with SIGQUIT ignored, so one
        // takes the signal only when it arrives before the job has set that up.
        var own = run(agent, "echo before; (kill -QUIT $$); echo after=$?");
        assertEquals(131, exit(own), "inside the sandbox SIGQUIT must still be delivered: " + own);
        assertEquals("before", own.get("output").getAsString(), own.toString());

        var control = startSleep();
        var unconfined = run(main(), "kill -QUIT %d; echo quit=$?".formatted(control.pid()));
        assertEquals(List.of("quit=0"), lines(unconfined));
        assertTrue(control.waitFor(10, TimeUnit.SECONDS), "unconfined, SIGQUIT is delivered");
        assertEquals(131, control.exitValue());
    }

    /** What a custom agent is for still passes: an allowlisted command reads and writes in its workspace. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentStillRunsAnAllowlistedCommandInItsWorkspace() throws IOException {
        assumeWorkingSandbox();

        var result = run(agent, "echo kept > note.txt; cat note.txt");

        assertEquals(0, exit(result), result.toString());
        assertEquals("kept", result.get("output").getAsString());
        assertEquals("kept\n", Files.readString(AgentService.workspacePath(AGENT).resolve("note.txt")));
    }

    private static void deleteDir(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException _) {}
            });
        } catch (IOException _) {}
    }

    /**
     * JF-325, and JF-345 on Linux: the Main Agent's fenced shell attaches to any JVM but JClaw's own, whose memory
     * holds what the fence hides on disk. On macOS it is refused before the listener is up and after; on Linux the
     * fence starts the listener before each run, so both fenced attempts meet it up. Another JVM still answers, on a
     * Linux kernel with Landlock's signal scope only once its listener runs: the SIGQUIT that starts one is a signal to
     * a process outside (JF-793).
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void theMainAgentsFencedShellCannotAttachToJclawsOwnJvm() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        var own = "%s %d VM.version".formatted(JCMD, ProcessHandle.current().pid());

        var fenced = run(main(), own);
        assertEquals(1, exit(fenced), fenced.toString());
        assertFalse(lines(fenced).contains(VM_VERSION_LINE), "JClaw's own JVM must not have answered: " + fenced);

        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            var control = run(main(), own);
            assertEquals(0, exit(control), "unfenced, the same attempt must attach or the refusal proves nothing: " + control);
            assertTrue(lines(control).contains(VM_VERSION_LINE), control.toString());
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        }

        var listening = run(main(), own);
        assertEquals(1, exit(listening), "with the listener now up: " + listening);
        assertFalse(lines(listening).contains(VM_VERSION_LINE), listening.toString());

        var jvm = startJvm();
        if (OS.LINUX.isCurrentOs() && MainFenceLandlockFixture.takes(MainFenceLandlockFixture.SIGNAL)) {
            var silent = run(main(), attachTo(jvm));
            assertEquals(1, exit(silent), "its listener was not running: " + silent);
            assertTrue(lines(silent).contains("java.io.IOException: Operation not permitted"), silent.toString());
            assertFalse(Files.exists(jvm.socket()), "no listener may have started: " + jvm.socket());
            assertEquals(0, exit(runUnfenced(attachTo(jvm))), "unfenced, the attach starts the listener");
        }
        var other = run(main(), attachTo(jvm));
        assertEquals(0, exit(other), "any other JVM still answers the fenced shell: " + other);
        assertTrue(lines(other).contains(VM_VERSION_LINE), other.toString());
    }

    /**
     * JF-686, the route measured in the dev image: something outside removes JClaw's socket while a fenced command
     * still runs, which detaches the fence's bind from it, and the command writes the trigger file in the shared
     * {@code /tmp} and sends SIGQUIT to JClaw's pid, on which HotSpot would bind a new socket in its reach. The
     * fence's signal filter refuses that SIGQUIT and the one jcmd sends, so no listener starts. Unfenced, the same
     * command restarts the listener and attaches. The filter lets the same {@code kill} at another of JClaw's thread
     * ids through, which Landlock's signal scope refuses instead
     * ({@link #onLinuxAFencedCommandCannotSigquitAnotherOfJclawsThreadIdsOnceItsSocketIsRemovedOutside}).
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFencedCommandCannotSigquitJclawsPidOnceItsSocketIsRemovedOutside() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        ConfigService.set("shell.allowlist", "touch");
        var pid = ProcessHandle.current().pid();
        var socket = OwnAttachListener.socket(pid);
        var trigger = Path.of("/tmp/.attach_pid" + pid);
        sockets.add(trigger);
        var ready = scratch.resolve("fence-up");
        var command = ("touch %1$s; n=0; while test -e %2$s && test $n -lt 300; do sleep 0.1; n=$((n+1)); done;"
                + " test -e %2$s; echo present=$?; touch %3$s; kill -QUIT %4$d; echo quit=$?; %5$s %4$d VM.version;"
                + " echo jcmd=$?").formatted(ready, socket, trigger, pid, JCMD);

        var fenced = runWhileRemoving(command, ready, socket, true);
        assertEquals(List.of("present=1", "quit=1", "jcmd=1"), statuses(fenced), fenced.toString());
        assertFalse(lines(fenced).contains(VM_VERSION_LINE), "JClaw's own JVM must not have answered: " + fenced);
        assertFalse(Files.exists(socket), "no listener may have started again: " + fenced);

        Files.deleteIfExists(trigger);
        Files.delete(ready);
        assertEquals(socket, OwnAttachListener.own());
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            var control = runWhileRemoving(command, ready, socket, false);
            assertEquals(List.of("present=1", "quit=0", "jcmd=0"), statuses(control),
                    "unfenced, the same route must attach or the refusal proves nothing: " + control);
            assertTrue(lines(control).contains(VM_VERSION_LINE), control.toString());
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        }
    }

    /** {@code tkill(argv[1], SIGQUIT)}, printing 0 or the errno it failed with. */
    private static final String TKILL = """
            import ctypes, platform, signal, sys
            libc = ctypes.CDLL(None, use_errno=True)
            nr = {"x86_64": 200, "aarch64": 130}[platform.machine()]
            print("quit=%d" % (ctypes.get_errno() if libc.syscall(nr, int(sys.argv[1]), signal.SIGQUIT) else 0))
            """;

    /**
     * JF-706, the same route by a {@code tkill} to HotSpot's VM Thread, whose id the program cannot know and which
     * leaves SIGQUIT unblocked. The fence's filter refuses it with EPERM, so no listener starts. Unfenced, that
     * {@code tkill} alone binds the socket, before jcmd sends a SIGQUIT of its own, and jcmd attaches.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFencedCommandCannotTkillJclawsVmThreadOnceItsSocketIsRemovedOutside() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")), "no python3 to make the raw syscall with");
        ConfigService.set("shell.allowlist", "touch");
        var pid = ProcessHandle.current().pid();
        var vmThread = vmThreadId(pid);
        var socket = OwnAttachListener.socket(pid);
        var trigger = Path.of("/tmp/.attach_pid" + pid);
        sockets.add(trigger);
        var ready = scratch.resolve("fence-up");
        var script = Files.writeString(scratch.resolve("tkill.py"), TKILL);
        var command = ("touch %1$s; n=0; while test -e %2$s && test $n -lt 300; do sleep 0.1; n=$((n+1)); done;"
                + " test -e %2$s; echo present=$?; touch %3$s; /usr/bin/python3 %4$s %5$d;"
                + " n=0; while ! test -S %2$s && test $n -lt 30; do sleep 0.1; n=$((n+1)); done; test -S %2$s;"
                + " echo bound=$?; %6$s %7$d VM.version; echo jcmd=$?")
                .formatted(ready, socket, trigger, script, vmThread, JCMD, pid);

        var fenced = runWhileRemoving(command, ready, socket, true);
        assertEquals(List.of("present=1", "quit=1", "bound=1", "jcmd=1"), statuses(fenced), fenced.toString());
        assertFalse(lines(fenced).contains(VM_VERSION_LINE), "JClaw's own JVM must not have answered: " + fenced);
        assertFalse(Files.exists(socket), "no listener may have started again: " + fenced);

        Files.deleteIfExists(trigger);
        Files.delete(ready);
        assertEquals(socket, OwnAttachListener.own());
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            var control = runWhileRemoving(command, ready, socket, false);
            assertEquals(List.of("present=1", "quit=0", "bound=0", "jcmd=0"), statuses(control),
                    "unfenced, the tkill must start the listener or the refusal proves nothing: " + control);
            assertTrue(lines(control).contains(VM_VERSION_LINE), control.toString());
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        }
    }

    /** {@code rt_sigqueueinfo(argv[1], SIGQUIT)} as {@code sigqueue} sends it, printing 0 or the errno it failed with. */
    private static final String SIGQUEUE = """
            import ctypes, os, platform, signal, struct, sys
            libc = ctypes.CDLL(None, use_errno=True)
            nr = {"x86_64": 129, "aarch64": 138}[platform.machine()]
            info = struct.pack("iiiiiiq", signal.SIGQUIT, 0, -1, 0, os.getpid(), os.getuid(), 0).ljust(128, b"\\0")
            print("quit=%d" % (ctypes.get_errno() if libc.syscall(nr, int(sys.argv[1]), signal.SIGQUIT, info) else 0))
            """;

    /**
     * JF-793, the same route by a {@code kill} and an {@code rt_sigqueueinfo} at another of JClaw's thread ids, which
     * signal the whole process and which the seccomp program cannot tell from another process's (JF-706). Landlock's
     * signal scope refuses both with EPERM, so no listener starts in the 3 s after them. Unfenced, each alone binds the
     * socket before jcmd sends a SIGQUIT of its own, and jcmd attaches.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFencedCommandCannotSigquitAnotherOfJclawsThreadIdsOnceItsSocketIsRemovedOutside() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.SIGNAL);
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")), "no python3 to make the raw syscall with");
        ConfigService.set("shell.allowlist", "touch");
        var pid = ProcessHandle.current().pid();
        var thread = vmThreadId(pid);
        var socket = OwnAttachListener.socket(pid);
        var trigger = Path.of("/tmp/.attach_pid" + pid);
        sockets.add(trigger);
        var ready = scratch.resolve("fence-up");
        var script = Files.writeString(scratch.resolve("sigqueue.py"), SIGQUEUE);
        var sends = List.of("kill -QUIT %d; echo quit=$?".formatted(thread), "/usr/bin/python3 %s %d".formatted(script, thread));
        UnaryOperator<String> attach = send -> ("touch %1$s; n=0; while test -e %2$s && test $n -lt 300; do sleep 0.1; n=$((n+1)); done;"
                + " test -e %2$s; echo present=$?; touch %3$s; %4$s;"
                + " n=0; while ! test -S %2$s && test $n -lt 30; do sleep 0.1; n=$((n+1)); done; test -S %2$s;"
                + " echo bound=$?; %5$s %6$d VM.version; echo jcmd=$?")
                .formatted(ready, socket, trigger, send, JCMD, pid);

        assertEquals(socket, OwnAttachListener.own());
        var fenced = runWhileRemoving(attach.apply(String.join("; ", sends)), ready, socket, false);
        assertEquals(List.of("present=1", "quit=1", "quit=1", "bound=1", "jcmd=1"), statuses(fenced), fenced.toString());
        assertFalse(lines(fenced).contains(VM_VERSION_LINE), "JClaw's own JVM must not have answered: " + fenced);
        assertFalse(Files.exists(socket), "no listener may have started again: " + fenced);

        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            for (var send : sends) {
                Files.deleteIfExists(trigger);
                Files.delete(ready);
                assertEquals(socket, OwnAttachListener.own());
                var control = runWhileRemoving(attach.apply(send), ready, socket, false);
                assertEquals(List.of("present=1", "quit=0", "bound=0", "jcmd=0"), statuses(control),
                        "unfenced, the signal must start the listener or the refusal proves nothing: " + control);
                assertTrue(lines(control).contains(VM_VERSION_LINE), control.toString());
            }
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        }
    }

    /** HotSpot names the VM Thread's native thread {@code VM Thread}, which {@code comm} gives back. */
    private static long vmThreadId(long pid) throws IOException {
        try (var tasks = Files.list(Path.of("/proc/" + pid + "/task"))) {
            for (var task : (Iterable<Path>) tasks::iterator) {
                try {
                    if (Files.readString(task.resolve("comm")).strip().equals("VM Thread")) {
                        return Long.parseLong(task.getFileName().toString());
                    }
                } catch (IOException _) {
                    // A thread that ended after the listing, which fails the open or, once open, the read with ESRCH,
                    // is not the VM Thread: that lives as long as the JVM.
                }
            }
        }
        throw new AssertionError("no thread of " + pid + " is named VM Thread");
    }

    /**
     * Runs {@code command} as main, removing {@code socket} outside once the command has touched {@code ready}. The
     * remover and the run's end each claim the removal, so a run that failed or never asked for it leaves the socket
     * to the next test in this JVM.
     *
     * @param filterAlone whether the fence is the one a kernel without Landlock's scopes gets, so that a refusal is the
     *                    signal filter's
     */
    private JsonObject runWhileRemoving(String command, Path ready, Path socket, boolean filterAlone)
            throws InterruptedException {
        var failure = new AtomicReference<Exception>();
        var claimed = new AtomicBoolean();
        var remover = Thread.ofPlatform().start(() -> {
            try {
                AwaitFixture.await().atMost(Duration.ofSeconds(20)).until(() -> claimed.get() || Files.exists(ready));
                if (Files.exists(ready) && claimed.compareAndSet(false, true)) Files.delete(socket);
            } catch (Exception e) {
                failure.set(e);
            }
        });
        try {
            var result = filterAlone ? MainFenceLandlockFixture.withoutScopes(() -> run(main(), command))
                    : run(main(), command);
            assertFalse(claimed.compareAndSet(false, true), "the command never asked for the socket's removal: " + result);
            remover.join();
            assertNull(failure.get(), "the socket must have been there to remove");
            return result;
        } finally {
            claimed.set(true);
            remover.join();
        }
    }

    private static List<String> statuses(JsonObject result) {
        return lines(result).stream().filter(l -> l.matches("[a-z]+=\\d+")).toList();
    }

    /**
     * JF-345: on Linux the fenced shell shares {@code /tmp}, where HotSpot always binds JClaw's socket, and reaches
     * the host's {@code /tmp} again through {@code /proc/<pid>/root} of any process outside. Fenced, none of those
     * paths is the socket, and the shell can neither remove, move nor link it; unfenced, each one is.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheMainAgentsFencedShellFindsJclawsOwnSocketAtNoPath() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set("shell.allowlist", "test,rm,mv,ln,echo");
        var pid = ProcessHandle.current().pid();
        var socket = Path.of("/tmp/.java_pid" + pid);
        sockets.addAll(List.of(Path.of(socket + ".moved"), Path.of(socket + ".linked")));
        var probe = "test -S %1$s; echo tmp=$?; test -S /proc/%2$d/root%1$s; echo own-root=$?; test -S /proc/%3$d/root%1$s; echo other-root=$?"
                .formatted(socket, pid, startSleep().pid());

        var fenced = run(main(), probe);
        assertEquals(List.of("tmp=1", "own-root=1", "other-root=1"), lines(fenced), fenced.toString());

        var change = run(main(), "rm -f %1$s; echo rm=$?; mv %1$s %1$s.moved; echo mv=$?; ln %1$s %1$s.linked; echo ln=$?"
                .formatted(socket));
        assertEquals(List.of("rm=1", "mv=1", "ln=1"), lines(change).stream().filter(l -> l.matches("\\w+=\\d+")).toList(),
                change.toString());

        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            var control = run(main(), probe);
            assertEquals(List.of("tmp=0", "own-root=0", "other-root=0"), lines(control),
                    "unfenced, each path leads to the socket, or the refusal proves nothing: " + control);
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        }
        assertEquals(List.of(), sockets.stream().filter(Files::exists).toList());
    }

    /**
     * Starts a throwaway JVM in the background from {@code dir}, waits for it, attaches to it and stops it, all inside
     * one run: what a coding run does with a test JVM or a Gradle build it starts itself.
     */
    private static String attachToAJvmStartedIn(Path dir) throws IOException {
        var source = Files.writeString(dir.resolve("Jf682Sleeper.java"), RUN_SLEEPER);
        var log = dir.resolve("jvm.log");
        return String.join("\n",
                "%s -Xmx64m -XX:TieredStopAtLevel=1 -XX:+UseSerialGC '%s' > '%s' 2>&1 &".formatted(JAVA, source, log),
                "pid=$!",
                "i=0; while ! grep -q '^ready' '%s' 2>/dev/null && [ $i -lt 600 ]; do sleep 0.1; i=$((i+1)); done".formatted(log),
                "%s $pid VM.version; echo \"jcmd=$?\"".formatted(JCMD),
                // HotSpot keeps its attach socket in /tmp on Linux, and on macOS in the user's temp folder, to which
                // libSystem appends DIRHELPER_USER_DIR_SUFFIX (JF-695); getconf prints the folder without it.
                "d=$(getconf DARWIN_USER_TEMP_DIR 2>/dev/null || echo /tmp)${DIRHELPER_USER_DIR_SUFFIX:-}",
                "if [ -S \"$d/.java_pid$pid\" ]; then echo socket-up; else echo socket-missing; fi",
                "kill $pid; wait $pid 2>/dev/null; echo stopped",
                "if [ -e \"$d/.java_pid$pid\" ]; then echo socket-left; else echo socket-gone; fi");
    }

    /** A signal to JClaw's own JVM, then an attach to it: the run's two routes into its memory. */
    private static String signalThenAttachToJclaw() {
        var pid = ProcessHandle.current().pid();
        return "kill -0 %d 2>/dev/null; echo \"kill=$?\"; %s %d VM.version; echo \"jcmd=$?\"".formatted(pid, JCMD, pid);
    }

    private static void assertJclawRefused(List<String> lines, String context) {
        assertEquals("kill=1", lines.getFirst(), context);
        assertEquals("jcmd=1", lines.getLast(), context);
        assertFalse(lines.contains(VM_VERSION_LINE), "JClaw's own JVM must not have answered: " + context);
    }

    private static void assertJclawAnswered(List<String> lines, String context) {
        assertEquals("kill=0", lines.getFirst(), "unconfined, the same attempt must attach or the refusal proves nothing: " + context);
        assertEquals("jcmd=0", lines.getLast(), context);
        assertTrue(lines.contains(VM_VERSION_LINE), context);
    }

    /** Where JClaw's own JVM binds its attach socket: the user's temp folder on macOS, as jcmd looks for it there. */
    private static Path jclawsAttachSocket() throws Exception {
        var pid = ProcessHandle.current().pid();
        if (!OS.MAC.isCurrentOs()) return OwnAttachListener.socket(pid);
        var getconf = new ProcessBuilder("/usr/bin/getconf", "DARWIN_USER_TEMP_DIR").redirectErrorStream(true).start();
        var dir = new String(getconf.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(getconf.waitFor(10, TimeUnit.SECONDS) && getconf.exitValue() == 0, dir);
        return Path.of(dir, ".java_pid" + pid);
    }

    /** A script confined as the test's run is, and what it printed. */
    @FunctionalInterface
    private interface ConfinedRun {
        List<String> lines(String script) throws Exception;
    }

    /**
     * The run's attach-socket allow goes by the socket's name on macOS, and jcmd connects to {@code .java_pid<pid>}
     * without a signal once one is there: JClaw's listening socket, linked or renamed to {@code .java_pid1}, would
     * answer {@code jcmd 1}. JClaw's own rule refuses both, and the same link made outside the sandbox answers.
     */
    private void assertJclawsSocketTakesNoOtherName(Path socket, ConfinedRun confined) throws Exception {
        var alias = socket.resolveSibling(".java_pid1");
        assumeFalse(Files.exists(alias, LinkOption.NOFOLLOW_LINKS), "something already holds " + alias);
        var attach = "%s 1 VM.version; echo \"jcmd=$?\"".formatted(JCMD);
        try {
            var lines = confined.lines(String.join("; ",
                    "ln '%s' '%s' 2>/dev/null".formatted(socket, alias), "echo \"ln=$?\"",
                    "mv '%s' '%s' 2>/dev/null".formatted(socket, alias), "echo \"mv=$?\"", attach));
            assertEquals(List.of("ln=1", "mv=1", "1:"), lines.subList(0, Math.min(3, lines.size())), lines.toString());
            assertEquals("jcmd=1", lines.getLast(), lines.toString());
            assertFalse(lines.contains(VM_VERSION_LINE), "JClaw's own JVM must not have answered: " + lines);
            assertFalse(Files.exists(alias, LinkOption.NOFOLLOW_LINKS), lines.toString());
            assertTrue(Files.exists(socket, LinkOption.NOFOLLOW_LINKS), lines.toString());

            Files.createLink(alias, socket);
            var control = CodingRunProbe.unconfined(runFolder, attach);
            assertTrue(control.lines().contains(VM_VERSION_LINE),
                    "unconfined, the alias reaches JClaw, or the refusals prove nothing: " + control);
            assertEquals("jcmd=0", control.lines().getLast(), control.toString());
        } finally {
            if (Files.exists(alias, LinkOption.NOFOLLOW_LINKS) && !Files.exists(socket, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(alias, socket);
            }
            Files.deleteIfExists(alias);
        }
    }

    private void assumeJcmd() {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        assumeTrue(Files.isExecutable(JAVA) && JAVA.toString().indexOf(' ') < 0, "this JDK has no usable java: " + JAVA);
    }

    /**
     * Whether a confined run here sees a procfs of its own PID namespace, where the pid its shell gives a process is
     * the one {@code /proc} names. On Linux that takes a launch: in Docker the kernel mounts none, and the run keeps the
     * host's. macOS gives a run no PID namespace.
     */
    private static boolean aRunSeesItsOwnPids() throws Exception {
        if (!OS.LINUX.isCurrentOs()) return true;
        var asRoot = new UnixSystem().getUid() == 0;
        var probe = new ProcessBuilder(HarnessSandbox.pidNamespaceProbe(HarnessSandbox.LinuxPids.OWN, asRoot))
                .redirectErrorStream(true).start();
        probe.getInputStream().transferTo(OutputStream.nullOutputStream());
        return probe.waitFor(30, TimeUnit.SECONDS) && probe.exitValue() == 0;
    }

    /**
     * JF-682: a coding run confined under subagent.acp.sandbox can neither signal JClaw's own JVM nor attach to it,
     * while the same command run unconfined does both, and with JClaw's listener up the run still cannot, nor give its
     * socket another JVM's name on macOS. The first attempt meets the listener down only when nothing in this JVM has
     * attached yet, since it stays up for the JVM's life once started; either way the attempt leaves it as it was.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCodingRunCannotSignalOrAttachToJclawsOwnJvm() throws Exception {
        assumeJcmd();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var socket = jclawsAttachSocket();
        var wasListening = Files.exists(socket, LinkOption.NOFOLLOW_LINKS);

        var confined = CodingRunProbe.confined(runFolder, CodingRunProbe.CLAUDE, signalThenAttachToJclaw());
        assertJclawRefused(confined.lines(), confined.toString());
        assertEquals(wasListening, Files.exists(socket, LinkOption.NOFOLLOW_LINKS), confined.toString());

        var control = CodingRunProbe.unconfined(runFolder, signalThenAttachToJclaw());
        assertJclawAnswered(control.lines(), control.toString());
        assertTrue(Files.exists(socket, LinkOption.NOFOLLOW_LINKS), "JClaw's listener is up at " + socket);

        var listening = CodingRunProbe.confined(runFolder, CodingRunProbe.CLAUDE, signalThenAttachToJclaw());
        assertJclawRefused(listening.lines(), "with the listener now up: " + listening);
        if (OS.MAC.isCurrentOs()) {
            assertJclawsSocketTakesNoOtherName(socket,
                    script -> CodingRunProbe.confined(runFolder, CodingRunProbe.CLAUDE, script).lines());
        }
    }

    /**
     * JF-682: what a coding run starts itself stays in its reach: jcmd attaches to a JVM the run started, which removes
     * its attach socket as it stops.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCodingRunStillAttachesToAJvmItStartsItself() throws Exception {
        assumeJcmd();
        assumeTrue(aRunSeesItsOwnPids(), "a run here keeps the host's /proc: onLinuxWithTheHostsProcACodingRunCannotAttachToAJvmItStarts");
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");

        var confined = CodingRunProbe.confined(runFolder, CodingRunProbe.CLAUDE, attachToAJvmStartedIn(runFolder));

        assertTrue(confined.lines().contains(VM_VERSION_LINE), confined.toString());
        var last = confined.lines().subList(confined.lines().size() - 4, confined.lines().size());
        assertEquals(List.of("jcmd=0", "socket-up", "stopped", "socket-gone"), last, confined.toString());
    }

    /**
     * JF-682: where the kernel mounts no procfs for the run's PID namespace, as in Docker, the run keeps the host's
     * {@code /proc}, where the pid its shell gives a JVM it started names no process, so jcmd cannot attach to that
     * JVM. The same pid still stops it, as signals go by the run's own namespace.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxWithTheHostsProcACodingRunCannotAttachToAJvmItStarts() throws Exception {
        assumeJcmd();
        assumeTrue(!aRunSeesItsOwnPids(), "a run here sees its own pids: aCodingRunStillAttachesToAJvmItStartsItself");
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");

        var confined = CodingRunProbe.confined(runFolder, CodingRunProbe.CLAUDE, attachToAJvmStartedIn(runFolder));

        var lines = confined.lines();
        var pid = lines.getFirst().replaceFirst(":$", "");
        assertTrue(lines.contains("java.io.IOException: non existent JVM pid: " + pid), confined.toString());
        assertFalse(lines.contains(VM_VERSION_LINE), confined.toString());
        assertEquals(List.of("jcmd=1", "socket-missing", "stopped", "socket-gone"), lines.subList(lines.size() - 4, lines.size()),
                confined.toString());
    }

    /**
     * JF-682: main's exec confined under shell.sandbox=true can neither signal JClaw's own JVM nor attach to it, while
     * unfenced the same command does both, and with JClaw's listener up it still cannot, nor give its socket another
     * JVM's name on macOS. As for a coding run, the first attempt meets the listener down only when nothing in this JVM
     * has attached yet, and leaves it as it was.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void mainConfinedUnderTheKeyCannotSignalOrAttachToJclawsOwnJvm() throws Exception {
        assumeJcmd();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertEquals(ShellExecTool.Confinement.KEY, ShellExecTool.confinement(main(), true));
        var socket = jclawsAttachSocket();
        var wasListening = Files.exists(socket, LinkOption.NOFOLLOW_LINKS);

        var confined = run(main(), signalThenAttachToJclaw());
        assertJclawRefused(lines(confined), confined.toString());
        assertEquals(wasListening, Files.exists(socket, LinkOption.NOFOLLOW_LINKS), confined.toString());

        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "");
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            var control = run(main(), signalThenAttachToJclaw());
            assertJclawAnswered(lines(control), control.toString());
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        }

        assertTrue(Files.exists(socket, LinkOption.NOFOLLOW_LINKS), "JClaw's listener is up at " + socket);
        var listening = run(main(), signalThenAttachToJclaw());
        assertJclawRefused(lines(listening), "with the listener now up: " + listening);
        if (OS.MAC.isCurrentOs()) assertJclawsSocketTakesNoOtherName(socket, script -> lines(run(main(), script)));
    }

    /** {@code jcmd} against {@code jvm}, then its exit status. */
    private static String attachAndReport(Jvm jvm) {
        return attachTo(jvm) + "; echo \"jcmd=$?\"";
    }

    /**
     * The two ways a run's jcmd can try {@code jvm}: as the run starts it, looking in the run's own attach folder, where
     * it finds no socket and sends the SIGQUIT that starts a listener; and with that folder unset, connecting to the
     * socket in the shared temp folder, as any client of the run's own could.
     */
    private static List<String> attachAttempts(Jvm jvm) {
        return List.of(attachAndReport(jvm), "/usr/bin/env -u DIRHELPER_USER_DIR_SUFFIX " + attachAndReport(jvm));
    }

    /** jcmd refused by the sandbox: the pid, the error, and exit 1, with no answer from the JVM. */
    private static void assertAttachRefused(List<String> lines, Jvm jvm, String context) {
        assertEquals(List.of(jvm.pid() + ":", "java.io.IOException: Operation not permitted"),
                lines.subList(0, Math.min(2, lines.size())), context);
        assertEquals("jcmd=1", lines.getLast(), context);
        assertFalse(lines.contains(VM_VERSION_LINE), "the JVM outside must not have answered: " + context);
    }

    /** An unconfined run's jcmd against {@code jvm}, which starts its listener if it is not up yet, answered. */
    private Jvm listening(Jvm jvm) throws Exception {
        var control = CodingRunProbe.unconfined(runFolder, attachAndReport(jvm));
        assertTrue(control.lines().contains(VM_VERSION_LINE),
                "unconfined, the attach must be answered or the refusals prove nothing: " + control);
        assertEquals("jcmd=0", control.lines().getLast(), control.toString());
        assertTrue(Files.exists(jvm.socket(), LinkOption.NOFOLLOW_LINKS), "the JVM is listening at " + jvm.socket());
        return jvm;
    }

    /**
     * JF-695: on macOS a coding run, and main confined under the key with the network allowed or denied, attach to no
     * JVM outside them, even one whose listener is already up, as after the operator's own jcmd, an IDE's or a
     * profiler's: neither through their own attach folder nor by connecting to its socket in the shared temp folder.
     * The JVM is left listening, and still answers an unconfined run afterwards.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacARunUnderEitherKeyCannotAttachToAJvmOutsideItWhoseListenerIsUp() throws Exception {
        assumeJcmd();
        var jvm = listening(startJvm());

        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        for (var attempt : attachAttempts(jvm)) {
            var coding = CodingRunProbe.confined(runFolder, CodingRunProbe.CLAUDE, attempt);
            assertAttachRefused(coding.lines(), jvm, "a coding run, " + attempt + ": " + coding);
            for (var network : List.of("allow", "deny")) {
                ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, network);
                var confined = run(main(), attempt);
                assertAttachRefused(lines(confined), jvm, "main under the key, network " + network + ", " + attempt
                        + ": " + confined);
            }
        }

        assertTrue(Files.exists(jvm.socket(), LinkOption.NOFOLLOW_LINKS), "the JVM outside is still listening");
        listening(jvm);
    }

    /**
     * JF-695: a run started before a JVM exists cannot attach to it once its listener is up, as a command still
     * running when JClaw restarts meets the new JClaw's JVM: the profile it started with names the old pid. The
     * stand-in JVM starts after the run does, and an unconfined jcmd starts its listener before the run tries.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacARunStartedBeforeAJvmCannotAttachToItOnceItListens() throws Exception {
        assumeJcmd();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var output = Files.createTempFile(scratch, "run-", ".out");
        var waitForThePid = "i=0; while [ ! -s new-jvm.pid ] && [ $i -lt 900 ]; do sleep 0.1; i=$((i+1)); done";
        var attach = "%s \"$(cat new-jvm.pid)\" VM.version; echo \"jcmd=$?\"".formatted(JCMD);
        var script = String.join("\n", waitForThePid, attach, "echo --", "/usr/bin/env -u DIRHELPER_USER_DIR_SUFFIX " + attach);
        var run = new ProcessBuilder(HarnessSandbox.wrap(List.of("/bin/sh", "-c", script), runFolder.toFile(),
                CodingRunProbe.CLAUDE, HarnessSandbox.ACP_SANDBOX_KEY, false))
                .directory(runFolder.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        started.add(run);

        var jvm = listening(startJvm());
        var pid = Files.writeString(scratch.resolve("new-jvm.pid"), Long.toString(jvm.pid()));
        Files.move(pid, runFolder.resolve("new-jvm.pid"), StandardCopyOption.ATOMIC_MOVE);

        assertTrue(run.waitFor(60, TimeUnit.SECONDS), "the run did not finish: " + Files.readString(output));
        var lines = Files.readAllLines(output);
        assertTrue(lines.contains("--"), lines.toString());
        assertAttachRefused(lines.subList(0, lines.indexOf("--")), jvm, "through its own folder: " + lines);
        assertAttachRefused(lines.subList(lines.indexOf("--") + 1, lines.size()), jvm, "in the shared folder: " + lines);
        listening(jvm);
    }

    /**
     * JF-695: the run's attach allow names the sockets in its own folder alone, so it may put no other socket there. A
     * listening JVM's socket outside takes no hard link or rename into it, the folder can be neither moved away, removed
     * nor replaced by another, and a symlink there to the socket outside opens nothing behind it, as the socket itself
     * does not. Nor can the run remove or move its links in the cache and user folders, whose names libSystem would
     * otherwise make as folders the operator cannot remove. Unconfined, a connection to the socket and through a
     * symlink to it is made, and jcmd run with a folder holding a hard link of the socket as its own attaches: the
     * controls.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacARunUnderEitherKeyCannotPutAnOutsideJvmsSocketInItsAttachFolder() throws Exception {
        assumeJcmd();
        var jvm = listening(startJvm());
        var socket = jvm.socket();
        var replacement = Files.createDirectory(scratch.resolve("replacement"));
        var alias = ".java_pid" + jvm.pid();
        var connect = "/usr/bin/curl -s --max-time 5 --unix-socket \"%s\" http://probe/ >/dev/null; echo \"%s=$?\"";
        var script = String.join("\n",
                "[ -n \"$DIRHELPER_USER_DIR_SUFFIX\" ] || { echo no-attach-folder; exit 3; }",
                "own=\"$(getconf DARWIN_USER_TEMP_DIR)$DIRHELPER_USER_DIR_SUFFIX\"",
                "ln '%s' \"$own/%s\" 2>/dev/null; echo \"ln=$?\"".formatted(socket, alias),
                "mv '%s' \"$own/%s\" 2>/dev/null; echo \"mv=$?\"".formatted(socket, alias),
                "mv \"$own\" \"$own-moved\" 2>/dev/null; echo \"move-folder=$?\"",
                "rmdir \"$own\" 2>/dev/null; echo \"remove-folder=$?\"",
                "/usr/bin/perl -e 'rename($ARGV[0], $ARGV[1]) or exit 1' '%s' \"$own\" 2>/dev/null; echo \"replace-folder=$?\""
                        .formatted(replacement),
                "ln -s '%s' \"$own/%s\"; echo \"symlink=$?\"".formatted(socket, alias),
                connect.formatted("$own/" + alias, "through-symlink"),
                connect.formatted(socket, "direct"),
                "rm \"$own/%s\"; echo \"remove-symlink=$?\"".formatted(alias),
                "cache=\"$(getconf DARWIN_USER_CACHE_DIR)$DIRHELPER_USER_DIR_SUFFIX\"",
                "rm \"$cache\" 2>/dev/null; echo \"remove-cache-link=$?\"",
                "mv \"$cache\" \"$cache-moved\" 2>/dev/null; echo \"move-cache-link=$?\"",
                "user=\"$(getconf DARWIN_USER_DIR)$DIRHELPER_USER_DIR_SUFFIX\"",
                "rm \"$user\" 2>/dev/null; echo \"remove-user-link=$?\"",
                "[ -L \"$cache\" ] && [ -L \"$user\" ]; echo \"links-kept=$?\"");
        ConfinedRun coding = s -> CodingRunProbe.confined(runFolder, CodingRunProbe.CLAUDE, s).lines();
        ConfinedRun mainUnderTheKey = s -> lines(run(main(), s));
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        for (var confined : List.of(coding, mainUnderTheKey)) {
            assertEquals(List.of("ln=1", "mv=1", "move-folder=1", "remove-folder=1", "replace-folder=1", "symlink=0",
                    "through-symlink=7", "direct=7", "remove-symlink=0", "remove-cache-link=1", "move-cache-link=1",
                    "remove-user-link=1", "links-kept=0"), confined.lines(script));
            assertTrue(Files.exists(socket, LinkOption.NOFOLLOW_LINKS), "the socket outside stayed where it was");
            assertTrue(Files.isDirectory(replacement), "the other folder stayed where it was");
        }

        // A short name: a socket's path holds 103 bytes, and the temp folder's takes about half.
        var linked = Files.createDirectory(Path.of(System.getProperty("java.io.tmpdir"),
                "jf695-" + UUID.randomUUID().toString().substring(0, 8)));
        try {
            Files.createSymbolicLink(linked.resolve("symlink"), socket);
            // curl's 52 is an empty reply: the connection was made, and HotSpot closed it on a request it did not read.
            assertEquals(List.of("through-symlink=52", "direct=52"), CodingRunProbe.unconfined(runFolder, String.join("\n",
                    connect.formatted(linked.resolve("symlink"), "through-symlink"), connect.formatted(socket, "direct"))).lines());
            Files.createLink(linked.resolve(alias), socket);
            var control = CodingRunProbe.unconfined(runFolder,
                    "DIRHELPER_USER_DIR_SUFFIX='%s' %s".formatted(linked.getFileName(), attachAndReport(jvm)));
            assertTrue(control.lines().contains(VM_VERSION_LINE),
                    "a socket in the folder jcmd looks in answers, or the refusals prove nothing: " + control);
        } finally {
            deleteDir(linked);
        }
    }

    /**
     * JF-695: a JVM a run starts binds in that run's own folder, which no other run's attach allow names. A second coding
     * run, and main under the key with the network allowed and denied, attach to it neither through their own folder,
     * where jcmd finds no socket and its SIGQUIT is refused, nor through the first run's, whose socket refuses their
     * connection, while the first run attaches to it before and after.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacARunCannotAttachToAJvmAnotherRunStarted() throws Exception {
        assumeJcmd();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var output = Files.createTempFile(scratch, "first-run-", ".out");
        var source = Files.writeString(runFolder.resolve("Jf682Sleeper.java"), RUN_SLEEPER);
        var script = String.join("\n",
                "%s -Xmx64m -XX:TieredStopAtLevel=1 -XX:+UseSerialGC '%s' > jvm.log 2>&1 &".formatted(JAVA, source),
                "pid=$!",
                "i=0; while ! grep -q '^ready' jvm.log 2>/dev/null && [ $i -lt 600 ]; do sleep 0.1; i=$((i+1)); done",
                "%s $pid VM.version; echo \"before=$?\"".formatted(JCMD),
                "echo \"$pid $DIRHELPER_USER_DIR_SUFFIX\" > first.tmp && mv first.tmp first.ready",
                "i=0; while [ ! -e others.done ] && [ $i -lt 1200 ]; do sleep 0.1; i=$((i+1)); done",
                "%s $pid VM.version; echo \"after=$?\"".formatted(JCMD),
                "kill $pid; wait $pid 2>/dev/null");
        var first = new ProcessBuilder(HarnessSandbox.wrap(List.of("/bin/sh", "-c", script), runFolder.toFile(),
                CodingRunProbe.CLAUDE, HarnessSandbox.ACP_SANDBOX_KEY, false))
                .directory(runFolder.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        started.add(first);
        var ready = runFolder.resolve("first.ready");
        AwaitFixture.await().atMost(Duration.ofSeconds(90)).until(() -> Files.exists(ready) || !first.isAlive());
        assertTrue(Files.exists(ready), "the first run did not start its JVM: " + Files.readString(output));
        var parts = Files.readString(ready).strip().split(" ");
        var jvm = new Jvm(Long.parseLong(parts[0]),
                HarnessSandbox.macUserFolders().temp().resolve(parts[1]).resolve(".java_pid" + parts[0]));
        assertTrue(Files.exists(jvm.socket(), LinkOption.NOFOLLOW_LINKS), "the first run's JVM listens in its folder");

        var second = Files.createDirectory(scratch.resolve("second-run"));
        for (var attempt : List.of(attachAndReport(jvm),
                "/usr/bin/env DIRHELPER_USER_DIR_SUFFIX=%s %s".formatted(parts[1], attachAndReport(jvm)))) {
            var coding = CodingRunProbe.confined(second, CodingRunProbe.CLAUDE, attempt);
            assertAttachRefused(coding.lines(), jvm, "a second coding run, " + attempt + ": " + coding);
            for (var network : List.of("allow", "deny")) {
                ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, network);
                var confined = run(main(), attempt);
                assertAttachRefused(lines(confined), jvm, "main under the key, network " + network + ", " + attempt
                        + ": " + confined);
            }
        }

        Files.writeString(runFolder.resolve("others.done"), "");
        assertTrue(first.waitFor(60, TimeUnit.SECONDS), "the first run did not finish: " + Files.readString(output));
        var lines = Files.readAllLines(output);
        assertEquals(List.of("before=0", "after=0"), lines.stream().filter(l -> l.matches("(before|after)=\\d+")).toList(),
                lines.toString());
        assertEquals(2, lines.stream().filter(VM_VERSION_LINE::equals).count(), lines.toString());
    }

    /** JF-682: main's exec confined under the key still attaches to a JVM it starts itself, which cleans up after it. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void mainConfinedUnderTheKeyStillAttachesToAJvmItStartsItself() throws Exception {
        assumeJcmd();
        assumeTrue(aRunSeesItsOwnPids(), "a run here keeps the host's /proc: onLinuxWithTheHostsProcACodingRunCannotAttachToAJvmItStarts");
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        // In the workspace, the one folder a Linux run of main's sees of the host's temp and home folders.
        var dir = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve("jf682-" + UUID.randomUUID()));
        try {
            var confined = run(main(), attachToAJvmStartedIn(dir));
            // exec notes after the command's own output that a command with an & may have left something running.
            var printed = lines(confined).subList(0, lines(confined).indexOf("stopped") + 2);

            assertTrue(printed.contains(VM_VERSION_LINE), confined.toString());
            assertEquals(List.of("jcmd=0", "socket-up", "stopped", "socket-gone"),
                    printed.subList(printed.size() - 4, printed.size()), confined.toString());
        } finally {
            deleteDir(dir);
        }
    }
}
