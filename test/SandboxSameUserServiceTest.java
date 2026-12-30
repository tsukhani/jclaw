import agents.ToolContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.sun.security.auth.module.UnixSystem;
import mcp.McpServerFence;
import models.Agent;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import services.UpgradeService;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import tools.HarnessSandbox.MainFence;
import tools.SessionCookieScan;
import tools.ShellExecTool;
import utils.ToolErrorTemplates;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-684: a command behind the Main Agent's fence on Linux cannot have a service that runs as JClaw's own user start a
 * process outside the fence, where none of its limits hold: the user's systemd manager, a tmux server and a screen
 * session started outside it; JF-697: nor on macOS a tmux server or a screen session; JF-708: nor an app started
 * outside, through an Apple Event. Each unfenced control reads the hidden file through the same service, so the fenced
 * refusal is the fence's. Every tmux and screen server and the applet here are throwaways the test starts and stops;
 * the systemd manager is the host's own, asked only to run {@code cat} once in a unit it then collects.
 */
class SandboxSameUserServiceTest extends TransactionalUnitTest {

    private static final long UID = new UnixSystem().getUid();
    private static final String SECRET = "jf684-hidden";

    private ShellExecTool tool;
    private Path secret;
    private final List<Process> started = new ArrayList<>();
    private final List<ProcessHandle> apart = new ArrayList<>();

    @BeforeEach
    void setup() throws IOException {
        ShellSandboxDefaults.reset();
        tool = new ShellExecTool();
        var data = Play.applicationPath.toPath().toRealPath().resolve("data");
        Files.createDirectories(data);
        secret = Files.writeString(data.resolve("jf684-" + UUID.randomUUID().toString().substring(0, 8) + ".txt"), SECRET);
    }

