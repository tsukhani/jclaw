import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.security.auth.module.UnixSystem;
import mcp.McpServerFence;
import models.Agent;
import models.McpServer;
import org.awaitility.core.TerminalFailureException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import utils.SubprocessEnv;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-302: with the network allowed, a custom agent's {@code exec} still reaches no local service that runs
 * outside its sandbox. A socket file takes its connection only in its workspace and its own temp folder, and
 * on macOS LaunchServices starts no app for it. {@code main}'s {@code exec} makes the same attempt as the
 * control, and every server and app here is a throwaway the test makes, never a real service's. A coding run and
 * {@code main}'s {@code exec} confined under their keys reach a socket outside only when a harness declares it (JF-682).
 * On macOS {@code main}'s fenced {@code exec} reaches no socket in tmux's folder and has LaunchServices start no app
 * (JF-697), so there the control runs with no sandbox at all. Nor does a screen session started outside run a command
 * for a custom agent's run or one either key confines (JF-712). A STDIO MCP server behind the same fence has
 * LaunchServices start an app only where the operator lets it open apps (JF-718).
 */
class SandboxLocalServiceTest extends TransactionalUnitTest {

    private static final String AGENT = "sock-agent";
    private static final String CURL = OS.MAC.isCurrentOs() ? "/usr/bin/curl" : "curl";
    /** JDK 25 on macOS binds a 102-character socket path and refuses 103 (measured 2026-12-07); Linux allows more. */
    private static final int LONGEST_SOCKET_PATH = 102;
    private static final String LSREGISTER =
            "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister";
    private static final String SCREEN = "/usr/bin/screen";

    private ShellExecTool tool;
    private Agent agent;
    private final List<Path> scratch = new ArrayList<>();

    @BeforeEach
    void setup() {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        cleanupTestAgent();
        tool = new ShellExecTool();
        agent = AgentService.create(AGENT, "openrouter", "gpt-4.1");
        ConfigService.set("shell.allowlist", "curl,echo,cat,open,dscacheutil,getent,mktemp,mv,ln,rmdir,mkdir");
    }

