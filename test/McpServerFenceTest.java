import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import mcp.LoosenedServerPrograms;
import mcp.McpServerFence;
import models.McpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.KeptSkillFiles;
import services.SkillPromotionService;
import services.WorkspaceFiles;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-396: every stdio MCP server starts behind the Main Agent's fence. Only the operator lists the files in JClaw's
 * own folders a server may read, never the key file, lets a server run without the fence, or on macOS lets it open
 * apps (JF-718), and while any holds only the operator changes how that server starts. Where no sandbox starts, the
 * server does not start.
 */
class McpServerFenceTest extends UnitTest {

    private Path folder;
    private Path hidden;

    @BeforeEach
    void setUp() throws IOException {
        ShellSandboxDefaults.reset();
        folder = KeptSkillFiles.root().resolve("jf396-" + UUID.randomUUID());
        Files.createDirectories(folder);
        hidden = folder.resolve("service-account.json");
        Files.writeString(hidden, "{\"type\":\"fake-jf396\"}\n");
    }

    @AfterEach
    void tearDown() throws IOException {
        try {
            SkillPromotionService.deleteRecursive(folder);
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    private static McpServer server(String name, boolean unfenced, String... readable) {
        var row = new McpServer();
        row.name = name;
        row.transport = McpServer.Transport.STDIO;
        row.runUnfenced = unfenced;
        row.fenceReadable = readable.length == 0 ? null : String.join("\n", readable);
        return row;
    }

    /**
     * {@code row} holding {@code argv} and {@code env} as its settings, with the project files where it starts recorded
     * as the operator's save records them, without which a loosened server does not start on Linux (JF-797).
     */
    private static McpServer saved(McpServer row, List<String> argv, Map<String, String> env) {
        var cfg = new JsonObject();
        cfg.addProperty("command", argv.getFirst());
        var args = new JsonArray();
        argv.subList(1, argv.size()).forEach(args::add);
        cfg.add("args", args);
        var vars = new JsonObject();
        env.forEach(vars::addProperty);
        cfg.add("env", vars);
        row.configJson = cfg.toString();
        row.savedProjectFiles = LoosenedServerPrograms.recordFor(row);
        return row;
    }

    private static McpServer opensApps(String name) {
        var row = server(name, false);
        row.mayOpenApps = true;
        return row;
    }

    private static Path keyFile() {
        return Play.applicationPath.toPath().resolve("certs/.env");
    }

    // ===== what a read list may hold =====

    @Test
    void aFileTheFenceHidesCanBeListed() {
        assertNull(McpServerFence.readableRejection(hidden.toString()));
    }

    @Test
    void aRelativePathIsRefused() {
        assertEquals("'tmp/key.json' is not an absolute path: give the file's full path.",
                McpServerFence.readableRejection("tmp/key.json"));
    }

    @Test
    void aFileOutsideJclawsOwnFoldersIsRefusedAsNeedless() throws IOException {
        var outside = Files.createTempFile("jf396-outside-", ".json");
        try {
            assertEquals(("'%s' is not in one of JClaw's own folders (data/, certs/, logs/ or the kept skill files), which"
                    + " every stdio server can already read: leave it off the list.").formatted(outside),
                    McpServerFence.readableRejection(outside.toString()));
        } finally {
            Files.delete(outside);
        }
    }

    @Test
    void theKeyFileIsRefusedWhoeverListsIt() {
        assertEquals("'%s' holds the key every stored credential is encrypted under, so no MCP server may read it."
                .formatted(keyFile()), McpServerFence.readableRejection(keyFile().toString()));
    }

    @Test
    void aFolderIsRefusedForTheFilesInIt() {
        assertEquals("'%s' is not a file: list each file the server reads.".formatted(folder),
                McpServerFence.readableRejection(folder.toString()));
    }

    @Test
    void aListIsStoredStrippedAndEachPathOnce() {
        assertEquals(List.of("/a/key.json", "/b/key.json"),
                McpServerFence.normalize(List.of(" /a/key.json ", "", "/a/key.json", "/b/key.json", "  ")));
    }

    // ===== who may change it =====

    @Test
    void onlyTheOperatorChangesAServersFenceSettings() {
        var refused = "runUnfenced, fenceReadable and mayOpenApps are operator-only: they loosen the fence every stdio"
                + " server starts behind, the same fence the Main Agent's own commands run behind.";
        var plain = server("plain", false);
        assertEquals(refused, McpServerFence.changeRefusal(true, plain, new McpServerFence.Change(true, null, null)), "the Main Agent switching it off");
        assertEquals(refused, McpServerFence.changeRefusal(true, plain, new McpServerFence.Change(null, List.of(hidden.toString()), null)));
        assertEquals(refused, McpServerFence.changeRefusal(true, plain, new McpServerFence.Change(null, null, true)), "the Main Agent letting it open apps");
        var loosened = server("loosened", true, hidden.toString());
        assertEquals(refused, McpServerFence.changeRefusal(true, loosened, new McpServerFence.Change(false, null, null)), "tightening is the operator's too");
        assertEquals(refused, McpServerFence.changeRefusal(true, loosened, new McpServerFence.Change(null, List.of(), null)));
        var opens = opensApps("peekaboo");
        assertEquals(refused, McpServerFence.changeRefusal(true, opens, new McpServerFence.Change(null, null, false)), "taking it away is the operator's too");

        assertNull(McpServerFence.changeRefusal(true, loosened, new McpServerFence.Change(true, List.of(hidden.toString()), false)), "an unchanged echo");
        assertNull(McpServerFence.changeRefusal(true, opens, new McpServerFence.Change(false, List.of(), true)), "an unchanged echo of an app opener");
        assertNull(McpServerFence.changeRefusal(true, plain, new McpServerFence.Change(null, null, null)), "a body without any of the fields");
        assertNull(McpServerFence.changeRefusal(false, plain, new McpServerFence.Change(true, List.of(hidden.toString()), true)), "the operator");
        assertNull(McpServerFence.changeRefusal(false, opens, new McpServerFence.Change(null, null, false)), "the operator taking it away");
    }

    @Test
    void onlyTheOperatorChangesHowALoosenedServerStarts() {
        assertEquals("MCP server 'chrome-devtools' runs without the fence, so only the operator may change its transport,"
                + " command, arguments or environment: any of them could run code that reads what the fence keeps from"
                + " the Main Agent.", McpServerFence.startChangeRefusal(true, server("chrome-devtools", true)));
        assertEquals("MCP server 'workspace' may read files in JClaw's own folders, so only the operator may change its"
                + " transport, command, arguments or environment: any of them could run code that reads what the fence"
                + " keeps from the Main Agent.",
                McpServerFence.startChangeRefusal(true, server("workspace", false, hidden.toString())));
        assertEquals("MCP server 'peekaboo' may open apps, so only the operator may change its transport, command,"
                + " arguments or environment: any of them could run code that opens a program outside the fence.",
                McpServerFence.startChangeRefusal(true, opensApps("peekaboo")), "the Main Agent's change");
        assertNull(McpServerFence.startChangeRefusal(true, server("plain", false)), "a fenced server with no list");
        assertNull(McpServerFence.startChangeRefusal(false, server("workspace", true, hidden.toString())), "the operator");
        assertNull(McpServerFence.startChangeRefusal(false, opensApps("peekaboo")), "the operator, for an app opener");
    }

    // ===== how it starts =====

    @Test
    void theFenceOpensOnlyListedFilesStillInsideItAndNeverTheKeyFile() throws IOException {
        var outside = Files.createTempFile("jf396-outside-", ".json");
        try {
            var row = server("listed", false, hidden.toString(), keyFile().toString(), outside.toString());
            assertEquals(List.of(SandboxHiddenRoots.canonical(hidden)), McpServerFence.readableFor(row),
                    "a key file or outside path stored some other way is dropped at every start");
        } finally {
            Files.delete(outside);
        }
    }

    @Test
    void aServerTheOperatorRunsUnfencedStartsAsItIs() {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.unavailable("no sandbox (test)"));
        var argv = List.of("npx", "-y", "chrome-devtools-mcp");
        var env = Map.of("LD_LIBRARY_PATH", "/opt/chrome/lib", "DEBUG", "1");
        assertEquals(new HarnessSandbox.FencedStart(argv, env),
                McpServerFence.start(saved(server("chrome-devtools", true), argv, env), argv, env));
    }

    @Test
    void whereNoSandboxStartsAFencedServerDoesNotStart() {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.unavailable("no sandbox (test)"));
        var thrown = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> McpServerFence.start(server("peekaboo", false), List.of("npx", "-y", "@steipete/peekaboo"), Map.of()));
        assertEquals("The fence every STDIO server starts behind cannot start here: no sandbox (test). JClaw starts this"
                + " server only behind it, unless the operator switches Run without the fence on for it.", thrown.getMessage());
    }

    private static HarnessSandbox.MainFence sampleFence() {
        return new HarnessSandbox.MainFence(
                List.of(Path.of("/srv/jclaw"), Path.of("/opt/play1"), Path.of("/home/op/.gradle")),
                Path.of("/srv/jclaw/workspace"),
                List.of(Path.of("/srv/jclaw/data"), Path.of("/srv/jclaw/certs"), Path.of("/srv/jclaw/logs")),
                List.of(Path.of("/srv/jclaw/data/backups")), 4242L);
    }

    @Test
    void theMacProfileOpensAListedFileForReadingAfterItsFolderIsHidden() {
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* file-mount (subpath "/srv/jclaw"))
                (deny file-write* file-mount (subpath "/opt/play1"))
                (deny file-write* file-mount (subpath "/home/op/.gradle"))
                (allow file-write* file-mount (subpath "/srv/jclaw/workspace"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/data"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/certs"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/logs"))
                (allow file-read* (subpath "/srv/jclaw/data/backups"))
                (allow file-read* (subpath "/srv/jclaw/certs/google.json"))
                (deny file-clone (literal "/srv") (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/home"))
                (deny file-write-create file-write-unlink file-mount (literal "/home/op"))
                (deny file-write-create file-write-unlink file-mount (literal "/opt"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw/workspace"))
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/tmux-[0-9]+(/|$)") (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny file-read* file-write* file-link network-outbound (require-all (regex #"/jclaw-fence-[^/]+(/|$)") (require-any (require-not (subpath "/private/var/t/jclaw-fence-4242-0123abcd")) (regex #"/jclaw-fence-[^/]+/(.+/)?jclaw-fence-[^/]+(/|$)"))))
                (deny lsopen)
                (deny appleevent-send)
                (allow process-exec (literal "/bin/ps") (with no-sandbox))
                (allow process-exec (literal "/usr/bin/top") (with no-sandbox))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid4242$"))
                """, HarnessSandbox.mainFenceMacosProfile(sampleFence().withReadable(List.of(Path.of("/srv/jclaw/certs/google.json"))),
                Path.of("/private/var/t/jclaw-fence-4242-0123abcd")));
    }

    /**
     * JF-718: a server the operator lets open apps gets the same profile but for {@code (deny lsopen)}: the hidden
     * folders, the tmux and screen folders, Apple Events and JClaw's attach socket stay refused.
     */
    @Test
    void theMacProfileOfAServerTheOperatorLetsOpenAppsLeavesOutOnlyTheLaunchServicesRule() {
        assertEquals("""
                (version 1)
                (allow default)
                (deny file-write* file-mount (subpath "/srv/jclaw"))
                (deny file-write* file-mount (subpath "/opt/play1"))
                (deny file-write* file-mount (subpath "/home/op/.gradle"))
                (allow file-write* file-mount (subpath "/srv/jclaw/workspace"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/data"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/certs"))
                (deny file-read* file-write* file-mount (subpath "/srv/jclaw/logs"))
                (allow file-read* (subpath "/srv/jclaw/data/backups"))
                (allow file-read* (subpath "/srv/jclaw/certs/google.json"))
                (deny file-clone (literal "/srv") (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/home"))
                (deny file-write-create file-write-unlink file-mount (literal "/home/op"))
                (deny file-write-create file-write-unlink file-mount (literal "/opt"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw/workspace"))
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/tmux-[0-9]+(/|$)") (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny file-read* file-write* file-link network-outbound (require-all (regex #"/jclaw-fence-[^/]+(/|$)") (require-any (require-not (subpath "/private/var/t/jclaw-fence-4242-89abcdef")) (regex #"/jclaw-fence-[^/]+/(.+/)?jclaw-fence-[^/]+(/|$)"))))
                (deny appleevent-send)
                (allow process-exec (literal "/bin/ps") (with no-sandbox))
                (allow process-exec (literal "/usr/bin/top") (with no-sandbox))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid4242$"))
                """, HarnessSandbox.mainFenceMacosProfile(
                sampleFence().withLaunchServices().withReadable(List.of(Path.of("/srv/jclaw/certs/google.json"))),
                Path.of("/private/var/t/jclaw-fence-4242-89abcdef")));
    }

    @Test
    void theLinuxArgvBindsAListedFileBackOverItsFoldersTmpfs() {
        var argv = HarnessSandbox.mainFenceLinuxArgv(List.of("uvx", "workspace-mcp"),
                sampleFence().withReadable(List.of(Path.of("/srv/jclaw/certs/google.json"))), Path.of("/tmp/.java_pid4242"), false, List.of(), List.of(),
                List.of());
        var tmpfs = argv.indexOf("/srv/jclaw/certs");
        var bound = argv.lastIndexOf("/srv/jclaw/certs/google.json");
        assertEquals("--tmpfs", argv.get(tmpfs - 1));
        assertEquals(List.of("--ro-bind", "/srv/jclaw/certs/google.json", "/srv/jclaw/certs/google.json",
                        "--ro-bind", "/dev/null", "/tmp/.java_pid4242", "uvx", "workspace-mcp"),
                argv.subList(bound - 2, argv.size()), "bound read-only, after the tmpfs that hides its folder: " + argv);
    }

    /** On this host, a real fenced server: a hidden file is refused unless listed, and the key file even when listed. */
    @Test
    void aFencedServerReadsAHiddenFileOnlyWhenListedAndNeverTheKeyFile() throws Exception {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
        assertEquals("refused", reads(hidden, List.of()));
        assertEquals("read", reads(hidden, McpServerFence.readableFor(server("listed", false, hidden.toString()))));
        assertEquals("read", reads(hidden, List.of(), "control, with no fence at all", false, false));
        assertEquals("refused", reads(keyFile(), McpServerFence.readableFor(server("keyed", false, keyFile().toString()))));
        assertEquals("refused", reads(hidden, List.of(), "a server the operator lets open apps", true, true));
    }

    /**
     * JF-686: a server's configured {@code LD_PRELOAD}, which the Main Agent may set, loads only inside the fence: the
     * library creates a file in a folder the fence hides, which appears only for a server run unfenced, and the server
     * still gets the variable.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFencedServersPreloadedLibraryLoadsOnlyInsideTheFence() throws Exception {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
        var dir = Files.createTempDirectory("jf686-mcp-");
        var marker = folder.resolve("preloaded");
        try {
            var library = MarkingLibrary.build(dir, marker);
            var env = Map.of("LD_PRELOAD", library.toString());
            var command = List.of("/bin/sh", "-c", "printenv LD_PRELOAD");

            assertEquals(library.toString(), started(McpServerFence.start(server("preload", false), command, env)));
            assertFalse(Files.exists(marker), "the library ran outside the fence");
            assertEquals(library.toString(),
                    started(McpServerFence.start(saved(server("preload", true), command, env), command, env)));
            assertTrue(Files.exists(marker), "unfenced the library marks, or its absence proves nothing");
        } finally {
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /** What {@code start} prints, started as {@code McpStdioTransport} starts a server. */
    private static String started(HarnessSandbox.FencedStart start) throws Exception {
        var builder = new ProcessBuilder(new ArrayList<>(start.argv())).redirectErrorStream(true);
        SubprocessEnv.apply(builder, start.environment());
        var process = builder.start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, process.waitFor(), out);
        return out;
    }

    /** Whether {@code file} reads under the fence with {@code readable} opened; its content is never printed. */
    private static String reads(Path file, List<Path> readable) throws Exception {
        return reads(file, readable, "fenced", true, false);
    }

    private static String reads(Path file, List<Path> readable, String label, boolean fenced, boolean opensApps)
            throws Exception {
        var command = List.of("/bin/sh", "-c", "cat \"$0\" > /dev/null 2>&1 && echo read || echo refused", file.toString());
        var start = fenced ? HarnessSandbox.wrapMcpServer(command, WorkspaceFiles.workspaceRoot().toFile(), readable, opensApps,
                SubprocessEnv.filteredHostEnv()) : new HarnessSandbox.FencedStart(command, SubprocessEnv.filteredHostEnv());
        var builder = new ProcessBuilder(new ArrayList<>(start.argv())).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().putAll(start.environment());
        var process = builder.start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, process.waitFor(), label + ": " + out);
        return out;
    }
}
