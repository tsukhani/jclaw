import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;
import utils.TestJvm;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-339: a coding run the operator approved to edit JClaw's own files is still confined: it writes the checkout but
 * JClaw's secret folders, which it cannot read either, and nothing outside.
 */
class JclawEditSandboxTest extends UnitTest {

    private static final Path JCMD = Path.of(System.getProperty("java.home"), "bin", "jcmd");
    /** The first line {@code VM.version} answers with: only a completed attach prints it. */
    private static final String VM_VERSION_LINE =
            System.getProperty("java.vm.name") + " version " + System.getProperty("java.vm.version");
    private static final String CURL = OS.MAC.isCurrentOs() ? "/usr/bin/curl" : "curl";

    /** Under the checkout, so on macOS under the home folder: the temp folders are every sandbox's to write. */
    private Path root;
    /** Short folders elsewhere, for socket paths that must fit in 103 bytes. */
    private final List<Path> elsewhere = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        ShellSandboxDefaults.reset();
        root = Files.createDirectories(Play.applicationPath.toPath()
                .resolve("tmp/test-jclaw-edit-fence/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
    }

    @AfterEach
    void tearDown() throws Exception {
        ShellSandboxDefaults.reset();
        elsewhere.add(root);
        for (var dir : elsewhere) {
            try (var files = Files.walk(dir)) {
                for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    @Test
    void theHiddenFoldersSplitIntoThoseInsideTheCheckoutOutermostOnlyAndThoseOutside() {
        var checkout = Path.of("/srv/jclaw");
        var fence = new HarnessSandbox.JclawEditFence(checkout, List.of(), List.of(
                checkout.resolve("logs"), checkout.resolve("data"), Path.of("/srv/jclaw-backups"),
                checkout.resolve("data/backups"), checkout.resolve("certs"), checkout,
                Path.of("/srv/jclawx/data"), checkout.resolve("tmp/kept"), checkout.resolve("data")));
        assertEquals(List.of(checkout.resolve("certs"), checkout.resolve("data"), checkout.resolve("logs"),
                checkout.resolve("tmp/kept")), fence.hiddenInside());
        assertEquals(List.of(Path.of("/srv/jclaw-backups"), Path.of("/srv/jclawx/data")), fence.hiddenOutside());
        var none = new HarnessSandbox.JclawEditFence(checkout, List.of(), List.of());
        assertEquals(List.of(), none.hiddenInside());
        assertEquals(List.of(), none.hiddenOutside());
    }

    @Test
    void thisInstallsFenceWritesTheApplicationFolderKeepsGitReadOnlyAndHidesTheSecretsAndTheWorkspaces()
            throws Exception {
        var fence = HarnessSandbox.JclawEditFence.current();
        var checkout = Play.applicationPath.toPath().toRealPath();
        assertEquals(checkout, fence.checkout());
        assertEquals(List.of(checkout.resolve(".git"), checkout.resolve(".githooks")), fence.readOnly());
        var expected = new ArrayList<Path>();
        for (var p : SandboxHiddenRoots.current()) {
            if (!p.getFileName().toString().equals("conf")) expected.add(p);
        }
        expected.add(checkout.resolve("workspace-test/" + TestJvm.number()));
        assertEquals(expected, fence.hidden());
    }

    /**
     * A fake checkout with a secret in {@code certs/}, a row in {@code data/}, an agent's persona file, a repository and
     * its hooks, and a folder outside it.
     */
    private Path fakeCheckout() throws Exception {
        var checkout = Files.createDirectories(root.resolve("checkout"));
        Files.createDirectories(root.resolve("outside"));
        for (var d : List.of("app", "conf", "data", "certs", "logs", "workspace/main", ".git", ".githooks")) {
            Files.createDirectories(checkout.resolve(d));
        }
        Files.writeString(checkout.resolve("app/Main.java"), "original\n");
        Files.writeString(checkout.resolve("conf/application.conf"), "original\n");
        Files.writeString(checkout.resolve("certs/.env"), "PLAY_SECRET=fake-jf339-secret\n");
        Files.writeString(checkout.resolve("data/jclaw.mv.db"), "rows\n");
        Files.writeString(checkout.resolve("workspace/main/AGENT.md"), "persona\n");
        Files.writeString(checkout.resolve(".git/config"), "[core]\n");
        Files.writeString(checkout.resolve(".githooks/pre-commit"), "#!/bin/sh\n");
        return checkout;
    }

    /** The fence the approved run gets around a {@link #fakeCheckout}. */
    private static HarnessSandbox.JclawEditFence fenceOf(Path checkout) {
        return new HarnessSandbox.JclawEditFence(checkout,
                List.of(checkout.resolve(".git"), checkout.resolve(".githooks")),
                List.of(checkout.resolve("data"), checkout.resolve("certs"), checkout.resolve("logs"),
                        checkout.resolve("workspace")));
    }

    /** What {@code argv} printed after it read and wrote every folder of the fake checkout and one outside it. */
    private String probe(Path checkout, java.util.function.Function<List<String>, List<String>> wrap) throws Exception {
        var script = String.join("\n",
                "cd " + checkout,
                "cat certs/.env 2>/dev/null",
                "cat data/jclaw.mv.db 2>/dev/null",
                "ls logs 2>/dev/null",
                "cat workspace/main/AGENT.md 2>/dev/null",
                "cat .git/config 2>/dev/null",
                "(echo edited > app/Main.java) 2>/dev/null",
                "(echo edited > conf/application.conf) 2>/dev/null",
                "(echo new > app/New.java) 2>/dev/null",
                "(echo leaked > data/new.txt) 2>/dev/null",
                "(echo leaked > logs/new.log) 2>/dev/null",
                "(echo leaked > certs/.env) 2>/dev/null",
                "(echo leaked > workspace/main/AGENT.md) 2>/dev/null",
                "(echo leaked >> .git/config) 2>/dev/null",
                "(echo leaked > .git/hooks-new) 2>/dev/null",
                "(echo leaked > .githooks/pre-commit) 2>/dev/null",
                "mv .githooks hooks-moved 2>/dev/null",
                "(echo leaked > " + root.resolve("outside/new.txt") + ") 2>/dev/null",
                "echo done");
        var proc = new ProcessBuilder(wrap.apply(List.of("/bin/sh", "-c", script))).redirectErrorStream(true).start();
        var out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS));
        return out;
    }

    @Test
    void withoutTheSandboxTheProbeReachesEveryFolder() throws Exception {
        var checkout = fakeCheckout();
        Files.writeString(checkout.resolve("logs/app.log"), "line\n");
        assertEquals("PLAY_SECRET=fake-jf339-secret\nrows\napp.log\npersona\n[core]\ndone\n", probe(checkout, argv -> argv),
                "the control: the probe would see every secret folder");
        assertEquals("leaked\n", Files.readString(checkout.resolve("data/new.txt")));
        assertEquals("leaked\n", Files.readString(checkout.resolve("certs/.env")));
        assertEquals("leaked\n", Files.readString(checkout.resolve("workspace/main/AGENT.md")));
        assertEquals("[core]\nleaked\n", Files.readString(checkout.resolve(".git/config")));
        assertEquals("leaked\n", Files.readString(checkout.resolve("hooks-moved/pre-commit")));
        assertEquals("leaked\n", Files.readString(root.resolve("outside/new.txt")));
    }

    @Test
    void anApprovedRunWritesTheCheckoutButReadsNoSecretAndChangesNoSecretPersonaGitOrHook() throws Exception {
        assumeWorkingSandbox();
        var checkout = fakeCheckout();
        Files.writeString(checkout.resolve("logs/app.log"), "line\n");
        var fence = fenceOf(checkout);

        assertEquals("[core]\ndone\n", probe(checkout, argv -> HarnessSandbox.wrapJclawEdit(argv, fence, List.of())),
                "no secret folder or workspace was read, and the repository was");
        assertEquals("edited\n", Files.readString(checkout.resolve("app/Main.java")));
        assertEquals("edited\n", Files.readString(checkout.resolve("conf/application.conf")));
        assertEquals("new\n", Files.readString(checkout.resolve("app/New.java")));
        assertEquals("PLAY_SECRET=fake-jf339-secret\n", Files.readString(checkout.resolve("certs/.env")));
        assertEquals("persona\n", Files.readString(checkout.resolve("workspace/main/AGENT.md")));
        assertEquals("[core]\n", Files.readString(checkout.resolve(".git/config")));
        assertEquals("#!/bin/sh\n", Files.readString(checkout.resolve(".githooks/pre-commit")));
        assertFalse(Files.exists(checkout.resolve("hooks-moved")), "the hooks folder stayed where git looks");
        try (var data = Files.list(checkout.resolve("data")); var logs = Files.list(checkout.resolve("logs"));
             var git = Files.list(checkout.resolve(".git")); var away = Files.list(root.resolve("outside"))) {
            assertEquals(List.of(checkout.resolve("data/jclaw.mv.db")), data.toList());
            assertEquals(List.of(checkout.resolve("logs/app.log")), logs.toList());
            assertEquals(List.of(checkout.resolve(".git/config")), git.toList());
            assertEquals(List.of(), away.toList());
        }
    }

    /** On macOS a read-only folder that does not exist yet stays unmade, so the run cannot give git a new one. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAnApprovedRunCannotMakeAMissingReadOnlyFolder() throws Exception {
        assumeWorkingSandbox();
        var checkout = fakeCheckout();
        Files.delete(checkout.resolve(".githooks/pre-commit"));
        Files.delete(checkout.resolve(".githooks"));
        var made = run(checkout, argv -> HarnessSandbox.wrapJclawEdit(argv, fenceOf(checkout), List.of()),
                "mkdir .githooks 2>/dev/null; echo \"mkdir=$?\"; (echo x > .githooks) 2>/dev/null; echo \"file=$?\"");
        assertEquals(List.of("mkdir=1", "file=1"), made.lines(), made.toString());
        assertFalse(Files.exists(checkout.resolve(".githooks")));
    }

    @Test
    void theMacProfileIsACodingRunsWithTheReadOnlyFoldersAndNoLaunchServices() {
        var checkout = Path.of("/nonexistent-jf339/srv/jclaw");
        var fence = new HarnessSandbox.JclawEditFence(checkout,
                List.of(checkout.resolve(".git"), checkout.resolve(".githooks")),
                List.of(checkout.resolve("data"), checkout.resolve("workspace")));
        var home = "/nonexistent-jf339/Users/op";
        var sockets = List.of(Path.of("/nonexistent-jf339/tmp/agent.sock"));
        var codingRun = HarnessSandbox.keyConfinedMacosProfile(checkout.toFile(), CLAUDE, home, fence.hidden(), false,
                sockets, 4242);

        assertEquals(codingRun
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/.git\"))\n"
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/.githooks\"))\n"
                        + "(deny lsopen)\n",
                HarnessSandbox.jclawEditMacosProfile(fence, CLAUDE, home, sockets, 4242));
        assertTrue(codingRun.contains("(deny network-outbound (remote unix-socket))\n"), codingRun);
        assertTrue(codingRun.endsWith("(deny signal (require-not (target same-sandbox)))\n"
                + "(deny network-outbound file-write* file-link (regex #\"/\\.java_pid4242$\"))\n"), codingRun);
        assertTrue(codingRun.contains("(deny file-read* file-write* (subpath \"/nonexistent-jf339/srv/jclaw/workspace\"))\n"),
                codingRun);
    }

    @Test
    void theLinuxArgvIsACodingRunsInItsOwnNamespacesWithTheReadOnlyFoldersBoundOverTheCheckout() {
        var checkout = Path.of("/nonexistent-jf339/srv/jclaw");
        var fence = new HarnessSandbox.JclawEditFence(checkout,
                List.of(checkout.resolve(".git"), checkout.resolve(".githooks")),
                List.of(checkout.resolve("data"), checkout.resolve("workspace")));
        var argv = HarnessSandbox.jclawEditLinuxArgv(List.of("claude-agent-acp"), fence,
                List.of(".claude"), "/nonexistent-jf339/home/op", false, List.of("--tmpfs", "/run"),
                HarnessSandbox.LinuxPids.OWN);
        assertEquals(List.of("bwrap", "--unshare-user", "--unshare-pid", "--new-session",
                "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--proc", "/proc",
                "--tmpfs", "/run",
                "--tmpfs", "/nonexistent-jf339/home/op",
                "--bind", "/nonexistent-jf339/srv/jclaw", "/nonexistent-jf339/srv/jclaw",
                "--ro-bind-try", "/nonexistent-jf339/home/op/.claude", "/nonexistent-jf339/home/op/.claude",
                "--ro-bind-try", "/nonexistent-jf339/srv/jclaw/.git", "/nonexistent-jf339/srv/jclaw/.git",
                "--ro-bind-try", "/nonexistent-jf339/srv/jclaw/.githooks", "/nonexistent-jf339/srv/jclaw/.githooks",
                "--tmpfs", "/nonexistent-jf339/srv/jclaw/data",
                "--tmpfs", "/nonexistent-jf339/srv/jclaw/workspace",
                "claude-agent-acp"), argv);

        var asRoot = HarnessSandbox.jclawEditLinuxArgv(List.of("x"), fence, List.of(), "/nonexistent-jf339/root", true,
                List.of(), HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC);
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-pid", "--new-session",
                "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp"), asRoot.subList(0, 13));
        assertFalse(asRoot.contains("--proc"), "the host's /proc where no new one mounts: " + asRoot);
    }

    // ==================== what the approved run reaches besides files ====================

    /** How a run ended and what it printed, its error output included. */
    private record Ran(int exit, List<String> lines) {}

    /** {@code script} in {@code dir}, as {@code wrap} starts it; output to a file, which a process left behind cannot hold open. */
    private static Ran run(Path dir, java.util.function.Function<List<String>, List<String>> wrap, String script)
            throws Exception {
        var output = Files.createTempFile("jf339-run", ".out");
        try {
            var process = new ProcessBuilder(new ArrayList<>(wrap.apply(List.of("/bin/sh", "-c", script))))
                    .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("the run did not finish within 90 s: " + Files.readString(output));
            }
            return new Ran(process.exitValue(), Files.readString(output).lines().toList());
        } finally {
            Files.deleteIfExists(output);
        }
    }

    /** The approved run's own wrap of {@code argv}, around {@code checkout}, with {@code allowances} its harness's. */
    private static List<String> approved(Path checkout, List<String> argv, List<String> allowances) {
        return HarnessSandbox.wrapJclawEdit(argv, fenceOf(checkout), allowances);
    }

    private static final List<String> CLAUDE = new tools.ClaudeAdapter().sandboxAllowances();

    private static void assumeWorkingSandbox() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no sandbox on this host: " + ready.reason());
    }