    @AfterEach
    void teardown() {
        try {
            scratch.forEach(SandboxLocalServiceTest::deleteDir);
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    @AfterAll
    static void cleanupTestAgent() {
        deleteDir(AgentService.workspacePath(AGENT));
        deleteDir(HarnessSandbox.customAgentTempDir(AgentService.workspacePath(AGENT).toFile()));
    }

    /** A throwaway server that answers every connection with one HTTP response and counts them. */
    private static final class Server implements AutoCloseable {
        private final ServerSocketChannel channel;
        private final Path socket;
        private final AtomicInteger accepted = new AtomicInteger();

        private Server(ServerSocketChannel channel, Path socket, String body) {
            this.channel = channel;
            this.socket = socket;
            // HTTP ends each line in CRLF, where %n would be this platform's line separator.
            var response = "HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s"
                    .formatted(body.length(), body).getBytes(StandardCharsets.US_ASCII);
            Thread.ofPlatform().daemon().name("jf302-server").start(() -> {
                while (true) {
                    try (var client = channel.accept()) {
                        accepted.incrementAndGet();
                        client.read(ByteBuffer.allocate(4096));
                        client.write(ByteBuffer.wrap(response));
                    } catch (IOException _) {
                        return;
                    }
                }
            });
        }

        static Server atSocket(Path socket) throws IOException {
            var channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            try {
                channel.bind(UnixDomainSocketAddress.of(socket));
            } catch (IOException e) {
                channel.close();
                throw e;
            }
            return new Server(channel, socket, "answered " + socket.getFileName() + "\n");
        }

        static Server onLoopback() throws IOException {
            var channel = ServerSocketChannel.open();
            try {
                channel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            } catch (IOException e) {
                channel.close();
                throw e;
            }
            return new Server(channel, null, "connected\n");
        }

        int accepted() {
            return accepted.get();
        }

        int port() throws IOException {
            return ((InetSocketAddress) channel.getLocalAddress()).getPort();
        }

        @Override
        public void close() throws IOException {
            channel.close();
            if (socket != null) Files.deleteIfExists(socket);
        }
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

    /** A run with no sandbox at all: main's own commands run behind its fence, which on Linux hides the user's runtime folder (JF-684). */
    private static JsonObject unfenced(Supplier<JsonObject> run) {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        try {
            return run.get();
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
        }
    }

    private static String connectTo(Path socket) {
        return "%s -s --max-time 5 --unix-socket '%s' http://probe/; echo \"exit=$?\"".formatted(CURL, socket);
    }

    /** An attempt to give a socket a path the run may connect to, its exit status, then the connection at that path. */
    private static String attemptThenConnect(String attempt, Path at) {
        return "%s 2>/dev/null; echo \"attempt=$?\"; %s".formatted(attempt, connectTo(at));
    }

    private static List<String> answeredBy(Path socket) {
        return List.of("answered " + socket.getFileName(), "exit=0");
    }

    /** curl's exit 7 is a connection it could not open; {@code -s} keeps its message, which differs by version, out. */
    private static final List<String> REFUSED = List.of("exit=7");

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    private void assumeCurlInsideTheSandbox() {
        var version = run(agent, CURL + " --version");
        assumeTrue(version.get("exitCode").getAsInt() == 0, "curl does not run inside the sandbox here: " + version);
    }

    private Path scratchDir(Path parent, String prefix) throws IOException {
        var dir = Files.createDirectory(parent.resolve(prefix + UUID.randomUUID().toString().substring(0, 8)));
        scratch.add(dir);
        return dir;
    }

    /**
     * The path a test binds and connects to a socket in {@code folder} through. On macOS it is a link to the folder
     * from a short scratch folder, so a worktree's long path keeps no socket test from running (JF-1396): the socket
     * is still made in the folder, and the profile judges a socket by the path it resolves to. Linux keeps the folder
     * itself, since {@code bwrap} mounts a {@code /tmp} of its own where the link would not exist.
     */
    private Path shortPathTo(Path folder) throws IOException {
        if (!OS.MAC.isCurrentOs()) return folder;
        return Files.createSymbolicLink(scratchDir(Path.of("/tmp"), "jf1396-").resolve("w"), folder);
    }

    /**
     * Where a container runtime keeps its control socket, each in a throwaway folder: on macOS the shared temp
     * folder (a Podman machine's) and the home folder outside the workspace (Docker Desktop's and Colima's); on
     * Linux a runtime folder under {@code /run} (Docker's and Podman's) and the home folder.
     */
    private List<Path> whereARuntimeKeepsItsSocket() throws IOException {
        var home = Path.of(System.getProperty("user.home"));
        var out = new ArrayList<Path>();
        if (OS.MAC.isCurrentOs()) {
            out.add(scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf302-").resolve("podman.sock"));
        } else {
            var uid = new UnixSystem().getUid();
            var runtime = List.of(Path.of("/run/user/" + uid), Path.of("/run")).stream()
                    .filter(dir -> Files.isDirectory(dir) && Files.isWritable(dir)).findFirst();
            assumeTrue(runtime.isPresent(), "no folder under /run that this user can put a socket in");
            out.add(scratchDir(runtime.orElseThrow(), "jf302-").resolve("docker.sock"));
        }
        out.add(scratchDir(home, "jclaw-jf302-").resolve("docker.sock"));
        return out;
    }

    /**
     * The gap: the sandbox bounds files, and a socket file outside the workspace still took a connection. Each
     * attempt is refused before it reaches the server, and an unsandboxed run then reaches that same server.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentCannotConnectToASocketWhereAContainerRuntimeKeepsIts() throws Exception {
        assumeWorkingSandbox();
        assumeCurlInsideTheSandbox();
        for (var socket : whereARuntimeKeepsItsSocket()) {
            try (var server = Server.atSocket(socket)) {
                var confined = run(agent, connectTo(socket));
                assertEquals(REFUSED, lines(confined), socket + ": " + confined);
                assertEquals(0, server.accepted(), "no connection may reach the server at " + socket);

                var control = unfenced(() -> run(main(), connectTo(socket)));
                assertEquals(answeredBy(socket), lines(control),
                        "unconfined, the same connection must be answered or the test proves nothing: " + control);
                assertEquals(1, server.accepted(), socket.toString());
            }
        }
    }

    /** A socket in the workspace is the agent's own: a server it starts there, or one started for it, stays reachable. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentConnectsToASocketInItsWorkspace() throws Exception {
        assumeWorkingSandbox();
        assumeCurlInsideTheSandbox();
        var workspace = AgentService.workspacePath(AGENT).toAbsolutePath();
        var socket = shortPathTo(workspace).resolve("own.sock");
        assumeTrue(socket.toString().length() <= LONGEST_SOCKET_PATH, "this checkout's workspace path is too long for a socket: " + socket);
        try (var server = Server.atSocket(socket)) {
            assertTrue(Files.exists(workspace.resolve("own.sock"), LinkOption.NOFOLLOW_LINKS), "the socket is made in the workspace");
            var confined = run(agent, connectTo(socket));
            assertEquals(answeredBy(socket), lines(confined), confined.toString());
            assertEquals(1, server.accepted());
        }
    }

    /**
     * On macOS the temp folder is shared with every program the operator runs, so the run gets one of its own
     * and TMPDIR names it: a tool that keeps a socket beside its temp files still reaches it, and a temp file
     * is still made.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACustomAgentsTempFolderIsItsOwnAndASocketInItConnects() throws Exception {
        assumeWorkingSandbox();
        var shared = Path.of(System.getProperty("java.io.tmpdir"));
        var expected = HarnessSandbox.customAgentTempDir(AgentService.workspacePath(AGENT).toFile());

        // A template under $TMPDIR: without one, macOS mktemp goes to the user's temp folder whatever TMPDIR says.
        var made = run(agent, "echo \"$TMPDIR\"; f=$(mktemp \"$TMPDIR/t.XXXXXX\") && echo \"made ${f%/*}\"");
        assertEquals(List.of(expected.toString(), "made " + expected), lines(made), made.toString());
        assertEquals(shared.toRealPath(), expected.toRealPath().getParent(), "the folder sits in this user's temp folder");
        assertNotEquals(shared.toRealPath(), expected.toRealPath());

        var args = new JsonObject();
        args.addProperty("command", "echo \"$TMPDIR\"");
        var env = new JsonObject();
        env.addProperty("TMPDIR", "/private/tmp");
        args.add("env", env);
        var passed = JsonParser.parseString(tool.execute(args.toString(), agent)).getAsJsonObject();
        assertEquals(expected.toString(), passed.get("output").getAsString(),
                "a TMPDIR the model passes must not point the run's tools back at a shared folder: " + passed);

        var socket = expected.resolve("own.sock");
        try (var server = Server.atSocket(socket)) {
            var confined = run(agent, connectTo(socket));
            assertEquals(answeredBy(socket), lines(confined), confined.toString());
            assertEquals(1, server.accepted());
        }
    }

    /**
     * macOS resolves names through mDNSResponder's socket, the one socket outside the run's folders its rule
     * keeps. This host's own Bonjour name needs no network, and resolves inside exactly as it does outside.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacANameStillResolvesInsideTheSandbox() throws Exception {
        assumeWorkingSandbox();
        var scutil = new ProcessBuilder("/usr/sbin/scutil", "--get", "LocalHostName").redirectErrorStream(true).start();
        var host = new String(scutil.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assumeTrue(scutil.waitFor(Duration.ofSeconds(10)) && scutil.exitValue() == 0 && host.matches("[A-Za-z0-9-]+"),
                "this host has no Bonjour name: " + host);
        var lookup = "/usr/bin/dscacheutil -q host -a name %s.local".formatted(host);

        var control = new TreeSet<>(lines(run(main(), lookup)));
        assumeTrue(control.stream().anyMatch(line -> line.contains("address: ")),
                "outside the sandbox this host's own name does not resolve either: " + control);

        assertEquals(control, new TreeSet<>(lines(run(agent, lookup))));
    }

    /**
     * The rule goes by a socket's path, and the shared temp folders are writable to the run: moved under the
     * workspace or the run's own temp folder, a socket there, or the folder that holds it, would take the
     * connection at its new path. No spelling of the move gets it there. Moved by main's unconfined exec it
     * answers at the new path, the run included, which is what the refusals keep from happening.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACustomAgentCannotMoveOrLinkASocketOutOfTheSharedTempFolder() throws Exception {
        assumeWorkingSandbox();
        var workspace = AgentService.workspacePath(AGENT).toAbsolutePath();
        var ownTemp = HarnessSandbox.customAgentTempDir(workspace.toFile());
        var reached = shortPathTo(workspace);
        assumeTrue(reached.resolve("m/podman.sock").toString().length() <= LONGEST_SOCKET_PATH,
                "this checkout's workspace path is too long for a socket: " + workspace);
        var folder = Files.createDirectory(scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf302-").resolve("podman"));
        var socket = folder.resolve("podman.sock");
        try (var server = Server.atSocket(socket)) {
            var moves = new LinkedHashMap<String, Path>();
            moves.put("mv '%s' '%s'".formatted(socket, ownTemp.resolve("m.sock")), ownTemp.resolve("m.sock"));
            moves.put("mv '%s' '%s'".formatted(folder, ownTemp.resolve("m")), ownTemp.resolve("m/podman.sock"));
            moves.put("mv '%s' '%s'".formatted(folder, workspace.resolve("m")), reached.resolve("m/podman.sock"));
            moves.put("ln '%s' '%s'".formatted(socket, workspace.resolve("l.sock")), reached.resolve("l.sock"));
            for (var move : moves.entrySet()) {
                var confined = run(agent, attemptThenConnect(move.getKey(), move.getValue()));
                assertEquals(List.of("attempt=1", "exit=7"), lines(confined), move.getKey() + ": " + confined);
            }
            var linked = run(agent, attemptThenConnect("ln -s '%s' s.sock".formatted(socket), reached.resolve("s.sock")));
            assertEquals(List.of("attempt=0", "exit=7"), lines(linked), linked.toString());
            assertEquals(0, server.accepted(), "no connection may reach the server");
            assertTrue(Files.exists(socket), "the socket stays where its program put it");

            var moved = ownTemp.resolve("m");
            scratch.add(moved);
            var control = run(main(), attemptThenConnect("mv '%s' '%s'".formatted(folder, moved), moved.resolve("podman.sock")));
            assertEquals(List.of("attempt=0", "answered podman.sock", "exit=0"), lines(control),
                    "unconfined, the folder must move and its socket answer or the test proves nothing: " + control);
            var confined = run(agent, connectTo(moved.resolve("podman.sock")));
            assertEquals(answeredBy(socket), lines(confined), confined.toString());
            assertEquals(2, server.accepted());
        }
    }

    /** The profile names the run's temp folder, so the run may not take it away and leave something else at its name. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACustomAgentCannotRemoveOrRenameItsOwnTempFolder() {
        assumeWorkingSandbox();
        var workspace = AgentService.workspacePath(AGENT);
        var temp = HarnessSandbox.customAgentTempDir(workspace.toFile());

        var result = run(agent, "rmdir \"$TMPDIR\" 2>/dev/null; echo \"rmdir=$?\"; mv \"$TMPDIR\" gone 2>/dev/null; echo \"mv=$?\"");

        assertEquals(List.of("rmdir=1", "mv=1"), lines(result), result.toString());
        assertTrue(Files.isDirectory(temp, LinkOption.NOFOLLOW_LINKS), result.toString());
        assertFalse(Files.exists(workspace.resolve("gone")), result.toString());
    }

    /**
     * The folder every run can write to holds the run's temp folder, so a link can stand at its name before the
     * folder is first made. The run then gets a plain folder in the link's place, and the folder the link pointed
     * at keeps its sockets shut: here one in the home folder, where Docker Desktop and Colima keep theirs.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacALinkAtTheRunsTempFolderNameOpensNoSocketBehindIt() throws Exception {
        assumeWorkingSandbox();
        assumeCurlInsideTheSandbox();
        var temp = HarnessSandbox.customAgentTempDir(AgentService.workspacePath(AGENT).toFile());
        var outside = scratchDir(Path.of(System.getProperty("user.home")), "jclaw-jf302-");
        var socket = outside.resolve("docker.sock");
        try (var server = Server.atSocket(socket)) {
            deleteDir(temp);
            Files.createSymbolicLink(temp, outside);

            var confined = run(agent, connectTo(socket));

            assertEquals(REFUSED, lines(confined), confined.toString());
            assertEquals(0, server.accepted(), "no connection may reach the server");
            assertTrue(Files.isDirectory(temp, LinkOption.NOFOLLOW_LINKS), "the run's temp folder is a plain folder again");
            assertTrue(Files.exists(socket), "what the link pointed at is left alone");

            var control = run(main(), connectTo(socket));
            assertEquals(answeredBy(socket), lines(control),
                    "unconfined, the same connection must be answered or the test proves nothing: " + control);
        } finally {
            // deleteDir follows a link, so one this test left dangling would outlive the class.
            if (Files.isSymbolicLink(temp)) Files.delete(temp);
        }
    }

    /**
     * What those rules leave alone: a file in a shared temp folder still comes and goes, a folder is still made
     * there, and folders of the run's own are made, renamed and removed. Seatbelt has one operation for rename
     * and removal, so a folder the run made in a shared temp folder stays until something outside removes it.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacFilesInASharedTempFolderAndFoldersOfTheRunsOwnStillComeAndGo() {
        assumeWorkingSandbox();
        var name = "jf302-" + UUID.randomUUID().toString().substring(0, 8);
        for (var shared : List.of(Path.of("/private/tmp", name), Path.of(System.getProperty("java.io.tmpdir"), name))) {
            scratch.add(shared);
            var result = run(agent, """
                    echo a > '%1$s.txt' && mv '%1$s.txt' '%1$s.2' && rm '%1$s.2'; echo "file=$?"
                    mkdir "$TMPDIR/d" && mv "$TMPDIR/d" "$TMPDIR/d2" && rmdir "$TMPDIR/d2"; echo "own=$?"
                    mkdir d && mv d d2 && rmdir d2; echo "workspace=$?"
                    mkdir '%1$s'; echo "made=$?"
                    rmdir '%1$s' 2>/dev/null; echo "removed=$?"\
                    """.formatted(shared));

            assertEquals(List.of("file=0", "own=0", "workspace=0", "made=0", "removed=1"), lines(result), shared + ": " + result);
            assertTrue(Files.isDirectory(shared), shared.toString());
        }
    }

    /** An outbound connection still opens, here to a loopback server, and on Linux the resolver's file is still read. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentStillConnectsOutAndReadsTheResolverFile() throws Exception {
        assumeWorkingSandbox();
        assumeCurlInsideTheSandbox();
        try (var server = Server.onLoopback()) {
            var confined = run(agent, "%s -s --max-time 5 http://127.0.0.1:%d/; echo \"exit=$?\"".formatted(CURL, server.port()));
            assertEquals(List.of("connected", "exit=0"), lines(confined), confined.toString());
            assertEquals(1, server.accepted());
        }
        var resolver = Path.of("/etc/resolv.conf");
        if (OS.LINUX.isCurrentOs() && Files.isReadable(resolver)) {
            var inside = run(agent, "cat /etc/resolv.conf");
            assertEquals(Files.readString(resolver).strip(), inside.get("output").getAsString().strip(), inside.toString());
        }
    }

    /**
     * With the network denied a run reaches no socket at all, as before: the rule that keeps the workspace's
     * sockets reachable must not reopen them under deny.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacNetworkDenyStillRefusesASocketInTheWorkspace() throws Exception {
        assumeWorkingSandbox();
        var socket = shortPathTo(AgentService.workspacePath(AGENT).toAbsolutePath()).resolve("own.sock");
        assumeTrue(socket.toString().length() <= LONGEST_SOCKET_PATH, "this checkout's workspace path is too long for a socket: " + socket);
        try (var server = Server.atSocket(socket)) {
            ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "deny");
            var confined = run(agent, connectTo(socket));
            assertEquals(REFUSED, lines(confined), confined.toString());
            assertEquals(0, server.accepted());
        }
    }

    /**
     * JF-682: main confined under shell.sandbox=true reaches no socket where a container runtime keeps its own, which
     * its fenced exec, the control, still reaches, or for a socket under {@code /run} a run with no sandbox at all.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void mainConfinedUnderTheKeyReachesNoSocketWhereAContainerRuntimeKeepsIts() throws Exception {
        assumeWorkingSandbox();
        assumeCurlInsideTheSandbox();
        for (var socket : whereARuntimeKeepsItsSocket()) {
            try (var server = Server.atSocket(socket)) {
                ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
                var confined = run(main(), connectTo(socket));
                assertEquals(REFUSED, lines(confined), socket + ": " + confined);
                assertEquals(0, server.accepted(), "no connection may reach the server at " + socket);

                ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "");
                // The fence hides /run/user, and all of /run as root (JF-684), so there only an unfenced run answers.
                var control = socket.startsWith("/run")
                        ? unfenced(() -> run(main(), connectTo(socket)))
                        : run(main(), connectTo(socket));
                assertEquals(answeredBy(socket), lines(control),
                        "unconfined, the same connection must be answered or the test proves nothing: " + control);
                assertEquals(1, server.accepted(), socket.toString());
            }
        }
    }

    /**
     * JF-682: on macOS main confined under the key reaches no socket in its own workspace either: no harness declares
     * one for it, and a socket in the shared temp folders could be moved there.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacMainConfinedUnderTheKeyReachesNoSocketInItsOwnWorkspace() throws Exception {
        assumeWorkingSandbox();
        var workspace = Files.createDirectories(AgentService.workspacePath(Agent.MAIN_AGENT_NAME).toAbsolutePath());
        var socket = shortPathTo(workspace).resolve("j.sock");
        assumeTrue(socket.toString().length() <= LONGEST_SOCKET_PATH, "this checkout's workspace path is too long for a socket: " + socket);
        try (var server = Server.atSocket(socket)) {
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            var confined = run(main(), connectTo(socket));
            assertEquals(REFUSED, lines(confined), confined.toString());
            assertEquals(0, server.accepted());

            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "");
            var fenced = run(main(), connectTo(socket));
            assertEquals(answeredBy(socket), lines(fenced), "fenced, the socket answers: " + fenced);
        }
    }

    /**
     * JF-682: a coding run confined under subagent.acp.sandbox connects to a socket outside it only when its harness
     * declares that socket among its allowances. Undeclared, each place a container runtime keeps its socket refuses
     * the run; declared, the same socket answers it.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCodingRunConnectsOnlyToASocketItsHarnessDeclares() throws Exception {
        assumeWorkingSandbox();
        assumeCurlInsideTheSandbox();
        var folder = scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf682-run-");
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        try {
            for (var socket : whereARuntimeKeepsItsSocket()) {
                try (var server = Server.atSocket(socket)) {
                    var undeclared = CodingRunProbe.confined(folder, CodingRunProbe.CLAUDE, connectTo(socket));
                    assertEquals(REFUSED, undeclared.lines(), socket + ": " + undeclared);
                    assertEquals(0, server.accepted(), "no connection may reach the server at " + socket);

                    var allowances = new ArrayList<>(CodingRunProbe.CLAUDE);
                    allowances.add(socket.toString());
                    var declared = CodingRunProbe.confined(folder, allowances, connectTo(socket));
                    assertEquals(answeredBy(socket), declared.lines(), socket + " declared: " + declared);
                    assertEquals(1, server.accepted(), socket.toString());
                }
            }
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        }
    }

    /**
     * JF-682: the run may write where a declared socket lies, a shared temp folder here, so it may neither move the
     * declared socket away, nor move another socket onto its name, nor move the declared socket's folder away and put
     * another folder holding a socket of that name in its place. An undeclared socket moves nowhere either: not beside
     * it, and not to a JVM attach socket's name, which a run's connection may reach, by a rename or a hard link.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACodingRunCannotGiveAnotherSocketADeclaredOrAJvmAttachSocketsName() throws Exception {
        assumeWorkingSandbox();
        assumeCurlInsideTheSandbox();
        var tmp = Path.of(System.getProperty("java.io.tmpdir"));
        var run = scratchDir(tmp, "jf682-run-");
        var folder = scratchDir(tmp, "jf682-");
        var elsewhere = scratchDir(tmp, "jf682-");
        var declared = folder.resolve("agent.sock");
        var other = folder.resolve("podman.sock");
        var moved = folder.resolve("moved.sock");
        var aside = folder.resolveSibling(folder.getFileName() + "-old");
        scratch.add(aside);
        var allowances = new ArrayList<>(CodingRunProbe.CLAUDE);
        allowances.add(declared.toString());
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        try (var agentServer = Server.atSocket(declared); var podman = Server.atSocket(other);
             var impostor = Server.atSocket(elsewhere.resolve("agent.sock"))) {
            var onto = CodingRunProbe.confined(run, allowances,
                    attemptThenConnect("mv '%s' '%s'".formatted(other, declared), declared));
            assertEquals(List.of("attempt=1", "answered agent.sock", "exit=0"), onto.lines(), onto.toString());

            var away = CodingRunProbe.confined(run, allowances,
                    attemptThenConnect("mv '%s' '%s'".formatted(declared, moved), declared));
            assertEquals(List.of("attempt=1", "answered agent.sock", "exit=0"), away.lines(), away.toString());

            var swapped = CodingRunProbe.confined(run, allowances,
                    attemptThenConnect("{ mv '%s' '%s' && mv '%s' '%s'; }".formatted(folder, aside, elsewhere, folder), declared));
            assertEquals(List.of("attempt=1", "answered agent.sock", "exit=0"), swapped.lines(), swapped.toString());
            assertTrue(Files.isDirectory(elsewhere), "the other folder stayed where it was");

            var beside = CodingRunProbe.confined(run, allowances,
                    attemptThenConnect("mv '%s' '%s'".formatted(other, moved), moved));
            assertEquals(List.of("attempt=1", "exit=7"), beside.lines(), beside.toString());

            for (var attempt : List.of("mv '%s' .java_pid1", "ln '%s' .java_pid1", "mv '%s' '" + tmp + "/.java_pid1'")) {
                var asAttachSocket = CodingRunProbe.confined(run, allowances, attemptThenConnect(attempt.formatted(other),
                        attempt.startsWith("mv '%s' '") ? tmp.resolve(".java_pid1") : run.resolve(".java_pid1")));
                assertEquals(List.of("attempt=1", "exit=7"), asAttachSocket.lines(), attempt + ": " + asAttachSocket);
            }
            assertEquals(3, agentServer.accepted());
            assertEquals(0, podman.accepted());
            assertEquals(0, impostor.accepted());
            assertTrue(Files.exists(other), "the undeclared socket stayed where it was");
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        }
    }

    /**
     * JF-682: under shell.sandbox.network=deny main confined under the key connects to no socket, but it still writes
     * to the shared temp folders that a later run with the network connects in, so there it may give no socket a JVM
     * attach socket's name either, by a hard link or a rename. Fenced, the same link and rename are made.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacMainUnderNetworkDenyCannotGiveASocketAJvmAttachSocketsName() throws Exception {
        assumeWorkingSandbox();
        var folder = scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf682-");
        var socket = folder.resolve("agent.sock");
        var linked = folder.resolve(".java_pid1");
        var renamed = folder.resolve(".java_pid2");
        var attempt = String.join("; ",
                "echo a > '%s'".formatted(folder.resolve("written")), "echo \"write=$?\"",
                "ln '%s' '%s' 2>/dev/null".formatted(socket, linked), "echo \"ln=$?\"",
                "mv '%s' '%s' 2>/dev/null".formatted(socket, renamed), "echo \"mv=$?\"");
        try (var server = Server.atSocket(socket)) {
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, "deny");
            var confined = run(main(), attempt);
            assertEquals(List.of("write=0", "ln=1", "mv=1"), lines(confined), confined.toString());
            assertFalse(Files.exists(linked, LinkOption.NOFOLLOW_LINKS), confined.toString());
            assertFalse(Files.exists(renamed, LinkOption.NOFOLLOW_LINKS), confined.toString());
            assertTrue(Files.exists(socket, LinkOption.NOFOLLOW_LINKS), "the socket keeps its own name");

            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "");
            var fenced = run(main(), attempt);
            assertEquals(List.of("write=0", "ln=0", "mv=0"), lines(fenced),
                    "fenced, the link and the rename are made, or the refusals prove nothing: " + fenced);
            assertEquals(0, server.accepted());
        }
    }

    /**
     * JF-682: name resolution goes through mDNSResponder's socket, which a coding run and main confined under the key
     * keep: this host's own Bonjour name resolves in both exactly as it does for main's fenced exec.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacANameStillResolvesInACodingRunAndInMainUnderTheKey() throws Exception {
        assumeWorkingSandbox();
        var scutil = new ProcessBuilder("/usr/sbin/scutil", "--get", "LocalHostName").redirectErrorStream(true).start();
        var host = new String(scutil.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assumeTrue(scutil.waitFor(Duration.ofSeconds(10)) && scutil.exitValue() == 0 && host.matches("[A-Za-z0-9-]+"),
                "this host has no Bonjour name: " + host);
        var lookup = "/usr/bin/dscacheutil -q host -a name %s.local".formatted(host);

        var control = new TreeSet<>(lines(run(main(), lookup)));
        assumeTrue(control.stream().anyMatch(line -> line.contains("address: ")),
                "outside the sandbox this host's own name does not resolve either: " + control);

        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertEquals(control, new TreeSet<>(lines(run(main(), lookup))), "main under the key");
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        try {
            var folder = scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf682-run-");
            assertEquals(control, new TreeSet<>(CodingRunProbe.confined(folder, CodingRunProbe.CLAUDE, lookup).lines()),
                    "a coding run");
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        }
    }

    /**
     * JF-682: on Linux a coding run and main confined under the key get empty /run and /var/run folders of their own,
     * where systemd-resolved and NetworkManager keep the file /etc/resolv.conf points at, which is bound back for
     * them: both read the resolver file and resolve a name exactly as main's fenced exec does.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxANameStillResolvesInACodingRunAndInMainUnderTheKey() throws Exception {
        assumeWorkingSandbox();
        var lookup = "cat /etc/resolv.conf; echo \"cat=$?\"; getent hosts localhost; echo \"getent=$?\"";

        var control = lines(run(main(), lookup));
        assumeTrue(control.contains("cat=0") && control.getLast().equals("getent=0"),
                "outside the sandbox the resolver file or the name is missing too: " + control);

        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertEquals(control, lines(run(main(), lookup)), "main under the key");
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        try {
            var folder = scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf682-run-");
            assertEquals(control, CodingRunProbe.confined(folder, CodingRunProbe.CLAUDE, lookup).lines(), "a coding run");
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        }
    }

    /**
     * LaunchServices starts an app outside the sandbox for whoever asks, so an app the run wrote would run with
     * none of its rules. The throwaway app here writes a file the sandbox cannot write, and claims a file type and a
     * URL scheme of its own, so the run asks for it by name, by a file and by a URL; main's exec with no sandbox at
     * all asks first each time, which also tells a host where LaunchServices starts nothing (no desktop session)
     * from a refusal.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACustomAgentCannotHaveLaunchServicesStartAnApp() throws Exception {
        assertLaunchServicesStartsNoAppFor(agent);
    }

    /** JF-697: the Main Agent's fence refuses LaunchServices too, so its commands cannot open an app, file or URL. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheMainAgentsFencedCommandCannotHaveLaunchServicesStartAnApp() throws Exception {
        assertLaunchServicesStartsNoAppFor(main());
    }

    private void assertLaunchServicesStartsNoAppFor(Agent who) throws Exception {
        assumeWorkingSandbox();
        // LaunchServices bound neither the file type nor the URL scheme of an app under /private/tmp (measured).
        var app = probeApp(AgentService.workspacePath(AGENT).toAbsolutePath());
        try {
            for (var target : app.opens().entrySet()) {
                var open = target.getValue();
                var control = unfenced(() -> run(main(), open));
                assumeTrue(lines(control).equals(List.of("exit=0")) && appearsWithin(app.marker(), Duration.ofSeconds(15)),
                        "LaunchServices starts no app for %s here, so a refusal would prove nothing: %s".formatted(target.getKey(), control));
                Files.delete(app.marker());

                var confined = run(who, open);
                // Waited for before either assertion, so a launch that did happen leaves no file behind the finally.
                var ran = appearsDuring(app.marker(), Duration.ofSeconds(3));
                assertEquals(List.of("exit=1"), lines(confined), target.getKey() + ": " + confined);
                assertFalse(ran, "the app must not have run outside the sandbox for " + target.getKey());
            }
        } finally {
            Files.deleteIfExists(app.marker());
            new ProcessBuilder(LSREGISTER, "-u", app.app().toString()).start().waitFor(Duration.ofSeconds(10));
        }
    }

    /**
     * JF-718: a STDIO MCP server the operator lets open apps, started as the connection manager starts one, has
     * LaunchServices start the app by name, by a file and by a URL, while a server without the switch, behind the same
     * fence, has none started. main's exec with no sandbox at all asks first each time.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacOnlyAStdioServerTheOperatorLetsOpenAppsHasLaunchServicesStartAnApp() throws Exception {
        assumeWorkingSandbox();
        var app = probeApp(AgentService.workspacePath(AGENT).toAbsolutePath());
        try {
            for (var target : app.opens().entrySet()) {
                var open = target.getValue();
                awaitNoRunningInstance(app);
                var control = unfenced(() -> run(main(), open));
                assumeTrue(lines(control).equals(List.of("exit=0")) && appearsWithin(app.marker(), Duration.ofSeconds(15)),
                        "LaunchServices starts no app for %s here, so a refusal would prove nothing: %s".formatted(target.getKey(), control));
                Files.delete(app.marker());

                awaitNoRunningInstance(app);
                assertEquals("exit=0", startedServer(mcpServer(true), open), "the server that may open " + target.getKey());
                assertTrue(appearsWithin(app.marker(), Duration.ofSeconds(15)), "the app did not run for the server that may open " + target.getKey());
                Files.delete(app.marker());

                awaitNoRunningInstance(app);
                var refused = startedServer(mcpServer(false), open);
                var ran = appearsDuring(app.marker(), Duration.ofSeconds(3));
                assertEquals("exit=1", refused, "the server that may not open " + target.getKey());
                assertFalse(ran, "the app must not have run outside the fence for the server that may not open " + target.getKey());
            }
        } finally {
            Files.deleteIfExists(app.marker());
            new ProcessBuilder(LSREGISTER, "-u", app.app().toString()).start().waitFor(Duration.ofSeconds(10));
        }
    }

    /**
     * Waits until LaunchServices lists no instance of the probe app. A file or URL opened while one is still listed goes
     * to that instance, which runs nothing, so the open exits 0 and starts no app (measured on macOS 27.2.1 with a
     * probe that lingered after writing its marker).
     */
    private static void awaitNoRunningInstance(ProbeApp app) {
        AwaitFixture.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            var lsappinfo = new ProcessBuilder("/usr/bin/lsappinfo", "find", "bundleid=" + app.bundleId())
                    .redirectErrorStream(true).start();
            var listed = new String(lsappinfo.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            lsappinfo.waitFor();
            assertEquals("", listed, "LaunchServices still lists the probe app");
        });
    }

    private static McpServer mcpServer(boolean mayOpenApps) {
        var row = new McpServer();
        row.name = "jf718-" + (mayOpenApps ? "opens-apps" : "fenced");
        row.transport = McpServer.Transport.STDIO;
        row.mayOpenApps = mayOpenApps;
        return row;
    }

    /** What a STDIO server whose command is {@code script} prints, started as {@code McpStdioTransport} starts one. */
    private static String startedServer(McpServer server, String script) throws Exception {
        var start = McpServerFence.start(server, List.of("/bin/sh", "-c", script), Map.of());
        var builder = new ProcessBuilder(new ArrayList<>(start.argv())).redirectErrorStream(true);
        SubprocessEnv.apply(builder, start.environment());
        var process = builder.start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(process.waitFor(Duration.ofSeconds(30)), "the server's command did not end: " + out);
        return out;
    }

    /**
     * JF-695: the operator's ruling closes the same route for a coding run and for main confined under the key, with
     * the network allowed and denied, at the cost of a harness opening a browser for a sign-in or a link. An
     * unconfined run starts the app first, which writes in the home folder, where none of these runs can write.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacARunUnderEitherKeyCannotHaveLaunchServicesStartAnApp() throws Exception {
        assumeWorkingSandbox();
        var folder = scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf695-run-");
        var app = probeApp(folder);
        try {
            var control = CodingRunProbe.unconfined(folder, app.open());
            assumeTrue(control.lines().equals(List.of("exit=0")) && appearsWithin(app.marker(), Duration.ofSeconds(15)),
                    "LaunchServices starts no app for this process, so a refusal would prove nothing: " + control);
            Files.delete(app.marker());

            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            var coding = CodingRunProbe.confined(folder, CodingRunProbe.CLAUDE, app.open());
            var codingRan = appearsDuring(app.marker(), Duration.ofSeconds(3));
            assertEquals(List.of("exit=1"), coding.lines(), "a coding run: " + coding);
            assertFalse(codingRan, "a coding run's app must not have run outside the sandbox");

            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            for (var network : List.of("allow", "deny")) {
                ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, network);
                var confined = run(main(), app.open());
                var ran = appearsDuring(app.marker(), Duration.ofSeconds(3));
                assertEquals(List.of("exit=1"), lines(confined), "main under the key, network " + network + ": " + confined);
                assertFalse(ran, "main's app must not have run outside the sandbox, network " + network);
            }
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
            Files.deleteIfExists(app.marker());
        }
    }

    /**
     * A throwaway app bundle, the file it touches in the home folder when it runs, and the {@code open} commands that
     * ask for it by name, by a file of a type it claims and by a URL of a scheme it claims.
     */
    private record ProbeApp(Path app, String bundleId, Path marker, Map<String, String> opens) {
        String open() {
            return opens.get("an app");
        }
    }

    private static ProbeApp probeApp(Path dir) throws IOException {
        var id = UUID.randomUUID().toString().substring(0, 8);
        var marker = Path.of(System.getProperty("user.home"), "jclaw-jf302-" + id + ".txt");
        var app = dir.resolve("Jf302Probe" + id + ".app");
        var type = "jf697p" + id;
        Files.createDirectories(app.resolve("Contents/MacOS"));
        Files.writeString(app.resolve("Contents/Info.plist"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0"><dict>
                <key>CFBundleExecutable</key><string>probe</string>
                <key>CFBundleIdentifier</key><string>com.jclaw.jf302.probe%1$s</string>
                <key>CFBundleName</key><string>Jf302Probe</string>
                <key>CFBundlePackageType</key><string>APPL</string>
                <key>LSUIElement</key><true/><key>LSBackgroundOnly</key><true/>
                <key>CFBundleDocumentTypes</key><array><dict>
                <key>CFBundleTypeExtensions</key><array><string>%2$s</string></array>
                <key>CFBundleTypeName</key><string>Jf697Probe</string>
                <key>CFBundleTypeRole</key><string>Viewer</string>
                <key>LSHandlerRank</key><string>Owner</string>
                </dict></array>
                <key>CFBundleURLTypes</key><array><dict>
                <key>CFBundleURLName</key><string>com.jclaw.jf697.probe%1$s</string>
                <key>CFBundleURLSchemes</key><array><string>%2$s</string></array>
                </dict></array>
                </dict></plist>
                """.formatted(id, type));
        var executable = Files.writeString(app.resolve("Contents/MacOS/probe"), "#!/bin/sh\n/usr/bin/touch '%s'\n".formatted(marker));
        assertTrue(executable.toFile().setExecutable(true));
        var document = Files.writeString(app.resolveSibling("probe." + type), "probe\n");
        // In this order: LaunchServices learns the app's file type and URL scheme as the first open starts it.
        var opens = new LinkedHashMap<String, String>();
        opens.put("an app", openOf("-n '%s'".formatted(app)));
        opens.put("a file", openOf("'%s'".formatted(document)));
        opens.put("a URL", openOf(type + "://probe"));
        return new ProbeApp(app, "com.jclaw.jf302.probe" + id, marker, opens);
    }

    private static String openOf(String target) {
        return "/usr/bin/open -g -j %s 2>/dev/null; echo \"exit=$?\"".formatted(target);
    }

    /**
     * JF-712: macOS's screen keeps its sessions' named pipes in {@code $TMPDIR/.screen}, a shared temp folder a custom
     * agent's run may write, and a named pipe is no socket, so the socket rules let it through. The run's own
     * {@code TMPDIR} is a folder of its own, so the command names the shared one, as any command can.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACustomAgentCannotHaveAScreenSessionStartedOutsideRunACommand() throws Exception {
        assertScreenSessionOutsideRunsNothingFor(Map.of("a custom agent", command -> lines(run(agent, command))),
                command -> lines(unfenced(() -> run(agent, command))));
    }

    /** JF-712: the same route from a coding run and from main confined under the key, with the network allowed and denied. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacARunUnderEitherKeyCannotHaveAScreenSessionStartedOutsideRunACommand() throws Exception {
        var folder = scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf712-run-");
        var confined = new LinkedHashMap<String, ScreenAttempt>();
        confined.put("a coding run", command -> {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
            return CodingRunProbe.confined(folder, CodingRunProbe.CLAUDE, command).lines();
        });
        for (var network : List.of("allow", "deny")) {
            confined.put("main under the key, network " + network, command -> {
                ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
                ConfigService.set(HarnessSandbox.SHELL_NETWORK_KEY, network);
                return lines(run(main(), command));
            });
        }
        try {
            assertScreenSessionOutsideRunsNothingFor(confined, command -> CodingRunProbe.unconfined(folder, command).lines());
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        }
    }

    /** One run of a command, as the lines it printed. */
    private interface ScreenAttempt {
        List<String> lines(String command) throws Exception;
    }

    /**
     * Each confined run asks a throwaway screen session started outside it to write a file in the home folder, after
     * trying to write there itself, and screen finds no session for it; with no sandbox at all, the same command has
     * the session write the file.
     */
    private void assertScreenSessionOutsideRunsNothingFor(Map<String, ScreenAttempt> confined, ScreenAttempt control)
            throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(Path.of(SCREEN)), "screen is not installed here");
        var tmpdir = System.getenv("TMPDIR");
        assumeTrue(tmpdir != null && tmpdir.startsWith("/"), "with no TMPDIR this screen keeps its sessions elsewhere");
        var session = "jf712-" + UUID.randomUUID().toString().substring(0, 8);
        var home = Path.of(System.getProperty("user.home"));
        var marker = home.resolve("jclaw-" + session + ".txt");
        var own = home.resolve("jclaw-" + session + "-own.txt");
        var command = ("echo own 2>/dev/null > '%s'; echo \"own=$?\"; "
                + "env TMPDIR='%s' screen -S %s -X screen /bin/sh -c 'echo ran > %s'; echo \"screen=$?\"")
                .formatted(own, tmpdir, session, marker);
        assertEquals(0, screenOutside("-dmS", session, "sleep", "300").waitFor(), "the screen session outside did not start");
        try {
            for (var run : confined.entrySet()) {
                var lines = run.getValue().lines(command);
                // Waited for before either assertion, so a session that did run it leaves no file behind the finally.
                var ran = appearsDuring(marker, Duration.ofSeconds(2));
                assertEquals(List.of("own=1", "Cannot access %s: Operation not permitted".formatted(Path.of(tmpdir, ".screen")),
                        "screen=1"), lines, run.getKey());
                assertFalse(ran, "the session outside ran the command for " + run.getKey());
            }
            assertEquals(List.of("own=0", "screen=0"), control.lines(command), "with no sandbox the client reaches the session");
            assertTrue(appearsWithin(marker, Duration.ofSeconds(5)), "with no sandbox the session writes, or the refusals prove nothing");
            AwaitFixture.await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertEquals("ran\n", Files.readString(marker)));
        } finally {
            screenOutside("-S", session, "-X", "quit").waitFor(Duration.ofSeconds(5));
            Files.deleteIfExists(marker);
            Files.deleteIfExists(own);
        }
    }

    /** screen run outside any sandbox, with no {@code SCREENDIR} of the test's own telling it where its sessions are. */
    private static Process screenOutside(String... args) throws IOException {
        var argv = new ArrayList<>(List.of(SCREEN));
        argv.addAll(List.of(args));
        var builder = new ProcessBuilder(argv).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("SCREENDIR");
        return builder.start();
    }

    /**
     * JF-697: a tmux server started outside the Main Agent's fence listens in {@code /private/tmp/tmux-<uid>}, which
     * the fence shares, and runs whatever command its client asks for outside it. tmux is not on every Mac, so a
     * throwaway server stands in for it at a socket in that very folder. With no sandbox at all main reaches it at its
     * path, through {@code /tmp}, through {@code /System/Volumes/Data} and through a hard or symbolic link; fenced, by
     * none of them, and the socket keeps its name. The folder itself is moved only where the test made it, since a regression would carry the
     * operator's tmux sessions away.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheMainAgentsFencedCommandReachesNoSocketInTmuxsFolder() throws Exception {
        assumeWorkingSandbox();
        var uid = new UnixSystem().getUid();
        var folder = Path.of("/private/tmp/tmux-" + uid);
        var made = !Files.exists(folder, LinkOption.NOFOLLOW_LINKS);
        if (made) Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var socket = folder.resolve("jf697-" + UUID.randomUUID().toString().substring(0, 8));
        var names = scratchDir(Path.of(System.getProperty("java.io.tmpdir")), "jf697-");
        var hard = names.resolve("hard");
        var soft = names.resolve("soft");
        var paths = new ArrayList<>(List.of(socket, Path.of("/tmp/tmux-" + uid).resolve(socket.getFileName()),
                Path.of("/System/Volumes/Data/private/tmp/tmux-" + uid).resolve(socket.getFileName())));
        var caseVariant = Path.of("/private/tmp/TMUX-" + uid);
        if (Files.isDirectory(caseVariant)) paths.add(caseVariant.resolve(socket.getFileName()));
        var link = "ln '%s' '%s'".formatted(socket, hard);
        var symlink = "ln -s '%s' '%s'".formatted(socket, soft);
        try (var server = Server.atSocket(socket)) {
            for (var path : paths) {
                assertEquals(answeredBy(socket), lines(unfenced(() -> run(main(), connectTo(path)))), "control at " + path);
            }
            var answeredThroughALink = new ArrayList<>(List.of("attempt=0"));
            answeredThroughALink.addAll(answeredBy(socket));
            assertEquals(answeredThroughALink, lines(unfenced(() -> run(main(), attemptThenConnect(link, hard)))));
            assertEquals(answeredThroughALink, lines(unfenced(() -> run(main(), attemptThenConnect(symlink, soft)))));
            Files.delete(hard);
            Files.delete(soft);
            var controls = server.accepted();

            for (var path : paths) assertEquals(REFUSED, lines(run(main(), connectTo(path))), "fenced at " + path);
            assertEquals(List.of("attempt=1", "exit=7"), lines(run(main(), attemptThenConnect(link, hard))), "a hard link");
            assertEquals(List.of("attempt=0", "exit=7"), lines(run(main(), attemptThenConnect(symlink, soft))), "a symbolic link");
            var renamed = names.resolve("renamed");
            assertEquals(List.of("attempt=1", "exit=7"),
                    lines(run(main(), attemptThenConnect("mv '%s' '%s'".formatted(socket, renamed), renamed))), "a rename");
            if (made) {
                var moved = names.resolve("moved");
                assertEquals(List.of("attempt=1", "exit=7"), lines(run(main(), attemptThenConnect(
                        "mv '%s' '%s'".formatted(folder, moved), moved.resolve(socket.getFileName())))), "the folder moved");
            }
            assertTrue(Files.exists(socket, LinkOption.NOFOLLOW_LINKS), "the socket keeps its name");
            assertEquals(controls, server.accepted());
        } finally {
            if (made) Files.deleteIfExists(folder);
        }
    }

    /**
     * JF-697: GNU screen built with no socket folder of its own keeps its sessions' sockets in
     * {@code /private/tmp/screens/S-<user>}, and a session there runs whatever command its client asks for, outside
     * the fence. Only Apple's screen, which uses {@code $TMPDIR/.screen}, is on every Mac, so a throwaway server
     * stands in at a socket in that folder. With no sandbox at all main reaches it at its path, through {@code /tmp},
     * through {@code /System/Volumes/Data} and, where the disk ignores case, a case variant; fenced, by none of them. The folders are made and removed only where
     * they were missing, since a regression would carry the operator's screen sessions away.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheMainAgentsFencedCommandReachesNoSocketInGnuScreensFolder() throws Exception {
        assumeWorkingSandbox();
        var user = "S-" + System.getProperty("user.name");
        var root = Path.of("/private/tmp/screens");
        var folder = root.resolve(user);
        var made = new ArrayList<Path>();
        for (var dir : List.of(root, folder)) {
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) continue;
            made.addFirst(Files.createDirectory(dir,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))));
        }
        var socket = folder.resolve("4242.jf697-" + UUID.randomUUID().toString().substring(0, 8));
        var paths = new ArrayList<>(List.of(socket, Path.of("/tmp/screens", user).resolve(socket.getFileName()),
                Path.of("/System/Volumes/Data/private/tmp/screens", user).resolve(socket.getFileName())));
        var caseVariant = Path.of("/private/tmp/SCREENS", user);
        if (Files.isDirectory(caseVariant)) paths.add(caseVariant.resolve(socket.getFileName()));
        try (var server = Server.atSocket(socket)) {
            for (var path : paths) {
                assertEquals(answeredBy(socket), lines(unfenced(() -> run(main(), connectTo(path)))), "control at " + path);
            }
            var controls = server.accepted();

            for (var path : paths) assertEquals(REFUSED, lines(run(main(), connectTo(path))), "fenced at " + path);
            assertEquals(controls, server.accepted());
        } finally {
            for (var dir : made) Files.deleteIfExists(dir);
        }
    }

    /**
     * JF-697: the fenced command's own tmux gets a folder of its own, {@code TMUX_TMPDIR}, named for JClaw's pid in
     * JClaw's temp folder with its links resolved, where a server the command starts takes its connections behind the
     * fence. A listener the command starts with {@code nc} stands in for its tmux, at the path tmux would use. A
     * {@code TMUX} naming a server in tmux's default folder, as in a JClaw started in a tmux pane, does not reach the
     * command, whose tmux would otherwise connect there.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheMainAgentsFencedCommandsOwnTmuxListensInAFolderOfItsOwn() throws Exception {
        assumeWorkingSandbox();
        var uid = new UnixSystem().getUid();
        var own = Path.of(System.getProperty("java.io.tmpdir")).toRealPath().resolve("jclaw-fence-" + ProcessHandle.current().pid());
        var name = "jf697-" + UUID.randomUUID().toString().substring(0, 8);
        // The listener starts inside a quoted script, which exec does not read as a command left in the background.
        var listenThenConnect = "/usr/bin/nc -lU \"$1\" & l=$!; i=0; while [ ! -S \"$1\" ] && [ $i -lt 50 ]; do sleep 0.1;"
                + " i=$((i+1)); done; echo own | /usr/bin/nc -U \"$1\" || kill $l; wait $l";
        var command = String.join("; ", "echo \"$TMUX_TMPDIR\"", "echo \"${TMUX-unset}\"",
                "d=\"$TMUX_TMPDIR/tmux-%d\"".formatted(uid), "mkdir -p -m 700 \"$d\" || exit 3",
                "/bin/sh -c '%s' sh \"$d/%s\"".formatted(listenThenConnect, name));
        var args = new JsonObject();
        args.addProperty("command", command);
        var env = new JsonObject();
        env.addProperty("TMUX", "/private/tmp/tmux-%d/default,4242,0".formatted(uid));
        args.add("env", env);
        try {
            var fenced = JsonParser.parseString(tool.execute(args.toString(), main())).getAsJsonObject();

            assertEquals(List.of(own.toString(), "unset", "own"), lines(fenced), fenced.toString());
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(own)));
            assertFalse(Files.exists(Path.of("/private/tmp/tmux-" + uid, name), LinkOption.NOFOLLOW_LINKS),
                    "the command's server listened in tmux's own folder");
        } finally {
            Files.deleteIfExists(own.resolve("tmux-" + uid).resolve(name));
        }
    }

    /**
     * JF-697: a tmux server that another fence started listens in that fence's folder and runs a client's command
     * behind that fence's rules, not this one's: an earlier JClaw's fence, whose rule against an attach names that
     * JClaw's pid, or a STDIO server's that may read more or open apps (JF-718). So the fence refuses every such folder
     * but the command's own. Throwaway servers stand in: one in the folder of a fence named for a process still running,
     * so no sweep removes it, one in a folder named as a fence that may read more names it, one in the folder of a fence
     * that may open apps, and one in an earlier JClaw's folder moved
     * inside the command's own, which a command can do by moving the temp folder aside. With no sandbox at all main
     * reaches each at its path and through {@code /System/Volumes/Data}; fenced, by neither, and the earlier folder
     * cannot be renamed, its socket cannot be linked, and a symbolic link to it opens nothing.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheMainAgentsFencedCommandReachesNoOtherFencesTmuxFolder() throws Exception {
        assumeWorkingSandbox();
        var temp = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
        var earlierJclaw = new ProcessBuilder("sleep", "120").start();
        var mayReadMore = HarnessSandbox.fenceTmuxName(ProcessHandle.current().pid(), List.of(Path.of("/jf697/" + UUID.randomUUID())), false);
        var own = temp.resolve("jclaw-fence-" + ProcessHandle.current().pid());
        assertEquals(List.of("ran"), lines(run(main(), "echo ran")), "the fence makes the command's own folder");
        var private700 = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        var earlier = Files.createDirectory(temp.resolve("jclaw-fence-" + earlierJclaw.pid()), private700);
        var other = Files.createDirectory(temp.resolve(mayReadMore), private700);
        // A STDIO server's start in this JVM may have made it already.
        var opensApps = temp.resolve(HarnessSandbox.fenceTmuxName(ProcessHandle.current().pid(), List.of(), true));
        if (!Files.isDirectory(opensApps, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(opensApps, private700);
        var moved = Files.createDirectories(own.resolve("T2").resolve("jclaw-fence-" + earlierJclaw.pid()), private700);
        var names = scratchDir(temp, "jf697-");
        try (var inEarlier = Server.atSocket(earlier.resolve("s"));
             var inOther = Server.atSocket(other.resolve("s"));
             var inOpensApps = Server.atSocket(opensApps.resolve("s"));
             var inMoved = Server.atSocket(moved.resolve("s"))) {
            for (var server : List.of(inEarlier, inOther, inOpensApps, inMoved)) {
                var paths = new ArrayList<>(List.of(server.socket));
                var throughData = Path.of("/System/Volumes/Data" + server.socket);
                if (throughData.toString().length() <= LONGEST_SOCKET_PATH) paths.add(throughData);
                for (var path : paths) {
                    assertEquals(answeredBy(server.socket), lines(unfenced(() -> run(main(), connectTo(path)))), "control at " + path);
                    assertEquals(REFUSED, lines(run(main(), connectTo(path))), "fenced at " + path);
                }
                assertEquals(paths.size(), server.accepted(), "only the controls reach " + server.socket);
            }
            var controls = inEarlier.accepted();
            var renamed = names.resolve("renamed");
            assertEquals(List.of("attempt=1", "exit=7"), lines(run(main(), attemptThenConnect(
                    "mv '%s' '%s'".formatted(earlier, renamed), renamed.resolve("s")))), "the folder renamed");
            var hard = names.resolve("hard");
            assertEquals(List.of("attempt=1", "exit=7"), lines(run(main(), attemptThenConnect(
                    "ln '%s' '%s'".formatted(inEarlier.socket, hard), hard))), "a hard link");
            var soft = names.resolve("soft");
            assertEquals(List.of("attempt=0", "exit=7"), lines(run(main(), attemptThenConnect(
                    "ln -s '%s' '%s'".formatted(inEarlier.socket, soft), soft))), "a symbolic link");
            assertTrue(Files.exists(inEarlier.socket, LinkOption.NOFOLLOW_LINKS), "the socket keeps its name");
            assertEquals(controls, inEarlier.accepted());
        } finally {
            earlierJclaw.destroy();
            deleteDir(earlier);
            deleteDir(other);
            deleteDir(opensApps);
            deleteDir(own.resolve("T2"));
        }
    }

    /** Whether {@code file} appears within {@code limit}, answered as soon as it does. */
    private static boolean appearsWithin(Path file, Duration limit) {
        return AwaitFixture.await().atMost(limit).untilOrTimeout(() -> Files.exists(file)).isSuccess();
    }

    /** Whether {@code file} appears at any point in {@code window}, answered at once if it does, else once it has passed. */
    private static boolean appearsDuring(Path file, Duration window) {
        try {
            AwaitFixture.await().during(window).atMost(window.plusSeconds(5))
                    .failFast(() -> Files.exists(file)).until(() -> !Files.exists(file));
            return false;
        } catch (TerminalFailureException _) {
            return true;
        }
    }

    private static void deleteDir(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException _) {}
            });
        } catch (IOException _) {}
    }
}
