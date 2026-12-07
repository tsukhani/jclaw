import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.McpServerFence;
import models.Agent;
import models.McpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.Tx;
import tools.FileSystemTools;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-731: while the operator lets a stdio MCP server run without the fence, read files in JClaw's own folders or open
 * apps, what its start runs is read-only to the Main Agent's commands, to a stdio server the operator has not loosened
 * and to the file tool, on this host's real sandbox; and while it runs npm's or uv's runner, those processes get package
 * caches of their own. Before JF-731 each write below landed, and the server ran it at its next start.
 */
class LoosenedServerProgramLockTest extends TransactionalUnitTest {

    private static final String ORIGINAL = "#!/bin/sh\necho serving\n";
    private static final String GLOBAL_PATHS = "agent.main.shell.allowGlobalPaths";

    private final ShellExecTool shell = new ShellExecTool();
    private final FileSystemTools files = new FileSystemTools();
    private final List<Path> cleanup = new ArrayList<>();
    private Path root;
    private Path script;

    @BeforeEach
    void setUp() throws IOException {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        ConfigService.set("shell.allowlist", "echo,mv,ln,printenv");
        root = remember(SandboxHiddenRoots.canonical(Files.createTempDirectory("jf731-")));
        script = executable(root.resolve("srv/server.sh"));
    }