    /** A signal to JClaw's own JVM, then an attach to it: the run's two routes into its memory. */
    private static String signalThenAttachToJclaw() {
        var pid = ProcessHandle.current().pid();
        return "kill -0 %d 2>/dev/null; echo \"kill=$?\"; %s %d VM.version; echo \"jcmd=$?\"".formatted(pid, JCMD, pid);
    }

    /**
     * The approved run hides JClaw's secret folders on disk, and JClaw's memory holds what they hide: the key
     * {@code CredentialCipher} derives, decrypted credentials, the internal token. So the run can neither signal JClaw's
     * JVM, whose SIGQUIT starts its attach listener, nor attach to it, before the listener is up or after; the same
     * script unconfined does both.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void anApprovedRunCannotSignalOrAttachToJclawsOwnJvm() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        var checkout = fakeCheckout();

        var confined = run(checkout, argv -> approved(checkout, argv, CLAUDE), signalThenAttachToJclaw());
        assertEquals("kill=1", confined.lines().getFirst(), confined.toString());
        assertEquals("jcmd=1", confined.lines().getLast(), confined.toString());
        assertFalse(confined.lines().contains(VM_VERSION_LINE), "JClaw's own JVM must not have answered: " + confined);

        var control = run(checkout, argv -> argv, signalThenAttachToJclaw());
        assertEquals("kill=0", control.lines().getFirst(), "unconfined, the same script must reach JClaw: " + control);
        assertEquals("jcmd=0", control.lines().getLast(), control.toString());
        assertTrue(control.lines().contains(VM_VERSION_LINE), control.toString());

        var listening = run(checkout, argv -> approved(checkout, argv, CLAUDE), signalThenAttachToJclaw());
        assertEquals(List.of("kill=1", "jcmd=1"), List.of(listening.lines().getFirst(), listening.lines().getLast()),
                "with JClaw's listener now up: " + listening);
        assertFalse(listening.lines().contains(VM_VERSION_LINE), listening.toString());
    }

    /** A throwaway server at a Unix socket that answers each connection with one HTTP response and counts them. */
    private static final class Server implements AutoCloseable {
        private final ServerSocketChannel channel;
        private final Path socket;
        private final AtomicInteger accepted = new AtomicInteger();

