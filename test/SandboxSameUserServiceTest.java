import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.sun.security.auth.module.UnixSystem;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import services.AgentService;
import services.ConfigService;
import tools.HarnessSandbox;
import tools.ShellExecTool;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-684: a command behind the Main Agent's fence on Linux cannot have a service that runs as JClaw's own user start a
 * process outside the fence, where none of its limits hold: the user's systemd manager, a tmux server and a screen
 * session started outside it. Each unfenced control reads the hidden file through the same service, so the fenced
 * refusal is the fence's. Every tmux and screen server here is a throwaway the test starts and stops; the systemd
 * manager is the host's own, asked only to run {@code cat} once in a unit it then collects.
 */
class SandboxSameUserServiceTest extends TransactionalUnitTest {

    private static final long UID = new UnixSystem().getUid();
    private static final String SECRET = "jf684-hidden";

    private ShellExecTool tool;
    private Path secret;
    private final List<Process> started = new ArrayList<>();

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
            for (var process : started) {
                process.destroy();
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
            }
            Files.deleteIfExists(secret);
        } finally {
            ShellSandboxDefaults.reset();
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

    /** On Linux, a host whose bwrap cannot create namespaces (the build host's) runs none of these. */
    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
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
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().keySet().removeAll(List.of("TMUX", "TMUX_TMPDIR", "SCREENDIR"));
        var process = builder.start();
        started.add(process);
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
        assertEquals(root
                ? """
                  System has not been booted with systemd as init system (PID 1). Can't operate.
                  Failed to connect to system scope bus via local transport: Host is down"""
                : "Failed to connect to user scope bus via local transport: No such file or directory",
                output(fenced));
        unfenced();
        var control = run(command, env);
        assertEquals(0, exit(control), "unfenced the manager reads it, or the refusal proves nothing: " + control);
        assertEquals(SECRET, output(control));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxATmuxServerStartedOutsideRunsNothingForAFencedCommand() throws Exception {
        assumeWorkingSandbox();
        assumeOnPath("tmux");
        var label = "jf684-" + UUID.randomUUID().toString().substring(0, 8);
        assertEquals(0, startOutside(List.of("tmux", "-L", label, "new-session", "-d", "-s", "outside", "sleep 300"))
                .waitFor(), "the tmux server outside did not start");
        ConfigService.set("shell.allowlist", "tmux");
        var command = "tmux -L %s run-shell 'cat %s'".formatted(label, secret);
        var env = Map.of("TMUX_TMPDIR", "");
        try {
            var fenced = run(command, env);

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals("error connecting to /tmp/tmux-%d/%s (No such file or directory)".formatted(UID, label),
                    output(fenced));
            unfenced();
            var control = run(command, env);
            assertEquals(0, exit(control), "unfenced the server reads it, or the refusal proves nothing: " + control);
            assertEquals(SECRET, output(control));
        } finally {
            startOutside(List.of("tmux", "-L", label, "kill-server")).waitFor(5, TimeUnit.SECONDS);
        }
    }

    /** screen keeps its sessions' sockets in {@code /run/screen/S-<user>} on Debian, Ubuntu and Fedora. */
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
        ConfigService.set("shell.allowlist", "screen");
        var command = "screen -S %s -X screen /bin/sh -c 'cat %s > %s'".formatted(session, secret, copy);
        try {
            var fenced = run(command, Map.of());

            assertEquals(1, exit(fenced), fenced.toString());
            assertEquals("No screen session found.", output(fenced));
            Thread.sleep(1_000);
            assertFalse(Files.exists(copy), "the session outside ran the command");
            unfenced();
            var control = run(command, Map.of());
            assertEquals(0, exit(control), control.toString());
            for (int i = 0; i < 100 && !Files.exists(copy); i++) Thread.sleep(50);
            assertEquals(SECRET, Files.readString(copy), "unfenced the session reads it, or the refusal proves nothing");
        } finally {
            startOutside(List.of("screen", "-S", session, "-X", "quit")).waitFor(5, TimeUnit.SECONDS);
            Files.deleteIfExists(copy);
        }
    }

    /**
     * The fenced command gets the folders it hides as empty ones of its own: tmux needs its folder private, and so a
     * tmux server the command starts serves it within the command. Outside, tmux's folder is left private as tmux
     * makes it, so a server the operator starts later still trusts it.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFencedCommandsOwnTmuxRunsInAPrivateFolderOfItsOwn() throws IOException {
        assumeWorkingSandbox();
        assumeOnPath("tmux");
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

    /** XDG_RUNTIME_DIR still names a private, empty folder the command may use. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFencedCommandHasAnEmptyRuntimeFolderOfItsOwn() {
        assumeWorkingSandbox();
        assumeTrue(UID != 0 && Files.isDirectory(Path.of("/run/user")), "no per-user runtime folders here");
        ConfigService.set("shell.allowlist", "stat,ls,touch");
        var folder = "/run/user/" + UID;

        var fenced = run("stat -c '%%a %%U' %s && ls -A %s && touch %s/own && ls -A %s".formatted(folder, folder,
                folder, folder), Map.of());

        assertEquals(0, exit(fenced), fenced.toString());
        assertEquals("700 " + System.getProperty("user.name") + "\nown", output(fenced));
        assertFalse(Files.exists(Path.of(folder, "own")), "the command wrote the user's runtime folder outside");
    }

    /** AC 2: what JF-325 left the Main Agent's commands stays, the network, the home folder and {@code ps} included. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFencedCommandKeepsTheNetworkTheHomeFolderAndPs() throws Exception {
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
