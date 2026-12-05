import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-290: a custom agent's {@code exec} can neither attach to a JVM outside its sandbox nor signal one into
 * starting its attach listener, while {@code main}'s unconfined {@code exec} does both against the same JVM.
 * Every JVM attached to here is a throwaway the test starts and stops.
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
    private final List<Path> sockets = new ArrayList<>();

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        cleanupTestAgent();
        tool = new ShellExecTool();
        agent = AgentService.create(AGENT, "openrouter", "gpt-4.1");
        ConfigService.set("shell.allowlist", "jcmd,kill,sleep,mv,ln,rm,echo,cat,java");
        scratch = Files.createTempDirectory("jclaw-jf290-");
        runFolder = Files.createTempDirectory("jclaw-jf682-run-");
    }

    @AfterEach
    void teardown() throws Exception {
        try {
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
        for (int i = 0; i < 600 && process.isAlive(); i++) {
            var ready = Files.readAllLines(log).stream().filter(l -> l.startsWith("ready ")).findFirst();
            if (ready.isPresent()) {
                var parts = ready.get().split(" ", 3);
                var socket = Path.of(parts[2]).resolve(".java_pid" + parts[1]);
                sockets.add(socket);
                return new Jvm(Long.parseLong(parts[1]), socket);
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the throwaway JVM did not start: " + Files.readString(log));
    }

    private Process startSleep() throws IOException {
        var process = new ProcessBuilder("/bin/sleep", "120").start();
        started.add(process);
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

        var control = run(main(), attachTo(jvm));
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

        var control = run(main(), attachTo(jvm));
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
     * fence starts the listener before each run, so both fenced attempts meet it up. Another JVM still answers.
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

        var other = run(main(), attachTo(startJvm()));
        assertEquals(0, exit(other), "any other JVM still answers the fenced shell: " + other);
        assertTrue(lines(other).contains(VM_VERSION_LINE), other.toString());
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
                "kill $pid; wait $pid 2>/dev/null; echo stopped",
                // HotSpot keeps its attach socket in the user's temp folder on macOS and in /tmp on Linux.
                "d=$(getconf DARWIN_USER_TEMP_DIR 2>/dev/null || echo /tmp)",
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
        var asRoot = new com.sun.security.auth.module.UnixSystem().getUid() == 0;
        var probe = new ProcessBuilder(HarnessSandbox.pidNamespaceProbe(HarnessSandbox.LinuxPids.OWN, asRoot))
                .redirectErrorStream(true).start();
        probe.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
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
        var last = confined.lines().subList(confined.lines().size() - 3, confined.lines().size());
        assertEquals(List.of("jcmd=0", "stopped", "socket-gone"), last, confined.toString());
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
        assertEquals(List.of("jcmd=1", "stopped", "socket-gone"), lines.subList(lines.size() - 3, lines.size()), confined.toString());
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
            assertEquals(List.of("jcmd=0", "stopped", "socket-gone"), printed.subList(printed.size() - 3, printed.size()),
                    confined.toString());
        } finally {
            deleteDir(dir);
        }
    }
}