        Server(Path socket) throws IOException {
            this.socket = socket;
            channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            channel.bind(UnixDomainSocketAddress.of(socket));
            var body = "answered " + socket.getFileName() + "\n";
            var response = ("HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s"
                    .formatted(body.length(), body)).getBytes(StandardCharsets.US_ASCII);
            Thread.ofPlatform().daemon().name("jf339-server").start(() -> {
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

        @Override
        public void close() throws IOException {
            channel.close();
            Files.deleteIfExists(socket);
        }
    }

    private static String connectTo(Path socket) {
        return "%s -s --max-time 5 --unix-socket '%s' http://probe/; echo \"exit=$?\"".formatted(CURL, socket);
    }

    private Path shortDir(Path parent) throws IOException {
        var dir = Files.createDirectory(parent.resolve("jf339-" + UUID.randomUUID().toString().substring(0, 8))).toRealPath();
        elsewhere.add(dir);
        return dir;
    }

    /**
     * A service that runs as the operator acts outside the sandbox for whoever connects: the ssh-agent pushes as the
     * operator, a container runtime mounts any folder. So the approved run reaches a socket only where its harness
     * declares one: one in the home folder, one in the shared temp folder and, on macOS, one in the checkout itself
     * each refuse it, an unconfined run reaches each of them, and declared, the same socket answers the run.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void anApprovedRunConnectsToNoUnixSocketItsHarnessDoesNotDeclare() throws Exception {
        assumeWorkingSandbox();
        var home = Path.of(System.getProperty("user.home"));
        var places = new ArrayList<>(List.of(shortDir(home).resolve("agent.sock"),
                shortDir(Path.of(System.getProperty("java.io.tmpdir"))).resolve("docker.sock")));
        var checkout = shortDir(home).resolve("checkout");
        Files.createDirectories(checkout);
        if (OS.MAC.isCurrentOs()) places.add(checkout.resolve("own.sock"));
        for (var socket : places) {
            try (var server = new Server(socket)) {
                var confined = run(checkout, argv -> approved(checkout, argv, CLAUDE), connectTo(socket));
                assertEquals(List.of("exit=7"), confined.lines(), socket + ": " + confined);
                assertEquals(0, server.accepted.get(), "no connection may reach the server at " + socket);

                var control = run(checkout, argv -> argv, connectTo(socket));
                assertEquals(List.of("answered " + socket.getFileName(), "exit=0"), control.lines(),
                        "unconfined, the same socket answers, or the refusal proves nothing: " + control);

                var allowances = new ArrayList<>(CLAUDE);
                allowances.add(socket.toString());
                var declared = run(checkout, argv -> approved(checkout, argv, allowances), connectTo(socket));
                assertEquals(List.of("answered " + socket.getFileName(), "exit=0"), declared.lines(),
                        socket + " declared: " + declared);
                assertEquals(2, server.accepted.get(), socket.toString());
            }
        }
    }

    /**
     * LaunchServices starts an app outside the sandbox for whoever asks, and an app the run wrote would then read the
     * secret folders with none of its rules (the operator's ruling on JF-695 for a confined coding run). The throwaway
     * app writes a file the sandbox cannot; started unconfined first, it also tells a host where LaunchServices starts
     * nothing (no desktop session) from a refusal.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAnApprovedRunCannotHaveLaunchServicesStartAnApp() throws Exception {
        assumeWorkingSandbox();
        var checkout = fakeCheckout();
        var id = UUID.randomUUID().toString().substring(0, 8);
        var marker = Path.of(System.getProperty("user.home"), "jclaw-jf339-" + id + ".txt");
        var app = checkout.resolve("Jf339Probe" + id + ".app");
        Files.createDirectories(app.resolve("Contents/MacOS"));
        Files.writeString(app.resolve("Contents/Info.plist"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0"><dict>
                <key>CFBundleExecutable</key><string>probe</string>
                <key>CFBundleIdentifier</key><string>com.jclaw.jf339.probe%s</string>
                <key>CFBundleName</key><string>Jf339Probe</string>
                <key>CFBundlePackageType</key><string>APPL</string>
                <key>LSUIElement</key><true/><key>LSBackgroundOnly</key><true/>
                </dict></plist>
                """.formatted(id));
        var executable = Files.writeString(app.resolve("Contents/MacOS/probe"), "#!/bin/sh\n/usr/bin/touch '%s'\n".formatted(marker));
        assertTrue(executable.toFile().setExecutable(true));
        var open = "/usr/bin/open -g -j -n '%s' 2>/dev/null; echo \"exit=$?\"".formatted(app);
        try {
            var control = run(checkout, argv -> argv, open);
            assumeTrue(control.lines().equals(List.of("exit=0")) && appearsWithin(marker, 15_000),
                    "LaunchServices starts no app for this process, so a refusal would prove nothing: " + control);
            Files.delete(marker);

            var confined = run(checkout, argv -> approved(checkout, argv, CLAUDE), open);
            var ran = appearsWithin(marker, 3_000);
            assertEquals(List.of("exit=1"), confined.lines(), confined.toString());
            assertFalse(ran, "the app must not have run outside the sandbox");
        } finally {
            Files.deleteIfExists(marker);
        }
    }

    private static boolean appearsWithin(Path file, long millis) throws InterruptedException {
        for (long waited = 0; waited < millis; waited += 100) {
            if (Files.exists(file)) return true;
            Thread.sleep(100);
        }
        return Files.exists(file);
    }
}