    @AfterEach
    void tearDown() throws IOException {
        try {
            // A loosened row left behind would lock its paths for every later class in this JVM.
            Tx.run(() -> {
                McpServer.delete("name like ?1", "jf731-%");
            });
            ConfigService.delete(GLOBAL_PATHS);
            for (var p : cleanup) deleteTree(p);
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    // ===== the Main Agent's commands =====

    @Test
    void whileTheOperatorLoosensAServerTheMainAgentsCommandCannotChangeItsScript() throws IOException {
        assumeWorkingSandbox();
        for (var kind : List.of(Loosening.RUN_UNFENCED, Loosening.LISTED_FILE, Loosening.MAY_OPEN_APPS)) {
            var row = seed(kind, script.toString(), List.of(), Map.of());

            var append = run("echo changed >> " + script);
            assertNotEquals(0, append.get("exitCode").getAsInt(), kind + ": " + append);
            assertEquals(ORIGINAL, Files.readString(script), kind + ": the command changed the server's script");

            var replacement = Files.writeString(root.resolve("replacement.sh"), "#!/bin/sh\necho planted\n");
            var replace = run("mv " + replacement + " " + script);
            assertNotEquals(0, replace.get("exitCode").getAsInt(), kind + ": " + replace);
            assertEquals(ORIGINAL, Files.readString(script), kind + ": the command moved another file over the script");

            var beside = run("echo notes >> " + root.resolve("srv/notes.txt"));
            assertEquals(0, beside.get("exitCode").getAsInt(), kind + ": the folder around the script stays writable: " + beside);
            assertEquals("notes\n", Files.readString(root.resolve("srv/notes.txt")));

            Tx.run(() -> {
                row.delete();
            });
            Files.delete(root.resolve("srv/notes.txt"));
            Files.deleteIfExists(replacement);
        }
        seed(Loosening.NONE, script.toString(), List.of(), Map.of());
        var unlocked = run("echo changed >> " + script);
        assertEquals(0, unlocked.get("exitCode").getAsInt(), "a server the operator has not loosened locks nothing: "
                + unlocked);
        assertEquals(ORIGINAL + "changed\n", Files.readString(script));
    }

    @Test
    void theMainAgentsCommandCannotCarryALockedScriptAwayByItsFolderOrALink() throws IOException {
        assumeWorkingSandbox();
        seed(Loosening.RUN_UNFENCED, script.toString(), List.of(), Map.of());
        var other = Files.createDirectories(root.resolve("other"));

        var renamed = run("mv " + root.resolve("srv") + " " + root.resolve("srv2"));
        assertNotEquals(0, renamed.get("exitCode").getAsInt(), renamed.toString());
        assertTrue(Files.isRegularFile(script), "the script's folder was moved away");

        var linked = run("ln " + script + " " + root.resolve("hard-link"));
        assertNotEquals(0, linked.get("exitCode").getAsInt(), linked.toString());
        assertFalse(Files.exists(root.resolve("hard-link"), LinkOption.NOFOLLOW_LINKS), "a hard link would write the script");

        var control = run("mv " + other + " " + root.resolve("other2"));
        assertEquals(0, control.get("exitCode").getAsInt(), "a folder holding no locked path still moves: " + control);
        assertTrue(Files.isDirectory(root.resolve("other2")));
    }

    /**
     * The server finds its command in a {@code PATH} folder behind one the command may write: a program left ahead of
     * it would start instead, so that name is refused there, and other names are not. On Linux bwrap mounts only over a
     * path that exists, so the refused name is an empty file, which no {@code PATH} search starts.
     */
    @Test
    void theMainAgentsCommandCannotLeaveAProgramAheadOfALoosenedServersCommand() throws IOException {
        assumeWorkingSandbox();
        var ahead = Files.createDirectories(root.resolve("ahead"));
        executable(root.resolve("tool/bin/jf731tool"));
        seed(Loosening.MAY_OPEN_APPS, "jf731tool", List.of(), Map.of("PATH", ahead + ":" + root.resolve("tool/bin")));

        var planted = run("echo planted > " + ahead.resolve("jf731tool"));
        assertNotEquals(0, planted.get("exitCode").getAsInt(), planted.toString());
        var refused = ahead.resolve("jf731tool");
        if (onLinux()) {
            assertEquals("", Files.readString(refused));
            assertFalse(Files.isExecutable(refused));
        } else {
            assertFalse(Files.exists(refused, LinkOption.NOFOLLOW_LINKS));
        }
        var other = run("echo mine > " + ahead.resolve("other"));
        assertEquals(0, other.get("exitCode").getAsInt(), other.toString());
        assertEquals("mine\n", Files.readString(ahead.resolve("other")));
    }

    /** npm's runner is loosened, so its cache is locked, and the Main Agent's commands get a cache of their own. */
    @Test
    void whileARunnersCacheIsLockedTheMainAgentsCommandsUseCachesOfTheirOwn() throws IOException {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        var own = ownCache();
        seed(Loosening.LISTED_FILE, script.toString(), List.of(), Map.of());
        assertEquals(hostValue("npm_config_cache"), printenv("npm_config_cache"), "a loosened script locks no cache");

        var npx = executable(root.resolve("node/bin/npx"));
        seed(Loosening.RUN_UNFENCED, npx.toString(), List.of("-y", "cowsay"), Map.of("npm_config_cache",
                root.resolve("npm-cache").toString(), "npm_config_userconfig", root.resolve("npmrc").toString()));
        assertEquals(own.resolve("npm").toString(), printenv("npm_config_cache"));
        assertEquals(own.resolve("uv").toString(), printenv("UV_CACHE_DIR"));
        assertEquals(own.toString(), printenv("XDG_CACHE_HOME"));
    }

    // ===== a stdio server the operator has not loosened =====

    @Test
    void aServerTheOperatorHasNotLoosenedCannotChangeWhatALoosenedServerStarts() throws Exception {
        assumeWorkingSandbox();
        seed(Loosening.RUN_UNFENCED, script.toString(), List.of(), Map.of());
        var plain = unsaved(Loosening.NONE);

        var out = started(McpServerFence.start(plain, List.of("/bin/sh", "-c", "(echo changed >> \"$0\") 2>/dev/null"
                + " && echo wrote || echo refused", script.toString()), Map.of()));

        assertEquals("refused", out);
        assertEquals(ORIGINAL, Files.readString(script));
    }

    /**
     * A loosened server's own start is the operator's to trust: its fence locks nothing, so its runner keeps the
     * operator's caches, while a server the operator has not loosened gets caches of its own and finds that one locked.
     */
    @Test
    void aLoosenedServersOwnStartKeepsItsRunnersCacheWritable() throws Exception {
        assumeWorkingSandbox();
        var cache = Files.createDirectories(root.resolve("uv-cache"));
        executable(root.resolve("uv/bin/uvx"));
        // Every path uv's runner uses kept in this test's tree, since on Linux a missing one is made empty.
        var listed = seed(Loosening.MAY_OPEN_APPS, "uvx", List.of("workspace-mcp"), Map.of("PATH",
                root.resolve("uv/bin").toString(), "UV_CACHE_DIR", cache.toString(), "XDG_DATA_HOME",
                root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString()));
        var write = List.of("/bin/sh", "-c", "(echo x > \"$0\") 2>/dev/null && echo wrote || echo refused",
                cache.resolve("entry").toString());

        assertEquals("refused", started(McpServerFence.start(unsaved(Loosening.NONE), write, Map.of())));
        assertEquals("wrote", started(McpServerFence.start(listed, write, Map.of("UV_CACHE_DIR", cache.toString()))));

        var printenv = List.of("/usr/bin/printenv", "UV_CACHE_DIR");
        assertEquals(ownCache().resolve("uv").toString(),
                started(McpServerFence.start(unsaved(Loosening.NONE), printenv, Map.of())));
        assertEquals(cache.toString(), started(McpServerFence.start(listed, printenv, Map.of("UV_CACHE_DIR",
                cache.toString()))), "the loosened server's own setting stands");
    }

    // ===== the file tool =====

    @Test
    void theFileToolCannotChangeWhatALoosenedServerStartsInOrOutsideTheWorkspace() throws IOException {
        ConfigService.set(GLOBAL_PATHS, "true");
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        var inside = executable(remember(workspace.resolve("jf731-" + UUID.randomUUID())).resolve("server.js"));
        var relative = workspace.relativize(inside).toString();
        seed(Loosening.LISTED_FILE, "/bin/sh", List.of(script.toString(), inside.toString()), Map.of());
        var main = main();

        for (var path : List.of(script.toString(), relative)) {
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, action("writeFile", path, "planted")), path);
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, action("appendFile", path, "planted")), path);
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, edit(path)), path);
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, patch("*** Begin Patch\n*** Delete File: "
                    + path + "\n*** End Patch\n")), path);
        }
        assertEquals(ORIGINAL, Files.readString(script));
        assertEquals(ORIGINAL, Files.readString(inside));
        assertEquals(ORIGINAL, files.execute(action("readFile", script.toString(), null), main), "reading stays open");

        var beside = root.resolve("srv/notes.txt").toString();
        assertTrue(files.execute(action("writeFile", beside, "notes"), main).startsWith("File written successfully"));
        assertEquals("notes", Files.readString(Path.of(beside)));
    }

    // ===== fixtures =====

    private enum Loosening { NONE, RUN_UNFENCED, LISTED_FILE, MAY_OPEN_APPS }

    private McpServer seed(Loosening kind, String command, List<String> args, Map<String, String> env) {
        var row = unsaved(kind);
        var cfg = new JsonObject();
        cfg.addProperty("command", command);
        var list = new JsonArray();
        args.forEach(list::add);
        cfg.add("args", list);
        var vars = new JsonObject();
        env.forEach(vars::addProperty);
        cfg.add("env", vars);
        row.configJson = cfg.toString();
        return Tx.run(() -> {
            row.save();
            return row;
        });
    }

    private static McpServer unsaved(Loosening kind) {
        var row = new McpServer();
        row.name = "jf731-" + UUID.randomUUID();
        row.enabled = false;
        row.transport = McpServer.Transport.STDIO;
        row.configJson = "{\"command\":\"true\"}";
        row.runUnfenced = kind == Loosening.RUN_UNFENCED;
        row.mayOpenApps = kind == Loosening.MAY_OPEN_APPS;
        row.fenceReadable = kind == Loosening.LISTED_FILE ? "/nonexistent/jf731-service-account.json" : null;
        return row;
    }

    /** {@code main}, unsaved: {@code Fixtures.deleteDatabase} removed its row, and it runs {@code exec} behind the fence. */
    private static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    private JsonObject run(String command) {
        var args = new JsonObject();
        args.addProperty("command", command);
        return JsonParser.parseString(shell.execute(args.toString(), main())).getAsJsonObject();
    }

    private String printenv(String name) {
        var out = run("printenv " + name);
        return out.get("output").getAsString().strip();
    }

    private static Path ownCache() {
        return AgentService.workspacePath(Agent.MAIN_AGENT_NAME).toAbsolutePath().normalize().resolve(".cache");
    }

    private static String hostValue(String name) {
        var value = SubprocessEnv.filteredHostEnv().get(name);
        return value == null ? "" : value;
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

    private String errorCode(Agent agent, String argsJson) {
        var structured = files.executeRich(argsJson, agent).structuredJson();
        if (structured == null) return "no error";
        var error = JsonParser.parseString(structured).getAsJsonObject().getAsJsonObject("error");
        return error == null ? "no error: " + structured : error.get("code").getAsString();
    }

    private static String action(String action, String path, String content) {
        var json = new JsonObject();
        json.addProperty("action", action);
        json.addProperty("path", path);
        if (content != null) json.addProperty("content", content);
        return json.toString();
    }

    private static String edit(String path) {
        var json = new JsonObject();
        json.addProperty("action", "editFile");
        json.addProperty("path", path);
        var edits = new JsonArray();
        var one = new JsonObject();
        one.addProperty("oldText", "serving");
        one.addProperty("newText", "planted");
        edits.add(one);
        json.add("edits", edits);
        return json.toString();
    }

    private static String patch(String body) {
        var json = new JsonObject();
        json.addProperty("action", "applyPatch");
        json.addProperty("patch", body);
        return json.toString();
    }

    private static Path executable(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, ORIGINAL);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return file;
    }

    private Path remember(Path path) {
        cleanup.add(path);
        return path;
    }

    private static boolean onLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    /** On Linux, a host whose bwrap cannot create namespaces (the build host's) runs none of the real-run tests. */
    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
