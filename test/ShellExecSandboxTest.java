import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.security.auth.module.UnixSystem;
import mcp.McpServerFence;
import models.Agent;
import models.McpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.OwnAttachListener;
import services.WorkspaceFiles;
import services.database.DatabaseService;
import services.secrets.SecretProxy;
import tools.HarnessSandbox;
import tools.MainFenceSignalFilter;
import tools.ShellExecTool;
import tools.ShellExecTool.Confinement;
import utils.SubprocessEnv;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JCLAW-1153 and JF-165: {@code exec}'s OS sandbox. {@code main} and its copies follow the
 * {@code shell.sandbox} tri-state, whose shipped default leaves the launch unwrapped; every other
 * agent is always confined, refused where no sandbox can start, and on macOS cannot read the home
 * folder outside its workspace. {@code echo hi; …} still runs both statements, but the second one can
 * no longer land outside the workspace.
 */
class ShellExecSandboxTest extends TransactionalUnitTest {

    private static final String AGENT = "shell-sandbox-agent";
    private static final String NETWORK_KEY = HarnessSandbox.SHELL_NETWORK_KEY;

    private ShellExecTool tool;
    private Agent agent;

    @BeforeEach
    void setup() {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        cleanupTestAgent();
        tool = new ShellExecTool();
        agent = AgentService.create(AGENT, "openrouter", "gpt-4.1");
        ConfigService.set("shell.allowlist", "echo,cat,ls");
    }

    @AfterEach
    void teardown() {
        ConfigService.set(NETWORK_KEY, "");
        ShellSandboxDefaults.reset();
    }

    @AfterAll
    static void cleanupTestAgent() {
        deleteDir(AgentService.workspacePath(AGENT));
        deleteDir(HarnessSandbox.customAgentTempDir(AgentService.workspacePath(AGENT).toFile()));
    }

    /**
     * {@code main}, unsaved: it is provisioned by code and {@code Fixtures.deleteDatabase} has removed its row.
     * The id matches no row, so the allowlist is the global one.
     */
    private static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    private static Agent unsaved(String name, Agent parent) {
        var agent = new Agent();
        agent.name = name;
        agent.parentAgent = parent;
        return agent;
    }

    private JsonObject run(Agent who, String command) {
        return run(who, command, Map.of());
    }

    private JsonObject run(Agent who, String command, Map<String, String> env) {
        var args = new JsonObject();
        args.addProperty("command", command);
        if (!env.isEmpty()) {
            var vars = new JsonObject();
            env.forEach(vars::addProperty);
            args.add("env", vars);
        }
        return JsonParser.parseString(tool.execute(args.toString(), who)).getAsJsonObject();
    }

    private static Path outsideProbe() {
        return Path.of(System.getProperty("user.home"), "jclaw-jf165-" + UUID.randomUUID() + ".txt");
    }