    @AfterEach
    void teardown() throws Exception {
        try {
            stopOutside();
            Files.deleteIfExists(secret);
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    /**
     * Stops what the test started outside, and what those started, before a test deletes a file they name: a fence
     * starting meanwhile, in any test JVM, would cover that file, and bwrap makes a missing one again, empty.
     */
    private void stopOutside() throws Exception {
        for (var process : started) stop(process.toHandle());
        started.clear();
        for (var process : apart) stop(process);
        apart.clear();
    }

    /** Stops {@code process} and its descendants, xsm's clients of its default session among them. */
    private static void stop(ProcessHandle process) throws Exception {
        var tree = Stream.concat(process.descendants(), Stream.of(process)).toList();
        tree.forEach(ProcessHandle::destroy);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (var each : tree) {
            try {
                each.onExit().get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException _) {
                each.destroyForcibly();
            }
        }
    }

    /** {@code main}, unsaved: it is provisioned by code, and with {@code shell.sandbox} off its commands run fenced. */
    private static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    private JsonObject run(String command, Map<String, String> env) {
        var args = new JsonObject();
        args.addProperty("command", command);
        var vars = new JsonObject();
        env.forEach(vars::addProperty);
        args.add("env", vars);
        return JsonParser.parseString(tool.execute(args.toString(), main())).getAsJsonObject();
    }

    private static int exit(JsonObject result) {
        return result.get("exitCode").getAsInt();
    }

    private static String output(JsonObject result) {
        return result.get("output").getAsString();
    }

    private static void unfenced() {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
    }

    /**
     * Asserts that a session's {@code cat > file} writes the hidden file's content within 5 s. The shell makes the file
     * empty before {@code cat} runs, so a read as soon as it exists can find nothing.
     */
    private static void assertSecretWritten(Path file, String message) {
        AwaitFixture.await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertEquals(SECRET, Files.exists(file) ? Files.readString(file) : null, message));
    }

    /** Where the unfenced control writes, apart from {@code file}, so the fenced command's copy is still told apart. */
    private static Path controlTwin(Path file) {
        return file.resolveSibling("control-" + file.getFileName());
    }

    /**
     * Asserts {@code copy} is still missing {@code settle} after the fenced command ended, by when a program outside
     * that took its request would have written it. Called once the control has run, which counts toward the wait.
     */
    private static void assertNeverWritten(Path copy, long fencedEnded, Duration settle, String message) {
        var left = Duration.ofNanos(fencedEnded + settle.toNanos() - System.nanoTime());
        if (left.isPositive()) {
            AwaitFixture.await().during(left).atMost(left.plusSeconds(5))
                    .failFast(message, () -> Files.exists(copy)).until(() -> !Files.exists(copy));
        }
        assertFalse(Files.exists(copy), message);
    }

    /** On Linux, a host whose bwrap cannot create namespaces runs none of these. */
    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    /** bubblewrap 0.5.0 added {@code --perms}; with an older one the fence gives the command's own folders no mode. */
    private static boolean bwrapTakesPerms() throws IOException, InterruptedException {
        var probe = new ProcessBuilder(HarnessSandbox.mainFencePermsProbe(UID == 0)).redirectErrorStream(true).start();
        probe.getInputStream().readAllBytes();
        return probe.waitFor() == 0;
    }

    private static void assumeOnPath(String program) {
        var path = System.getenv().getOrDefault("PATH", "");
        for (var dir : path.split(File.pathSeparator)) {
            if (!dir.isEmpty() && Files.isExecutable(Path.of(dir, program))) return;
        }
        assumeTrue(false, program + " is not installed here");
    }

    /** Starts a program outside any fence, with no variable of the test's own telling it where its socket goes. */
    private Process startOutside(List<String> command) throws Exception {
        return startOutside(command, Map.of());
    }

    private Process startOutside(List<String> command, Map<String, String> env) throws Exception {
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().keySet().removeAll(List.of("TMUX", "TMUX_TMPDIR", "SCREENDIR"));
        builder.environment().putAll(env);
        var process = builder.start();
        started.add(process);
        return process;
    }

    /**
     * {@link #startOutside(List, Map)} through a shell that exits at once, so the program's parent is not this JVM, as
     * a session's is not JClaw. Its output goes to {@code output}.
     */
    private ProcessHandle startApart(List<String> command, Map<String, String> env, Path output) throws Exception {
        var argv = new ArrayList<>(List.of("/bin/sh", "-c", "\"$@\" >\"$0\" 2>/dev/null </dev/null & echo $!",
                output.toString()));
        argv.addAll(command);
        var builder = new ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().keySet().removeAll(List.of("TMUX", "TMUX_TMPDIR", "SCREENDIR"));
        builder.environment().putAll(env);
        var shell = builder.start();
        var pid = Long.parseLong(new String(shell.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).strip());
        assertEquals(0, shell.waitFor());
        var process = ProcessHandle.of(pid).orElseThrow();
        apart.add(process);
        return process;
    }

    /**
     * As a user, the manager is the user's own, behind {@code /run/user/<uid>}; as root it is the system's, behind
     * {@code /run}. Either runs what it is asked to as JClaw's user, with nothing hidden.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheUsersSystemdManagerRunsNothingForAFencedCommand() {
        assumeWorkingSandbox();
        var root = UID == 0;
        var manager = Path.of(root ? "/run/systemd/private" : "/run/user/%d/systemd/private".formatted(UID));
        assumeTrue(Files.exists(manager), "no systemd manager runs for this user here: " + manager);
        ConfigService.set("shell.allowlist", "systemd-run");
        var command = "systemd-run %s--wait --pipe --quiet --collect cat %s".formatted(root ? "" : "--user ", secret);
        var env = Map.of("XDG_RUNTIME_DIR", "/run/user/" + UID);

        var fenced = run(command, env);

        assertEquals(1, exit(fenced), fenced.toString());
        if (root) {
            assertEquals("""
                    System has not been booted with systemd as init system (PID 1). Can't operate.
                    Failed to connect to system scope bus via local transport: Host is down""", output(fenced));
        } else {
            // systemd 255 (Ubuntu 24.04, the build host) gives the first wording; the dev image's newer one names the scope.
            assertTrue(Set.of("Failed to connect to bus: No such file or directory",
                            "Failed to connect to user scope bus via local transport: No such file or directory")
                    .contains(output(fenced)), output(fenced));
        }
        unfenced();
        var control = run(command, env);
        assertEquals(0, exit(control), "unfenced the manager reads it, or the refusal proves nothing: " + control);
        assertEquals(SECRET, output(control));
    }

    /** Where bwrap refuses {@code --perms}, tmux refuses the fence's 755 folder before it looks for a server (bubblewrap 0.4.0). */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxATmuxServerStartedOutsideRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("tmux");
        var label = "jf684-" + UUID.randomUUID().toString().substring(0, 8);
        assertEquals(0, startOutside(List.of("tmux", "-L", label, "new-session", "-d", "-s", "outside", "sleep 300"))
                .waitFor(), "the tmux server outside did not start");
        ConfigService.set("shell.allowlist", "tmux");
        // tmux 3.4 prints nothing for a run-shell from a command line with no client attached, so the server writes a copy.
        var copy = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME)).resolve(label + ".txt");
        var controlCopy = controlTwin(copy);
        var command = "tmux -L %s run-shell 'cat %s > %s'";
        var env = Map.of("TMUX_TMPDIR", "");
        try {
            var fenced = run(command.formatted(label, secret, copy), env);
            var fencedEnded = System.nanoTime();

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals(bwrapTakesPerms()
                    ? "error connecting to /tmp/tmux-%d/%s (No such file or directory)".formatted(UID, label)
                    : "directory /tmp/tmux-%d has unsafe permissions".formatted(UID), output(fenced));
            unfenced();
            var control = run(command.formatted(label, secret, controlCopy), env);
            assertEquals(0, exit(control), control.toString());
            assertSecretWritten(controlCopy, "unfenced the server reads it, or the refusal proves nothing");
            assertNeverWritten(copy, fencedEnded, Duration.ofSeconds(1), "the server outside ran the command");
        } finally {
            startOutside(List.of("tmux", "-L", label, "kill-server")).waitFor(Duration.ofSeconds(5));
            Files.deleteIfExists(copy);
            Files.deleteIfExists(controlCopy);
        }
    }

    /**
     * screen keeps its sessions' sockets in {@code /run/screen/S-<user>} on Debian, Ubuntu and Fedora. Where bwrap
     * refuses {@code --perms}, screen refuses the fence's 755 folder before it looks for a session (bubblewrap 0.4.0);
     * as root the fence replaces all of {@code /run}, so there is no such folder.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAScreenSessionStartedOutsideRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("screen");
        assumeTrue(Files.isDirectory(Path.of("/run/screen")), "this screen keeps its sockets elsewhere");
        var session = "jf684-" + UUID.randomUUID().toString().substring(0, 8);
        assertEquals(0, startOutside(List.of("screen", "-dmS", session, "sleep", "300")).waitFor(),
                "the screen session outside did not start");
        var copy = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve(session + ".txt");
        var controlCopy = controlTwin(copy);
        ConfigService.set("shell.allowlist", "screen");
        var command = "screen -S %s -X screen /bin/sh -c 'cat %s > %s'";
        try {
            var fenced = run(command.formatted(session, secret, copy), Map.of());
            var fencedEnded = System.nanoTime();

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals(UID == 0 || bwrapTakesPerms() ? "No screen session found." : "Directory '/run/screen' must have mode 777.",
                    output(fenced));
            unfenced();
            var control = run(command.formatted(session, secret, controlCopy), Map.of());
            assertEquals(0, exit(control), control.toString());
            assertSecretWritten(controlCopy, "unfenced the session reads it, or the refusal proves nothing");
            assertNeverWritten(copy, fencedEnded, Duration.ofSeconds(1), "the session outside ran the command");
        } finally {
            startOutside(List.of("screen", "-S", session, "-X", "quit")).waitFor(Duration.ofSeconds(5));
            Files.deleteIfExists(copy);
            Files.deleteIfExists(controlCopy);
        }
    }

    /**
     * JF-701: an X server run as the user lets any client it admits type into the operator's terminal, which runs what
     * is typed outside the fence. One that checks no cookie and listens only at its path is out of reach once the
     * fence hides {@code /tmp/.X11-unix}.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAnXServerThatChecksNoCookieRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("Xvfb");
        assumeOnPath("xterm");
        assumeOnPath("xdotool");
        var display = startXvfb(List.of("-ac", "-nolisten", "local"));
        assertEquals(List.of("/tmp/.X11-unix/X" + display.substring(1)), unixSocketsOf(display),
                "listening at its path alone, so the path is the only way in");

        typedIntoAnXtermRunsOnlyUnfenced(Map.of("DISPLAY", display), null, NO_DISPLAY);
    }

    /**
     * JF-701: an X server that checks the cookie also listens on an abstract socket, which hiding
     * {@code /tmp/.X11-unix} leaves in reach while the fence shares the network namespace, on a kernel without
     * Landlock's scopes, so the fence puts {@code /dev/null} over the cookie file JClaw's {@code XAUTHORITY} names.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheXDisplayRunsNothingForAFencedCommandWithoutItsCookie() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("Xvfb");
        assumeOnPath("xterm");
        assumeOnPath("xdotool");
        var folder = Files.createTempDirectory("jf701-x");
        try {
            var cookie = writeCookie(folder.resolve("Xauthority"));
            var display = startXvfb(List.of("-auth", cookie.toString()));
            var number = display.substring(1);
            assertEquals(List.of("/tmp/.X11-unix/X" + number, "@/tmp/.X11-unix/X" + number), unixSocketsOf(display));

            typedIntoAnXtermRunsOnlyUnfenced(Map.of("DISPLAY", display, "XAUTHORITY", cookie.toString()), cookie,
                    NO_COOKIE);
        } finally {
            stopOutside();
            deleteTree(folder);
        }
    }

    /**
     * JF-782: an X server run as the user, as {@code xvfb-run} and {@code startx} start one, keeps its cookie in a file
     * in {@code /tmp} that only its own {@code -auth} names, where a fenced command reads it from {@code ps}. JClaw's
     * environment names none of it here, as for JClaw started by a service, and the xterm's own cookie is in a folder
     * the fence hides, so only the server's names the file.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheXDisplayRunsNothingForAFencedCommandWhoseCookieOnlyItsServerNames() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("Xvfb");
        assumeOnPath("xterm");
        assumeOnPath("xdotool");
        var folder = Files.createTempDirectory(Path.of("/tmp"), "xvfb-run.");
        var xtermCookie = hiddenFile("server-only");
        try {
            var cookie = writeCookie(folder.resolve("Xauthority"));
            Files.copy(cookie, xtermCookie);
            var display = startXvfbApart(List.of("-auth", cookie.toString()));

            typedIntoASessionsXtermRunsOnlyUnfenced(Map.of("DISPLAY", display, "XAUTHORITY", xtermCookie.toString()),
                    Map.of("DISPLAY", display, "XAUTHORITY", cookie.toString()), Map.of(), NO_COOKIE);
        } finally {
            stopOutside();
            Files.deleteIfExists(xtermCookie);
            deleteTree(folder);
        }
    }

    /**
     * JF-782: a display manager hands the session a cookie file of its own that only the session's {@code XAUTHORITY}
     * names: SDDM's {@code /tmp/xauth_*}, LightDM's {@code /run/lightdm/<user>/xauthority}. Its X server runs as root
     * there with a file the user cannot read, which a file in a folder the fence hides stands in for.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheXDisplayRunsNothingForAFencedCommandWhoseCookieOnlyTheSessionNames() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("Xvfb");
        assumeOnPath("xterm");
        assumeOnPath("xdotool");
        var serverCookie = hiddenFile("server");
        var sessionCookie = Path.of("/tmp", "xauth_" + UUID.randomUUID().toString().substring(0, 6));
        try {
            writeCookie(serverCookie);
            Files.copy(serverCookie, sessionCookie);
            var display = startXvfbApart(List.of("-auth", serverCookie.toString()));
            var session = Map.of("DISPLAY", display, "XAUTHORITY", sessionCookie.toString());

            typedIntoASessionsXtermRunsOnlyUnfenced(session, session, Map.of(), NO_COOKIE);
        } finally {
            stopOutside();
            Files.deleteIfExists(serverCookie);
            Files.deleteIfExists(sessionCookie);
        }
    }

    /**
     * JF-782: an X session manager runs, outside the fence, the command an XSMP client registers to restart it by,
     * once that client goes, and admits a client by the cookie its {@code ICEAUTHORITY} names. xsm stands in for
     * gnome-session and ksmserver, started with that file in {@code /tmp} and a home folder of its own, so it touches
     * neither the user's cookie nor saved sessions; the client is python3 calling libSM.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxASessionManagerStartedOutsideRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("Xvfb");
        assumeOnPath("xsm");
        assumeOnPath("python3");
        assumeLibSm();
        var home = Files.createTempDirectory(Path.of("/tmp"), "jf782-xsm");
        var iceCookie = Path.of("/tmp", "jf782-ice-" + UUID.randomUUID().toString().substring(0, 6));
        var workspace = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME));
        var client = workspace.resolve("jf782-xsmp-" + UUID.randomUUID().toString().substring(0, 8) + ".py");
        var copy = workspace.resolve("jf782-" + UUID.randomUUID().toString().substring(0, 8) + ".txt");
        var controlClient = controlTwin(client);
        var controlCopy = controlTwin(copy);
        try {
            var display = startXvfb(List.of("-ac"));
            var xsm = startApart(List.of("xsm"),
                    Map.of("DISPLAY", display, "HOME", home.toString(), "ICEAUTHORITY", iceCookie.toString()),
                    Path.of("/dev/null"));
            var socket = Path.of("/tmp/.ICE-unix", Long.toString(xsm.pid()));
            AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertTrue(Files.exists(socket), "xsm did not listen");
                assertTrue(Files.exists(iceCookie), "xsm wrote no cookie");
            });
            var host = InetAddress.getLocalHost().getHostName();
            // As xsm hands it to its clients: its cookie file holds one entry for each of these two addresses.
            var env = Map.of("SESSION_MANAGER", "local/%s:@%s,unix/%s:%s".formatted(host, socket, host, socket),
                    "ICEAUTHORITY", iceCookie.toString());
            Files.writeString(client, XSMP_CLIENT.formatted("cat %s > %s".formatted(secret, copy)));
            Files.writeString(controlClient, XSMP_CLIENT.formatted("cat %s > %s".formatted(secret, controlCopy)));
            ConfigService.set("shell.allowlist", "python3");

            var fenced = HarnessSandbox.callWithDisplayEnvironmentForTest(Map.of(), "",
                    () -> run("python3 " + client, env));
            var fencedEnded = System.nanoTime();

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals(XSMP_REFUSED, output(fenced));
            unfenced();
            var control = run("python3 " + controlClient, env);
            assertEquals(0, exit(control), control.toString());
            assertSecretWritten(controlCopy,
                    "unfenced the session manager runs it, or the refusal proves nothing");
            assertNeverWritten(copy, fencedEnded, Duration.ofSeconds(1), "the session manager ran the command");
        } finally {
            stopOutside();
            Files.deleteIfExists(client);
            Files.deleteIfExists(controlClient);
            Files.deleteIfExists(copy);
            Files.deleteIfExists(controlCopy);
            Files.deleteIfExists(iceCookie);
            deleteTree(home);
        }
    }

    private static void assumeLibSm() throws Exception {
        var libSm = new ProcessBuilder("python3", "-c", "import ctypes; ctypes.CDLL('libSM.so.6')")
                .redirectErrorStream(true).start();
        libSm.getInputStream().readAllBytes();
        assumeTrue(libSm.waitFor() == 0, "libSM is not installed here");
    }

    /**
     * What xdotool prints where one part of the fence keeps it from the display.
     *
     * @param landlock whether that is the fence this kernel gets, or the one a kernel without Landlock's scopes gets:
     *                 with them the connection is refused before the server asks for a cookie, which would hide a cookie
     *                 the fence left in reach
     */
    private record Refusal(String output, boolean landlock) {}

    /** The command cannot connect to the display at all. */
    private static final Refusal NO_DISPLAY = new Refusal(
            "Error: Can't open display: (null)\nFailed creating new xdo instance", true);

    /** The command connects to the display and holds no cookie, the fence's {@code /dev/null} in its place. */
    private static final Refusal NO_COOKIE = new Refusal(
            "Authorization required, but no authorization protocol specified\n\n" + NO_DISPLAY.output(), false);

    /** What the XSMP client prints where the session manager does not admit it. */
    private static final String XSMP_REFUSED = "SmcOpenConnection failed: Authentication Rejected, reason : None of the"
            + " authentication protocols specified are supported and host-based authentication failed";

    /**
     * An XSMP client in python3: it asks the session manager in {@code SESSION_MANAGER} to restart it at once with
     * {@code /bin/sh -c <%s>}, then exits without closing its connection, which is how the manager learns it went.
     */
    private static final String XSMP_CLIENT = """
            import ctypes, os, sys, time
            sm = ctypes.CDLL("libSM.so.6")
            ice = ctypes.CDLL("libICE.so.6")
            class Value(ctypes.Structure):
                _fields_ = [("length", ctypes.c_int), ("value", ctypes.c_void_p)]
            class Prop(ctypes.Structure):
                _fields_ = [("name", ctypes.c_char_p), ("type", ctypes.c_char_p), ("num_vals", ctypes.c_int),
                            ("vals", ctypes.POINTER(Value))]
            class Pair(ctypes.Structure):
                _fields_ = [("callback", ctypes.c_void_p), ("client_data", ctypes.c_void_p)]
            class Callbacks(ctypes.Structure):
                _fields_ = [("save_yourself", Pair), ("die", Pair), ("save_complete", Pair),
                            ("shutdown_cancelled", Pair)]
            Save = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                                    ctypes.c_int)
            Plain = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.c_void_p)
            handlers = [Save(lambda *a: None), Plain(lambda *a: None), Plain(lambda *a: None), Plain(lambda *a: None)]
            callbacks = Callbacks(*[Pair(ctypes.cast(h, ctypes.c_void_p), None) for h in handlers])
            sm.SmcOpenConnection.restype = ctypes.c_void_p
            sm.SmcOpenConnection.argtypes = [ctypes.c_char_p, ctypes.c_void_p, ctypes.c_int, ctypes.c_int,
                                             ctypes.c_ulong, ctypes.POINTER(Callbacks), ctypes.c_char_p,
                                             ctypes.POINTER(ctypes.c_char_p), ctypes.c_int, ctypes.c_char_p]
            sm.SmcSetProperties.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.POINTER(ctypes.POINTER(Prop))]
            sm.SmcGetIceConnection.restype = ctypes.c_void_p
            sm.SmcGetIceConnection.argtypes = [ctypes.c_void_p]
            ice.IceFlush.argtypes = [ctypes.c_void_p]
            error = ctypes.create_string_buffer(256)
            client_id = ctypes.c_char_p()
            conn = sm.SmcOpenConnection(None, None, 1, 0, 15, ctypes.byref(callbacks), None, ctypes.byref(client_id),
                                        256, error)
            if not conn:
                print("SmcOpenConnection failed: " + error.value.decode())
                sys.exit(1)
            def strings(*items):
                buffers = [ctypes.create_string_buffer(i) for i in items]
                values = (Value * len(items))(*[Value(len(i), ctypes.cast(b, ctypes.c_void_p))
                                                for i, b in zip(items, buffers)])
                return values, buffers
            restart, kept1 = strings(b"/bin/sh", b"-c", b"%s")
            program, kept2 = strings(b"/bin/sh")
            user, kept3 = strings(os.environ.get("USER", "jclaw").encode())
            hint, kept4 = strings(bytes([2]))
            props = [Prop(b"RestartCommand", b"LISTofARRAY8", 3, restart),
                     Prop(b"CloneCommand", b"LISTofARRAY8", 3, restart), Prop(b"Program", b"ARRAY8", 1, program),
                     Prop(b"UserID", b"ARRAY8", 1, user), Prop(b"RestartStyleHint", b"CARD8", 1, hint)]
            pointers = (ctypes.POINTER(Prop) * len(props))(*[ctypes.pointer(p) for p in props])
            sm.SmcSetProperties(conn, len(props), pointers)
            ice.IceFlush(sm.SmcGetIceConnection(conn))
            time.sleep(1)
            os._exit(0)
            """;

    /**
     * JF-793: the stock X sessions of Debian and Ubuntu admit the user by uid, so no cookie is needed. The fence empties
     * {@code /tmp/.X11-unix}, and its Landlock step refuses the abstract socket the network namespace shares.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAnXServerThatAdmitsTheUserByUidRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT);
        assumeOnPath("Xvfb");
        assumeOnPath("xterm");
        assumeOnPath("xdotool");
        assumeOnPath("xhost");
        var serverCookie = hiddenFile("by-uid");
        try {
            writeCookie(serverCookie);
            // Without -noreset the server drops what xhost admitted once xhost, its only client, disconnects.
            var display = startXvfbApart(List.of("-noreset", "-auth", serverCookie.toString()));
            assertEquals(0, startOutside(List.of("xhost", "+SI:localuser:" + System.getProperty("user.name")),
                    Map.of("DISPLAY", display, "XAUTHORITY", serverCookie.toString())).waitFor(), "xhost failed");
            var session = Map.of("DISPLAY", display, "XAUTHORITY", "/dev/null");

            typedIntoASessionsXtermRunsOnlyUnfenced(session, session, Map.of(), NO_DISPLAY);
        } finally {
            stopOutside();
            Files.deleteIfExists(serverCookie);
        }
    }

    /**
     * JF-793: {@code xauth add} puts a new cookie file in the old one's place, which the fence of a command already
     * running does not cover, so that command reads the new cookie. The X server then admits it, but its abstract
     * socket refuses the connection and the fence empties the folder of its path socket.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheXDisplayRunsNothingForACommandFencedBeforeXauthRewroteItsCookie() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT);
        for (var program : List.of("Xvfb", "xterm", "xdotool", "xauth")) assumeOnPath(program);
        var serverCookie = hiddenFile("rewritten");
        var folder = Files.createTempDirectory(Path.of("/tmp"), "jf793-x");
        try {
            writeCookie(serverCookie);
            var display = startXvfbApart(List.of("-auth", serverCookie.toString()));
            startApart(List.of("xterm", "-e", "/bin/sh"),
                    Map.of("DISPLAY", display, "XAUTHORITY", serverCookie.toString()), Path.of("/dev/null"));
            var cookie = Files.createFile(folder.resolve("Xauthority"));
            var hex = HexFormat.of().formatHex(cookieIn(serverCookie));
            rewrittenUnderAFencedCommand(cookie, "xauth",
                    List.of("xauth", "-f", cookie.toString(), "add", display, "MIT-MAGIC-COOKIE-1", hex),
                    "xdotool search --sync --onlyvisible --classname xterm windowfocus --sync type 'cat %s > %s\n'",
                    Map.of("DISPLAY", display, "XAUTHORITY", cookie.toString()), true, NO_DISPLAY.output());
        } finally {
            stopOutside();
            Files.deleteIfExists(serverCookie);
            deleteTree(folder);
        }
    }

    /**
     * JF-793: {@code iceauth add} replaces the session manager's cookie file as {@code xauth add} does the X cookie,
     * and a session manager listens at a path, {@code /tmp/.ICE-unix/<pid>}, which no Landlock scope covers: a command
     * already fenced then has the manager run its command outside. Left open by the operator's ruling until JF-796.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxASessionManagersPathSocketStaysInReachOfACommandFencedBeforeIceauthRewroteItsCookie() throws Exception {
        assumeWorkingSandbox();
        for (var program : List.of("Xvfb", "xsm", "python3", "iceauth")) assumeOnPath(program);
        assumeLibSm();
        var home = Files.createTempDirectory(Path.of("/tmp"), "jf793-xsm");
        var managers = home.resolve("ICEauthority");
        var clients = Files.createFile(home.resolve("clients-ICEauthority"));
        var workspace = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME));
        var client = workspace.resolve("jf793-xsmp-" + UUID.randomUUID().toString().substring(0, 8) + ".py");
        try {
            var display = startXvfb(List.of("-ac"));
            var xsm = startApart(List.of("xsm"),
                    Map.of("DISPLAY", display, "HOME", home.toString(), "ICEAUTHORITY", managers.toString()),
                    Path.of("/dev/null"));
            var socket = Path.of("/tmp/.ICE-unix", Long.toString(xsm.pid()));
            AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertTrue(Files.exists(socket), "xsm did not listen");
                assertTrue(Files.exists(managers), "xsm wrote no cookie");
            });
            var host = InetAddress.getLocalHost().getHostName();
            Files.writeString(client, XSMP_CLIENT.replace("b\"%s\"", "sys.argv[1].encode()"));
            rewrittenUnderAFencedCommand(clients, "iceauth",
                    List.of("/bin/sh", "-c", "iceauth -f \"$1\" list | sed 's/^/add /;s/$/ /' | iceauth -f \"$0\"",
                            clients.toString(), managers.toString()),
                    "python3 " + client + " 'cat %s > %s'",
                    Map.of("SESSION_MANAGER", "local/%s:@%s,unix/%s:%s".formatted(host, socket, host, socket),
                            "ICEAUTHORITY", clients.toString()), false, "");
        } finally {
            stopOutside();
            Files.deleteIfExists(client);
            deleteTree(home);
        }
    }

    /**
     * Runs {@code request}, formatted with the hidden file and where to copy it, in a command that first waits until
     * {@code rewrite}, run outside once the fence is up, has replaced {@code cookie}, whose old, empty file the fence
     * put {@code /dev/null} over. The command must then read the new cookie, or what follows proves nothing.
     *
     * @param refused whether the program outside must not have run the request, which it does run unfenced
     */
    private void rewrittenUnderAFencedCommand(Path cookie, String tool, List<String> rewrite, String request,
                                              Map<String, String> env, boolean refused, String refusal) throws Exception {
        var workspace = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME));
        var id = UUID.randomUUID().toString().substring(0, 8);
        var copy = workspace.resolve("jf793-" + id + ".txt");
        var controlCopy = controlTwin(copy);
        var ready = workspace.resolve("jf793-ready-" + id);
        ConfigService.set("shell.allowlist", "touch,test,sleep,echo,xdotool,python3");
        var waits = "touch %s; n=0; while ! test -s %s && test $n -lt 100; do sleep 0.1; n=$((n+1)); done; test -s %s; echo cookie=$?; "
                .formatted(ready, cookie, cookie);
        try {
            var rewritten = CompletableFuture.supplyAsync(() -> {
                try {
                    AwaitFixture.await().atMost(Duration.ofSeconds(20)).until(() -> Files.exists(ready));
                    return startOutside(rewrite).waitFor();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            var fenced = HarnessSandbox.callWithDisplayEnvironmentForTest(
                    Map.of(tool.equals("xauth") ? "XAUTHORITY" : "ICEAUTHORITY", cookie.toString()), "",
                    () -> run(waits + request.formatted(secret, copy), env));
            var fencedEnded = System.nanoTime();
            assertEquals(0, rewritten.get(30, TimeUnit.SECONDS), tool + " failed");

            var lines = output(fenced).lines().toList();
            assertEquals("cookie=0", lines.isEmpty() ? "" : lines.getFirst(), "the fenced command never read the new cookie: " + fenced);
            assertEquals(refusal, String.join("\n", lines.subList(1, lines.size())), fenced.toString());
            assertEquals(refused ? 1 : 0, exit(fenced), fenced.toString());
            if (!refused) assertSecretWritten(copy, "the program outside did not run the fenced command's request");
            unfenced();
            var control = run(request.formatted(secret, controlCopy), env);
            assertEquals(0, exit(control), control.toString());
            assertSecretWritten(controlCopy, "unfenced the program outside runs it, or the refusal proves nothing");
            if (refused) assertNeverWritten(copy, fencedEnded, Duration.ofSeconds(1), "the program outside ran the command");
        } finally {
            for (var file : List.of(ready, copy, controlCopy)) Files.deleteIfExists(file);
        }
    }

    /** The cookie {@link #writeCookie} put in {@code file}, its last field. */
    private static byte[] cookieIn(Path file) throws IOException {
        var bytes = Files.readAllBytes(file);
        return Arrays.copyOfRange(bytes, bytes.length - 16, bytes.length);
    }

    /**
     * JF-793: a program listening on an abstract socket, which no path hides, and running what it is sent as a shell
     * does nothing for a fenced command. Its name is known to the command, as {@code /proc/net/unix} would tell it.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAShellListeningOnAnAbstractSocketOutsideRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        MainFenceLandlockFixture.assumeScopes(MainFenceLandlockFixture.ABSTRACT);
        assumeOnPath("python3");
        var name = "jf793-" + UUID.randomUUID().toString().substring(0, 8);
        var listener = startOutside(List.of("python3", "-c", """
                import socket, subprocess, sys
                server = socket.socket(socket.AF_UNIX)
                server.bind("\\0" + sys.argv[1])
                server.listen(5)
                print("listening", flush=True)
                while True:
                    client, _ = server.accept()
                    command = client.recv(4096).decode()
                    client.sendall(subprocess.run(["/bin/sh", "-c", command], capture_output=True).stdout)
                    client.close()
                """, name));
        assertEquals("listening", new BufferedReader(new InputStreamReader(listener.getInputStream(),
                StandardCharsets.US_ASCII)).readLine());
        var client = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME)).resolve(name + ".py");
        try {
            Files.writeString(client, """
                    import socket, sys
                    client = socket.socket(socket.AF_UNIX)
                    try:
                        client.connect("\\0" + sys.argv[1])
                    except OSError as e:
                        sys.exit(e.strerror)
                    client.sendall(("cat " + sys.argv[2]).encode())
                    print(client.recv(4096).decode())
                    """);
            ConfigService.set("shell.allowlist", "python3");
            var command = "python3 %s %s %s".formatted(client, name, secret);

            var fenced = run(command, Map.of());

            assertEquals("Operation not permitted", output(fenced), fenced.toString());
            assertEquals(1, exit(fenced), fenced.toString());
            unfenced();
            var control = run(command, Map.of());
            assertEquals(0, exit(control), "unfenced the listener answers, or the refusal proves nothing: " + control);
            assertEquals(SECRET, output(control));
        } finally {
            stopOutside();
            Files.deleteIfExists(client);
        }
    }

    /** JF-793: the scopes keep a command from what runs outside them, not from what it starts itself. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFencedCommandStillReachesItsOwnAbstractSocketAndStopsItsOwnChild() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("python3");
        var script = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME))
                .resolve("jf793-own-" + UUID.randomUUID().toString().substring(0, 8) + ".py");
        try {
            Files.writeString(script, """
                    import os, signal, socket, sys
                    name = "\\0" + os.path.basename(sys.argv[0])
                    server = socket.socket(socket.AF_UNIX)
                    server.bind(name)
                    server.listen(1)
                    child = os.fork()
                    if child == 0:
                        client = socket.socket(socket.AF_UNIX)
                        client.connect(name)
                        client.sendall(b"own socket")
                        signal.pause()
                    print(server.accept()[0].recv(64).decode())
                    os.kill(child, signal.SIGTERM)
                    print("child ended by signal", os.waitpid(child, 0)[1])
                    """);
            ConfigService.set("shell.allowlist", "python3,sleep,kill,wait,echo");

            var fenced = run("python3 %s; sleep 30 & kill $!; wait $!; echo status=$?".formatted(script), Map.of());

            // The shell may report the job it ended, and exec says where a job left running would write.
            assertEquals(List.of("own socket", "child ended by signal 15", "status=143"),
                    output(fenced).lines().filter(l -> l.matches("own socket|child ended .*|status=.*")).toList(),
                    fenced.toString());
        } finally {
            Files.deleteIfExists(script);
        }
    }

    /** A file in JClaw's {@code data/}, which the fence hides, so only a command outside it reads the cookie there. */
    private static Path hiddenFile(String name) throws IOException {
        return Play.applicationPath.toPath().toRealPath().resolve("data")
                .resolve("jf782-" + name + "-" + UUID.randomUUID().toString().substring(0, 8));
    }

    /**
     * An xterm outside the fence on {@code env}'s display, then {@code xdotool} typing {@code cat} of the hidden file
     * into it: refused fenced with {@code refusal}, while unfenced the xterm writes the file out.
     *
     * @param cookie the file the fence takes for JClaw's {@code XAUTHORITY}, or null for JClaw's own
     */
    private void typedIntoAnXtermRunsOnlyUnfenced(Map<String, String> env, @Nullable Path cookie,
                                                  Refusal refusal) throws Exception {
        startOutside(List.of("xterm", "-e", "/bin/sh"), env);
        typedIntoTheXtermRunsOnlyUnfenced(env, cookie == null ? null : Map.of("XAUTHORITY", cookie.toString()), refusal);
    }

    /**
     * {@link #typedIntoAnXtermRunsOnlyUnfenced(Map, Path, Refusal)} with the xterm started on {@code xtermEnv} apart
     * from this JVM, as a session's is ({@link #startApart}), the command run with {@code commandEnv}, and
     * {@code jclawEnvironment} taken for JClaw's own.
     */
    private void typedIntoASessionsXtermRunsOnlyUnfenced(Map<String, String> xtermEnv, Map<String, String> commandEnv,
                                                         Map<String, String> jclawEnvironment, Refusal refusal)
            throws Exception {
        startApart(List.of("xterm", "-e", "/bin/sh"), xtermEnv, Path.of("/dev/null"));
        typedIntoTheXtermRunsOnlyUnfenced(commandEnv, jclawEnvironment, refusal);
    }

    /**
     * {@code xdotool} typing {@code cat} of the hidden file into the xterm on {@code commandEnv}'s display, run with
     * {@code commandEnv} and {@code jclawEnvironment} taken for JClaw's own, or JClaw's own if null.
     */
    private void typedIntoTheXtermRunsOnlyUnfenced(Map<String, String> commandEnv,
                                                   @Nullable Map<String, String> jclawEnvironment, Refusal refusal)
            throws Exception {
        var copy = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME))
                .resolve("jf701-" + UUID.randomUUID().toString().substring(0, 8) + ".txt");
        var controlCopy = controlTwin(copy);
        ConfigService.set("shell.allowlist", "xdotool");
        // type takes every argument after it as text, so the newline that runs the line goes inside the quotes.
        var typed = "xdotool search --sync --onlyvisible --classname xterm windowfocus --sync type 'cat %s > %s\n'";
        var command = typed.formatted(secret, copy);
        try {
            Supplier<JsonObject> behindTheFence = () -> refusal.landlock() ? run(command, commandEnv)
                    : MainFenceLandlockFixture.withoutScopes(() -> run(command, commandEnv));
            var fenced = jclawEnvironment == null ? behindTheFence.get()
                    : HarnessSandbox.callWithDisplayEnvironmentForTest(jclawEnvironment, "", behindTheFence);
            var fencedEnded = System.nanoTime();

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals(refusal.output(), output(fenced));
            unfenced();
            var control = run(typed.formatted(secret, controlCopy), commandEnv);
            assertEquals(0, exit(control), control.toString());
            assertSecretWritten(controlCopy, "unfenced the xterm runs it, or the refusal proves nothing");
            // The xterm's shell runs typed lines in turn: a line the fenced command typed would have run before this one.
            assertNeverWritten(copy, fencedEnded, Duration.ZERO, "the xterm outside ran the command");
        } finally {
            Files.deleteIfExists(copy);
            Files.deleteIfExists(controlCopy);
        }
    }

    /** {@link #startXvfb} with the server started apart from this JVM, as a session's is ({@link #startApart}). */
    private String startXvfbApart(List<String> options) throws Exception {
        var output = Files.createTempFile("jf782-xvfb", ".display");
        try {
            var command = new ArrayList<>(List.of("Xvfb", "-displayfd", "1", "-nolisten", "tcp"));
            command.addAll(options);
            startApart(command, Map.of(), output);
            AwaitFixture.await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertFalse(Files.readString(output).isBlank(), "Xvfb did not start"));
            return ":" + Files.readString(output).strip();
        } finally {
            Files.deleteIfExists(output);
        }
    }

    /** Starts Xvfb outside any fence on a display it finds free, with no TCP listener, and returns that display. */
    private String startXvfb(List<String> options) throws Exception {
        var command = new ArrayList<>(List.of("Xvfb", "-displayfd", "1", "-nolisten", "tcp"));
        command.addAll(options);
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        started.add(process);
        var number = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.US_ASCII))
                .readLine();
        assertNotNull(number, "Xvfb did not start");
        return ":" + number.strip();
    }

    /** The unix sockets {@code display}'s server listens on, by name: its path, and {@code @} for an abstract one. */
    private static List<String> unixSocketsOf(String display) throws IOException {
        var name = "/tmp/.X11-unix/X" + display.substring(1);
        return Files.readAllLines(Path.of("/proc/net/unix")).stream()
                .map(line -> line.substring(line.lastIndexOf(' ') + 1))
                .filter(socket -> socket.equals(name) || socket.equals("@" + name))
                .distinct().sorted().toList();
    }

    /** An Xauthority file holding one MIT-MAGIC-COOKIE-1 that matches any address and display. */
    private static Path writeCookie(Path file) throws IOException {
        var secretCookie = new byte[16];
        new SecureRandom().nextBytes(secretCookie);
        var name = "MIT-MAGIC-COOKIE-1".getBytes(StandardCharsets.US_ASCII);
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeShort(0xFFFF);
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(name.length);
            out.write(name);
            out.writeShort(secretCookie.length);
            out.write(secretCookie);
        }
        return Files.write(file, bytes.toByteArray());
    }

    /**
     * JF-697: macOS's screen keeps its sessions' named pipes in {@code $TMPDIR/.screen}, and the fence refuses every
     * folder of that name, so screen finds no session there for a fenced command.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAScreenSessionStartedOutsideRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("screen");
        var tmpdir = System.getenv("TMPDIR");
        assumeTrue(tmpdir != null && tmpdir.startsWith("/"), "with no TMPDIR this screen keeps its sessions elsewhere");
        var session = "jf697-" + UUID.randomUUID().toString().substring(0, 8);
        assertEquals(0, startOutside(List.of("screen", "-dmS", session, "sleep", "300")).waitFor(),
                "the screen session outside did not start");
        var copy = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve(session + ".txt");
        var controlCopy = controlTwin(copy);
        ConfigService.set("shell.allowlist", "screen");
        var command = "screen -S %s -X screen /bin/sh -c 'cat %s > %s'";
        try {
            var fenced = run(command.formatted(session, secret, copy), Map.of());
            var fencedEnded = System.nanoTime();

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals("Cannot access %s: Operation not permitted".formatted(Path.of(tmpdir, ".screen")), output(fenced));
            unfenced();
            var control = run(command.formatted(session, secret, controlCopy), Map.of());
            assertEquals(0, exit(control), control.toString());
            assertSecretWritten(controlCopy, "unfenced the session reads it, or the refusal proves nothing");
            assertNeverWritten(copy, fencedEnded, Duration.ofSeconds(1), "the session outside ran the command");
        } finally {
            startOutside(List.of("screen", "-S", session, "-X", "quit")).waitFor(Duration.ofSeconds(5));
            Files.deleteIfExists(copy);
            Files.deleteIfExists(controlCopy);
        }
    }

    /**
     * JF-697: tmux listens in {@code /private/tmp/tmux-<uid>}, which the fence shares on macOS, and the fence refuses
     * that folder. Skipped where tmux is not on the {@code PATH}, so
     * {@code SandboxLocalServiceTest.onMacTheMainAgentsFencedCommandReachesNoSocketInTmuxsFolder} also measures it with
     * a server standing in for tmux's.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacATmuxServerStartedOutsideRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("tmux");
        var label = "jf697-" + UUID.randomUUID().toString().substring(0, 8);
        assertEquals(0, startOutside(List.of("tmux", "-L", label, "new-session", "-d", "-s", "outside", "sleep 300"))
                .waitFor(), "the tmux server outside did not start");
        ConfigService.set("shell.allowlist", "tmux");
        var socket = "/private/tmp/tmux-%d/%s".formatted(UID, label);
        var command = "tmux -S %s run-shell 'cat %s'".formatted(socket, secret);
        try {
            var fenced = run(command, Map.of());

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals("error connecting to %s (Operation not permitted)".formatted(socket), output(fenced));
            unfenced();
            var control = run(command, Map.of());
            assertEquals(0, exit(control), "unfenced the server reads it, or the refusal proves nothing: " + control);
            assertEquals(SECRET, output(control));
        } finally {
            startOutside(List.of("tmux", "-L", label, "kill-server")).waitFor(Duration.ofSeconds(5));
            // tmux 3.8 leaves its socket behind a kill-server (measured here).
            Files.deleteIfExists(Path.of(socket));
        }
    }

    /**
     * JF-697: on macOS the fenced command's own tmux listens in a folder of its own, {@code TMUX_TMPDIR}, so it still
     * serves the command while tmux's default folder is refused. A {@code TMUX} naming a server in that refused folder,
     * as in a JClaw started in a tmux pane, does not reach the command: tmux given neither {@code -L} nor {@code -S}
     * would connect there.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheFencedCommandsOwnTmuxRunsInAFolderOfItsOwn() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("tmux");
        ConfigService.set("shell.allowlist", "tmux");

        var socket = Path.of(System.getProperty("java.io.tmpdir"), "jclaw-fence-" + ProcessHandle.current().pid(),
                "tmux-" + UID, "default");
        try {
            var own = run("tmux new-session -d -s inside 'sleep 30' "
                    + "&& tmux display-message -p -t inside '#{session_name} #{session_windows}' && tmux kill-server",
                    Map.of("TMUX", "/private/tmp/tmux-%d/default,4242,0".formatted(UID)));

            assertEquals(0, exit(own), own.toString());
            assertEquals("inside 1", output(own));
            assertTrue(Files.exists(socket, LinkOption.NOFOLLOW_LINKS), "the command's server listened elsewhere");
        } finally {
            // Left behind by kill-server, it would keep the fence's folder from every later sweep.
            Files.deleteIfExists(socket);
        }
    }

    /**
     * JF-697: a tmux server an earlier JClaw's fence started stays in that fence's folder after a restart and runs a
     * client's command behind that fence's rules, whose rule against an attach names the earlier JClaw's pid, so a
     * command could have it attach to the new JClaw. The fence refuses every fence's folder but the command's own. A
     * server started outside, in the folder of a fence named for a process still running so no sweep removes it, stands
     * in; unfenced, it reads the hidden file.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacATmuxServerAnEarlierFenceStartedRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("tmux");
        var earlierJclaw = startOutside(List.of("sleep", "300"));
        var folder = Files.createDirectory(Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
                .resolve("jclaw-fence-" + earlierJclaw.pid()), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var label = "jf697-" + UUID.randomUUID().toString().substring(0, 8);
        var socket = folder.resolve("tmux-" + UID).resolve(label);
        var outside = new ProcessBuilder("tmux", "-L", label, "new-session", "-d", "-s", "outside", "sleep 300").redirectErrorStream(true);
        outside.environment().remove("TMUX");
        outside.environment().put("TMUX_TMPDIR", folder.toString());
        var server = outside.start();
        started.add(server);
        ConfigService.set("shell.allowlist", "tmux");
        var command = "tmux -S %s run-shell 'cat %s'".formatted(socket, secret);
        try {
            assertEquals(0, server.waitFor(), "the tmux server outside did not start");

            var fenced = run(command, Map.of());

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals("error connecting to %s (Operation not permitted)".formatted(socket), output(fenced));
            unfenced();
            var control = run(command, Map.of());
            assertEquals(0, exit(control), "unfenced the server reads it, or the refusal proves nothing: " + control);
            assertEquals(SECRET, output(control));
        } finally {
            startOutside(List.of("tmux", "-S", socket.toString(), "kill-server")).waitFor(Duration.ofSeconds(5));
            Files.deleteIfExists(socket);
            Files.deleteIfExists(socket.getParent());
            Files.deleteIfExists(folder);
        }
    }

    /**
     * JF-708: the fence refuses every Apple Event a command sends, so it cannot have an app started outside run a
     * command for it. The refusal is {@code -600}, where macOS alone answers {@code -10004}, so it is the fence's rule.
     * A throwaway applet that copies the hidden file when asked to open a document stands in. Open Documents needs no
     * consent, so neither run here asks for any.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAnAppStartedOutsideRunsNothingForAFencedCommandsAppleEvent() throws Exception {
        assumeWorkingSandbox();
        var folder = Files.createTempDirectory("jf708-").toRealPath();
        var id = "com.jclaw.jf708.probe" + UUID.randomUUID().toString().substring(0, 8);
        var copy = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve(id + ".txt");
        var app = probeApplet(folder, id, copy);
        var document = Files.writeString(folder.resolve("probe.txt"), "probe\n");
        ConfigService.set("shell.allowlist", "osascript");
        var command = ("osascript -e 'try' -e 'tell application id \"%s\" to open POSIX file \"%s\"' -e 'return \"sent\"' "
                + "-e 'on error message number code' -e 'return (code as text) & \": \" & message' -e 'end try'")
                .formatted(id, document);
        try {
            assertEquals(0, startOutside(List.of("/usr/bin/open", "-g", "-j", app.toString())).waitFor(), "open refused the applet");
            assumeTrue(appletRunning(app, Duration.ofSeconds(15)),
                    "LaunchServices starts no app here, so a refusal would prove nothing");

            var fenced = run(command, Map.of());

            assertEquals(0, exit(fenced), fenced.toString());
            assertEquals("-600: Jf708Probe got an error: Application isn\u2019t running.", output(fenced));
            var window = Duration.ofSeconds(2);
            AwaitFixture.await().during(window).atMost(window.plusSeconds(5))
                    .failFast("the applet ran the command", () -> Files.exists(copy)).until(() -> !Files.exists(copy));
            unfenced();
            var control = run(command, Map.of());
            assertEquals(0, exit(control), control.toString());
            assertEquals("sent", output(control));
            assertSecretWritten(copy, "unfenced the applet reads it, or the refusal proves nothing");
        } finally {
            ProcessHandle.allProcesses().filter(p -> isApplet(p, app)).forEach(ProcessHandle::destroy);
            new ProcessBuilder(LSREGISTER, "-u", app.toString()).start().waitFor(Duration.ofSeconds(10));
            Files.deleteIfExists(copy);
            deleteTree(folder);
        }
    }

    /** JF-708: AppleScript that sends no event to another app runs fenced as it does unfenced. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAFencedCommandsAppleScriptStillRunsWhatNeedsNoOtherApp() {
        assumeWorkingSandbox();
        ConfigService.set("shell.allowlist", "osascript");
        var command = "osascript -e 'return (do shell script \"echo inside\") & \" \" & (POSIX path of (path to home folder))"
                + " & \" \" & (2 + 3)'";
        var expected = "inside " + System.getProperty("user.home") + "/ 5";

        var fenced = run(command, Map.of());

        assertEquals(0, exit(fenced), fenced.toString());
        assertEquals(expected, output(fenced));
        unfenced();
        assertEquals(expected, output(run(command, Map.of())));
    }

    /**
     * JF-1683: with the operator's switch on, the Main Agent's command opens an app and has it act, though neither
     * program is on the allowlist, and every other command stays behind the fence. The applet needs no consent, as above.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheOperatorsSwitchLetsTheMainAgentsCommandsOpenAndControlAnApp() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set("shell.macAutomation", "true");
        withClosedApplet((open, control, copy, app) -> onTurn(true, () -> {
            assertRan("", open);
            assertTrue(appletRunning(app, Duration.ofSeconds(15)), "the applet did not start");
            assertRan("sent", control);
            assertSecretWritten(copy, "the applet acted on the command's event");
            assertRan("5", "osascript -e 'return 2 + 3'");
            var cat = JsonParser.parseString(execute("cat '" + secret + "'", main())).getAsJsonObject();
            assertEquals(1, exit(cat), "another command reads no more than before: " + cat);
        }));
    }

    /** JF-1683: whoever or whatever keeps a command from the Mac's apps, the refusal says so, and nothing starts. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACommandKeptFromOtherAppsIsToldWhy() throws Exception {
        assumeWorkingSandbox();
        var custom = new Agent();
        custom.name = "jf1683-custom";
        withClosedApplet((open, control, copy, app) -> {
            var switchOff = "Tell the operator they can turn on macAutomation in Settings, Shell Execution.";
            onTurn(true, () -> assertKeptFromApps(switchOff, main(), open, control));
            ConfigService.set("shell.allowlist", "open,osascript");
            // macOS words the refusal differently for an app that is named.
            var openByName = "open -g -j -a '" + app + "'";
            onTurn(true, () -> assertKeptFromApps(switchOff, main(), open, openByName, control));
            ConfigService.set("shell.macAutomation", "true");
            onTurn(false, () -> assertKeptFromApps("Only the operator can have a command open or control Mac apps.",
                    main(), open, control));
            onTurn(true, () -> assertKeptFromApps("Only the Main Agent's commands can open or control Mac apps.",
                    custom, open));
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            onTurn(true, () -> assertKeptFromApps("The sandbox setting confines this command", main(), open));
            assertFalse(appletRunning(app, Duration.ofSeconds(2)), "a refused command started the applet");
            assertFalse(Files.exists(copy));
        });
    }

    /** A switch the operator did not turn on widens nothing for a command that names no Mac automation. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheSwitchLeavesTheRestOfTheAllowlistAlone() {
        ConfigService.set("shell.macAutomation", "true");

        var refused = Objects.requireNonNull(onTurnGet(true, () -> execute("launchctl list", main())));

        assertTrue(refused.contains("Command 'launchctl' is not in the allowed commands list."), refused);
    }

    private interface AppletCase {
        void run(String open, String control, Path copy, Path app) throws Exception;
    }

    /** {@code body} with a command that opens {@link #probeApplet}, not running yet, and one that has it copy the hidden file. */
    private void withClosedApplet(AppletCase body) throws Exception {
        var folder = Files.createTempDirectory("jf1683-").toRealPath();
        var id = "com.jclaw.jf1683.probe" + UUID.randomUUID().toString().substring(0, 8);
        var copy = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve(id + ".txt");
        var app = probeApplet(folder, id, copy);
        var document = Files.writeString(folder.resolve("probe.txt"), "probe\n");
        try {
            body.run("open -g -j '" + app + "'", ("osascript -e 'tell application \"%s\" to open POSIX file \"%s\"' "
                    + "-e 'return \"sent\"'").formatted(app, document), copy, app);
        } finally {
            ProcessHandle.allProcesses().filter(p -> isApplet(p, app)).forEach(ProcessHandle::destroy);
            new ProcessBuilder(LSREGISTER, "-u", app.toString()).start().waitFor(Duration.ofSeconds(10));
            Files.deleteIfExists(copy);
            deleteTree(folder);
        }
    }

    private void assertRan(String expected, String command) {
        var result = JsonParser.parseString(execute(command, main())).getAsJsonObject();
        assertEquals(0, exit(result), result.toString());
        assertEquals(expected, output(result));
    }

    private void assertKeptFromApps(String why, Agent agent, String... commands) {
        for (var command : commands) {
            var refused = execute(command, agent);
            assertTrue(refused.contains("was kept from opening or controlling another Mac app.") && refused.contains(why), command + ": " + refused);
        }
    }

    private String execute(String command, Agent agent) {
        var args = new JsonObject();
        args.addProperty("command", command);
        return tool.execute(args.toString(), agent);
    }

    private static void onTurn(boolean operator, Runnable body) {
        onTurnGet(operator, () -> {
            body.run();
            return "";
        });
    }

    /** {@code body} on a turn of the operator's web chat, or of a stranger's Telegram chat. */
    private static <T> T onTurnGet(boolean operator, Supplier<T> body) {
        var chat = Tx.run(() -> {
            var found = Agent.findByName("jf1683-chat");
            var agent = found != null ? found : AgentService.create("jf1683-chat", "openrouter", "gpt-4.1");
            return ConversationService.create(agent, operator ? "web" : "telegram", operator ? "operator" : "6262").id;
        });
        return OwnerTagFixture.inChat(operator, chat, () -> ToolContext.withConversation(chat, body));
    }

    private static final String LSREGISTER =
            "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister";

    /**
     * A stay-open applet, {@code Jf708Probe.app} with no Dock icon, that copies the hidden file to {@code copy} when
     * asked to open a document. Signed again once its {@code Info.plist} changes, which voids osacompile's signature.
     */
    private Path probeApplet(Path folder, String id, Path copy) throws Exception {
        var source = Files.writeString(folder.resolve("probe.applescript"), """
                on open theItems
                	do shell script "/bin/cat '%s' > '%s'"
                end open
                """.formatted(secret, copy));
        var app = folder.resolve("Jf708Probe.app");
        for (var step : List.of(
                List.of("/usr/bin/osacompile", "-s", "-o", app.toString(), source.toString()),
                List.of("/usr/libexec/PlistBuddy", "-c", "Add :CFBundleIdentifier string " + id, "-c",
                        "Add :LSUIElement bool true", app.resolve("Contents/Info.plist").toString()),
                List.of("/usr/bin/codesign", "-f", "-s", "-", app.toString()))) {
            var process = new ProcessBuilder(step).redirectErrorStream(true).start();
            var printed = new String(process.getInputStream().readAllBytes());
            assertEquals(0, process.waitFor(), step.getFirst() + ": " + printed);
        }
        return app;
    }

    /** Whether the applet is running within {@code limit}, read from the process table every 100 ms. */
    private static boolean appletRunning(Path app, Duration limit) {
        return AwaitFixture.await().atMost(limit).pollInterval(Duration.ofMillis(100))
                .untilOrTimeout(() -> ProcessHandle.allProcesses().anyMatch(p -> isApplet(p, app))).isSuccess();
    }

    private static boolean isApplet(ProcessHandle process, Path app) {
        return process.info().command().filter(c -> c.startsWith(app + "/Contents/MacOS/")).isPresent();
    }

    /**
     * The fenced command gets the folders it hides as empty ones of its own: tmux needs its folder private, and so a
     * tmux server the command starts serves it within the command. Outside, tmux's folder is left private as tmux
     * makes it, so a server the operator starts later still trusts it.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFencedCommandsOwnTmuxRunsInAPrivateFolderOfItsOwn() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("tmux");
        assumeTrue(bwrapTakesPerms(), "this bwrap refuses --perms, so the command's own tmux refuses its folder");
        var label = "jf684-own-" + UUID.randomUUID().toString().substring(0, 8);
        ConfigService.set("shell.allowlist", "tmux,stat");

        var own = run(("stat -c '%%a %%U' /tmp/tmux-%d && tmux -L %s new-session -d -s inside 'sleep 30' "
                + "&& tmux -L %s display-message -p -t inside '#{session_name} #{session_windows}' "
                + "&& tmux -L %s kill-server").formatted(UID, label, label, label), Map.of("TMUX_TMPDIR", ""));

        assertEquals(0, exit(own), own.toString());
        assertEquals("700 " + System.getProperty("user.name") + "\ninside 1", output(own));
        var outside = Path.of("/tmp/tmux-" + UID);
        assertTrue(Files.isDirectory(outside, LinkOption.NOFOLLOW_LINKS));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(outside)));
        assertFalse(Files.exists(outside.resolve(label)), "the command's server listened outside the fence");
    }

    /**
     * Where bwrap refuses {@code --perms}, as bubblewrap 0.4.0 on Rocky Linux, RHEL and AlmaLinux 8 does, the fence still
     * empties the services' folders, at bwrap's 755 rather than the 700 tmux needs, and JClaw says why; where the
     * plain probe fails too, nothing starts and the refusal names that cause. The stand-ins print what bubblewrap 0.4.0
     * printed on Rocky 8, and what a setuid bwrap printed with user namespaces refused.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxABwrapWithoutPermsStillEmptiesTheServicesFolders() throws Exception {
        assumeWorkingSandbox();
        var tmp = Path.of("/tmp");
        var tmux = tmp.resolve("tmux-" + UID);
        HarnessSandbox.existingServiceFolders(UID, tmp);
        var marker = Files.writeString(tmux.resolve("jf684-" + UUID.randomUUID().toString().substring(0, 8)), "");
        ConfigService.set("shell.allowlist", "stat,ls");
        var command = "stat -c '%%a' %s && ls -A %s".formatted(tmux, tmux);
        var refusesPerms = List.of("/bin/sh", "-c", "echo 'bwrap: Unknown option --perms'; exit 1");
        try {
            var ran = new ArrayList<JsonObject>();
            var logged = EventLogger.captureForTest(() -> ran.add(
                    HarnessSandbox.callWithMainFenceProbeForTest(refusesPerms, List.of("true"), () -> run(command, Map.of()))));

            assertEquals(0, exit(ran.getFirst()), ran.toString());
            assertEquals("755", output(ran.getFirst()), "emptied, with no mode");
            assertEquals(List.of("Sandbox: this bwrap refuses --perms, which bubblewrap 0.5.0 added (bwrap: Unknown option"
                            + " --perms), so the Main Agent's commands get the folders of the services running as JClaw's"
                            + " user empty at mode 755, where a tmux or screen of their own refuses them"),
                    logged.stream().map(EventLogger.Captured::message).filter(m -> m.startsWith("Sandbox:")).toList());
            var takesPerms = bwrapTakesPerms();
            var real = run(command, Map.of());
            assertEquals(takesPerms ? "700" : "755", output(real), "this bwrap takes --perms: " + takesPerms + ", " + real);

            var noUserNamespace = List.of("/bin/sh", "-c",
                    "echo 'bwrap: Creating new namespace failed: Operation not permitted'; exit 1");
            var refused = HarnessSandbox.callWithMainFenceProbeForTest(refusesPerms, noUserNamespace, () -> assertThrows(
                    HarnessSandbox.SandboxUnavailableException.class, () -> HarnessSandbox.wrapMainFence(List.of("true"),
                            WorkspaceFiles.workspaceRoot().toFile(), Map.of())));
            assertEquals("'bwrap' cannot start the Main Agent's user namespace: "
                    + "bwrap: Creating new namespace failed: Operation not permitted", refused.getMessage());
        } finally {
            Files.deleteIfExists(marker);
        }
    }

    /**
     * Where tmux's folder is missing, JClaw makes it private, as tmux makes it, before the fence mounts over it: bwrap
     * would make the mount point readable to all, and tmux outside would then refuse it. Root's uid is 0.
     */
    @Test
    void aMissingTmuxFolderIsMadePrivateBeforeTheFenceMountsOverIt() throws IOException {
        var tmp = Files.createTempDirectory("jf684-tmp");
        try {
            for (var uid : List.of(0L, 1000L)) {
                var tmux = tmp.resolve("tmux-" + uid);

                var found = HarnessSandbox.existingServiceFolders(uid, tmp);

                assertEquals("rwx------", PosixFilePermissions.toString(
                        Files.getPosixFilePermissions(tmux, LinkOption.NOFOLLOW_LINKS)), "uid " + uid);
                assertEquals(List.of(tmux.toString()), underTmp(found, tmp), "uid " + uid);
            }
        } finally {
            deleteTree(tmp);
        }
    }

    /** One already there, the operator's tmux's, keeps its mode and what it holds. */
    @Test
    void aTmuxFolderAlreadyThereIsLeftAsItIs() throws IOException {
        var tmp = Files.createTempDirectory("jf684-tmp");
        try {
            var tmux = Files.createDirectory(tmp.resolve("tmux-1000"));
            Files.setPosixFilePermissions(tmux, PosixFilePermissions.fromString("rwxr-x---"));
            Files.writeString(tmux.resolve("default"), "");

            var found = HarnessSandbox.existingServiceFolders(1000, tmp);

            assertEquals("rwxr-x---", PosixFilePermissions.toString(Files.getPosixFilePermissions(tmux)));
            try (var listed = Files.list(tmux)) {
                assertEquals(List.of("default"), listed.map(f -> f.getFileName().toString()).toList());
            }
            assertEquals(List.of(tmux.toString()), underTmp(found, tmp));
        } finally {
            deleteTree(tmp);
        }
    }

    /** With no uid, the fence cannot name the operator's folders, so it starts nothing and makes nothing. */
    @Test
    void anUnknownUidStartsNoFenceAndMakesNoFolder() throws IOException {
        var tmp = Files.createTempDirectory("jf684-tmp");
        try {
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.existingServiceFolders(-1, tmp));

            assertEquals("JClaw's own uid cannot be read here, so the fence cannot find the folders of the services"
                    + " that run as JClaw's user", refused.getMessage());
            try (var listed = Files.list(tmp)) {
                assertEquals(List.of(), listed.toList());
            }
        } finally {
            deleteTree(tmp);
        }
    }

    /**
     * JF-701: the X server's socket folder is listed where it is a folder, never followed through a link and never
     * made, since an X server wants it root's.
     */
    @Test
    void theXServersSocketFolderIsListedOnlyWhereItIsAFolder() throws IOException {
        var tmp = Files.createTempDirectory("jf701-tmp");
        try {
            var tmux = tmp.resolve("tmux-1000").toString();
            var x11 = tmp.resolve(".X11-unix");

            assertEquals(List.of(tmux), underTmp(HarnessSandbox.existingServiceFolders(1000, tmp), tmp));
            assertFalse(Files.exists(x11, LinkOption.NOFOLLOW_LINKS), "the X server's folder was made");

            Files.createSymbolicLink(x11, Files.createDirectory(tmp.resolve("elsewhere")));
            assertEquals(List.of(tmux), underTmp(HarnessSandbox.existingServiceFolders(1000, tmp), tmp), "a link");

            Files.delete(x11);
            Files.createDirectory(x11);
            var found = HarnessSandbox.existingServiceFolders(1000, tmp);
            assertEquals(List.of(tmux, x11.toString()), underTmp(found, tmp));
            assertEquals(Stream.of("/run/user", "/run/screen")
                    .filter(dir -> Files.isDirectory(Path.of(dir), LinkOption.NOFOLLOW_LINKS)).toList(),
                    found.stream().filter(dir -> dir.startsWith("/run/")).toList(), "the fixed folders this computer has");
        } finally {
            deleteTree(tmp);
        }
    }

    /**
     * JF-701: the fence hides the cookie file JClaw's {@code XAUTHORITY} names, then {@code .Xauthority} in JClaw's
     * {@code HOME} and in the user's home, at its real path, each once, in that order. With neither variable set, as
     * in JClaw started by a service, the user's home still names it.
     */
    @Test
    void theFenceHidesJclawsXauthorityAndTheHomesCookieAtTheirRealPaths() throws IOException {
        var root = Files.createTempDirectory("jf701-cookies").toRealPath();
        try {
            var home = Files.createDirectory(root.resolve("home"));
            var userHome = Files.createDirectory(root.resolve("user"));
            var named = Files.writeString(root.resolve("named"), "cookie");
            var target = Files.writeString(root.resolve("target"), "cookie");
            Files.createSymbolicLink(home.resolve(".Xauthority"), target);
            var users = Files.writeString(userHome.resolve(".Xauthority"), "cookie");
            var both = Map.of("XAUTHORITY", named.toString(), "HOME", home.toString());

            assertEquals(List.of(named, target, users),
                    HarnessSandbox.displayCookies(both, userHome.toString(), List.of(), List.of()));
            assertEquals(List.of(named), HarnessSandbox.displayCookies(Map.of("XAUTHORITY", named.toString()), "",
                    List.of(), List.of()), "XAUTHORITY alone");
            assertEquals(List.of(target),
                    HarnessSandbox.displayCookies(Map.of("HOME", home.toString()), "", List.of(), List.of()),
                    "HOME alone");
            assertEquals(List.of(users),
                    HarnessSandbox.displayCookies(Map.of(), userHome.toString(), List.of(), List.of()),
                    "the user's home alone");
            assertEquals(List.of(target), HarnessSandbox.displayCookies(
                    Map.of("XAUTHORITY", home.resolve(".Xauthority").toString(), "HOME", home.toString()),
                    home.toString(), List.of(), List.of()), "the same file named three times");
            assertEquals(List.of(),
                    HarnessSandbox.displayCookies(Map.of("PATH", home.toString()), "", List.of(), List.of()),
                    "no variable that names a cookie");
        } finally {
            deleteTree(root);
        }
    }

    /**
     * JF-701: no cookie is hidden that is missing, a folder or named by a relative path, where bwrap would make a mount
     * point, refuse to start or meet another file, nor one beneath a folder the fence already empties.
     */
    @Test
    void theFenceHidesNoCookieThatIsMissingNotAFileRelativeOrAlreadyEmptied() throws IOException {
        var root = Files.createTempDirectory("jf701-cookies").toRealPath();
        try {
            var home = Files.createDirectory(root.resolve("home"));
            var folder = Files.createDirectory(root.resolve("folder"));
            var named = Files.writeString(root.resolve("named"), "cookie");
            var relative = Path.of("").toAbsolutePath().relativize(named).toString();
            var emptied = Files.createDirectory(root.resolve("run"));
            var inEmptied = Files.writeString(emptied.resolve("xauth"), "cookie");
            var services = List.of("--perms", "0700", "--tmpfs", emptied.toString());

            assertEquals(List.of(), HarnessSandbox.displayCookies(Map.of("HOME", home.toString()), home.toString(),
                    List.of(), List.of()), "missing");
            assertEquals(List.of(),
                    HarnessSandbox.displayCookies(xauthority(folder.toString()), "", List.of(), List.of()), "a folder");
            assertTrue(Files.isRegularFile(Path.of(relative)), relative);
            assertEquals(List.of(), HarnessSandbox.displayCookies(Map.of("XAUTHORITY", relative, "HOME", ""), "",
                    List.of(), List.of()), "relative");
            assertEquals(List.of(),
                    HarnessSandbox.displayCookies(xauthority(inEmptied.toString()), "", List.of(), services),
                    "emptied");
            assertEquals(List.of(named),
                    HarnessSandbox.displayCookies(xauthority(named.toString()), "", List.of(), services));
        } finally {
            deleteTree(root);
        }
    }

    /**
     * JF-782: the session manager's cookie (ICE) is hidden as the X display's is: the file JClaw's
     * {@code ICEAUTHORITY} names, then {@code .ICEauthority} in JClaw's {@code HOME} and in the user's home, each after
     * the X cookie of the same source.
     */
    @Test
    void theFenceHidesTheSessionManagersCookieWhereJclawsEnvironmentAndTheHomesNameIt() throws IOException {
        var root = Files.createTempDirectory("jf782-cookies").toRealPath();
        try {
            var home = Files.createDirectory(root.resolve("home"));
            var userHome = Files.createDirectory(root.resolve("user"));
            var xNamed = Files.writeString(root.resolve("x"), "cookie");
            var iceNamed = Files.writeString(root.resolve("ice"), "cookie");
            var homeX = Files.writeString(home.resolve(".Xauthority"), "cookie");
            var homeIce = Files.writeString(home.resolve(".ICEauthority"), "cookie");
            var userIce = Files.writeString(userHome.resolve(".ICEauthority"), "cookie");
            var all = Map.of("XAUTHORITY", xNamed.toString(), "ICEAUTHORITY", iceNamed.toString(),
                    "HOME", home.toString());

            assertEquals(List.of(xNamed, iceNamed, homeX, homeIce, userIce),
                    HarnessSandbox.displayCookies(all, userHome.toString(), List.of(), List.of()));
            assertEquals(List.of(iceNamed),
                    HarnessSandbox.displayCookies(Map.of("ICEAUTHORITY", iceNamed.toString()), "", List.of(),
                            List.of()), "ICEAUTHORITY alone");
            assertEquals(List.of(userIce),
                    HarnessSandbox.displayCookies(Map.of(), userHome.toString(), List.of(), List.of()),
                    "the user's home alone");
        } finally {
            deleteTree(root);
        }
    }

    /**
     * JF-782: a cookie file the running session names is hidden like one JClaw's environment names, at its real path,
     * after those and once, and only where it is a regular file named by an absolute path outside a folder the fence
     * already empties.
     */
    @Test
    void theFenceHidesTheCookieFilesTheRunningSessionNames() throws IOException {
        var root = Files.createTempDirectory("jf782-session").toRealPath();
        try {
            var serverAuth = Files.writeString(root.resolve("serverauth"), "cookie");
            var target = Files.writeString(root.resolve("target"), "cookie");
            var link = Files.createSymbolicLink(root.resolve("xauth_link"), target);
            var named = Files.writeString(root.resolve("named"), "cookie");
            var folder = Files.createDirectory(root.resolve("folder"));
            var emptied = Files.createDirectory(root.resolve("run"));
            var inEmptied = Files.writeString(emptied.resolve("xauthority"), "cookie");
            var relative = Path.of("").toAbsolutePath().relativize(serverAuth).toString();
            var session = List.of(serverAuth.toString(), link.toString(), named.toString(),
                    root.resolve("gone").toString(), folder.toString(), relative, inEmptied.toString(),
                    serverAuth.toString());

            var services = List.of("--perms", "0700", "--tmpfs", emptied.toString());

            assertEquals(List.of(serverAuth, target, named),
                    HarnessSandbox.displayCookies(Map.of(), "", session, services));
            assertEquals(List.of(named, serverAuth, target), HarnessSandbox.displayCookies(xauthority(named.toString()),
                    "", session, services), "JClaw's own first, then the session's, each once");
        } finally {
            deleteTree(root);
        }
    }

    /**
     * JF-782: the session names a cookie file by an X server's {@code -auth} and by a process's {@code XAUTHORITY} and
     * {@code ICEAUTHORITY}, in pid order and once each; a process in another user namespace, as every fenced command
     * is, or another uid's, whose namespace a JClaw not run as root may not read (measured), names nothing.
     */
    @Test
    void theSessionNamesTheXServersAuthFileAndItsProcessesCookieVariables() throws IOException {
        var proc = Files.createTempDirectory("jf782-proc");
        var files = Files.createTempDirectory("jf782-named").toRealPath();
        try {
            var serverAuth = namedFile(files, "serverauth.a");
            var xauth = namedFile(files, "xauth_b");
            var ice = namedFile(files, "ice");
            var lightdm = namedFile(files, "xauthority");
            jclaw(proc, List.of());
            fakeProcess(proc, 41, List.of("Xvfb", ":3", "-auth", serverAuth, "-nolisten", "tcp"),
                    List.of("HOME=/home/u", "XAUTHORITY=" + xauth, "ICEAUTHORITY=" + ice, "XAUTHORITY=" + serverAuth));
            fakeProcess(proc, 7, List.of("xterm", "-e", "/bin/sh"),
                    List.of("PATH=/bin", "XAUTHORITY=" + lightdm, "NOT_XAUTHORITY=" + namedFile(files, "not")));
            var fenced = fakeProcess(proc, 300, List.of("Xvfb", "-auth", namedFile(files, "fenced")),
                    List.of("XAUTHORITY=" + namedFile(files, "fenced-x")));
            namespace(fenced, "user:[4026532001]");
            var otherUid = fakeProcess(proc, 55, List.of("Xvfb", "-auth", namedFile(files, "other-uid")),
                    List.of("XAUTHORITY=" + namedFile(files, "other-uid-x")));
            Files.delete(otherUid.resolve("ns/user"));
            fakeProcess(proc, 9, List.of("Xorg", "-auth"), List.of());
            Files.createDirectory(proc.resolve("sys"));

            assertEquals(List.of(lightdm, serverAuth, xauth, ice), HarnessSandbox.sessionCookieNames(proc, UID));

            Files.delete(proc.resolve("100/ns/user"));
            assertEquals(List.of(), HarnessSandbox.sessionCookieNames(proc, UID), "JClaw's own namespace unknown");
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * JF-782: the two processes JClaw starts outside each sandbox name no cookie file for a later fence to cover. A
     * bwrap stays in JClaw's user namespace as JClaw's uid, with the command's own environment, the model's {@code env}
     * included, and a stdio MCP server's arguments on its argv, wherever its parent is, since one outlives a JClaw that
     * stops without killing it; so does the shell {@code withSignalFilter} starts it through, until it becomes bwrap,
     * matched by its exact script. Any other process JClaw started outside the fence still names its files: an
     * {@code xvfb-run} that a stdio MCP server run without the fence wraps its browser in starts an Xvfb whose cookie
     * the fence must hide from every fenced command, or one reaches that display.
     */
    @Test
    void aSandboxsBwrapAndItsShellNameNoCookieWhileAnXServerJclawStartedDoes() throws IOException {
        var proc = Files.createTempDirectory("jf782-proc");
        var files = Files.createTempDirectory("jf782-named").toRealPath();
        try {
            jclaw(proc, List.of());
            fakeProcess(proc, 200, List.of("/usr/bin/bwrap", "--unshare-user", "--dev-bind", "/", "/", "Xvfb",
                    "-auth", namedFile(files, "mcp-argument")), List.of("XAUTHORITY=" + namedFile(files, "model")));
            fakeProcess(proc, 201, List.of("/bin/sh", "-c", "exec \"$@\" 9<\"$0\"", "/tmp/filter", "/usr/bin/bwrap",
                    "--seccomp", "9", "Xvfb", "-auth", namedFile(files, "wrapper-argument")),
                    List.of("XAUTHORITY=" + namedFile(files, "model-x"), "ICEAUTHORITY=" + namedFile(files, "model-ice")));
            fakeProcess(proc, 202, List.of("bwrap", "--unshare-user", "--ro-bind", "/", "/", "sh"),
                    List.of("XAUTHORITY=" + namedFile(files, "confined")));
            var xvfbRun = Files.createDirectory(files.resolve("xvfb-run.Ab12Cd"));
            var cookie = namedFile(xvfbRun, "Xauthority");
            fakeProcess(proc, 203, List.of("/bin/sh", "/usr/bin/xvfb-run", "-a", "npx", "browser-mcp"), List.of());
            fakeProcess(proc, 204, List.of("Xvfb", ":99", "-screen", "0", "1280x1024x24", "-nolisten", "tcp",
                    "-auth", cookie), List.of());
            fakeProcess(proc, 205, List.of("node", "browser-mcp.js"), List.of("XAUTHORITY=" + cookie));
            var nearMiss = namedFile(files, "near-miss");
            fakeProcess(proc, 206, List.of("/bin/sh", "-c", "exec \"$@\"", "/usr/bin/bwrap"),
                    List.of("XAUTHORITY=" + nearMiss));
            fakeProcess(proc, 300, List.of("/usr/bin/bwrap", "--unshare-user", "Xvfb", "-auth",
                    namedFile(files, "orphan-argument")), List.of("XAUTHORITY=" + namedFile(files, "orphan")));

            assertEquals(List.of(cookie, nearMiss), HarnessSandbox.sessionCookieNames(proc, UID));
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * JF-782 comment 18308: a program names a cookie file by its {@code -auth} argument whatever its name, so an X
     * server under a name no list holds, such as a kdrive server or a launcher's own, still has its cookie covered. A
     * tool whose {@code -auth} names a file of its own has every fenced command see that file empty: a fault that
     * shows, where a missed cookie would let a fenced command reach a display. Each {@code -auth} on the argv counts.
     */
    @Test
    void anXServerUnderAnyNameNamesItsCookieByItsAuthArgument() throws IOException {
        var proc = Files.createTempDirectory("jf782-proc");
        var files = Files.createTempDirectory("jf782-named").toRealPath();
        try {
            jclaw(proc, List.of());
            var listed = namedFile(files, "listed");
            var kdrive = namedFile(files, "kdrive");
            var launcher = namedFile(files, "launcher");
            var vnc = namedFile(files, "vnc");
            var token = namedFile(files, "token.json");
            var first = namedFile(files, "first");
            var second = namedFile(files, "second");
            fakeProcess(proc, 40, List.of("/usr/lib/xorg/Xorg", ":0", "-auth", listed), List.of());
            fakeProcess(proc, 41, List.of("Xfbdev", ":1", "-auth", kdrive), List.of());
            fakeProcess(proc, 42, List.of("/opt/remote/bin/display-server", ":2", "-auth", launcher), List.of());
            fakeProcess(proc, 43, List.of("x11vnc", "-display", ":0", "-auth", vnc), List.of());
            fakeProcess(proc, 44, List.of("/home/u/go/bin/tool", "-auth", token), List.of());
            fakeProcess(proc, 45, List.of("Xvfb", ":3", "-auth", first, "-auth", second), List.of());
            fakeProcess(proc, 46, List.of("-auth", namedFile(files, "program-name")), List.of());

            assertEquals(List.of(listed, kdrive, launcher, vnc, token, first, second),
                    HarnessSandbox.sessionCookieNames(proc, UID));
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * JF-782: a process names a cookie file only where its real, effective, saved and filesystem uid are all JClaw's
     * and it started with no privileges its starter lacked. A setuid program another user runs keeps that user's real
     * uid, argv and environment: su, sudo-rs and sudo.ws at their password prompts held real uid 1000 and the rest 0,
     * with that user's {@code XAUTHORITY} and AT_SECURE set (measured as root in the dev image). As root, JClaw reads
     * every user's namespace, so another uid's process is in reach there. A process with any one of its four uids
     * another's, AT_SECURE clear, or whose status or auxv cannot be read, names nothing.
     */
    @Test
    void aProcessNamesACookieOnlyWhereItRunsAsJclawsUidAloneAndStartedWithoutPrivileges() throws IOException {
        var proc = Files.createTempDirectory("jf782-proc");
        var files = Files.createTempDirectory("jf782-named").toRealPath();
        try {
            jclaw(proc, List.of());
            var own = namedFile(files, "own");
            fakeProcess(proc, 41, List.of("Xvfb", "-auth", own), List.of());
            var helper = fakeProcess(proc, 42, List.of("sudo", "sleep", "-auth", namedFile(files, "setuid")),
                    List.of("XAUTHORITY=" + namedFile(files, "setuid-x")));
            uids(helper, UID + 1, UID, UID, UID);
            privileged(helper, true);
            privileged(fakeProcess(proc, 43, List.of("Xorg", "-auth", namedFile(files, "secure")), List.of()),
                    true);
            uids(fakeProcess(proc, 44, List.of("Xvfb", "-auth", namedFile(files, "another-user")),
                    List.of("XAUTHORITY=" + namedFile(files, "another-user-x"))), UID + 1, UID + 1, UID + 1, UID + 1);
            Files.delete(fakeProcess(proc, 45, List.of("Xvfb", "-auth", namedFile(files, "no-auxv")), List.of())
                    .resolve("auxv"));
            Files.delete(fakeProcess(proc, 46, List.of("Xvfb", "-auth", namedFile(files, "no-status")), List.of())
                    .resolve("status"));
            var other = UID + 1;
            uids(fakeProcess(proc, 47, List.of("Xvfb", "-auth", namedFile(files, "real-other")), List.of()), other, UID,
                    UID, UID);
            uids(fakeProcess(proc, 48, List.of("Xvfb", "-auth", namedFile(files, "effective-other")), List.of()), UID,
                    other, UID, UID);
            uids(fakeProcess(proc, 49, List.of("Xvfb", "-auth", namedFile(files, "saved-other")), List.of()), UID, UID,
                    other, UID);
            uids(fakeProcess(proc, 50, List.of("Xvfb", "-auth", namedFile(files, "filesystem-other")), List.of()), UID,
                    UID, UID, other);

            assertEquals(List.of(own), HarnessSandbox.sessionCookieNames(proc, UID));
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * A process's names count only where its start time is the same before and after they are read: a pid freed during
     * the scan can pass to a fenced command's process, which runs as JClaw's uid with AT_SECURE clear. Each
     * {@code stat} here changes while the scan reads the process, as procfs would: one's CPU time grows, as any
     * process's does between two reads, and the other's start time is later, the pid's next process. Their names hold
     * ") (", as a process's may.
     */
    @Test
    void aProcessNamesACookieOnlyWhereItsStartTimeHoldsWhileItIsRead() throws Exception {
        var proc = Files.createTempDirectory("jf782-proc");
        var files = Files.createTempDirectory("jf782-named").toRealPath();
        try {
            jclaw(proc, List.of());
            var kept = namedFile(files, "kept");
            var running = fakeProcess(proc, 41, List.of("Xvfb", "-auth", kept), List.of());
            Files.writeString(running.resolve("stat"), stat(41, "x) (y", 3, 5000));
            var passedOn = fakeProcess(proc, 42, List.of("Xvfb", "-auth", namedFile(files, "passed")), List.of());
            Files.writeString(passedOn.resolve("stat"), stat(42, "x) (y", 3, 5000));
            try (var _ = statChangesWhenStatusIsRead(running, stat(41, "x) (y", 4, 5000));
                 var _ = statChangesWhenStatusIsRead(passedOn, stat(42, "x) (y", 3, 5001))) {
                assertEquals(List.of(kept), HarnessSandbox.sessionCookieNames(proc, UID));
            }
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * A 32-bit program's {@code auxv} has 32-bit pairs on a 64-bit kernel, read by the program's ELF class: its cookie
     * counts where AT_SECURE is clear and not where it is set. A 64-bit program's {@code auxv} is read 64 bits wide,
     * and a program that is no ELF file names nothing, as one whose {@code auxv} cannot be read.
     */
    @Test
    void theAuxvIsReadAsWideAsTheProgramsWords() throws IOException {
        var proc = Files.createTempDirectory("jf782-proc");
        var files = Files.createTempDirectory("jf782-named").toRealPath();
        try {
            jclaw(proc, List.of());
            var clear = namedFile(files, "clear");
            var narrow = fakeProcess(proc, 41, List.of("Xvfb", "-auth", clear), List.of());
            program(narrow, 1);
            privileged32(narrow, false);
            var secure = fakeProcess(proc, 42, List.of("Xvfb", "-auth", namedFile(files, "secure")), List.of());
            program(secure, 1);
            privileged32(secure, true);
            var wide = fakeProcess(proc, 43, List.of("Xvfb", "-auth", namedFile(files, "wide")), List.of());
            privileged32(wide, false);
            var script = fakeProcess(proc, 44, List.of("Xvfb", "-auth", namedFile(files, "script")), List.of());
            Files.writeString(script.resolve("exe"), "#!/bin/sh\n");

            assertEquals(List.of(clear), HarnessSandbox.sessionCookieNames(proc, UID));
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * JF-782: the fence binds over itself only a folder above a cookie that a command of JClaw's uid could rename, one
     * whose parent it may write to or owns, outermost first. Bound too, {@code /tmp} or {@code /usr} would be a mount of
     * its own, and the kernel moves no file from one mount to another (EXDEV). As root, every folder can be written to.
     */
    @Test
    void theFenceBindsOverItselfOnlyTheFoldersACommandCouldRename() throws IOException {
        var tmp = Path.of("/tmp").toRealPath();
        var root = Files.createTempDirectory(tmp, "jf782-folders");
        var locked = Files.createDirectory(root.resolve("locked"));
        try {
            var xvfbRun = Files.createDirectory(root.resolve("xvfb-run.Ab12Cd"));
            var sub = Files.createDirectory(locked.resolve("sub"));
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
            var expected = new ArrayList<Path>();
            if (UID == 0) expected.add(tmp);
            expected.addAll(List.of(root, xvfbRun, locked, sub));

            assertEquals(expected,
                    HarnessSandbox.renamableFolders(List.of(xvfbRun.resolve("Xauthority"), sub.resolve("cookie")), UID));
            var system = Path.of("/usr/bin/jf782-absent");
            assertEquals(UID == 0 ? List.of(Path.of("/usr"), Path.of("/usr/bin"), system) : List.of(),
                    HarnessSandbox.renamableFolders(List.of(system.resolve("cookie")), UID), "folders root owns");
            assertEquals(List.of(), HarnessSandbox.renamableFolders(List.of(Path.of("/Xauthority")), UID));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
            deleteTree(root);
        }
    }

    /**
     * JF-782: a name counts only where it is an absolute path to a file JClaw's uid owns, the only cookie a fenced
     * command of that uid reads, so a process cannot have the fence cover another user's file or a system one.
     */
    @Test
    void aNamedFileCountsOnlyWhereJclawsUidOwnsIt() throws IOException {
        var proc = Files.createTempDirectory("jf782-proc");
        var files = Files.createTempDirectory("jf782-named").toRealPath();
        try {
            var owned = namedFile(files, "owned");
            var link = Files.createSymbolicLink(files.resolve("link"), Path.of(owned)).toString();
            var relative = Path.of("").toAbsolutePath().relativize(Path.of(owned)).toString();
            var other = UID + 1;
            jclaw(proc, List.of());
            uids(fakeProcess(proc, 41, List.of("Xvfb", "-auth", owned),
                    List.of("XAUTHORITY=" + link, "ICEAUTHORITY=" + relative)), other, other, other, other);
            uids(fakeProcess(proc, 42, List.of("Xvfb", "-auth", files.resolve("gone").toString()),
                    List.of("XAUTHORITY=" + link)), other, other, other, other);

            assertEquals(List.of(), HarnessSandbox.sessionCookieNames(proc, other),
                    "files another uid owns, a missing one and a relative name");

            uids(proc.resolve("41"), UID, UID, UID, UID);
            assertEquals(List.of(owned, link), HarnessSandbox.sessionCookieNames(proc, UID));
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * JF-826: a read of a process stuck holding its memory map's lock waits in the kernel until the process answers,
     * and no interrupt ends it; a FIFO no one writes stands in for one here. Once a read has waited the limit, the scan
     * is refused, naming the process and, its {@code cmdline} read, its program, so the fence starts nothing rather than
     * start with that process's cookies readable (the operator's ruling of 2026-12-08).
     */
    @Test
    void aScanWhoseReadOfAProcessWaitsPastTheLimitIsRefusedNamingIt() throws Exception {
        var proc = Files.createTempDirectory("jf826-proc");
        var files = Files.createTempDirectory("jf826-named").toRealPath();
        try {
            jclaw(proc, List.of());
            fakeProcess(proc, 41, List.of("/usr/bin/Xvfb", ":3", "-auth", namedFile(files, "cookie")), List.of());
            var limit = Duration.ofMillis(500);
            var scan = new SessionCookieScan(proc, limit, new CountedReaders());
            try (var _ = new UnansweredRead(proc.resolve("41/environ"))) {
                var startedAt = System.nanoTime();
                var refused = assertThrows(HarnessSandbox.FenceHeldUpException.class,
                        () -> within(limit.plusSeconds(5), () -> scan.names(UID)));
                var waited = Duration.ofNanos(System.nanoTime() - startedAt);

                assertEquals("the fence's read of process 41 (Xvfb) has not finished in 500 ms, and it starts nothing"
                        + " until it knows which display cookies the running processes name", refused.getMessage());
                assertTrue(waited.compareTo(limit) >= 0 && waited.compareTo(limit.plusSeconds(2)) < 0,
                        "refused after " + waited);
            }
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * JF-826: while that read still waits, every later scan is refused at once, naming the same process, and none
     * starts another thread to read it again: the scan's one reader is the thread the read holds. Once the process
     * answers, the next scan names its cookie, on that same reader.
     */
    @Test
    void whileAReadWaitsEveryScanIsRefusedAtOnceAndNoneStartsAnotherReader() throws Exception {
        var proc = Files.createTempDirectory("jf826-proc");
        var files = Files.createTempDirectory("jf826-named").toRealPath();
        try {
            jclaw(proc, List.of());
            var cookie = namedFile(files, "cookie");
            fakeProcess(proc, 41, List.of("Xvfb", ":3", "-auth", cookie), List.of());
            var limit = Duration.ofSeconds(1);
            var readers = new CountedReaders();
            var scan = new SessionCookieScan(proc, limit, readers);
            var refusal = "the fence's read of process 41 has not finished in 1 s, and it starts nothing until it knows"
                    + " which display cookies the running processes name";
            try (var read = new UnansweredRead(proc.resolve("41/cmdline"))) {
                var first = assertThrows(HarnessSandbox.FenceHeldUpException.class,
                        () -> within(limit.plusSeconds(5), () -> scan.names(UID)));
                assertEquals(refusal, first.getMessage());

                var startedAt = System.nanoTime();
                var second = assertThrows(HarnessSandbox.FenceHeldUpException.class,
                        () -> within(limit.plusSeconds(5), () -> scan.names(UID)));
                var waited = Duration.ofNanos(System.nanoTime() - startedAt);
                assertEquals(refusal, second.getMessage());
                assertTrue(waited.compareTo(limit) < 0, "the second scan waited " + waited);
                assertEquals(1, readers.started(), "readers started while the read waits");

                read.answer();
                readers.awaitIdle();
                assertEquals(List.of(cookie), within(limit.plusSeconds(5), () -> scan.names(UID)));
                assertEquals(1, readers.started(), "readers started in all");
            }
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /** JF-826: a slow read that answers inside the limit lets the scan go on, and the cookie it names is still named. */
    @Test
    void aSlowReadThatAnswersInsideTheLimitStillNamesItsCookie() throws Exception {
        var proc = Files.createTempDirectory("jf826-proc");
        var files = Files.createTempDirectory("jf826-named").toRealPath();
        try {
            jclaw(proc, List.of());
            var cookie = namedFile(files, "cookie");
            var xauth = namedFile(files, "xauth");
            fakeProcess(proc, 41, List.of("Xvfb", ":3", "-auth", cookie), List.of("XAUTHORITY=" + xauth));
            var scan = new SessionCookieScan(proc, SessionCookieScan.READ_LIMIT, new CountedReaders());
            var slow = Duration.ofMillis(300);
            try (var read = new UnansweredRead(proc.resolve("41/environ"))) {
                var startedAt = System.nanoTime();
                var answerer = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        // The scan bounds each read by the wall clock, so the read must really answer this late.
                        SimulatedDelay.of(slow.toMillis());
                        read.answer();
                    } catch (IOException | InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                });

                assertEquals(List.of(cookie, xauth),
                        within(SessionCookieScan.READ_LIMIT.plusSeconds(5), () -> scan.names(UID)));
                var waited = Duration.ofNanos(System.nanoTime() - startedAt);
                assertTrue(waited.compareTo(slow) >= 0, "the read answered after " + waited);
                answerer.join();
            }
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * JF-826: the limit is on each process's read, not on the whole scan: four slow processes, each answering inside the
     * limit, hold the scan past it, and it still names every cookie. Each read answers 0.6 s after it starts, 1.4 s
     * inside the 2 s limit, and an answer that comes late only lengthens the scan past it.
     */
    @Test
    void aScanLongerThanTheLimitGoesOnWhileEachProcessAnswersInsideIt() throws Exception {
        var proc = Files.createTempDirectory("jf826-proc");
        var files = Files.createTempDirectory("jf826-named").toRealPath();
        try {
            jclaw(proc, List.of());
            var named = new ArrayList<String>();
            for (int i = 0; i < 4; i++) {
                named.add(namedFile(files, "cookie" + i));
                fakeProcess(proc, 41 + i, List.of("Xvfb", ":" + (3 + i), "-auth", named.get(i)), List.of());
            }
            try (var first = new UnansweredRead(proc.resolve("41/environ"));
                    var second = new UnansweredRead(proc.resolve("42/environ"));
                    var third = new UnansweredRead(proc.resolve("43/environ"));
                    var fourth = new UnansweredRead(proc.resolve("44/environ"))) {
                var reads = List.of(first, second, third, fourth);
                var limit = Duration.ofSeconds(2);
                var step = Duration.ofMillis(600);
                var scan = new SessionCookieScan(proc, limit, new CountedReaders());
                var startedAt = System.nanoTime();
                var answerer = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        for (var read : reads) {
                            // Each read must really take this long on the wall clock the scan bounds it by.
                            SimulatedDelay.of(step.toMillis());
                            read.answer();
                        }
                    } catch (IOException | InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                });

                assertEquals(named, within(limit.plusSeconds(5), () -> scan.names(UID)));
                var waited = Duration.ofNanos(System.nanoTime() - startedAt);
                assertTrue(waited.compareTo(limit) > 0, "the scan took " + waited);
                answerer.join();
            }
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /** JF-826: with no read waiting, the bounded scan names exactly what the scan names. */
    @Test
    void theBoundedScanNamesWhatTheScanNames() throws Exception {
        var proc = Files.createTempDirectory("jf826-proc");
        var files = Files.createTempDirectory("jf826-named").toRealPath();
        try {
            var serverAuth = namedFile(files, "serverauth.a");
            var xauth = namedFile(files, "xauth_b");
            jclaw(proc, List.of());
            fakeProcess(proc, 41, List.of("Xvfb", ":3", "-auth", serverAuth), List.of("XAUTHORITY=" + xauth));
            fakeProcess(proc, 42, List.of("/usr/bin/bwrap", "--unshare-user", "Xvfb", "-auth", namedFile(files, "argv")),
                    List.of());
            namespace(fakeProcess(proc, 300, List.of("Xvfb", "-auth", namedFile(files, "fenced")), List.of()),
                    "user:[4026532001]");

            var scan = new SessionCookieScan(proc, SessionCookieScan.READ_LIMIT, new CountedReaders());

            assertEquals(List.of(serverAuth, xauth), within(SessionCookieScan.READ_LIMIT, () -> scan.names(UID)));
            assertEquals(HarnessSandbox.sessionCookieNames(proc, UID), scan.names(UID));
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /** A file under {@code folder} a process names, owned by the test's uid. */
    private static String namedFile(Path folder, String name) throws IOException {
        return Files.writeString(folder.resolve(name), "cookie").toString();
    }

    /**
     * JClaw's own process under {@code proc}, pid 100, with {@code self} linked to it as procfs links it, and pid 1,
     * root's, whose namespace JClaw may not read.
     */
    private static void jclaw(Path proc, List<String> environment) throws IOException {
        fakeProcess(proc, 100, List.of("java", "-jar", "play.jar"), environment);
        Files.createSymbolicLink(proc.resolve("self"), Path.of("100"));
        var init = fakeProcess(proc, 1, List.of("/sbin/init"), List.of());
        uids(init, 0, 0, 0, 0);
        Files.delete(init.resolve("ns/user"));
    }

    /**
     * A process under {@code proc} as procfs shows it: in JClaw's user namespace, its four uids the test's, a 64-bit
     * program started without privileges, with that argv and environment.
     */
    private static Path fakeProcess(Path proc, long pid, List<String> argv, List<String> environment)
            throws IOException {
        var dir = Files.createDirectory(proc.resolve(Long.toString(pid)));
        namespace(dir, "user:[4026531837]");
        uids(dir, UID, UID, UID, UID);
        program(dir, 2);
        privileged(dir, false);
        Files.writeString(dir.resolve("stat"), stat(pid, "p", 3, 5000));
        Files.writeString(dir.resolve("cmdline"), nulTerminated(argv));
        Files.writeString(dir.resolve("environ"), nulTerminated(environment));
        return dir;
    }

    /**
     * A procfs {@code stat} line: the pid, the name in parentheses, then the fields after it, CPU time spent as a user
     * the 14th and the start time the 22nd.
     */
    private static String stat(long pid, String name, long userTime, long startTime) {
        return "%d (%s) S 1 %d %d 0 -1 4194560 120 0 0 0 %d 2 0 0 20 0 1 0 %d 2846720 512 18446744073709551615%n"
                .formatted(pid, name, pid, pid, userTime, startTime);
    }

    /** {@code dir}'s {@code exe} as an ELF program whose class is 1 (32-bit) or 2 (64-bit). */
    private static void program(Path dir, int elfClass) throws IOException {
        Files.write(dir.resolve("exe"), new byte[] {0x7f, 'E', 'L', 'F', (byte) elfClass, 1, 1, 0});
    }

    /** The real, effective, saved and filesystem uid in {@code dir}'s {@code status}, as procfs gives them. */
    private static void uids(Path dir, long real, long effective, long saved, long filesystem) throws IOException {
        Files.writeString(dir.resolve("status"), "Name:\tp\nUmask:\t0022\nUid:\t%d\t%d\t%d\t%d\nGid:\t0\t0\t0\t0\n"
                .formatted(real, effective, saved, filesystem));
    }

    /**
     * {@code dir}'s {@code auxv} as a 64-bit kernel gives a 64-bit program's, native-endian type and value pairs ending
     * in AT_NULL, with AT_SECURE (23) set where its program started with privileges its starter lacked.
     */
    private static void privileged(Path dir, boolean secure) throws IOException {
        var auxv = ByteBuffer.allocate(6 * Long.BYTES).order(ByteOrder.nativeOrder());
        auxv.putLong(6).putLong(4096).putLong(23).putLong(secure ? 1 : 0).putLong(0).putLong(0);
        Files.write(dir.resolve("auxv"), auxv.array());
    }

    /** As {@link #privileged}, for a 32-bit program, whose pairs a 64-bit kernel gives 32 bits wide. */
    private static void privileged32(Path dir, boolean secure) throws IOException {
        var auxv = ByteBuffer.allocate(6 * Integer.BYTES).order(ByteOrder.nativeOrder());
        auxv.putInt(6).putInt(4096).putInt(23).putInt(secure ? 1 : 0).putInt(0).putInt(0);
        Files.write(dir.resolve("auxv"), auxv.array());
    }

    /**
     * {@code dir}'s {@code status} made a FIFO whose first reader finds {@code dir}'s {@code stat} already rewritten as
     * {@code statThen}: the scan reads {@code status} once, between its two reads of the start time, so the process the
     * pid shows changes between them. Every later reader gets the same {@code status}. Closing it stops the writer.
     */
    private static AutoCloseable statChangesWhenStatusIsRead(Path dir, String statThen) throws Exception {
        var status = dir.resolve("status");
        var content = Files.readAllBytes(status);
        Files.delete(status);
        assertEquals(0, new ProcessBuilder("mkfifo", status.toString()).inheritIO().start().waitFor());
        var stop = new AtomicBoolean();
        var writer = Thread.ofPlatform().daemon().start(() -> {
            var changed = false;
            while (!stop.get()) {
                // Opened to write, a FIFO waits for a reader.
                try (var out = Files.newOutputStream(status, StandardOpenOption.WRITE)) {
                    if (stop.get()) return;
                    if (!changed) Files.writeString(dir.resolve("stat"), statThen);
                    changed = true;
                    out.write(content);
                } catch (IOException _) {
                    // That reader left before the write; the next one gets it.
                }
                try {
                    // An open while the last reader is still reading would join its read rather than wait for the next,
                    // and a FIFO's writer cannot see that reader close.
                    SimulatedDelay.of(100);
                } catch (InterruptedException _) {
                    return;
                }
            }
        });
        return () -> {
            stop.set(true);
            // Opened to read and write at once, a FIFO waits for no one, and lets a waiting writer go on and stop.
            try (var _ = FileChannel.open(status, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                writer.join(TimeUnit.SECONDS.toMillis(5));
            }
        };
    }

    /**
     * {@code file} made a FIFO no one writes: a read of it waits in the kernel, as a read of a process stuck holding its
     * memory map's lock does, and no interrupt ends it. {@link #answer} ends that read with what the file held and
     * leaves the file regular for every read after it; closing answers too, so no reader is left waiting.
     */
    private static final class UnansweredRead implements AutoCloseable {
        private final Path file;
        private final byte[] content;
        private final FileChannel writer;
        private boolean answered;

        UnansweredRead(Path file) throws Exception {
            this.file = file;
            content = Files.readAllBytes(file);
            Files.delete(file);
            assertEquals(0, new ProcessBuilder("mkfifo", file.toString()).inheritIO().start().waitFor());
            // Opened to read and write at once, a FIFO waits for no one; held from here, a reader's open finds a writer
            // and only its read waits, for the content and the end of file the close gives.
            writer = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
        }

        synchronized void answer() throws IOException {
            if (answered) return;
            answered = true;
            var regular = Files.write(file.resolveSibling(file.getFileName() + ".new"), content);
            Files.move(regular, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            try (writer) {
                writer.write(ByteBuffer.wrap(content));
            }
        }

        @Override
        public void close() throws IOException {
            answer();
        }
    }

    /** Named platform threads for a scan's reader, each kept, so a test sees how many a scan started. */
    private static final class CountedReaders implements ThreadFactory {
        private final ThreadFactory platform = Thread.ofPlatform().daemon().name("jf826-reader-", 0).factory();
        private final List<Thread> made = Collections.synchronizedList(new ArrayList<>());

        @Override
        public Thread newThread(Runnable task) {
            var thread = platform.newThread(task);
            made.add(thread);
            return thread;
        }

        int started() {
            return made.size();
        }

        /** Waits up to 5 s for each reader to wait for its next scan: a read in the kernel shows as RUNNABLE. */
        void awaitIdle() {
            AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(List.of(),
                    made.stream().filter(t -> t.getState() != Thread.State.TIMED_WAITING).map(Thread::getName).toList(),
                    "readers still busy"));
        }
    }

    /**
     * {@code call}'s result, run on a thread of its own so that a call waiting on a read that never answers, as the
     * unbounded scan does, fails the test instead of holding it; that thread waits until the read is answered.
     */
    private static <T> T within(Duration bound, Callable<T> call) throws Exception {
        var result = new CompletableFuture<T>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                result.complete(call.call());
            } catch (Exception e) {
                result.completeExceptionally(e);
            }
        });
        try {
            return result.get(bound.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        } catch (TimeoutException _) {
            throw new AssertionError("still waiting after " + bound);
        }
    }

    /** {@code parts} as procfs gives a {@code cmdline} or {@code environ}: each ends in a NUL byte. */
    private static String nulTerminated(List<String> parts) {
        var out = new StringBuilder();
        for (var part : parts) out.append(part).append((char) 0);
        return out.toString();
    }

    /** {@code ns/user} under {@code dir}, the link procfs shows, to a target that names the namespace. */
    private static void namespace(Path dir, String userNamespace) throws IOException {
        var link = Files.createDirectories(dir.resolve("ns")).resolve("user");
        Files.deleteIfExists(link);
        Files.createSymbolicLink(link, Path.of(userNamespace));
    }

    private static Map<String, String> xauthority(String file) {
        return Map.of("XAUTHORITY", file);
    }

    /**
     * JF-701: the fence wraps every command with {@code /dev/null} over the cookie JClaw's own environment names, its
     * {@code XAUTHORITY} and the {@code HOME} its commands inherit, and over the one in the user's home, which the
     * fence still covers where that environment names none, as for JClaw started by a service.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFenceHidesTheCookiesJclawsEnvironmentAndTheUsersHomeName() throws IOException {
        assumeWorkingSandbox();
        var root = Files.createTempDirectory("jf701-env").toRealPath();
        try {
            var home = Files.createDirectory(root.resolve("home"));
            var inHome = Files.writeString(home.resolve(".Xauthority"), "cookie").toString();
            var userHome = Files.createDirectory(root.resolve("user"));
            var inUserHome = Files.writeString(userHome.resolve(".Xauthority"), "cookie").toString();
            var named = Files.writeString(root.resolve("named"), "cookie").toString();

            assertEquals(List.of(inHome), devNullBindsUnder(root, Map.of("HOME", home.toString()), ""));
            assertEquals(List.of(named, inHome),
                    devNullBindsUnder(root, Map.of("XAUTHORITY", named, "HOME", home.toString()), ""));
            assertEquals(List.of(named), devNullBindsUnder(root, Map.of("XAUTHORITY", named), ""));
            assertEquals(List.of(inUserHome), devNullBindsUnder(root, Map.of(), userHome.toString()),
                    "the user's home alone");
            assertEquals(List.of(inHome, inUserHome),
                    devNullBindsUnder(root, Map.of("HOME", home.toString()), userHome.toString()));
            assertEquals(List.of(), devNullBindsUnder(root, Map.of(), ""));
        } finally {
            deleteTree(root);
        }
    }

    /**
     * JF-782: a command JClaw starts behind the fence names no cookie for a later fence to cover, whether JClaw still
     * runs it, as an exec or a stdio MCP server, or it outlived the JClaw that started it: its bwrap outside the
     * sandbox carries the model's {@code XAUTHORITY} and the server's {@code -auth} argument. A program running as an
     * X server outside the fence still names its cookie, one JClaw started as well as a session's started apart from
     * JClaw, or the list proves nothing.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFencedCommandNamesNoCookieForALaterFenceWhileAnXServerOutsideDoes() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("bash");
        var root = Files.createTempDirectory("jf782-fenced").toRealPath();
        try {
            var model = namedFile(root, "model");
            var argument = namedFile(root, "argument");
            var childServer = namedFile(root, "child-server");
            var sessionCookie = namedFile(root, "session");
            var sessionServer = namedFile(root, "session-server");
            var environment = new HashMap<>(System.getenv());
            environment.put("XAUTHORITY", model);
            var start = HarnessSandbox.wrapMainFence(List.of("sh", "-c", "sleep 30; :", "-auth", argument),
                    WorkspaceFiles.workspaceRoot().toFile(), environment);
            var child = new ProcessBuilder(start.argv()).redirectErrorStream(true);
            child.environment().clear();
            child.environment().putAll(start.environment());
            var running = child.start();
            started.add(running);
            var outlived = startApart(start.argv(), start.environment(), Path.of("/dev/null"));
            var xServer = startOutside(asAnXServer(childServer)).toHandle();
            var sessions = startApart(asAnXServer(sessionServer), Map.of("XAUTHORITY", sessionCookie),
                    Path.of("/dev/null"));
            for (var bwrap : List.of(running.toHandle(), outlived)) {
                AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                        assertTrue(bwrap.children().findAny().isPresent(), "bwrap did not start its sandbox"));
            }
            for (var server : List.of(xServer, sessions)) awaitRunningAs(server, "Xvfb");

            assertEquals(List.of(childServer, sessionServer, sessionCookie), devNullBindsUnder(root, Map.of(), ""));
        } finally {
            stopOutside();
            deleteTree(root);
        }
    }

    /** A process that runs as {@code Xvfb -c 'sleep 30; :' -auth <cookie>}, the name an X server runs under. */
    private static List<String> asAnXServer(String cookie) {
        return List.of("bash", "-c", "exec -a Xvfb sh -c 'sleep 30; :' -auth \"$0\"", cookie);
    }

    /** Waits up to 5 s for {@code process}'s {@code argv[0]} to be {@code name}, as procfs shows it. */
    private static void awaitRunningAs(ProcessHandle process, String name) {
        var cmdline = Path.of("/proc", Long.toString(process.pid()), "cmdline");
        AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertEquals(name, Files.readString(cmdline).split("\0", 2)[0], "argv[0] of " + process.pid()));
    }

    /**
     * JF-782: {@code xvfb-run}, as a stdio MCP server run without the fence wraps a browser that shows its window,
     * starts an Xvfb whose cookie only its {@code -auth} and its command's {@code XAUTHORITY} name, in
     * {@code /tmp/xvfb-run.*}. Both are processes JClaw started, and a fenced command that read the cookie would reach
     * that browser's window, and the browser reads JClaw's own folders. An xterm stands in for the browser; JClaw's
     * environment names no cookie here, as for JClaw started by a service.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheXDisplayOfAnXvfbRunJclawStartedRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("xvfb-run");
        assumeOnPath("Xvfb");
        assumeOnPath("xterm");
        assumeOnPath("xdotool");
        @Nullable Path folder = null;
        try {
            var session = startXvfbRunWithAnXterm();
            folder = Path.of(session.get("XAUTHORITY")).getParent();

            typedIntoTheXtermRunsOnlyUnfenced(session, Map.of(), NO_COOKIE);
        } finally {
            stopOutside();
            if (folder != null && Files.exists(folder)) deleteTree(folder);
        }
    }

    /**
     * JF-782: a fenced command cannot rename {@code xvfb-run}'s folder in {@code /tmp}, which the user owns. Moved, the
     * cookie would be gone from the name the server's {@code -auth} and its command's {@code XAUTHORITY} give the next
     * fence, which would cover nothing, and that fence's command could read it at the new path and reach the display.
     * The fence binds each folder above a cookie over itself, and the kernel refuses to rename a mount point. The next
     * fenced command still cannot reach the display, and unfenced both the display and the rename work, or the
     * refusals prove nothing.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFencedCommandCannotMoveTheFolderOfACookieTheFenceHides() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("xvfb-run");
        assumeOnPath("Xvfb");
        assumeOnPath("xterm");
        assumeOnPath("xdotool");
        assumeOnPath("python3");
        var workspace = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME));
        var script = Files.writeString(
                workspace.resolve("jf782-rename-" + UUID.randomUUID().toString().substring(0, 8) + ".py"), RENAME);
        @Nullable Path folder = null;
        @Nullable Path moved = null;
        try {
            var session = startXvfbRunWithAnXterm();
            folder = Path.of(session.get("XAUTHORITY")).getParent();
            moved = folder.resolveSibling(folder.getFileName() + "-moved");
            var rename = "python3 %s %s %s".formatted(script, folder, moved);
            ConfigService.set("shell.allowlist", "python3");

            var fenced = HarnessSandbox.callWithDisplayEnvironmentForTest(Map.of(), "", () -> run(rename, Map.of()));

            assertEquals(0, exit(fenced), fenced.toString());
            assertEquals("EBUSY", output(fenced));
            typedIntoTheXtermRunsOnlyUnfenced(session, Map.of(), NO_COOKIE);
            ConfigService.set("shell.allowlist", "python3");
            var control = run(rename, Map.of());
            assertEquals("renamed", output(control), "unfenced the folder moves, or the refusal proves nothing");
        } finally {
            stopOutside();
            Files.deleteIfExists(script);
            if (folder != null && Files.exists(folder)) deleteTree(folder);
            if (moved != null && Files.exists(moved)) deleteTree(moved);
        }
    }

    /**
     * JF-782: beside a cookie the fence hides in a folder of its own in {@code /tmp}, a fenced command still moves a
     * file from {@code /tmp} to {@code /var/tmp}, while it cannot rename that folder. Had the fence bound {@code /tmp}
     * over itself as well, the move would cross from one mount to another, which the kernel refuses (EXDEV). Unfenced,
     * the move and the rename work, or the two folders are on different filesystems here and this proves nothing. As
     * root in a container the fence binds both over a read-only disk (JF-1664), so there the move does cross.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFencedCommandStillMovesAFileOutOfTmpBesideACookieTheFenceHides() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("python3");
        var tag = UUID.randomUUID().toString().substring(0, 8);
        var workspace = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME));
        var script = Files.writeString(workspace.resolve("jf782-rename-" + tag + ".py"), RENAME);
        var folder = Files.createDirectory(Path.of("/tmp/jf782-cookie-" + tag));
        var renamed = Path.of(folder + "-moved");
        var from = Files.writeString(Path.of("/tmp/jf782-move-" + tag), "moved");
        var to = Path.of("/var/tmp/jf782-move-" + tag);
        try {
            var cookie = Map.of("XAUTHORITY", namedFile(folder, "cookie"));
            ConfigService.set("shell.allowlist", "python3");

            var move = HarnessSandbox.callWithDisplayEnvironmentForTest(cookie, "",
                    () -> run("python3 %s %s %s".formatted(script, from, to), Map.of()));
            var rename = HarnessSandbox.callWithDisplayEnvironmentForTest(cookie, "",
                    () -> run("python3 %s %s %s".formatted(script, folder, renamed), Map.of()));
            unfenced();
            var moveBack = output(move).equals("renamed") ? "python3 %s %s %s".formatted(script, to, from)
                    : "python3 %s %s %s".formatted(script, from, to);
            var control = run(moveBack, Map.of());
            assumeTrue(output(control).equals("renamed"), "/tmp and /var/tmp are on two filesystems: " + control);

            var bound = MainFence.keepsSystem(HarnessSandbox.runsAsRoot(), true, UpgradeService.isContainer());
            assertEquals(bound ? "EXDEV" : "renamed", output(move), move.toString());
            assertEquals("EBUSY", output(rename), rename.toString());
            assertEquals("renamed", output(run("python3 %s %s %s".formatted(script, folder, renamed), Map.of())),
                    "unfenced the folder moves, or the refusal proves nothing");
        } finally {
            Files.deleteIfExists(script);
            Files.deleteIfExists(from);
            Files.deleteIfExists(to);
            if (Files.exists(folder)) deleteTree(folder);
            if (Files.exists(renamed)) deleteTree(renamed);
        }
    }

    /** Renames its first argument to its second and prints "renamed", or the name of the error the kernel gave. */
    private static final String RENAME = """
            import errno, os, sys
            try:
                os.rename(sys.argv[1], sys.argv[2])
                print("renamed")
            except OSError as e:
                print(errno.errorcode.get(e.errno, str(e.errno)))
            """;

    /**
     * {@code xvfb-run} started as this JVM's child, as a stdio MCP server run without the fence starts it, with an
     * xterm on its display; the {@code DISPLAY} and {@code XAUTHORITY} it gave the xterm.
     */
    private Map<String, String> startXvfbRunWithAnXterm() throws Exception {
        var named = Files.createTempFile("jf782-xvfb-run", ".env");
        try {
            startOutside(List.of("xvfb-run", "-a", "/bin/sh", "-c",
                    "echo \"$DISPLAY $XAUTHORITY\" > \"$0\"; exec xterm -e /bin/sh", named.toString()));
            AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(2,
                    Files.readString(named).strip().split(" ").length,
                    "xvfb-run did not start its command: " + Files.readString(named)));
            var parts = Files.readString(named).strip().split(" ");
            var folder = Path.of(parts[1]).getParent();
            assertTrue(folder != null && folder.getFileName().toString().startsWith("xvfb-run."), parts[1]);
            return Map.of("DISPLAY", parts[0], "XAUTHORITY", parts[1]);
        } finally {
            Files.deleteIfExists(named);
        }
    }

    /**
     * JF-826: the Main Agent's commands and every stdio MCP server start only once the scan has read each process. A
     * read that answers inside the limit, however slowly, lets the start go on with the cookie it names hidden; one that
     * has waited the limit refuses the start, naming the process: the Main Agent's {@code exec} tells the model to
     * retry, and a stdio server's refusal says it can start once the process answers, not that this host cannot start
     * the fence.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFenceStartsNothingWhileItsReadOfAProcessWaitsPastTheLimit() throws Exception {
        assumeWorkingSandbox();
        var proc = Files.createTempDirectory("jf826-proc");
        var files = Files.createTempDirectory("jf826-named").toRealPath();
        try {
            jclaw(proc, List.of());
            var cookie = namedFile(files, "cookie");
            fakeProcess(proc, 41, List.of("Xvfb", ":3", "-auth", cookie), List.of());
            var slow = new SessionCookieScan(proc, SessionCookieScan.READ_LIMIT, new CountedReaders());
            try (var read = new UnansweredRead(proc.resolve("41/environ"))) {
                var answerer = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        // A read that answers slowly, inside the limit the scan bounds it by on the wall clock.
                        SimulatedDelay.of(300);
                        read.answer();
                    } catch (IOException | InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                });
                var argv = within(SessionCookieScan.READ_LIMIT.plusSeconds(5),
                        () -> HarnessSandbox.callWithDisplayEnvironmentForTest(Map.of(), "", slow,
                                () -> HarnessSandbox.wrapMainFence(List.of("true"),
                                        WorkspaceFiles.workspaceRoot().toFile(), Map.of()).argv()));
                assertEquals(List.of(cookie), devNullBindsUnder(files, argv));
                answerer.join();
            }

            var limit = Duration.ofMillis(500);
            var stuck = new SessionCookieScan(proc, limit, new CountedReaders());
            var reason = "the fence's read of process 41 (Xvfb) has not finished in 500 ms, and it starts nothing until"
                    + " it knows which display cookies the running processes name";
            try (var _ = new UnansweredRead(proc.resolve("41/environ"))) {
                var command = assertThrows(HarnessSandbox.FenceHeldUpException.class,
                        () -> within(limit.plusSeconds(5), () -> HarnessSandbox.callWithDisplayEnvironmentForTest(
                                Map.of(), "", stuck, () -> HarnessSandbox.wrapMainFence(List.of("true"),
                                        WorkspaceFiles.workspaceRoot().toFile(), Map.of()))));
                assertEquals(reason, command.getMessage());
                var server = assertThrows(HarnessSandbox.FenceHeldUpException.class,
                        () -> within(limit.plusSeconds(5), () -> HarnessSandbox.callWithDisplayEnvironmentForTest(
                                Map.of(), "", stuck, () -> HarnessSandbox.wrapMcpServer(List.of("true"),
                                        WorkspaceFiles.workspaceRoot().toFile(), List.of(), false, Map.of()))));
                assertEquals(reason, server.getMessage());

                ConfigService.set("shell.allowlist", "echo");
                var args = new JsonObject();
                args.addProperty("command", "echo jf826");
                var row = new McpServer();
                row.name = "jf826-held-up";
                row.transport = McpServer.Transport.STDIO;
                assertAll(
                        () -> assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellFenceHeldUp("echo jf826", reason)),
                                within(limit.plusSeconds(5), () -> HarnessSandbox.callWithDisplayEnvironmentForTest(
                                        Map.of(), "", stuck, () -> tool.execute(args.toString(), main())))),
                        () -> assertEquals("The fence every STDIO server starts behind is held up: " + reason
                                        + ". The server can start once that process answers.",
                                assertThrows(HarnessSandbox.FenceHeldUpException.class, () -> within(limit.plusSeconds(5),
                                        () -> HarnessSandbox.callWithDisplayEnvironmentForTest(Map.of(), "", stuck,
                                                () -> McpServerFence.start(row, List.of("true"), Map.of()))))
                                        .getMessage()));
            }
        } finally {
            deleteTree(proc);
            deleteTree(files);
        }
    }

    /**
     * What the fence's argv for {@code true} binds {@code /dev/null} over beneath {@code root}, given that environment
     * and user's home.
     */
    private static List<String> devNullBindsUnder(Path root, Map<String, String> jclawEnvironment, String userHome) {
        var argv = HarnessSandbox.callWithDisplayEnvironmentForTest(jclawEnvironment, userHome,
                () -> HarnessSandbox.wrapMainFence(List.of("true"), WorkspaceFiles.workspaceRoot().toFile(), Map.of())
                        .argv());
        return devNullBindsUnder(root, argv);
    }

    /** The files under {@code root} the fence's {@code argv} puts {@code /dev/null} over. */
    private static List<String> devNullBindsUnder(Path root, List<String> argv) {
        var out = new ArrayList<String>();
        for (int i = 0; i + 2 < argv.size(); i++) {
            if (argv.get(i).equals("--ro-bind") && argv.get(i + 1).equals("/dev/null")
                    && argv.get(i + 2).startsWith(root + "/")) out.add(argv.get(i + 2));
        }
        return out;
    }

    private static List<String> underTmp(Set<String> found, Path tmp) {
        return found.stream().filter(f -> f.startsWith(tmp.toString())).toList();
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    /** XDG_RUNTIME_DIR still names a private, empty folder the command may use. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFencedCommandHasAnEmptyRuntimeFolderOfItsOwn() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(UID != 0 && Files.isDirectory(Path.of("/run/user")), "no per-user runtime folders here");
        assumeTrue(bwrapTakesPerms(), "this bwrap refuses --perms, so the folder is 755");
        ConfigService.set("shell.allowlist", "stat,ls,touch");
        var folder = "/run/user/" + UID;

        var fenced = run("stat -c '%%a %%U' %s && ls -A %s && touch %s/own && ls -A %s".formatted(folder, folder,
                folder, folder), Map.of());

        assertEquals(0, exit(fenced), fenced.toString());
        assertEquals("700 " + System.getProperty("user.name") + "\nown", output(fenced));
        assertFalse(Files.exists(Path.of(folder, "own")), "the command wrote the user's runtime folder outside");
    }

    /**
     * JF-684's AC 2 and JF-697's AC 3: what JF-325 left the Main Agent's commands stays, the network, the home folder
     * and {@code ps} included.
     */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void theFencedCommandKeepsTheNetworkTheHomeFolderAndPs() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("curl");
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        var sleep = startOutside(List.of("/bin/sleep", "120"));
        var home = Path.of(System.getProperty("user.home"), "jf684-" + UUID.randomUUID().toString().substring(0, 8));
        ConfigService.set("shell.allowlist", "curl,touch,ps");
        try {
            var fenced = run("curl -s -o /dev/null -w '%%{http_code}\\n' http://127.0.0.1:%d/ && touch %s && ps -p %d -o pid="
                    .formatted(server.getAddress().getPort(), home, sleep.pid()), Map.of());

            assertEquals(0, exit(fenced), fenced.toString());
            assertEquals("204\n" + sleep.pid(), output(fenced).replaceAll("(?m)^ +", ""));
            assertTrue(Files.exists(home), "the command could not write the home folder");
        } finally {
            server.stop(0);
            Files.deleteIfExists(home);
        }
    }
}