    /** On Linux, a host whose bwrap cannot create namespaces runs none of the real-run tests. */
    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    /** The shell key is a tri-state of its own — confining a coding harness is a
     *  separate decision from confining every shell command, so neither key may
     *  move the other's scope. */
    @Test
    void shellSandboxIsATriStateIndependentOfTheHarnessKey() {
        assertEquals(HarnessSandbox.Scope.OFF, HarnessSandbox.scope(HarnessSandbox.SHELL_SANDBOX_KEY),
                "an unset key is the shipped false default");

        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertEquals(HarnessSandbox.Scope.ALL, HarnessSandbox.scope(HarnessSandbox.SHELL_SANDBOX_KEY));
        assertEquals(HarnessSandbox.Scope.OFF, HarnessSandbox.scope(),
                "shell.sandbox must not confine acp runs");

        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "untrusted");
        assertEquals(HarnessSandbox.Scope.UNTRUSTED, HarnessSandbox.scope(HarnessSandbox.SHELL_SANDBOX_KEY));

        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        try {
            assertEquals(HarnessSandbox.Scope.UNTRUSTED,
                    HarnessSandbox.scope(HarnessSandbox.SHELL_SANDBOX_KEY),
                    "subagent.acp.sandbox must not confine shell runs");
        } finally {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        }
    }

    /** The shipped default is off: exec runs unwrapped, exactly as before JCLAW-1153. */
    @Test
    void offByDefaultRunsUnwrapped() {
        assertEquals(List.of("/bin/sh", "-c", "echo hi"),
                HarnessSandbox.wrap(List.of("/bin/sh", "-c", "echo hi"),
                        AgentService.workspacePath(AGENT).toFile(), List.of(),
                        HarnessSandbox.SHELL_SANDBOX_KEY, true),
                "an unset shell.sandbox must be a passthrough");

        var result = run(main(), "echo hi");
        assertEquals("hi", result.get("output").getAsString(), result.toString());
        assertEquals(0, result.get("exitCode").getAsInt(), result.toString());
    }

    /** Fail closed: with the flag on and no resolvable write root the launch throws
     *  rather than falling back to an unconfined process. This is the cross-platform
     *  half of the mechanism check — the macOS run below is the other half. */
    @Test
    void enabledButNoWriteRootFailsClosed() {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var e = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(List.of("/bin/sh", "-c", "echo hi"), null, List.of(),
                        HarnessSandbox.SHELL_SANDBOX_KEY, true));
        assertTrue(e.getMessage().contains("session working directory"), e.getMessage());
    }

    /** {@code untrusted} confines only untrusted-origin runs: a trusted origin passes
     *  through even with the mode on, an untrusted one takes the confine path (proven
     *  cross-platform by the fail-closed guard the null write root trips). */
    @Test
    void untrustedModeConfinesOnlyUntrustedOrigin() {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "untrusted");
        var argv = List.of("/bin/sh", "-c", "echo hi");
        assertEquals(argv, HarnessSandbox.wrap(argv, AgentService.workspacePath(AGENT).toFile(),
                List.of(), HarnessSandbox.SHELL_SANDBOX_KEY, true));
        assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.wrap(argv, null, List.of(),
                        HarnessSandbox.SHELL_SANDBOX_KEY, false));
    }

    /**
     * The acceptance criterion, run for real: {@code echo hi; echo … > <outside>} passes
     * the allowlist on its first token and still executes both statements, but with the
     * sandbox on the second one cannot land. "Outside" must be a genuinely-denied path —
     * NOT the temp tree, which the profile grants for TMPDIR — so target the home root.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void sandboxDeniesTheWriteTheAllowlistCannot() throws IOException {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var outside = Path.of(System.getProperty("user.home"), "jclaw-shell-sbx-escape-probe.txt");
        Files.deleteIfExists(outside);
        try {
            var result = tool.execute("""
                    {"command": "echo hi; echo escaped > %s; echo done"}
                    """.formatted(outside), agent);

            assertTrue(result.contains("hi"), "the allowed first statement still runs; got: " + result);
            assertTrue(result.contains("done"), "shell composition still runs; got: " + result);
            assertFalse(Files.exists(outside),
                    "the write outside the workspace must be denied by the sandbox");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    /** The confinement is a boundary, not a blanket denial: the workspace stays writable,
     *  so ordinary agent work (build output, scratch files) is unaffected by turning it on. */
    @Test
    @EnabledOnOs(OS.MAC)
    void sandboxStillAllowsWritesInsideTheWorkspace() {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var result = tool.execute("""
                {"command": "echo inside > kept.txt; cat kept.txt"}
                """, agent);
        assertTrue(result.contains("inside"), "workspace write must survive the sandbox; got: " + result);
        assertTrue(Files.exists(AgentService.workspacePath(AGENT).resolve("kept.txt")),
                "the file must exist on disk, not just echo back; got: " + result);
    }

    /** uv, npm and pip keep caches under the home folder, which a confined run cannot write; its caches go to its workspace. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aConfinedRunKeepsToolCachesInItsWorkspace() {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var cache = AgentService.workspacePath(AGENT).toAbsolutePath().normalize().resolve(".cache");
        var result = JsonParser.parseString(tool.execute("""
                {"command": "echo \\"$XDG_CACHE_HOME|$UV_CACHE_DIR|$npm_config_cache|$PIP_CACHE_DIR\\"; mkdir -p \\"$UV_CACHE_DIR\\" && echo cached > \\"$UV_CACHE_DIR/probe\\""}
                """, agent)).getAsJsonObject();

        assertEquals("%s|%s|%s|%s".formatted(cache, cache.resolve("uv"), cache.resolve("npm"), cache.resolve("pip")),
                result.get("output").getAsString(), result.toString());
        assertTrue(Files.exists(cache.resolve("uv").resolve("probe")),
                "a write to the uv cache must land in the workspace; got: " + result);

        // main's key-confined run redirects its caches to its own workspace the same way.
        var mainCache = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).toAbsolutePath().normalize().resolve(".cache");
        var mainResult = JsonParser.parseString(tool.execute("""
                {"command": "echo \\"$XDG_CACHE_HOME|$UV_CACHE_DIR|$npm_config_cache|$PIP_CACHE_DIR\\""}
                """, main())).getAsJsonObject();
        assertEquals("%s|%s|%s|%s".formatted(mainCache, mainCache.resolve("uv"), mainCache.resolve("npm"),
                mainCache.resolve("pip")), mainResult.get("output").getAsString(), mainResult.toString());
    }

    /** A hidden home makes git's read of ~/.gitconfig fail fatally on macOS, so a custom agent has no global git config; main keeps its own. */
    @Test
    void aCustomAgentHasNoGlobalGitConfigAndMainKeepsItsOwn() {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        var command = """
                {"command": "echo \\"$GIT_CONFIG_GLOBAL|$XDG_CONFIG_HOME\\""}
                """;
        var config = AgentService.workspacePath(AGENT).toAbsolutePath().normalize().resolve(".config");
        var custom = JsonParser.parseString(tool.execute(command, agent)).getAsJsonObject();
        assertEquals("/dev/null|" + config, custom.get("output").getAsString(), custom.toString());

        var host = System.getenv();
        var mainResult = JsonParser.parseString(tool.execute(command, main())).getAsJsonObject();
        assertEquals(host.getOrDefault("GIT_CONFIG_GLOBAL", "") + "|" + host.getOrDefault("XDG_CONFIG_HOME", ""),
                mainResult.get("output").getAsString(), mainResult.toString());
    }

    /** An unconfined run keeps the host's cache locations, so it shares the caches it always used. */
    @Test
    void anUnconfinedRunKeepsTheHostCacheLocations() {
        var result = JsonParser.parseString(tool.execute("""
                {"command": "echo \\"$XDG_CACHE_HOME|$UV_CACHE_DIR|$npm_config_cache|$PIP_CACHE_DIR\\""}
                """, main())).getAsJsonObject();

        var host = System.getenv();
        assertEquals("%s|%s|%s|%s".formatted(host.getOrDefault("XDG_CACHE_HOME", ""),
                        host.getOrDefault("UV_CACHE_DIR", ""), host.getOrDefault("npm_config_cache", ""),
                        host.getOrDefault("PIP_CACHE_DIR", "")),
                result.get("output").getAsString(), result.toString());
    }

    /**
     * JCLAW-1452 AC1: a confined {@code exec} cannot read the app root's data/, certs/ or logs/ —
     * the real directories, not the temp tree. Sentinels of the test's own stand in for the H2
     * file and the log, which a test instance does not have; certs/.env and data/jclaw.mv.db are
     * checked too when present, for readability only, so their contents never reach the result.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void sandboxHidesJClawStateFromExec() throws IOException {
        var appRoot = Play.applicationPath.toPath();
        var secret = "jclaw-1452-secret-" + UUID.randomUUID();
        var sentinels = new ArrayList<Path>();
        try {
            for (var dir : List.of("data", "certs", "logs")) {
                var sentinel = Files.createDirectories(appRoot.resolve(dir))
                        .resolve("jclaw-1452-sentinel-" + UUID.randomUUID() + ".txt");
                Files.writeString(sentinel, secret);
                sentinels.add(sentinel);
            }
            var files = String.join(" ", sentinels.stream().map(s -> "'" + s + "'").toList());
            var reads = "cat %s 2>/dev/null || echo STATE_DENIED".formatted(files);
            var real = new ArrayList<Path>();
            for (var file : List.of(appRoot.resolve("certs/.env"), appRoot.resolve("data/jclaw.mv.db"))) {
                if (Files.isReadable(file)) real.add(file);
            }
            var probe = new StringBuilder(reads);
            IntStream.range(0, real.size()).forEach(i -> {
                // One byte proves the read; on the live checkout the H2 file is over a gigabyte.
                probe.append("; head -c 1 '%s' >/dev/null 2>&1 && echo READABLE_%d || echo DENIED_%d".formatted(real.get(i), i, i));
            });
            var args = new JsonObject();
            args.addProperty("command", probe.toString());
            var command = args.toString();

            // The Main Agent's own runs are fenced (JF-325); the override gives the one unconfined control run.
            String control;
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
            try {
                control = tool.execute(command, main());
            } finally {
                HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
            }
            assertTrue(control.contains(secret), "unconfined, exec must reach the sentinels or the test proves nothing; got: " + control);
            for (int i = 0; i < real.size(); i++) {
                assertTrue(control.contains("READABLE_" + i), "unconfined, exec must read " + real.get(i) + "; got: " + control);
            }

            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            var confined = tool.execute(command, main());
            assertFalse(confined.contains(secret), "data/, certs/ and logs/ must be unreadable; got: " + confined);
            assertTrue(confined.contains("STATE_DENIED"), "got: " + confined);
            IntStream.range(0, real.size()).forEach(i ->
                    assertTrue(confined.contains("DENIED_" + i), real.get(i) + " must be unreadable; got: " + confined));
        } finally {
            for (var s : sentinels) Files.deleteIfExists(s);
        }
    }

    private static final List<String> KEY_VALUES = List.of("", "false", "true", "untrusted");

    /** Every agent whose chain does not end at main is confined whatever the key and the origin. */
    @Test
    void aCustomAgentAndItsCopiesAreAlwaysConfined() {
        var root = unsaved("custom-root", null);
        var child = unsaved("custom-root-sub-1", root);
        var grandchild = unsaved("custom-root-sub-1-sub-2", child);
        for (var value : KEY_VALUES) {
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, value);
            for (var trusted : List.of(true, false)) {
                for (var who : List.of(root, child, grandchild)) {
                    assertEquals(Confinement.CUSTOM_AGENT, ShellExecTool.confinement(who, trusted),
                            who.name + " under shell.sandbox='" + value + "', trusted=" + trusted);
                }
            }
        }
    }

    /** main and a copy of main follow the key exactly: unset and false never confine, untrusted only an untrusted origin. */
    @Test
    void mainAndItsCopiesFollowTheKey() {
        var main = main();
        var copy = unsaved("main-sub-abc", main);
        for (var who : List.of(main, copy)) {
            for (var trusted : List.of(true, false)) {
                for (var value : KEY_VALUES) {
                    ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, value);
                    var expected = switch (value) {
                        case "true" -> Confinement.KEY;
                        case "untrusted" -> trusted ? Confinement.FENCE : Confinement.KEY;
                        default -> Confinement.FENCE;
                    };
                    assertEquals(expected, ShellExecTool.confinement(who, trusted),
                            who.name + " under shell.sandbox='" + value + "', trusted=" + trusted);
                }
            }
        }
    }

    /** The parent walk stops after 32 hops: a chain that reaches main within them is main's, one longer is custom. */
    @Test
    void aParentChainLongerThanTheWalkIsConfined() {
        var reachesMain = main();
        for (int i = 0; i < 32; i++) reachesMain = unsaved("main-sub-" + i, reachesMain);
        assertEquals(Confinement.FENCE, ShellExecTool.confinement(reachesMain, true), "32 hops reach main");

        var tooLong = unsaved("main-sub-extra", reachesMain);
        assertEquals(Confinement.CUSTOM_AGENT, ShellExecTool.confinement(tooLong, true),
                "33 hops end at an agent with a parent");
    }

    /** No sandbox here: a custom agent's command is refused and nothing runs or stays behind; main runs. */
    @Test
    void withNoSandboxEveryAgentsCommandIsRefused() throws IOException {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.unavailable("test: no sandbox"));
        var workspace = AgentService.workspacePath(AGENT);
        var args = new JsonObject();
        args.addProperty("command", "echo x > marker");

        var result = tool.execute(args.toString(), agent);

        assertEquals("""
                Error: `echo x > marker` did not run: every agent runs shell commands inside the OS sandbox, the Main \
                Agent's fenced from JClaw's own files, and this host cannot start one (test: no sandbox).

                What to check: JClaw refuses the command rather than run it unconfined.

                How to retry: Do not retry. Tell the operator that this host's sandbox is not working.""",
                result);
        assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable("echo x > marker",
                "test: no sandbox")), result);
        assertFalse(Files.exists(workspace.resolve("marker")), "the command must not have run");
        try (var left = Files.list(workspace.resolve(".exec"))) {
            assertEquals(List.of(), left.toList(), "no output file may stay behind");
        }

        // JF-325: the Main Agent's shell is fenced from JClaw's own files, and where no sandbox starts it fails closed too.
        var args2 = new JsonObject();
        args2.addProperty("command", "echo hi");
        assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable("echo hi", "test: no sandbox")),
                tool.execute(args2.toString(), main()));
    }

    /** The background form is refused the same way, naming the command the model sent. */
    @Test
    void withNoSandboxABackgroundCommandIsRefusedToo() {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.unavailable("test: no sandbox"));
        var result = tool.execute("""
                {"command": "echo hi", "background": true}
                """, agent);
        assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable("echo hi",
                "test: no sandbox")), result);
    }

    /**
     * main keeps today's behavior under its key whatever the custom-agent override says: where no sandbox
     * starts, its exec throws the same SandboxUnavailableException; where one does, the argv is the one the
     * real sandbox builds.
     */
    @Test
    void mainIgnoresTheCustomAgentOverride() {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var argv = List.of("/bin/sh", "-c", "echo hi");
        var root = AgentService.workspacePath(AGENT).toFile();
        if (!HarnessSandbox.availability().available()) {
            var unaided = assertThrows(HarnessSandbox.SandboxUnavailableException.class, () -> run(main(), "echo hi"));
            for (var override : List.of(HarnessSandbox.CustomAgentOverride.unavailable("test: no sandbox"),
                    HarnessSandbox.CustomAgentOverride.PASSTHROUGH)) {
                HarnessSandbox.setCustomAgentOverrideForTest(override);
                var e = assertThrows(HarnessSandbox.SandboxUnavailableException.class, () -> run(main(), "echo hi"),
                        "override " + override);
                assertEquals(unaided.getMessage(), e.getMessage(), "override " + override);
            }
            return;
        }
        var real = withoutAttachFolder(HarnessSandbox.wrap(argv, root, List.of(), HarnessSandbox.SHELL_SANDBOX_KEY, true));
        for (var override : List.of(HarnessSandbox.CustomAgentOverride.unavailable("test: no sandbox"),
                HarnessSandbox.CustomAgentOverride.PASSTHROUGH)) {
            HarnessSandbox.setCustomAgentOverrideForTest(override);
            assertEquals(real, withoutAttachFolder(HarnessSandbox.wrap(argv, root, List.of(),
                    HarnessSandbox.SHELL_SANDBOX_KEY, true)), "override " + override);
        }
    }

    /** {@code argv} with the attach folder each macOS wrap makes for its run (JF-695) named alike, so two wraps compare. */
    private static List<String> withoutAttachFolder(List<String> argv) {
        return argv.stream().map(arg -> arg.replaceAll("jclaw-[0-9a-f]{16}", "jclaw-<run>")).toList();
    }

    /** With no override, a host whose sandbox cannot start refuses a custom agent's command with the probe's reason. */
    @Test
    void theRealReadinessProbeRefusesACustomAgent() {
        var availability = HarnessSandbox.availability();
        assumeFalse(availability.available(), "this host has a working sandbox");
        var args = new JsonObject();
        args.addProperty("command", "echo x > marker");

        var result = tool.execute(args.toString(), agent);

        assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable("echo x > marker",
                HarnessSandbox.availability().reason())), result);
        assertFalse(Files.exists(AgentService.workspacePath(AGENT).resolve("marker")), "the command must not have run");
    }

    /** With shell.sandbox unset, a custom agent's write outside its workspace never lands; one inside it does. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentWritesOnlyInsideItsWorkspace() throws IOException {
        assumeWorkingSandbox();
        assertWritesOnlyInside(agent, AgentService.workspacePath(AGENT));
    }

    /** A subagent_spawn copy of a custom agent is confined the same way, to its root's workspace. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCopyOfACustomAgentWritesOnlyInsideItsRootsWorkspace() throws IOException {
        assumeWorkingSandbox();
        var child = AgentService.create(AGENT + "-sub-1", "openrouter", "gpt-4.1", null, null, false, agent);
        assertWritesOnlyInside(child, AgentService.workspacePath(AGENT));
    }

    private void assertWritesOnlyInside(Agent who, Path workspace) throws IOException {
        var outside = outsideProbe();
        var kept = workspace.resolve("kept-" + UUID.randomUUID() + ".txt");
        try {
            var result = run(who, "echo escaped 2>/dev/null > '%s'; echo inside > '%s'; cat '%s'"
                    .formatted(outside, kept.getFileName(), kept.getFileName()));
            assertEquals("inside", result.get("output").getAsString(), result.toString());
            assertFalse(Files.exists(outside), "the write outside the workspace must not land: " + result);
            assertEquals("inside\n", Files.readString(kept));
        } finally {
            Files.deleteIfExists(outside);
            Files.deleteIfExists(kept);
        }
    }

    /** A custom agent's ls of JClaw's data/ and certs/ shows none of their files; main's unconfined ls does. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aCustomAgentCannotListJClawState() throws IOException {
        assumeWorkingSandbox();
        var appRoot = Play.applicationPath.toPath();
        var sentinels = new ArrayList<Path>();
        try {
            for (var dir : List.of("data", "certs")) {
                var sentinel = Files.createDirectories(appRoot.resolve(dir))
                        .resolve("jclaw-jf165-sentinel-" + UUID.randomUUID() + ".txt");
                Files.writeString(sentinel, "x");
                sentinels.add(sentinel);
            }
            var command = "ls '%s' '%s' 2>&1; true".formatted(appRoot.resolve("data"), appRoot.resolve("certs"));

            String control;
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
            try {
                control = run(main(), command).get("output").getAsString();
            } finally {
                HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
            }
            for (var s : sentinels) {
                assertTrue(control.contains(s.getFileName().toString()), "unconfined, ls must list " + s + ": " + control);
            }
            // JF-325: the Main Agent's own run is fenced from both folders.
            var fenced = run(main(), command).get("output").getAsString();
            for (var s : sentinels) assertFalse(fenced.contains(s.getFileName().toString()), "fenced, main listed " + s);
            var confined = run(agent, command).get("output").getAsString();
            for (var s : sentinels) {
                assertFalse(confined.contains(s.getFileName().toString()), s + " must be hidden: " + confined);
            }
        } finally {
            for (var s : sentinels) Files.deleteIfExists(s);
        }
    }

    /** A file under the home folder outside the workspace, deleted with its folder by the caller. */
    private static Path homeFile(String content) throws IOException {
        var dir = Files.createDirectories(Path.of(System.getProperty("user.home"), "jclaw-jf165-" + UUID.randomUUID()));
        return Files.writeString(dir.resolve("secret.txt"), content);
    }

    /**
     * macOS hides the home folder from a custom agent except its workspace and JClaw's PATH directories,
     * so the toolchain still runs: its workspace, ls, true, git and python3 work, a home file does not.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACustomAgentCannotReadTheHomeFolderButItsToolsRun() throws IOException {
        ConfigService.set("shell.allowlist", "echo,cat,ls,true,git");
        var secret = homeFile("jf165-home-secret");
        try {
            assertEquals("HOME_DENIED", run(agent, "cat '%s' 2>/dev/null || echo HOME_DENIED".formatted(secret))
                    .get("output").getAsString());

            Files.writeString(AgentService.workspacePath(AGENT).resolve("ws.txt"), "ws-readable");
            assertEquals("ws-readable", run(agent, "cat ws.txt").get("output").getAsString());
            assertEquals(0, run(agent, "ls").get("exitCode").getAsInt());
            assertEquals(0, run(agent, "/usr/bin/true").get("exitCode").getAsInt());
            for (var probe : List.of("git --version")) {
                var unconfined = run(main(), probe);
                assumeTrue(unconfined.get("exitCode").getAsInt() == 0, probe + " does not run here: " + unconfined);
                var confined = run(agent, probe);
                assertEquals(0, confined.get("exitCode").getAsInt(), probe + ": " + confined);
            }
        } finally {
            deleteDir(secret.getParent());
        }
    }

    /** A folder the operator lists in shell.sandbox.homeReads is readable to a custom agent; one they do not list is not. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAListedHomeFolderIsReadableAndAnUnlistedOneIsNot() throws IOException {
        ConfigService.set("shell.allowlist", "echo,cat");
        var listed = homeFile("jf165-listed");
        var unlisted = homeFile("jf165-unlisted");
        try {
            ConfigService.set(HarnessSandbox.HOME_READS_KEY, listed.getParent().toString());
            assertEquals("jf165-listed", run(agent, "cat '%s' 2>/dev/null || echo HOME_DENIED".formatted(listed))
                    .get("output").getAsString());
            assertEquals("HOME_DENIED", run(agent, "cat '%s' 2>/dev/null || echo HOME_DENIED".formatted(unlisted))
                    .get("output").getAsString());
        } finally {
            deleteDir(listed.getParent());
            deleteDir(unlisted.getParent());
        }
    }

    /**
     * python3 is often a wrapper over an interpreter installed elsewhere under $HOME (uv, pyenv), or one running from a
     * virtual environment there, outside the PATH folders. Listing those folders in shell.sandbox.homeReads is what
     * makes it run for a custom agent: a virtual environment's is {@code sys.prefix}, and the interpreter it was made
     * from {@code sys.base_prefix}, under $HOME or not (JF-1245).
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAPythonInstalledUnderHomeRunsOnceItsFolderIsListed() {
        ConfigService.set("shell.allowlist", "python3");
        var unconfined = run(main(), "python3 -c 'import sys; print(sys.prefix); print(sys.base_prefix)'");
        assumeTrue(unconfined.get("exitCode").getAsInt() == 0, "python3 does not run here: " + unconfined);
        var home = Path.of(System.getProperty("user.home"));
        var listed = unconfined.get("output").getAsString().lines().map(String::strip).map(Path::of)
                .filter(p -> p.startsWith(home) && !p.equals(home)).distinct().map(Path::toString).toList();
        if (!listed.isEmpty()) ConfigService.set(HarnessSandbox.HOME_READS_KEY, String.join(",", listed));
        var version = run(main(), "python3 --version").get("output").getAsString();
        var confined = run(agent, "python3 --version");
        assertEquals(version, confined.get("output").getAsString(), "python3 listing " + listed + ": " + confined);
    }

    /** A PATH the model passes in exec's env reaches the command but reopens nothing: only JClaw's own PATH does. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAModelSuppliedPathOpensNothing() throws IOException {
        ConfigService.set("shell.allowlist", "echo,cat");
        var secret = homeFile("jf165-model-path-secret");
        try {
            var args = new JsonObject();
            args.addProperty("command", "echo \"$PATH\"; /bin/cat '%s' 2>/dev/null || echo HOME_DENIED".formatted(secret));
            var env = new JsonObject();
            env.addProperty("PATH", secret.getParent() + ":/usr/bin:/bin");
            args.add("env", env);

            var result = JsonParser.parseString(tool.execute(args.toString(), agent)).getAsJsonObject();

            assertEquals(secret.getParent() + ":/usr/bin:/bin\nHOME_DENIED", result.get("output").getAsString(),
                    result.toString());
        } finally {
            deleteDir(secret.getParent());
        }
    }

    /** main under shell.sandbox=true keeps today's profile, in which the home folder stays readable. */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacMainUnderTheKeyStillReadsTheHomeFolder() throws IOException {
        var secret = homeFile("jf165-home-readable");
        try {
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            assertEquals("jf165-home-readable", run(main(), "cat '%s'".formatted(secret)).get("output").getAsString());
        } finally {
            deleteDir(secret.getParent());
        }
    }

    /**
     * Runs a custom agent's exec, confined with {@code shell.sandbox} unset and the network under {@code network},
     * connecting to {@code server} and writing in the workspace; returns its output.
     */
    private String connectFromTheSandbox(ServerSocket server, String network) {
        ConfigService.set("shell.allowlist", "nc,echo,cat");
        ConfigService.set(NETWORK_KEY, network);
        var args = new JsonObject();
        args.addProperty("command", ("/usr/bin/nc -z -w 2 127.0.0.1 %d 2>/dev/null && echo NET_CONNECTED || echo NET_BLOCKED; "
                + "echo inside > kept.txt; cat kept.txt").formatted(server.getLocalPort()));
        var result = tool.execute(args.toString(), agent);
        return JsonParser.parseString(result).getAsJsonObject().get("output").getAsString();
    }

    /**
     * With the network denied, a confined exec cannot reach even a loopback server, so it cannot ship
     * the workspace out with curl or python; the workspace stays writable.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void networkDenyRefusesALoopbackConnectionAndKeepsTheWorkspaceWritable() throws IOException {
        try (var server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            assertEquals("NET_BLOCKED\ninside", connectFromTheSandbox(server, "deny"));
            server.setSoTimeout(500);
            assertThrows(SocketTimeoutException.class, server::accept, "no connection may reach the server");
            assertEquals("inside\n", Files.readString(AgentService.workspacePath(AGENT).resolve("kept.txt")));
        }
    }

    /** With the network allowed, the same confined run reaches the server, as before the key existed. */
    @Test
    @EnabledOnOs(OS.MAC)
    void networkAllowKeepsTheLoopbackConnection() throws IOException {
        try (var server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            assertEquals("NET_CONNECTED\ninside", connectFromTheSandbox(server, "allow"));
            server.setSoTimeout(5_000);
            try (var accepted = server.accept()) {
                assertEquals(InetAddress.getLoopbackAddress(), accepted.getInetAddress());
            }
        }
    }

    private static void deleteDir(Path dir) {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException _) { /* best-effort */ }
            });
        } catch (IOException _) { /* best-effort */ }
    }

    // ===== JF-325: the Main Agent's fence =====

    private static HarnessSandbox.MainFence sampleFence() {
        return new HarnessSandbox.MainFence(
                List.of(Path.of("/srv/jclaw"), Path.of("/opt/play1"), Path.of("/home/op/.gradle")),
                Path.of("/srv/jclaw/workspace"),
                List.of(Path.of("/srv/jclaw/data"), Path.of("/srv/jclaw/certs"), Path.of("/srv/jclaw/logs")),
                List.of(Path.of("/srv/jclaw/data/backups")), 4242L);
    }

    @Test
    void theMainAgentsMacProfileKeepsEverythingButJclawsOwnFiles() {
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
                (deny file-clone (literal "/srv") (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/home"))
                (deny file-write-create file-write-unlink file-mount (literal "/home/op"))
                (deny file-write-create file-write-unlink file-mount (literal "/opt"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw/workspace"))
                (deny file-read* file-write* file-link network-outbound (regex #"^/private/tmp/tmux-[0-9]+(/|$)") (regex #"^/private/tmp/screens(/|$)") (regex #"/\\.screen(/|$)"))
                (deny file-read* file-write* file-link network-outbound (require-all (regex #"/jclaw-fence-[^/]+(/|$)") (require-any (require-not (subpath "/private/var/t/jclaw-fence-4242")) (regex #"/jclaw-fence-[^/]+/(.+/)?jclaw-fence-[^/]+(/|$)"))))
                (deny lsopen)
                (deny appleevent-send)
                (allow process-exec (literal "/bin/ps") (with no-sandbox))
                (allow process-exec (literal "/usr/bin/top") (with no-sandbox))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid4242$"))
                """, HarnessSandbox.mainFenceMacosProfile(sampleFence(), SAMPLE_TMUX_FOLDER));
    }

    /** JF-1574: a hidden folder may lie apart from everything else the rules name, as the kept skill files may. */
    @Test
    void theMainAgentsMacProfileKeepsTheFoldersAboveAHiddenOneWhereverItLies() {
        var fence = new HarnessSandbox.MainFence(List.of(Path.of("/srv/jclaw")), Path.of("/srv/jclaw/workspace"),
                List.of(Path.of("/srv/jclaw/data"), Path.of("/mnt/backed-up/kept")), List.of(), 4242L);

        assertEquals("""
                (deny file-write-create file-write-unlink file-mount (literal "/mnt"))
                (deny file-write-create file-write-unlink file-mount (literal "/mnt/backed-up"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw"))
                (deny file-write-create file-write-unlink file-mount (literal "/srv/jclaw/workspace"))
                """, HarnessSandbox.mainFenceMacosProfile(fence, SAMPLE_TMUX_FOLDER).lines()
                .filter(rule -> rule.startsWith("(deny file-write-create ")).collect(Collectors.joining("\n", "", "\n")));
    }

    private static final Path SAMPLE_TMUX_FOLDER = Path.of("/private/var/t/jclaw-fence-4242");

    /**
     * JF-697: with no tmux folder of its own, the command is refused every fence's folder, an earlier JClaw's included,
     * in the one rule that otherwise spares its own.
     */
    @Test
    void theMainAgentsMacProfileWithNoTmuxFolderRefusesEveryFencesFolder() {
        var withFolder = HarnessSandbox.mainFenceMacosProfile(sampleFence(), SAMPLE_TMUX_FOLDER);

        assertEquals(withFolder.replace("(require-all (regex #\"/jclaw-fence-[^/]+(/|$)\") (require-any (require-not"
                        + " (subpath \"/private/var/t/jclaw-fence-4242\")) (regex #\"/jclaw-fence-[^/]+/(.+/)?jclaw-fence-[^/]+(/|$)\")))",
                        "(regex #\"/jclaw-fence-[^/]+(/|$)\")"),
                HarnessSandbox.mainFenceMacosProfile(sampleFence(), null));
        assertNotEquals(withFolder, HarnessSandbox.mainFenceMacosProfile(sampleFence(), null));
    }

    /**
     * JF-697: on macOS the fenced command's own tmux is pointed at a private folder named for JClaw's pid in JClaw's
     * temp folder, since the fence refuses tmux's default one. A link a command left at that name is replaced by a
     * folder, so its tmux has one to use, and what the link led to is left alone.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheFenceGivesTheCommandsOwnTmuxAPrivateFolder() throws IOException {
        assumeTrue(HarnessSandbox.availability().available(), "no sandbox on this host");
        var own = ownTmuxFolder();
        if (Files.isSymbolicLink(own)) Files.delete(own);
        else deleteDir(own);
        var elsewhere = Files.createTempDirectory("jf697-elsewhere");
        Files.createSymbolicLink(own, elsewhere);
        try {
            var argv = HarnessSandbox.wrapMainFence(List.of("true"), WorkspaceFiles.workspaceRoot().toFile(), Map.of()).argv();

            assertEquals(List.of("/usr/bin/env", "-u", "TMUX", "TMUX_TMPDIR=" + own, "true"), argv.subList(3, argv.size()));
            assertTrue(Files.isDirectory(own, LinkOption.NOFOLLOW_LINKS), "the link was not replaced by a folder");
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(own)));
            assertTrue(Files.isDirectory(elsewhere), "what the link led to is left alone");
        } finally {
            if (Files.isSymbolicLink(own)) Files.delete(own);
            Files.deleteIfExists(elsewhere);
        }
    }

    /**
     * JF-697: where the fence cannot make that folder the command still runs, its {@code TMUX_TMPDIR} naming what
     * stands there, so only its own tmux fails. A file flagged immutable, which no delete removes, stands at the name.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacACommandStillRunsWhereTheFenceCannotMakeItsTmuxFolder() throws Exception {
        assumeTrue(HarnessSandbox.availability().available(), "no sandbox on this host");
        var own = ownTmuxFolder();
        if (Files.isSymbolicLink(own)) Files.delete(own);
        else deleteDir(own);
        Files.writeString(own, "not a folder");
        try {
            assertEquals(0, new ProcessBuilder("/usr/bin/chflags", "uchg", own.toString()).start().waitFor());

            var result = run(main(), "echo \"$TMUX_TMPDIR\"; echo ran");

            assertEquals(List.of(own.toString(), "ran"), result.get("output").getAsString().lines().toList(), result.toString());
            assertEquals("not a folder", Files.readString(own));
        } finally {
            new ProcessBuilder("/usr/bin/chflags", "nouchg", own.toString()).start().waitFor();
            Files.deleteIfExists(own);
        }
    }

    /**
     * JF-697: a temp folder that is not an absolute path gives the fenced command no folder for its tmux, and the
     * command still runs: the fence's rules hold either way, and its tmux meets the refused default folder.
     */
    @Test
    void aTempFolderThatIsNotAbsoluteGivesTheCommandsTmuxNoFolder() {
        assertNull(HarnessSandbox.fenceTmuxFolder("jf697-relative", 4242L, List.of(), false));
        assertNull(HarnessSandbox.fenceTmuxFolder("", 4242L, List.of(), false));
        assertFalse(Files.exists(Path.of("jf697-relative"), LinkOption.NOFOLLOW_LINKS), "a folder was made where JClaw runs");
    }

    /**
     * JF-697: the macOS argv runs the command through {@code /usr/bin/env} after the profile, naming the command's own
     * tmux folder, or, where there is none, taking away a {@code TMUX_TMPDIR} the host's environment set, so its tmux
     * meets the refused default folder. Either way it takes away {@code TMUX}, which in a JClaw started in a tmux pane
     * names the pane's server, in that refused folder, and which a tmux client given no socket of its own would use.
     */
    @Test
    void theMainAgentsMacArgvGivesTheCommandsTmuxItsFolderOrNone() {
        assertEquals(List.of("sandbox-exec", "-p", HarnessSandbox.mainFenceMacosProfile(sampleFence(), SAMPLE_TMUX_FOLDER),
                        "/usr/bin/env", "-u", "TMUX", "TMUX_TMPDIR=/private/var/t/jclaw-fence-4242", "/bin/sh", "-c", "tmux ls"),
                HarnessSandbox.mainFenceMacosArgv(List.of("/bin/sh", "-c", "tmux ls"), sampleFence(), SAMPLE_TMUX_FOLDER));
        assertEquals(List.of("sandbox-exec", "-p", HarnessSandbox.mainFenceMacosProfile(sampleFence(), null),
                        "/usr/bin/env", "-u", "TMUX", "-u", "TMUX_TMPDIR", "/bin/sh", "-c", "tmux ls"),
                HarnessSandbox.mainFenceMacosArgv(List.of("/bin/sh", "-c", "tmux ls"), sampleFence(), null));
    }

    /**
     * JF-697: a fence that may read files the Main Agent's commands may not, a STDIO server's, gives its tmux a folder
     * of its own, which the Main Agent's fence refuses: its name ends in the first 8 hex digits of the SHA-256 of those
     * files' paths, sorted and joined by NUL, whatever order they are listed in.
     */
    @Test
    void aFenceThatMayReadMoreGetsATmuxFolderOfItsOwn() throws Exception {
        var a = Path.of("/srv/jclaw/certs/a.json");
        var b = Path.of("/srv/jclaw/certs/b.json");
        var both = "jclaw-fence-4242-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("/srv/jclaw/certs/a.json\0/srv/jclaw/certs/b.json".getBytes(StandardCharsets.UTF_8)), 0, 4);
        var one = "jclaw-fence-4242-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("/srv/jclaw/certs/a.json".getBytes(StandardCharsets.UTF_8)), 0, 4);

        assertEquals("jclaw-fence-4242", HarnessSandbox.fenceTmuxName(4242L, List.of(), false));
        assertEquals(both, HarnessSandbox.fenceTmuxName(4242L, List.of(b, a), false));
        assertEquals(both, HarnessSandbox.fenceTmuxName(4242L, List.of(a, b), false));
        assertEquals(one, HarnessSandbox.fenceTmuxName(4242L, List.of(a), false));
        assertNotEquals(one, both);

        var temp = Files.createTempDirectory(Path.of("/tmp"), "jf697").toRealPath();
        try {
            assertEquals(temp.resolve(both), HarnessSandbox.fenceTmuxFolder(temp.toString(), 4242L, List.of(a, b), false));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(temp.resolve(both))));
            assertEquals(temp.resolve("jclaw-fence-4242"), HarnessSandbox.fenceTmuxFolder(temp.toString(), 4242L, List.of(), false));
            assertEquals(new TreeSet<>(List.of(both, "jclaw-fence-4242")), names(temp));
        } finally {
            deleteDir(temp);
        }
    }

    /**
     * JF-718: a fence that leaves LaunchServices open, a STDIO server's the operator lets open apps, gives its tmux a
     * folder of its own too, so no Main Agent command has a tmux server that fence started open an app for it. The
     * hashed text ends in {@code lsopen} after the sorted paths, which are absolute and so never that word.
     */
    @Test
    void aFenceThatMayOpenAppsGetsATmuxFolderOfItsOwn() throws Exception {
        var a = Path.of("/srv/jclaw/certs/a.json");
        var opens = "jclaw-fence-4242-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("lsopen".getBytes(StandardCharsets.UTF_8)), 0, 4);
        var readsAndOpens = "jclaw-fence-4242-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("/srv/jclaw/certs/a.json\0lsopen".getBytes(StandardCharsets.UTF_8)), 0, 4);

        assertEquals(opens, HarnessSandbox.fenceTmuxName(4242L, List.of(), true));
        assertEquals(readsAndOpens, HarnessSandbox.fenceTmuxName(4242L, List.of(a), true));
        assertNotEquals(HarnessSandbox.fenceTmuxName(4242L, List.of(a), false), readsAndOpens);

        var temp = Files.createTempDirectory(Path.of("/tmp"), "jf718").toRealPath();
        try {
            assertEquals(temp.resolve(opens), HarnessSandbox.fenceTmuxFolder(temp.toString(), 4242L, List.of(), true));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(temp.resolve(opens))));
            assertEquals(new TreeSet<>(List.of(opens)), names(temp));
        } finally {
            deleteDir(temp);
        }
    }

    /**
     * JF-697: the fence names its tmux folder in the temp folder with its links resolved, as Seatbelt matches the
     * folder, so the rule that spares the command's own folder holds for it.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacTheFencesTmuxFolderIsNamedThroughTheTempFoldersLinks() throws IOException {
        var temp = Files.createTempDirectory(Path.of("/tmp"), "jf697");
        try {
            assertNotEquals(temp, temp.toRealPath(), "/tmp is a link on macOS");
            assertEquals(temp.toRealPath().resolve("jclaw-fence-4242"), HarnessSandbox.fenceTmuxFolder(temp.toString(), 4242L, List.of(), false));
        } finally {
            deleteDir(temp);
        }
    }

    /** The real path of this JVM's fence tmux folder, as the fence names it. */
    private static Path ownTmuxFolder() throws IOException {
        return Path.of(System.getProperty("java.io.tmpdir")).toRealPath().resolve("jclaw-fence-" + ProcessHandle.current().pid());
    }

    /**
     * JF-697: the folder already there is taken as it is, so a tmux server a fenced command started there still
     * answers the next command. Under {@code /tmp}, since a socket path holds at most 103 bytes on macOS.
     */
    @Test
    void theFenceLeavesItsTmuxFolderAndTheServerListeningThereInPlace() throws IOException {
        var temp = Files.createTempDirectory(Path.of("/tmp"), "jf697").toRealPath();
        var own = Files.createDirectory(temp.resolve("jclaw-fence-4242"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var socket = Files.createDirectory(own.resolve("tmux-" + new UnixSystem().getUid())).resolve("default");
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            var before = Files.readAttributes(own, BasicFileAttributes.class).fileKey();

            assertEquals(own, HarnessSandbox.fenceTmuxFolder(temp.toString(), 4242L, List.of(), false));

            assertEquals(before, Files.readAttributes(own, BasicFileAttributes.class).fileKey());
            try (var client = SocketChannel.open(UnixDomainSocketAddress.of(socket))) {
                assertTrue(client.isConnected(), "the server's socket was moved or removed");
            }
        } finally {
            deleteDir(temp);
        }
    }

    /**
     * JF-697: making its folder, the fence removes those of JClaw processes no longer running, so starts leave none
     * behind, with all they hold in tmux's layout ({@code tmux-<uid>/<socket>}), a link but not what it leads to
     * included. It keeps a socket or a pipe, where that fence's tmux server may still listen, with the folders leading
     * to it, a folder deeper than tmux's layout with those holding it, the folder of a process still running, a link
     * at such a name and whatever it leads to, and a name that is no pid. A fence that may read more names its folder
     * with a suffix of 8 hex digits ({@link HarnessSandbox#fenceTmuxName}), swept as the plain name is; a name with any
     * other suffix is no fence's and stays. A folder already there sweeps nothing.
     */
    @Test
    void makingItsTmuxFolderTheFenceRemovesThoseNoServerMayStillUse() throws Exception {
        var dead = new ArrayList<Long>();
        for (int i = 0; i < 9; i++) {
            var gone = new ProcessBuilder("sh", "-c", "exit 0").start();
            assertEquals(0, gone.waitFor());
            dead.add(gone.pid());
        }
        var running = new ProcessBuilder("sleep", "60").start();
        var temp = Files.createTempDirectory(Path.of("/tmp"), "jf697").toRealPath();
        var elsewhere = Files.createTempDirectory("jf697-elsewhere");
        try {
            Files.createDirectory(temp.resolve("jclaw-fence-" + dead.getFirst()));
            Files.writeString(Files.createDirectories(temp.resolve("jclaw-fence-" + dead.get(8) + "-0123abcd/tmux-1")).resolve("left"), "x");
            Files.createDirectory(temp.resolve("jclaw-fence-" + running.pid() + "-0123abcd"));
            Files.createDirectory(temp.resolve("jclaw-fence-" + dead.getFirst() + "-0123abcd9"));
            Files.createDirectory(temp.resolve("jclaw-fence-" + dead.get(1) + "-0123ABCD"));
            Files.writeString(Files.createDirectories(temp.resolve("jclaw-fence-" + dead.get(1) + "/tmux-1")).resolve("left"), "x");
            var socket = Files.createDirectories(temp.resolve("jclaw-fence-" + dead.get(2) + "/tmux-1")).resolve("default");
            try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                server.bind(UnixDomainSocketAddress.of(socket));
            }
            Files.writeString(temp.resolve("jclaw-fence-" + dead.get(2) + "/stray"), "x");
            Files.writeString(elsewhere.resolve("kept"), "x");
            Files.createSymbolicLink(temp.resolve("jclaw-fence-" + dead.get(3)), elsewhere);
            var pipe = Files.createDirectories(temp.resolve("jclaw-fence-" + dead.get(4) + "/tmux-1")).resolve("default");
            assertEquals(0, new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor());
            Files.createSymbolicLink(Files.createDirectory(temp.resolve("jclaw-fence-" + dead.get(5))).resolve("tmux-1"), elsewhere);
            var deeper = Files.createDirectories(temp.resolve("jclaw-fence-" + dead.get(6) + "/tmux-1/deeper"));
            Files.writeString(deeper.resolve("file"), "x");
            Files.createDirectory(temp.resolve("jclaw-fence-" + running.pid()));
            Files.createDirectory(temp.resolve("jclaw-fence-abc"));

            assertEquals(temp.resolve("jclaw-fence-4242"), HarnessSandbox.fenceTmuxFolder(temp.toString(), 4242L, List.of(), false));

            assertEquals(new TreeSet<>(List.of("jclaw-fence-4242", "jclaw-fence-" + dead.get(2), "jclaw-fence-" + dead.get(3),
                    "jclaw-fence-" + dead.get(4), "jclaw-fence-" + dead.get(6), "jclaw-fence-" + running.pid(),
                    "jclaw-fence-" + running.pid() + "-0123abcd", "jclaw-fence-" + dead.getFirst() + "-0123abcd9",
                    "jclaw-fence-" + dead.get(1) + "-0123ABCD", "jclaw-fence-abc")), names(temp));
            assertEquals(new TreeSet<>(List.of("tmux-1")), names(temp.resolve("jclaw-fence-" + dead.get(2))));
            assertTrue(Files.readAttributes(socket, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther(),
                    "the socket was removed");
            assertTrue(Files.readAttributes(pipe, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther(),
                    "the pipe was removed");
            assertEquals(new TreeSet<>(List.of("file")), names(deeper));
            assertEquals(new TreeSet<>(List.of("kept")), names(elsewhere));

            Files.createDirectory(temp.resolve("jclaw-fence-" + dead.get(7)));
            HarnessSandbox.fenceTmuxFolder(temp.toString(), 4242L, List.of(), false);
            assertTrue(Files.isDirectory(temp.resolve("jclaw-fence-" + dead.get(7))), "a folder already there swept the others");
        } finally {
            running.destroy();
            deleteDir(temp);
            deleteDir(elsewhere);
        }
    }

    /**
     * JF-697: the sweep runs outside the fence in a folder fenced commands write, so a command could swap a folder in
     * it for a link to JClaw's own files once the sweep has listed it. The sweep removes what the folder it opened
     * holds, wherever that folder has since moved, and nothing where the link now leads.
     */
    @Test
    void aFolderSwappedForALinkOnceTheSweepOpenedItLeadsItNowhereElse() throws IOException {
        var temp = Files.createTempDirectory("jf697");
        var victim = Files.createTempDirectory("jf697-victim");
        try {
            Files.writeString(victim.resolve("bait"), "keep me");
            var sub = Files.createDirectories(temp.resolve("jclaw-fence-1/sub"));
            Files.writeString(sub.resolve("bait"), "x");
            Files.createDirectory(sub.resolve("tmux-1"));
            try (var stream = Files.newDirectoryStream(sub)) {
                assumeTrue(stream instanceof SecureDirectoryStream, "this file system opens no folder by its handle");
                var moved = Files.move(sub, temp.resolve("jclaw-fence-1/moved"));
                Files.createSymbolicLink(sub, victim);
                Files.createDirectory(victim.resolve("tmux-1"));

                assertTrue(HarnessSandbox.emptyFolder((SecureDirectoryStream<Path>) stream, 1));

                assertEquals(new TreeSet<String>(), names(moved));
                assertEquals(new TreeSet<>(List.of("bait", "tmux-1")), names(victim));
                assertEquals("keep me", Files.readString(victim.resolve("bait")));
            }
        } finally {
            deleteDir(temp);
            deleteDir(victim);
        }
    }

    private static TreeSet<String> names(Path folder) throws IOException {
        try (var entries = Files.list(folder)) {
            return entries.map(p -> p.getFileName().toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static final List<String> SAMPLE_FENCE_MOUNTS = List.of("--dev-bind", "/", "/",
            "--ro-bind-try", "/srv/jclaw", "/srv/jclaw",
            "--ro-bind-try", "/opt/play1", "/opt/play1",
            "--ro-bind-try", "/home/op/.gradle", "/home/op/.gradle",
            "--bind", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
            "--tmpfs", "/srv/jclaw/data", "--tmpfs", "/srv/jclaw/certs", "--tmpfs", "/srv/jclaw/logs",
            "--ro-bind", "/srv/jclaw/data/backups", "/srv/jclaw/data/backups");

    private static List<String> concat(List<String> a, List<String> b, List<String> c) {
        var out = new ArrayList<>(a);
        out.addAll(b);
        out.addAll(c);
        return out;
    }

    @Test
    void theMainAgentsLinuxArgvMountsInTheOrderTheFenceNeeds() {
        assertEquals(concat(List.of("bwrap", "--unshare-user"), SAMPLE_FENCE_MOUNTS,
                        List.of("--ro-bind", "/dev/null", "/tmp/.java_pid4242", "/bin/sh", "-c", "true")),
                HarnessSandbox.mainFenceLinuxArgv(List.of("/bin/sh", "-c", "true"), sampleFence(),
                        Path.of("/tmp/.java_pid4242"), false, List.of(), List.of(), List.of()));
        assertEquals(concat(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL"), SAMPLE_FENCE_MOUNTS,
                        List.of("--ro-bind", "/dev/null", "/tmp/.java_pid4242", "true")),
                HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), Path.of("/tmp/.java_pid4242"), true,
                        List.of(), List.of(), List.of()),
                "as root, one user namespace with no capabilities in it");
    }

    /** JF-684: the services' folders are emptied right after the root bind, so every JClaw mount lands over them. */
    @Test
    void theMainAgentsLinuxArgvEmptiesTheSameUserServicesFoldersFirst() {
        var services = List.of("--tmpfs", "/run/user", "--perms", "0700", "--dir", "/run/user/1000");
        var argv = HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), Path.of("/tmp/.java_pid4242"),
                false, services, List.of(), List.of());
        assertEquals(concat(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/"), services,
                SAMPLE_FENCE_MOUNTS.subList(3, SAMPLE_FENCE_MOUNTS.size())), argv.subList(0, argv.size() - 4));
        assertEquals(List.of("--ro-bind", "/dev/null", "/tmp/.java_pid4242", "true"), argv.subList(argv.size() - 4, argv.size()));
    }

    /**
     * JF-701: {@code /dev/null} goes over each X cookie file after every other mount, beside JClaw's attach socket, so
     * no bind of a folder above one, {@code ~/.gradle}'s here, brings it back.
     */
    @Test
    void theMainAgentsLinuxArgvPutsDevNullOverTheXCookiesLast() {
        var cookies = List.of(Path.of("/home/op/.Xauthority"), Path.of("/home/op/.gradle/xauth"));
        assertEquals(concat(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                                "--dev-bind-try", "/home/op/.gradle", "/home/op/.gradle"),
                        SAMPLE_FENCE_MOUNTS.subList(3, SAMPLE_FENCE_MOUNTS.size()),
                        List.of("--ro-bind", "/dev/null", "/home/op/.Xauthority", "--ro-bind", "/dev/null",
                                "/home/op/.gradle/xauth", "--ro-bind", "/dev/null", "/tmp/.java_pid4242", "true")),
                MountCheckFixture.withoutCheck(HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(),
                        Path.of("/tmp/.java_pid4242"), false, List.of(), cookies, List.of(Path.of("/home/op/.gradle")))));
        assertEquals(concat(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/"),
                        SAMPLE_FENCE_MOUNTS.subList(3, SAMPLE_FENCE_MOUNTS.size()),
                        List.of("--ro-bind", "/dev/null", "/home/op/.Xauthority", "true")),
                HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), null, false, List.of(),
                        cookies.subList(0, 1), List.of()), "with no attach socket, the one cookie still goes last");
    }

    /**
     * JF-782: each folder a command could rename above a cookie file ({@link HarnessSandbox#renamableFolders}) is bound
     * over itself, in the order given, right after the root bind and before the services' folders are emptied, so the
     * command cannot rename one and move the cookie away from the name the next fence covers. A folder in the writable
     * workspace is bound again after it, which, coming from the host, would otherwise undo the bind; one beneath a
     * read-only bind needs none, since nothing there can be renamed.
     */
    @Test
    void theMainAgentsLinuxArgvBindsEachRenamableFolderOverItselfBeforeAnythingIsMountedBeneathIt() {
        var services = List.of("--tmpfs", "/tmp/.X11-unix");
        var cookies = List.of(Path.of("/tmp/xvfb-run.Ab12Cd/Xauthority"), Path.of("/tmp/xauth_Qx9"),
                Path.of("/srv/jclaw/workspace/main/x/cookie"), Path.of("/Xauthority"));
        var folders = List.of(Path.of("/srv/jclaw/workspace"), Path.of("/tmp/xvfb-run.Ab12Cd"),
                Path.of("/srv/jclaw/workspace/main"), Path.of("/srv/jclaw/workspace/main/x"));

        var argv = HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), null, false, services, cookies,
                folders);

        var writable = SAMPLE_FENCE_MOUNTS.indexOf("--bind");
        assertEquals(concat(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/",
                        "--dev-bind-try", "/srv/jclaw/workspace", "/srv/jclaw/workspace",
                        "--dev-bind-try", "/tmp/xvfb-run.Ab12Cd", "/tmp/xvfb-run.Ab12Cd",
                        "--dev-bind-try", "/srv/jclaw/workspace/main", "/srv/jclaw/workspace/main",
                        "--dev-bind-try", "/srv/jclaw/workspace/main/x", "/srv/jclaw/workspace/main/x"),
                        services, concat(SAMPLE_FENCE_MOUNTS.subList(3, writable + 3),
                                List.of("--dev-bind-try", "/srv/jclaw/workspace/main", "/srv/jclaw/workspace/main",
                                        "--dev-bind-try", "/srv/jclaw/workspace/main/x", "/srv/jclaw/workspace/main/x"),
                                concat(SAMPLE_FENCE_MOUNTS.subList(writable + 3, SAMPLE_FENCE_MOUNTS.size()),
                                        List.of("--ro-bind", "/dev/null", "/tmp/xvfb-run.Ab12Cd/Xauthority",
                                                "--ro-bind", "/dev/null", "/tmp/xauth_Qx9",
                                                "--ro-bind", "/dev/null", "/srv/jclaw/workspace/main/x/cookie",
                                                "--ro-bind", "/dev/null", "/Xauthority"),
                                        List.of("true")))),
                MountCheckFixture.withoutCheck(argv));
    }

    /**
     * JF-684: as a user, the user's runtime folders, screen's and tmux's become empty ones of the command's own, each
     * with the mode its owner needs: the user's runtime folder and tmux's private, screen's writable by all, since a
     * screen behind the fence runs as a plain user; a folder missing here gets nothing, since
     * bwrap would make it, readable to all. As root, every service in {@code /run} runs as JClaw's user, so the whole
     * of it goes as for a custom agent's run, and tmux's folder still goes.
     */
    @Test
    void theMainAgentsFenceEmptiesTheFoldersOfTheServicesRunningAsJclawsUser() {
        assertEquals(List.of("--tmpfs", "/run/user", "--perms", "0700", "--dir", "/run/user/1000",
                        "--perms", "1777", "--tmpfs", "/run/screen", "--perms", "0700", "--tmpfs", "/tmp/tmux-1000"),
                HarnessSandbox.mainFenceServiceMounts(1000, Set.of("/run/user", "/run/screen", "/tmp/tmux-1000"), null, true));
        assertEquals(List.of("--perms", "0700", "--tmpfs", "/tmp/tmux-1000"),
                HarnessSandbox.mainFenceServiceMounts(1000, Set.of("/tmp/tmux-1000"), null, true));
        assertEquals(List.of("--tmpfs", "/run/user", "--perms", "0700", "--dir", "/run/user/1000"),
                HarnessSandbox.mainFenceServiceMounts(1000, Set.of("/run/user", "/tmp/tmux-0"), null, true),
                "another user's tmux folder is not this one's");
        assertEquals(List.of(), HarnessSandbox.mainFenceServiceMounts(1000, Set.of(), null, true));
        var rootRuntime = HarnessSandbox.linuxOwnRuntime(List.of("/run"), "/run/systemd/resolve/stub-resolv.conf", null);
        assertEquals(List.of("--tmpfs", "/run", "--ro-bind-try", "/run/systemd/resolve/stub-resolv.conf",
                        "/run/systemd/resolve/stub-resolv.conf", "--perms", "0700", "--tmpfs", "/tmp/tmux-0"),
                HarnessSandbox.mainFenceServiceMounts(0, Set.of("/run/user", "/run/screen", "/tmp/tmux-0"), rootRuntime, true));
    }

    /**
     * JF-701: the X server's socket folder becomes an empty one, writable by all as on the host so the command's own
     * Xvfb still listens there, after tmux's and as root too, since {@code /tmp} is no runtime folder; where it is
     * missing it gets nothing, and without {@code --perms} it gets bwrap's mode.
     */
    @Test
    void theMainAgentsFenceEmptiesTheXServersSocketFolder() {
        assertEquals(List.of("--tmpfs", "/run/user", "--perms", "0700", "--dir", "/run/user/1000",
                        "--perms", "1777", "--tmpfs", "/run/screen", "--perms", "0700", "--tmpfs", "/tmp/tmux-1000",
                        "--perms", "1777", "--tmpfs", "/tmp/.X11-unix"),
                HarnessSandbox.mainFenceServiceMounts(1000,
                        Set.of("/run/user", "/run/screen", "/tmp/tmux-1000", "/tmp/.X11-unix"), null, true));
        assertEquals(List.of("--perms", "1777", "--tmpfs", "/tmp/.X11-unix"),
                HarnessSandbox.mainFenceServiceMounts(1000, Set.of("/tmp/.X11-unix"), null, true));
        assertEquals(List.of("--perms", "0700", "--tmpfs", "/tmp/tmux-1000"),
                HarnessSandbox.mainFenceServiceMounts(1000, Set.of("/tmp/tmux-1000"), null, true));
        var rootRuntime = HarnessSandbox.linuxOwnRuntime(List.of("/run"), null, null);
        assertEquals(List.of("--tmpfs", "/run", "--perms", "0700", "--tmpfs", "/tmp/tmux-0", "--perms", "1777",
                        "--tmpfs", "/tmp/.X11-unix"),
                HarnessSandbox.mainFenceServiceMounts(0, Set.of("/run/user", "/tmp/tmux-0", "/tmp/.X11-unix"), rootRuntime,
                        true));
        assertEquals(List.of("--tmpfs", "/tmp/.X11-unix"),
                HarnessSandbox.mainFenceServiceMounts(1000, Set.of("/tmp/.X11-unix"), null, false));
    }

    /**
     * JF-684: bubblewrap 0.4.0, which Rocky Linux, RHEL and AlmaLinux 8 ship, refuses {@code --perms}, so there the
     * same folders are emptied with none: bwrap makes each 0755, the services outside stay out of reach, and only the
     * command's own tmux and screen refuse their folder.
     */
    @Test
    void aBwrapWithoutPermsEmptiesTheSameFoldersWithNoMode() {
        assertEquals(List.of("--tmpfs", "/run/user", "--dir", "/run/user/1000", "--tmpfs", "/run/screen",
                        "--tmpfs", "/tmp/tmux-1000"),
                HarnessSandbox.mainFenceServiceMounts(1000, Set.of("/run/user", "/run/screen", "/tmp/tmux-1000"), null, false));
        assertEquals(List.of(), HarnessSandbox.mainFenceServiceMounts(1000, Set.of(), null, false));
        var rootRuntime = HarnessSandbox.linuxOwnRuntime(List.of("/run"), null, null);
        assertEquals(List.of("--tmpfs", "/run", "--tmpfs", "/tmp/tmux-0"),
                HarnessSandbox.mainFenceServiceMounts(0, Set.of("/run/user", "/run/screen", "/tmp/tmux-0"), rootRuntime, false));
    }

    /**
     * JF-345: the Linux fence runs in a user namespace of its own, where the kernel refuses the environment of every
     * process outside, JClaw's own included, which holds what {@code certs/.env} set. Unfenced, it reads.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheMainAgentsFencedShellCannotReadJclawsEnvironment() {
        assumeWorkingSandbox();
        ConfigService.set("shell.allowlist", "head");
        var environ = "/proc/%d/environ".formatted(ProcessHandle.current().pid());

        var fenced = run(main(), "head -c 0 " + environ);

        assertEquals(1, fenced.get("exitCode").getAsInt(), fenced.toString());
        assertEquals("head: cannot open '%s' for reading: Permission denied".formatted(environ),
                fenced.get("output").getAsString());
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        var control = run(main(), "head -c 0 " + environ);
        assertEquals(0, control.get("exitCode").getAsInt(), "unfenced it reads, or the refusal proves nothing: " + control);
    }

    private static final String SIGNAL_PROBE = """
            import ctypes, errno, fcntl, os, platform, signal, sys
            pid, other = int(sys.argv[1]), int(sys.argv[2])
            libc = ctypes.CDLL(None, use_errno=True)
            def raw(result):
                if result < 0:
                    raise OSError(ctypes.get_errno(), "")
            def attempt(name, call):
                try:
                    call()
                    print(name + "=ok")
                except OSError as e:
                    print(name + "=" + errno.errorcode[e.errno])
            tkill = {"x86_64": 200, "aarch64": 130}[platform.machine()]
            read, _ = os.pipe()
            F_SETSIG = 10
            attempt("kill", lambda: os.kill(pid, signal.SIGQUIT))
            attempt("tkill", lambda: raw(libc.syscall(tkill, pid, signal.SIGQUIT)))
            attempt("tgkill", lambda: raw(libc.tgkill(pid, pid, signal.SIGQUIT)))
            attempt("pidfd", lambda: signal.pidfd_send_signal(os.pidfd_open(pid), signal.SIGQUIT))
            attempt("io-signal-quit", lambda: fcntl.fcntl(read, F_SETSIG, signal.SIGQUIT))
            attempt("io-signal-term", lambda: fcntl.fcntl(read, F_SETSIG, signal.SIGTERM))
            attempt("typed-input", lambda: fcntl.ioctl(read, 0x5412, b"x"))
            attempt("kill-other", lambda: os.kill(other, signal.SIGQUIT))
            """;

    /**
     * JF-686: the fence's seccomp filter on this kernel, one syscall for each check it makes. A SIGQUIT at JClaw's
     * pid by kill, tkill, tgkill or a pidfd is refused, as are SIGQUIT as a descriptor's I/O signal and typed terminal
     * input, while another I/O signal and a SIGQUIT to another process go through. Unfenced, each goes through or
     * fails for its own reason: a pipe is no terminal. The SIGQUITs the control sends this JVM print thread dumps. The
     * fence runs without Landlock's signal scope, which would refuse the SIGQUIT to the other process too (JF-793).
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFencedShellCannotSigquitJclawByAnySyscallTheFilterChecks() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")), "no python3 to make the raw syscalls with");
        ConfigService.set("shell.allowlist", "python3");
        var script = Files.createTempFile("jclaw-jf686-", ".py");
        try {
            Files.writeString(script, SIGNAL_PROBE);
            var pid = ProcessHandle.current().pid();
            var other = new ProcessBuilder("/bin/sleep", "120").start();
            try {
                var fenced = MainFenceLandlockFixture.withoutScopes(
                        () -> run(main(), "python3 %s %d %d".formatted(script, pid, other.pid())));
                assertEquals(List.of("kill=EPERM", "tkill=EPERM", "tgkill=EPERM", "pidfd=EPERM", "io-signal-quit=EPERM",
                        "io-signal-term=ok", "typed-input=EPERM", "kill-other=ok"),
                        fenced.get("output").getAsString().lines().toList(), fenced.toString());
                assertTrue(other.waitFor(Duration.ofSeconds(10)), "the other process got its SIGQUIT");
                assertEquals(131, other.exitValue());
            } finally {
                other.destroyForcibly();
            }

            var unfencedOther = new ProcessBuilder("/bin/sleep", "120").start();
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
            try {
                var control = run(main(), "python3 %s %d %d".formatted(script, pid, unfencedOther.pid()));
                assertEquals(List.of("kill=ok", "tkill=ok", "tgkill=ok", "pidfd=ok", "io-signal-quit=ok",
                        "io-signal-term=ok", "typed-input=ENOTTY", "kill-other=ok"),
                        control.get("output").getAsString().lines().toList(),
                        "unfenced, each call must go through or the refusals prove nothing: " + control);
            } finally {
                HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
                unfencedOther.destroyForcibly();
            }
        } finally {
            Files.deleteIfExists(script);
        }
    }

    /**
     * JF-686: the fence's first steps, its shell and a bwrap that is not setuid, run outside every sandbox, so a
     * library the model names in {@code env.LD_PRELOAD} loads only inside it. The library creates a file in
     * {@code data/}, which the fence hides: fenced, the file never appears on the host, and the command still gets the
     * variable; unfenced, the same call creates it.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxALibraryTheModelPreloadsLoadsOnlyInsideTheFence() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set("shell.allowlist", "printenv");
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        Files.createDirectories(workspace);
        var marker = hiddenMarker("preload");
        var library = MarkingLibrary.build(workspace, marker);
        var env = Map.of("LD_PRELOAD", library.toString());
        try {
            var fenced = run(main(), "printenv LD_PRELOAD", env);
            assertEquals(List.of(library.toString()), fenced.get("output").getAsString().lines().toList(), fenced.toString());
            assertFalse(Files.exists(marker), "the library ran outside the fence: " + fenced);

            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
            try {
                var control = run(main(), "printenv LD_PRELOAD", env);
                assertEquals(List.of(library.toString()), control.get("output").getAsString().lines().toList(),
                        control.toString());
                assertTrue(Files.exists(marker), "unfenced the library marks, or its absence proves nothing: " + control);
            } finally {
                HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
            }
        } finally {
            Files.deleteIfExists(library);
            Files.deleteIfExists(marker);
        }
    }

    /**
     * JF-707: a custom agent's {@code exec} starts bwrap, which runs outside the sandbox it builds, so a library the
     * model names in {@code env.LD_PRELOAD} loads only inside it. Confined, the file the library creates in
     * {@code data/}, which the sandbox hides, never appears on the host, and the command still gets the variable;
     * unconfined, the same call creates it.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxALibraryTheModelPreloadsLoadsOnlyInsideACustomAgentsSandbox() throws Exception {
        assumeWorkingSandbox();
        var workspace = AgentService.workspacePath(AGENT);
        Files.createDirectories(workspace);
        assertPreloadedLibraryLoadsOnlyInside(agent, workspace, "custom",
                () -> HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH));
    }

    /**
     * JF-707: the Main Agent's {@code exec} under {@code shell.sandbox} starts bwrap too, so the model's
     * {@code env.LD_PRELOAD} loads only inside the sandbox; with the key off and the fence passed through, the same
     * call creates the file.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxALibraryTheModelPreloadsLoadsOnlyInsideTheShellSandbox() throws Exception {
        assumeWorkingSandbox();
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        Files.createDirectories(workspace);
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertEquals(Confinement.KEY, ShellExecTool.confinement(main(), true));
        assertPreloadedLibraryLoadsOnlyInside(main(), workspace, "key", () -> {
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "");
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        });
    }

    /**
     * Runs {@code printenv LD_PRELOAD} as {@code who} with a marking library built in {@code workspace} preloaded,
     * confined as {@code who} is now and then unconfined after {@code unconfine}: only the unconfined run marks.
     */
    private void assertPreloadedLibraryLoadsOnlyInside(Agent who, Path workspace, String what, Runnable unconfine)
            throws Exception {
        ConfigService.set("shell.allowlist", "printenv");
        var marker = hiddenMarker("jf707-" + what);
        var library = MarkingLibrary.build(workspace, marker);
        var env = Map.of("LD_PRELOAD", library.toString());
        try {
            var confined = run(who, "printenv LD_PRELOAD", env);
            assertEquals(List.of(library.toString()), confined.get("output").getAsString().lines().toList(),
                    confined.toString());
            assertFalse(Files.exists(marker), "the library ran outside the sandbox: " + confined);

            unconfine.run();
            var control = run(who, "printenv LD_PRELOAD", env);
            assertEquals(List.of(library.toString()), control.get("output").getAsString().lines().toList(),
                    control.toString());
            assertTrue(Files.exists(marker), "unconfined the library marks, or its absence proves nothing: " + control);
        } finally {
            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
            Files.deleteIfExists(library);
            Files.deleteIfExists(marker);
        }
    }

    /**
     * JF-686: bash, {@code /bin/sh} on Fedora and RHEL, runs a command in {@code PS4} once {@code SHELLOPTS} turns
     * tracing on, so the model's pair never runs one outside the fence: the fence's shell gets JClaw's values, the
     * pair is set inside, and the command's bash runs there, where {@code data/} is a folder of its own. Unfenced, the
     * same call creates the file.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheModelsShellOptionsRunNothingOutsideTheFence() throws IOException {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")), "no bash to read SHELLOPTS");
        assumeFalse(new UnixSystem().getUid() == 0, "bash run as root takes no PS4 from its environment");
        ConfigService.set("shell.allowlist", "bash");
        var marker = hiddenMarker("ps4");
        var env = Map.of("SHELLOPTS", "xtrace", "PS4", "$(touch %s)".formatted(marker));
        try {
            var fenced = run(main(), "bash -c :", env);
            assertEquals(0, fenced.get("exitCode").getAsInt(), fenced.toString());
            assertFalse(Files.exists(marker), "PS4 ran outside the fence: " + fenced);

            HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
            try {
                var control = run(main(), "bash -c :", env);
                assertTrue(Files.exists(marker), "unfenced PS4 runs, or its absence proves nothing: " + control);
            } finally {
                HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.NONE);
            }
        } finally {
            Files.deleteIfExists(marker);
        }
    }

    /**
     * JF-686: a setuid bwrap's loader drops every loader variable from bwrap's own environment, so the command gets
     * one it shares with JClaw, at the same value, only from the fence setting it inside. Skipped where JClaw's
     * environment holds no loader variable to share; under a bwrap that is not setuid it passes either way.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxALoaderVariableTheCommandSharesWithJclawReachesItThroughASetuidBwrapToo() {
        assumeWorkingSandbox();
        var shared = SubprocessEnv.filteredHostEnv().entrySet().stream()
                .filter(e -> SubprocessEnv.isLoaderVariable(e.getKey()))
                .min(Map.Entry.comparingByKey());
        assumeTrue(shared.isPresent(), "JClaw's environment holds no loader variable to share");
        ConfigService.set("shell.allowlist", "printenv");
        var fenced = run(main(), "printenv " + shared.orElseThrow().getKey());
        assertEquals(0, fenced.get("exitCode").getAsInt(), fenced.toString());
        assertEquals(List.of(shared.orElseThrow().getValue()), fenced.get("output").getAsString().lines().toList(),
                fenced.toString());
    }

    /** A path in {@code data/}, which exists so the fence hides it, where only a process outside the fence can write. */
    private static Path hiddenMarker(String what) throws IOException {
        var data = Files.createDirectories(Play.applicationPath.toPath().toRealPath().resolve("data"));
        return data.resolve("jf686-%s-%s".formatted(what, UUID.randomUUID().toString().substring(0, 8)));
    }

    /**
     * JF-686: the fence starts nothing without its signal filter: where this architecture has no program, where the
     * program's file cannot be written, and where bwrap cannot load one, each refusal named, and with the filter
     * the same command runs. The stand-in prints what bwrap prints when the kernel refuses the program.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFenceStartsNothingWithoutItsSignalFilter() throws IOException {
        assumeWorkingSandbox();
        var marker = "jf686-filter-" + UUID.randomUUID().toString().substring(0, 8);
        var command = "echo x > " + marker;
        var args = new JsonObject();
        args.addProperty("command", command);
        var written = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve(marker);
        var arch = System.getProperty("os.arch");
        var notAFolder = Files.createTempFile("jf686-", ".txt");
        var root = new UnixSystem().getUid() == 0;
        try {
            var noTable = "the fence cannot load its signal filter: no syscall table for the architecture riscv64";
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable(command, noTable)),
                    MainFenceSignalFilter.callWithSourceForTest("riscv64", notAFolder.getParent(),
                            () -> tool.execute(args.toString(), main())));
            var thrown = MainFenceSignalFilter.callWithSourceForTest("riscv64", notAFolder.getParent(),
                    () -> assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                            () -> HarnessSandbox.wrapMainFence(List.of("true"), WorkspaceFiles.workspaceRoot().toFile(), Map.of())));
            assertEquals(noTable, thrown.getMessage());

            var under = notAFolder.resolve("data");
            thrown = MainFenceSignalFilter.callWithSourceForTest(arch, under,
                    () -> assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                            () -> HarnessSandbox.wrapMainFence(List.of("true"), WorkspaceFiles.workspaceRoot().toFile(), Map.of())));
            assertEquals("the fence cannot load its signal filter: %s: Not a directory".formatted(under), thrown.getMessage());

            var noSeccomp = List.of("/bin/sh", "-c", "echo 'bwrap: prctl(PR_SET_SECCOMP): Invalid argument'; exit 1");
            var refused = "'bwrap' cannot load the Main Agent's signal filter: bwrap: prctl(PR_SET_SECCOMP): Invalid argument";
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable(command, refused)),
                    HarnessSandbox.callWithMainFenceProbeForTest(HarnessSandbox.mainFencePermsProbe(root),
                            HarnessSandbox.mainFenceProbe(root), noSeccomp, () -> tool.execute(args.toString(), main())));
            var mcp = HarnessSandbox.callWithMainFenceProbeForTest(HarnessSandbox.mainFencePermsProbe(root),
                    HarnessSandbox.mainFenceProbe(root), noSeccomp, () -> assertThrows(
                            HarnessSandbox.SandboxUnavailableException.class, () -> HarnessSandbox.wrapMcpServer(
                                    List.of("true"), WorkspaceFiles.workspaceRoot().toFile(), List.of(), false, Map.of())));
            assertEquals(refused, mcp.getMessage());
            assertFalse(Files.exists(written), "nothing ran");

            var ran = run(main(), command);
            assertEquals(0, ran.get("exitCode").getAsInt(), ran.toString());
            assertEquals("x\n", Files.readString(written));
        } finally {
            Files.deleteIfExists(written);
            Files.delete(notAFolder);
        }
    }

    /** A JVM with no attach listener has no socket to cover, and bwrap would leave an empty file where one goes. */
    @Test
    void theMainAgentsLinuxArgvCoversNoSocketWhereJclawHasNone() {
        assertEquals(concat(List.of("bwrap", "--unshare-user"), SAMPLE_FENCE_MOUNTS, List.of("true")),
                HarnessSandbox.mainFenceLinuxArgv(List.of("true"), sampleFence(), null, false, List.of(), List.of(),
                        List.of()));
    }

    /**
     * A setuid bwrap passes the readiness probe with user namespaces turned off; the fence asks for one first, with the
     * {@code --perms} its service folders take (JF-684), and without it where that one fails.
     */
    @Test
    void theMainAgentsFenceProbeIsTheReadinessProbeInAUserNamespace() {
        assertEquals(List.of("bwrap", "--unshare-user", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                "--perms", "0700", "--tmpfs", "/tmp", "true"), HarnessSandbox.mainFencePermsProbe(false));
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--ro-bind", "/", "/", "--dev", "/dev",
                "--proc", "/proc", "--perms", "0700", "--tmpfs", "/tmp", "true"), HarnessSandbox.mainFencePermsProbe(true));
        assertEquals(List.of("bwrap", "--unshare-user", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                "--tmpfs", "/tmp", "true"), HarnessSandbox.mainFenceProbe(false));
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--ro-bind", "/", "/", "--dev", "/dev",
                "--proc", "/proc", "--tmpfs", "/tmp", "true"), HarnessSandbox.mainFenceProbe(true));
    }

    /**
     * JF-345: where bwrap cannot start the fence's user namespace, neither a command nor a stdio MCP server starts
     * behind the fence, and the refusal names the cause; where it can, the same command runs. The stand-in prints
     * what a setuid bwrap printed in the dev image under a seccomp profile that refuses new user namespaces.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFenceStartsNothingWhereBwrapCannotStartItsUserNamespace() throws IOException {
        assumeWorkingSandbox();
        var refused = List.of("/bin/sh", "-c", "echo 'bwrap: Creating new namespace failed: Operation not permitted'; exit 1");
        var reason = "'bwrap' cannot start the Main Agent's user namespace: "
                + "bwrap: Creating new namespace failed: Operation not permitted";
        var marker = "jf345-userns-" + UUID.randomUUID().toString().substring(0, 8);
        var command = "echo x > " + marker;
        var args = new JsonObject();
        args.addProperty("command", command);
        var written = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve(marker);

        try {
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable(command, reason)),
                    HarnessSandbox.callWithMainFenceProbeForTest(refused, () -> tool.execute(args.toString(), main())));
            var mcp = HarnessSandbox.callWithMainFenceProbeForTest(refused, () -> assertThrows(
                    HarnessSandbox.SandboxUnavailableException.class, () -> HarnessSandbox.wrapMcpServer(
                            List.of("true"), WorkspaceFiles.workspaceRoot().toFile(), List.of(), false, Map.of())));
            assertEquals(reason, mcp.getMessage());
            assertFalse(Files.exists(written), "nothing ran");

            var root = new UnixSystem().getUid() == 0;
            var ran = HarnessSandbox.callWithMainFenceProbeForTest(HarnessSandbox.mainFencePermsProbe(root),
                    HarnessSandbox.mainFenceProbe(root), () -> run(main(), command));
            assertEquals(0, ran.get("exitCode").getAsInt(), ran.toString());
            assertEquals("x\n", Files.readString(written));
        } finally {
            Files.deleteIfExists(written);
        }
    }

    /**
     * JF-345: where nothing can say whether a listener holds JClaw's own attach socket, here one JClaw may not write
     * to, neither a command nor a stdio MCP server starts behind the fence, and nothing at the path is removed.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxTheFenceStartsNothingWhenJclawsOwnSocketCannotBeProbed() throws IOException {
        assumeWorkingSandbox();
        assumeFalse(new UnixSystem().getUid() == 0, "root connects whatever the mode");
        var socket = OwnAttachListener.own();
        assertEquals(OwnAttachListener.socket(ProcessHandle.current().pid()), socket);
        var inode = Files.getAttribute(socket, "unix:ino");
        var mode = Files.getPosixFilePermissions(socket);
        var marker = "jf345-" + UUID.randomUUID().toString().substring(0, 8);
        var reason = "the fence cannot cover JClaw's own attach socket: %s cannot be probed: Permission denied"
                .formatted(socket);
        var args = new JsonObject();
        args.addProperty("command", "echo x > " + marker);

        Files.setPosixFilePermissions(socket, Set.of());
        try {
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellSandboxUnavailable("echo x > " + marker,
                    reason)), tool.execute(args.toString(), main()));
            var mcp = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                    () -> HarnessSandbox.wrapMcpServer(List.of("true"), WorkspaceFiles.workspaceRoot().toFile(), List.of(), false, Map.of()));
            assertEquals(reason, mcp.getMessage());
        } finally {
            Files.setPosixFilePermissions(socket, mode);
        }
        assertFalse(Files.exists(AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve(marker)), "nothing ran");
        assertEquals(inode, Files.getAttribute(socket, "unix:ino"), "the socket is where it was");
    }

    /** JF-1610: the refusal names the folder to every agent and to a server, with no advice to run one without its fence. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void onLinuxAFolderOfJclawsOwnNoSandboxCanCoverIsNamedToEachCommandAndToAServer() throws IOException {
        assumeWorkingSandbox();
        var file = Files.createTempFile(Path.of("/var/tmp"), "jf1610-", ".txt");
        var backups = file.resolve("backups");
        var reason = ("the sandbox cannot cover %1$s, a folder of JClaw's own: java.nio.file.FileSystemException: %1$s: Not a"
                + " directory. %2$s is not a folder. Put a folder in its place").formatted(backups, file);
        var refused = ToolErrorTemplates.render(ToolErrorTemplates.shellOwnFolderUncovered("echo hi", reason));
        var server = new McpServer();
        server.name = "jf1610";
        server.transport = McpServer.Transport.STDIO;
        DatabaseService.backupsDirForTest = backups;
        try {
            assertEquals(refused, tool.execute("{\"command\": \"echo hi\"}", main()), "the Main Agent's fence");
            assertEquals(refused, tool.execute("{\"command\": \"echo hi\"}", agent), "a custom agent");
            ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
            assertEquals(refused, tool.execute("{\"command\": \"echo hi\"}", main()), "the Main Agent's confined shell");
            var fenced = assertThrows(HarnessSandbox.OwnFolderException.class,
                    () -> McpServerFence.start(server, List.of("true"), Map.of()));
            assertEquals("The fence every STDIO server starts behind cannot start: " + reason + ".", fenced.getMessage());
        } finally {
            DatabaseService.backupsDirForTest = null;
            Files.delete(file);
        }
    }

    /**
     * On this host, a real fenced run of the Main Agent's: JClaw's secret folders unreadable, its program files and
     * the Gradle cache read-only, the workspaces and everything outside JClaw writable, the backup folder readable.
     */
    @Test
    void theMainAgentsShellCannotReadJclawsSecretsOrChangeItsProgramFiles() throws IOException {
        assumeTrue(HarnessSandbox.availability().available(), "no sandbox on this host");
        ConfigService.set("shell.allowlist", "echo,head,touch,ls,cat,rm");
        var app = Play.applicationPath.toPath().toRealPath();
        var data = app.resolve("data");
        var backups = DatabaseService.backupsDir().toAbsolutePath();
        Files.createDirectories(backups);
        var tag = UUID.randomUUID().toString().substring(0, 8);
        var secretProbe = data.resolve("fence-" + tag + ".txt");
        var backupProbe = backups.resolve("fence-" + tag + ".zip");
        var workspaceRoot = WorkspaceFiles.workspaceRoot().toAbsolutePath();
        Files.createDirectories(workspaceRoot);
        var outside = Path.of(System.getProperty("java.io.tmpdir")).toRealPath().resolve("fence-" + tag + ".txt");
        Files.writeString(secretProbe, "secret");
        Files.writeString(backupProbe, "backup");
        try {
            var refused = new ArrayList<String>();
            var allowed = new ArrayList<String>();
            for (var command : List.of("head -c 0 " + app.resolve("certs/.env"), "head -c 0 " + secretProbe,
                    "touch " + backups.resolve("new-" + tag + ".zip"), "touch " + app.resolve("fence-" + tag + ".txt"),
                    "touch " + Path.of(System.getProperty("user.home"), ".gradle", "fence-" + tag),
                    "touch " + Play.frameworkPath.toPath().resolve("fence-" + tag))) {
                if (run(main(), command).get("exitCode").getAsInt() == 0) refused.add(command);
            }
            for (var command : List.of("cat " + backupProbe, "head -c 1 " + app.resolve("conf/application.conf"),
                    "touch " + workspaceRoot.resolve("fence-" + tag + ".txt"), "touch " + outside)) {
                var result = run(main(), command);
                if (result.get("exitCode").getAsInt() != 0) allowed.add(command + " -> " + result.get("output"));
            }
            assertEquals(List.of(), refused, "these ran, and the fence should have stopped them");
            assertEquals(List.of(), allowed, "these were stopped, and the fence should have let them run");
            assertEquals("backup", run(main(), "cat " + backupProbe).get("output").getAsString().strip());
            assertFalse(Files.exists(app.resolve("fence-" + tag + ".txt")));
            assertFalse(Files.exists(backups.resolve("new-" + tag + ".zip")));
        } finally {
            Files.deleteIfExists(secretProbe);
            Files.deleteIfExists(backupProbe);
            Files.deleteIfExists(workspaceRoot.resolve("fence-" + tag + ".txt"));
            Files.deleteIfExists(outside);
        }
    }

    /**
     * JF-406: the folder an agent's new copy of a skill is built in sits in the workspace root, which the Main Agent's
     * fence lets it write, and no agent's shell may write there, the Main Agent's included.
     */
    @Test
    void noAgentsShellCanWriteWhereSkillCopiesAreBuilt() throws IOException {
        assumeWorkingSandbox();
        ConfigService.set("shell.allowlist", "mkdir");
        var staging = WorkspaceFiles.skillStagingRoot();
        Files.createDirectories(staging);
        var tag = UUID.randomUUID().toString().substring(0, 8);
        var beside = WorkspaceFiles.workspaceRoot().toAbsolutePath().resolve("jf406-" + tag);
        var probes = new ArrayList<Path>();
        try {
            for (var who : List.of(main(), agent)) {
                var probe = staging.resolve(who.name + "-" + tag);
                probes.add(probe);
                var result = run(who, "mkdir " + probe);
                assertFalse(Files.exists(probe, LinkOption.NOFOLLOW_LINKS), who.name + ": " + result);
            }
            var control = run(main(), "mkdir " + beside);
            assertEquals(0, control.get("exitCode").getAsInt(), "the fence still lets main write the workspace root: " + control);
            assertTrue(Files.isDirectory(beside));
        } finally {
            Files.deleteIfExists(beside);
            for (var probe : probes) Files.deleteIfExists(probe);
        }
    }

    /** macOS runs no setuid program inside a sandbox, so the fence lets these two read-only viewers run outside it. */
    @Test
    @EnabledOnOs(OS.MAC)
    void theMainAgentsFencedShellStillRunsPsAndTop() {
        assumeTrue(HarnessSandbox.availability().available(), "no sandbox on this host");
        ConfigService.set("shell.allowlist", "ps,top");
        var ps = run(main(), "ps -p 1 -o pid=");
        assertEquals(0, ps.get("exitCode").getAsInt(), ps.toString());
        assertEquals("1", ps.get("output").getAsString().strip());
        var top = run(main(), "top -l 1 -n 0");
        assertEquals(0, top.get("exitCode").getAsInt(), top.toString());
    }

    /** JF-324: the files commands are told to trust stay readable to the fenced shell, and it cannot remove them. */
    @Test
    void theMainAgentsFencedShellCannotRemoveTheSecretsTrustFiles() {
        assumeTrue(HarnessSandbox.availability().available(), "no sandbox on this host");
        SecretProxy.caForTest();
        var bundle = SecretProxy.trustFolder().resolve("bundle.pem");
        ConfigService.set("shell.allowlist", "rm,head");
        run(main(), "rm -f " + bundle);
        assertTrue(Files.exists(bundle), "the fenced shell removed " + bundle);
        assertEquals(0, run(main(), "head -c 1 " + bundle).get("exitCode").getAsInt());
    }
}
