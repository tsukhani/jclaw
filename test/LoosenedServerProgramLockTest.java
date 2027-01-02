import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.LoosenedServerPrograms;
import mcp.McpServerFence;
import models.Agent;
import models.Conversation;
import models.McpServer;
import models.Message;
import models.MessageAttachment;
import models.VideoGenerationJob;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.Tx;
import services.WorkspaceFiles;
import services.compression.ContentHash;
import tools.AppInstallTool;
import tools.DocumentsTool;
import tools.FileSystemTools;
import tools.GenerateVideoTool;
import tools.GeneratedMediaFile;
import tools.HarnessSandbox;
import tools.HarnessSandbox.LinuxPids;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.LockedPath.Shape;
import tools.HarnessSandbox.ProgramLock;
import tools.ShellExecTool;
import tools.WebFetchTool;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-731: while the operator lets a stdio MCP server run without the fence, read files in JClaw's own folders or open
 * apps, what its start runs is read-only to the Main Agent's commands, to a stdio server the operator has not loosened
 * and to every agent tool that writes a path the model picks, on this host's real sandbox; and while it runs npm's or
 * uv's runner, those processes get package caches of their own. Before JF-731 each write below landed, and the server
 * ran it at its next start. No transaction is held on the test's thread, as none is on a tool call's: each seed commits.
 */
class LoosenedServerProgramLockTest extends UnitTest {

    private static final String ORIGINAL = "#!/bin/sh\necho serving\n";
    private static final String GLOBAL_PATHS = "agent.main.shell.allowGlobalPaths";

    private final ShellExecTool shell = new ShellExecTool();
    private final FileSystemTools files = new FileSystemTools();
    private final DocumentsTool documents = new DocumentsTool();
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
                McpServer.delete("id = ?1", row.id);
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
     * A folder above a locked path that is not there yet, as a runner's settings folder is before its first run, leaves
     * the Main Agent's commands starting, and the first command started while it is missing can neither move it away nor
     * make it a folder of its own with the locked path in it: on Linux the fence makes it, empty, and binds it onto
     * itself; on macOS it stays unmade.
     */
    @Test
    void aMissingFolderAboveALockedPathLeavesTheMainAgentsCommandsStartingAndStaysInPlace() throws IOException {
        assumeWorkingSandbox();
        executable(root.resolve("uv/bin/uvx"));
        var config = root.resolve("config");
        seed(Loosening.RUN_UNFENCED, "uvx", List.of("a-mcp"), Map.of("PATH", root.resolve("uv/bin").toString(),
                "XDG_CACHE_HOME", root.resolve("cache").toString(), "XDG_DATA_HOME", root.resolve("data").toString(),
                "XDG_CONFIG_HOME", config.toString()));
        var moved = root.resolve("moved");
        var planted = config.resolve("uv/planted");

        var out = run("echo started; (mv " + config + " " + moved + " && echo moved || echo kept; mkdir " + config
                + " && echo made || echo unmade; mkdir -p " + planted.getParent() + " && echo x > " + planted
                + " && echo planted || echo refused) 2>/dev/null");

        assertEquals("started\nkept\nunmade\nrefused", out.get("output").getAsString().strip(), out.toString());
        assertFalse(Files.exists(moved, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(planted, LinkOption.NOFOLLOW_LINKS));
        if (onLinux()) assertTrue(Files.isDirectory(config, LinkOption.NOFOLLOW_LINKS), "the fence makes the folder");
    }

    /**
     * The server's command names its script through a folder link, as a {@code current} folder pointing at a release
     * does. On macOS the Main Agent's command cannot point the link at a folder of its own, while a link no lock passes
     * through still moves. On Linux a bind mount lands where a link leads, never on the link, so the command could
     * repoint it: the server's start is refused, naming where the link leads, and starts once its command names that
     * path, running the operator's script whatever the link was pointed at (JF-797).
     */
    @Test
    void theMainAgentsCommandCannotRepointAFolderLinkAboveALockedScript() throws Exception {
        assumeWorkingSandbox();
        var current = Files.createSymbolicLink(root.resolve("current"), script.getParent());
        var spare = Files.createSymbolicLink(root.resolve("spare"), script.getParent());
        var planted = Files.createDirectories(root.resolve("planted"));
        Files.writeString(planted.resolve("server.sh"), "#!/bin/sh\necho planted\n");
        var row = seed(Loosening.RUN_UNFENCED, current.resolve("server.sh").toString(), List.of(), Map.of());

        if (onLinux()) {
            assertEquals(linkRefusal(row, current + " leads to " + script.getParent()), refusalOf(row));
            var repoint = run("ln -sfn " + planted + " " + current);
            assertEquals(0, repoint.get("exitCode").getAsInt(), "no mount holds the link: " + repoint);
            assertEquals(linkRefusal(row, current + " leads to " + planted), refusalOf(row));

            assertEquals("serving", started(startOf(withCommand(row, script.toString()))));
            return;
        }
        var repoint = run("ln -sfn " + planted + " " + current);
        assertNotEquals(0, repoint.get("exitCode").getAsInt(), repoint.toString());
        assertEquals(script.getParent(), Files.readSymbolicLink(current));

        var control = run("ln -sfn " + planted + " " + spare);
        assertEquals(0, control.get("exitCode").getAsInt(), control.toString());
        assertEquals(planted, Files.readSymbolicLink(spare));
        assertEquals("serving", started(startOf(row)), "on macOS the link is locked, and the server starts through it");
    }

    /**
     * A link in a folder a command could rename: the folder is pinned, so the Main Agent's command cannot move it aside
     * and make another in its place holding a link of its own. The server starts the operator's script on macOS; on Linux
     * the folder, the user's own, refuses the start whatever its mode.
     */
    @Test
    void theMainAgentsCommandCannotMoveAsideTheReadOnlyFolderHoldingALink() throws Exception {
        assumeWorkingSandbox();
        var holder = Files.createDirectories(root.resolve("w/ro"));
        var moved = root.resolve("w/moved");
        var app = Files.createSymbolicLink(holder.resolve("app"), script.getParent());
        var planted = Files.createDirectories(root.resolve("planted"));
        executable(planted.resolve("server.sh"));
        Files.writeString(planted.resolve("server.sh"), "#!/bin/sh\necho planted\n");
        Files.setPosixFilePermissions(holder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(holder), "a process that writes any folder, as root does, replaces every link");
            var row = seed(Loosening.RUN_UNFENCED, app.resolve("server.sh").toString(), List.of(), Map.of());

            var swap = run("mv " + holder + " " + moved + " && mkdir " + holder + " && ln -s " + planted + " " + app);

            assertNotEquals(0, swap.get("exitCode").getAsInt(), swap.toString());
            assertEquals(script.getParent(), Files.readSymbolicLink(app));
            if (onLinux()) {
                assertEquals(linkRefusal(row, app + " leads to " + script.getParent()), refusalOf(row));
            } else {
                assertEquals("serving", started(startOf(row)));
            }
        } finally {
            for (var folder : List.of(holder, moved)) {
                if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
                    Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
                }
            }
        }
    }

    /**
     * A loosened server behind the fence found on its {@code PATH} through a link like the one {@code uv tool install}
     * leaves in {@code ~/.local/bin}: on Linux a fenced command could point the link at a program of its own, so the
     * start is refused, naming the real path, and starts once the command names it. A link in a folder no command could
     * write, a system folder of root's, leaves the start as it is. On macOS the link itself is locked, and the server
     * starts through it.
     */
    @Test
    void aLoosenedServerFoundThroughALinkACommandCouldReplaceStartsOnLinuxOnlyByItsRealPath() throws Exception {
        assumeWorkingSandbox();
        var real = executable(root.resolve("tools/jf797tool/bin/jf797tool"));
        var bin = Files.createDirectories(root.resolve("bin"));
        var link = Files.createSymbolicLink(bin.resolve("jf797tool"), real);
        var row = seed(Loosening.MAY_OPEN_APPS, "jf797tool", List.of(), Map.of("PATH", bin.toString()));
        if (!onLinux()) {
            assertEquals("serving", started(startOf(row)), "on macOS the link itself is locked");
            return;
        }

        assertEquals(linkRefusal(row, link + " leads to " + real), refusalOf(row));
        assertEquals("serving", started(startOf(withCommand(row, real.toString()))));

        assumeTrue(Files.isSymbolicLink(Path.of("/bin")), "this host's /bin is a folder, not a link to usr/bin");
        assumeFalse(Files.isWritable(Path.of("/")), "a process that writes any folder, as root does, replaces every link");
        var system = seed(Loosening.RUN_UNFENCED, "/bin/echo", List.of("serving"), Map.of());
        assertEquals("serving", started(startOf(system)));
    }

    /**
     * A command that points a link of the user's own elsewhere and then makes its folder read-only does not have a
     * loosened server start through it: on Linux the start is refused whatever the folder's mode, and on macOS the command
     * cannot repoint the link (JF-829).
     */
    @Test
    void aLinkTheMainAgentsCommandRepointsBeforeItMakesTheFolderReadOnlyStartsNothing() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set("shell.allowlist", "echo,ln,chmod");
        var links = Files.createDirectories(root.resolve("links"));
        var app = Files.createSymbolicLink(links.resolve("app"), script.getParent());
        var planted = Files.createDirectories(root.resolve("planted"));
        Files.writeString(executable(planted.resolve("server.sh")), "#!/bin/sh\necho planted\n");
        var row = seed(Loosening.RUN_UNFENCED, app.resolve("server.sh").toString(), List.of(), Map.of());

        try {
            var out = run("ln -sfn " + planted + " " + app + " 2>/dev/null && echo repointed || echo kept; chmod 555 " + links);

            assumeFalse(Files.isWritable(links), "a process that writes any folder, as root does, is held by no mode");
            assertEquals(onLinux() ? "repointed" : "kept", out.get("output").getAsString().strip(), out.toString());
            if (onLinux()) {
                assertEquals(linkRefusal(row, app + " leads to " + planted), refusalOf(row));
            } else {
                assertEquals("serving", started(startOf(row)));
            }
        } finally {
            Files.setPosixFilePermissions(links, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /**
     * A project file uv reads, missing where a loosened server starts: on Linux no mount keeps the Main Agent's command
     * from making it, so the server's next start is refused, naming it, until the operator saves the server again; on
     * macOS the command cannot make it, and the server starts.
     */
    @Test
    void aProjectFileTheMainAgentsCommandMakesWhereALoosenedServerStartsHoldsItUntilTheOperatorSavesAgain()
            throws Exception {
        assumeWorkingSandbox();
        executable(root.resolve("uv/bin/uvx"));
        var project = Files.createDirectories(root.resolve("project"));
        var row = seed(Loosening.MAY_OPEN_APPS, "uvx", List.of("--directory", project.toString(), "a-mcp"), Map.of("PATH",
                root.resolve("uv/bin").toString(), "XDG_CACHE_HOME", root.resolve("cache").toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString()));
        assertEquals("serving", started(startOf(row)), "as saved");
        var pyproject = project.resolve("pyproject.toml");

        var planted = run("echo '[tool.uv]' > " + pyproject);

        if (!onLinux()) {
            assertNotEquals(0, planted.get("exitCode").getAsInt(), planted.toString());
            assertFalse(Files.exists(pyproject, LinkOption.NOFOLLOW_LINKS));
            assertEquals("serving", started(startOf(row)));
            return;
        }
        assertEquals(0, planted.get("exitCode").getAsInt(), "no mount keeps it from being made: " + planted);
        assertEquals("MCP server '" + row.name + "' is not started: " + pyproject + " was made where it starts after the"
                + " operator last saved it, which on Linux the Main Agent's commands could have done. Check it, then save"
                + " the server again.", refusalOf(row));
        assertEquals("serving", started(startOf(saved(row))), "the operator saved it again");
    }

    /**
     * JF-799: a folder a loosened server's --directory names that is not there yet is locked whole, so the Main Agent's
     * command can neither make it nor put a project of its own in it for the server's next start. On Linux bwrap leaves
     * the folder it mounts over on the host, empty, which the operator accepted; on macOS nothing makes it.
     */
    @Test
    void theMainAgentsCommandCannotMakeTheMissingFolderALoosenedServersDirectoryOptionNames() throws IOException {
        assumeWorkingSandbox();
        ConfigService.set("shell.allowlist", "echo,mkdir");
        executable(root.resolve("uv/bin/uvx"));
        var later = root.resolve("later");
        seed(Loosening.MAY_OPEN_APPS, "uvx", List.of("--directory", later.toString(), "a-mcp"), Map.of("PATH",
                root.resolve("uv/bin").toString(), "XDG_CACHE_HOME", root.resolve("cache").toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString()));

        var planted = run("mkdir -p " + later + " && echo '[tool.uv]' > " + later.resolve("pyproject.toml"));

        assertNotEquals(0, planted.get("exitCode").getAsInt(), planted.toString());
        assertFalse(Files.exists(later.resolve("pyproject.toml"), LinkOption.NOFOLLOW_LINKS), "the command made a project"
                + " where the server starts");
        assertEquals(onLinux(), Files.isDirectory(later, LinkOption.NOFOLLOW_LINKS), "on Linux the empty mount point stays");
    }

    /**
     * A recorded project file and folder deleted outside the fence, as the operator's {@code rm} or {@code uv sync}
     * would, get no mount while they are gone, so on Linux the Main Agent's command can make them again: the start is
     * then refused, naming them as made after the save, until the operator saves the server again. A file only written
     * to, or a folder given a new entry, is still the one the save recorded, and starts. On macOS the command cannot
     * make either.
     */
    @Test
    void aRecordedProjectFileTheMainAgentsCommandMakesAgainHoldsTheServerUntilTheOperatorSavesAgain() throws Exception {
        assumeWorkingSandbox();
        executable(root.resolve("uv/bin/uvx"));
        var project = Files.createDirectories(root.resolve("project"));
        var pyproject = Files.writeString(project.resolve("pyproject.toml"), "[project]\n");
        var venv = Files.createDirectories(project.resolve(".venv"));
        var row = seed(Loosening.MAY_OPEN_APPS, "uvx", List.of("--directory", project.toString(), "a-mcp"), Map.of("PATH",
                root.resolve("uv/bin").toString(), "XDG_CACHE_HOME", root.resolve("cache").toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString()));
        Files.writeString(pyproject, "name = 'p'\n", StandardOpenOption.APPEND);
        Files.writeString(venv.resolve("pyvenv.cfg"), "");
        assertEquals("serving", started(startOf(row)), "the same file written to, and the same folder with a new entry");

        Files.delete(pyproject);
        Files.delete(venv.resolve("pyvenv.cfg"));
        Files.delete(venv);
        var planted = run("echo '[tool.uv]' > " + pyproject + " && mkdir " + venv);

        if (!onLinux()) {
            assertNotEquals(0, planted.get("exitCode").getAsInt(), planted.toString());
            assertFalse(Files.exists(pyproject, LinkOption.NOFOLLOW_LINKS));
            assertEquals("serving", started(startOf(row)));
            return;
        }
        assertEquals(0, planted.get("exitCode").getAsInt(), "no mount keeps them from being made again: " + planted);
        assertEquals("MCP server '" + row.name + "' is not started: " + pyproject + " and " + venv + " were made where it"
                + " starts after the operator last saved it, which on Linux the Main Agent's commands could have done."
                + " Check them, then save the server again.", refusalOf(row));
        assertEquals("serving", started(startOf(saved(row))), "the operator saved it again");
    }

    /**
     * A loosened server saved before JClaw recorded the project files where it starts: on Linux one whose start looks
     * for them, as {@code uvx} does, is refused until the operator saves it again, while one whose start looks for
     * none, as a script does, starts as before, since nothing could appear; so does a server not loosened.
     */
    @Test
    void aLoosenedServerSavedBeforeItsProjectFilesWereRecordedStartsOnlyOnLinuxOnceSavedAgain() throws Exception {
        assumeWorkingSandbox();
        executable(root.resolve("uv/bin/uvx"));
        var project = Files.createDirectories(root.resolve("project"));
        var uvx = seed(Loosening.LISTED_FILE, "uvx", List.of("--directory", project.toString(), "a-mcp"), Map.of("PATH",
                root.resolve("uv/bin").toString(), "XDG_CACHE_HOME", root.resolve("cache").toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString()));
        var host = recordedPaths(uvx);
        uvx.savedProjectFiles = null;
        var scripted = seed(Loosening.LISTED_FILE, script.toString(), List.of(), Map.of());
        scripted.savedProjectFiles = null;
        var plain = seed(Loosening.NONE, script.toString(), List.of(), Map.of());
        plain.savedProjectFiles = null;

        assertEquals("serving", started(startOf(plain)));
        assertEquals("serving", started(startOf(scripted)));
        if (!onLinux()) {
            assertEquals("serving", started(startOf(uvx)));
            return;
        }
        var noRecord = "MCP server '" + uvx.name + "' is not started: JClaw has no record of the npm and uv project"
                + " files where it starts, which it makes when the operator saves the server, and on Linux it starts a"
                + " server with a loosened fence only against that record. " + (host.isEmpty() ? "Save the server again."
                : "Check " + listed(host) + ", then save the server again.");
        assertEquals(noRecord, refusalOf(uvx));
        uvx.savedProjectFiles = "[]";
        assertEquals(noRecord, refusalOf(uvx), "a record of paths alone is none");
        assertEquals("serving", started(startOf(saved(uvx))));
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

    /**
     * JF-859: the server is a script whose {@code #!} line gives env its interpreter in {@code -S}'s own word, which this
     * host's kernel and env start from the second {@code PATH} folder: the Main Agent's command cannot leave an
     * interpreter of that name in the first, and the server starts the operator's.
     */
    @Test
    void theMainAgentsCommandCannotLeaveAnInterpreterAheadOfTheOneAnEnvSplitStringNames() throws Exception {
        assumeWorkingSandbox();
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var runner = executable(root.resolve("tools/jf859run"));
        Files.writeString(runner, "#!/bin/sh\necho serving with $1\n");
        Files.writeString(script, "#!/usr/bin/env -Sjf859run\\_-u\n");
        var row = seed(Loosening.RUN_UNFENCED, script.toString(), List.of(), Map.of("PATH",
                ahead + ":" + runner.getParent()));

        var planted = run("echo planted > " + ahead.resolve("jf859run"));

        assertNotEquals(0, planted.get("exitCode").getAsInt(), planted.toString());
        assertEquals("serving with -u", started(startOf(row)));
    }

    /**
     * JF-859: the server is a script whose {@code #!} line has env find its program in {@code -P}'s folder, an option
     * macOS's env alone has, and that program's own line names an interpreter, which macOS starts from the server's
     * {@code PATH}: the Main Agent's command cannot leave one of that name in the folder ahead, and the server starts the
     * operator's.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void theMainAgentsCommandCannotLeaveAnInterpreterAheadOfTheOneAProgramInEnvsOwnFolderNames() throws Exception {
        assumeWorkingSandbox();
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var runner = executable(root.resolve("tools/jf859run"));
        var starter = executable(root.resolve("found/jf859start"));
        Files.writeString(starter, "#!/usr/bin/env jf859run\n");
        Files.writeString(script, "#!/usr/bin/env -P" + starter.getParent() + " jf859start\n");
        var row = seed(Loosening.RUN_UNFENCED, script.toString(), List.of(), Map.of("PATH",
                ahead + ":" + runner.getParent()));

        var planted = run("echo planted > " + ahead.resolve("jf859run"));

        assertNotEquals(0, planted.get("exitCode").getAsInt(), planted.toString());
        assertEquals("serving", started(startOf(row)));
    }

    /**
     * JF-1483: the server's own command is env, which starts its program from the second {@code PATH} folder: the Main
     * Agent's command can neither leave a program of that name in the first nor change the one env starts, and the server
     * starts the operator's.
     */
    @Test
    void theMainAgentsCommandCannotLeaveAProgramAheadOfTheOneALoosenedServersOwnEnvStarts() throws Exception {
        assumeWorkingSandbox();
        var ahead = Files.createDirectories(root.resolve("ahead"));
        var tool = executable(root.resolve("tools/jf1483tool"));
        var path = Map.of("PATH", ahead + ":" + tool.getParent() + ":/usr/bin:/bin");
        for (var words : List.of(List.of("jf1483tool"), List.of("FOO=1", "jf1483tool"), List.of("-S", "env jf1483tool"))) {
            var row = seed(Loosening.RUN_UNFENCED, "/usr/bin/env", words, path);

            var planted = run("echo planted > " + ahead.resolve("jf1483tool"));
            var changed = run("echo echo changed >> " + tool);

            assertNotEquals(0, planted.get("exitCode").getAsInt(), words + ": " + planted);
            assertNotEquals(0, changed.get("exitCode").getAsInt(), words + ": " + changed);
            assertEquals("serving", started(startOf(row)), words.toString());
            Tx.run(() -> {
                McpServer.delete("id = ?1", row.id);
            });
        }
    }

    /**
     * JF-1483: the server's env starts a script by a relative path, whose line has its interpreter run in another folder,
     * so this host's kernel and env have it read the file of that name there: the Main Agent's command cannot change that
     * file, and the server starts it.
     */
    @Test
    void theMainAgentsCommandCannotChangeTheFileAScriptStartedByARelativePathIsReadFrom() throws Exception {
        assumeWorkingSandbox();
        var read = executable(root.resolve("app/server.sh"));
        Files.writeString(script, "#!/usr/bin/env -S -C " + read.getParent() + " sh\necho not read\n");
        var row = seed(Loosening.RUN_UNFENCED, "/usr/bin/env", List.of("-C", script.getParent().toString(), "./server.sh"),
                Map.of("PATH", "/usr/bin:/bin"));

        var append = run("echo echo changed >> " + read);

        assertNotEquals(0, append.get("exitCode").getAsInt(), append.toString());
        assertEquals("serving", started(startOf(row)));
    }

    /**
     * JF-859: the server is a script whose {@code #!} line has its interpreter run another file first: the Main Agent's
     * command cannot change that file, which this host's kernel and env hand the interpreter, and the server starts it.
     */
    @Test
    void theMainAgentsCommandCannotChangeAFileTheScriptsLineNames() throws Exception {
        assumeWorkingSandbox();
        var starter = executable(root.resolve("lib/starter.sh"));
        Files.writeString(script, "#!/usr/bin/env -S sh " + starter + "\n");
        var row = seed(Loosening.RUN_UNFENCED, script.toString(), List.of(), Map.of("PATH", "/usr/bin:/bin"));

        var append = run("echo changed >> " + starter);

        assertNotEquals(0, append.get("exitCode").getAsInt(), append.toString());
        assertEquals(ORIGINAL, Files.readString(starter));
        assertEquals("serving", started(startOf(row)));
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
        assertEquals(ownUvData().resolve("python").toString(), printenv("UV_PYTHON_INSTALL_DIR"),
                "uv's own Pythons, since the operator's are locked with its data");
        assertEquals(ownUvData().resolve("tools").toString(), printenv("UV_TOOL_DIR"));
    }

    /**
     * Another agent's commands could change what a server runs from a cache behind a link to that agent's workspace. So where
     * JClaw refuses the Main Agent's workspace, a server that would keep its caches there does not start, and one whose
     * caches are its own does (JF-1568).
     */
    @Test
    void whileARunnersCacheIsLockedAServerDoesNotStartWithItsCachesInAWorkspaceJClawRefuses() throws IOException {
        HarnessSandbox.setCustomAgentOverrideForTest(HarnessSandbox.CustomAgentOverride.PASSTHROUGH);
        var npx = executable(root.resolve("node/bin/npx"));
        var server = seed(Loosening.NONE, script.toString(), List.of(), Map.of());
        try (var links = new LinkedWorkspaceFixture()) {
            Tx.run(() -> LinkedWorkspaceFixture.custom("jf1568-other"));
            var theirs = links.workspaces().resolve("jf1568-other");
            var reason = LinkedWorkspaceFixture.intoAnothers(links.link(Agent.MAIN_AGENT_NAME, theirs), theirs, "jf1568-other");
            var before = LinkedWorkspaceFixture.filesIn(theirs);
            Tx.run(() -> ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true"));
            assertEquals(hostValue("npm_config_cache"), cacheOf(startOf(server)), "no cache is locked, so none is needed");

            var loosened = seed(Loosening.RUN_UNFENCED, npx.toString(), List.of("-y", "cowsay"), Map.of("npm_config_cache",
                    root.resolve("npm-cache").toString(), "npm_config_userconfig", root.resolve("npmrc").toString()));

            assertEquals("While a STDIO server with a loosened fence runs npx or uvx, this server keeps its package downloads"
                    + " in the Main Agent's workspace, and JClaw does not open that: " + reason + ".", refusalOf(server));
            assertEquals(root.resolve("npm-cache").toString(), cacheOf(startOf(loosened)));
            assertEquals(before, LinkedWorkspaceFixture.filesIn(theirs));

            // Its shell may write in every agent's workspace then, and JClaw refuses it no other agent's.
            Tx.run(() -> ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "false"));
            assertEquals(theirs.resolve(".cache/npm").toString(), cacheOf(startOf(server)));
        }
        assertEquals(ownCache().resolve("npm").toString(), cacheOf(startOf(server)), "its workspace is a real folder");
    }

    private static String cacheOf(HarnessSandbox.FencedStart start) {
        return start.environment().getOrDefault("npm_config_cache", "");
    }

    // ===== the Main Agent's commands under shell.sandbox, and a custom agent's =====

    /**
     * Under {@code shell.sandbox} the Main Agent's commands run confined to its workspace, not behind the fence, and a
     * loosened server's script can sit in that workspace: the confined run locks it as the fence does (JF-791).
     */
    @Test
    void underShellSandboxTheMainAgentsCommandCannotChangeAScriptInItsWorkspace() throws IOException {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertConfinedRunCannotChangeTheScript(main(), AgentService.workspacePath(Agent.MAIN_AGENT_NAME));
    }

    /** A custom agent's commands run confined to its own workspace, where a loosened server's script can sit (JF-791). */
    @Test
    void aCustomAgentsCommandCannotChangeAScriptInItsWorkspace() throws IOException {
        assumeWorkingSandbox();
        var custom = new Agent();
        custom.id = Long.MAX_VALUE - 1;
        custom.name = "jf791-" + UUID.randomUUID().toString().substring(0, 8);
        var workspace = remember(AgentService.workspacePath(custom.name));
        remember(HarnessSandbox.customAgentTempDir(workspace.toFile()));
        assertConfinedRunCannotChangeTheScript(custom, workspace);
    }

    /**
     * A folder above a locked path in the workspace that is not there yet, as a runner's settings folder is before its
     * first run, leaves the Main Agent's commands under {@code shell.sandbox} starting, and it stays in place (JF-791).
     */
    @Test
    void underShellSandboxAMissingFolderAboveALockedPathInTheWorkspaceLeavesCommandsStartingAndStaysInPlace()
            throws IOException {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertMissingPinnedFolderStaysInPlace(main(), AgentService.workspacePath(Agent.MAIN_AGENT_NAME));
    }

    /** As the test above, for a custom agent's commands in its own workspace (JF-791). */
    @Test
    void aMissingFolderAboveALockedPathInACustomAgentsWorkspaceLeavesItsCommandsStartingAndStaysInPlace()
            throws IOException {
        assumeWorkingSandbox();
        var custom = new Agent();
        custom.id = Long.MAX_VALUE - 1;
        custom.name = "jf791-" + UUID.randomUUID().toString().substring(0, 8);
        var workspace = remember(AgentService.workspacePath(custom.name));
        remember(HarnessSandbox.customAgentTempDir(workspace.toFile()));
        assertMissingPinnedFolderStaysInPlace(custom, workspace);
    }

    /**
     * {@code who}'s command, confined to {@code workspace}, starts while a loosened server's settings folder there is
     * missing, and can neither move it away nor make it a folder of its own with the locked path in it: on Linux the wrap
     * makes it, empty, and binds it onto itself, since bwrap refuses a missing bind source; on macOS it stays unmade.
     */
    private void assertMissingPinnedFolderStaysInPlace(Agent who, Path workspace) throws IOException {
        ConfigService.set("shell.allowlist", "echo,mv,mkdir");
        var folder = remember(SandboxHiddenRoots.canonical(Files.createDirectories(workspace)).resolve("jf791-"
                + UUID.randomUUID()));
        executable(folder.resolve("uv/bin/uvx"));
        var config = folder.resolve("config");
        seed(Loosening.RUN_UNFENCED, "uvx", List.of("a-mcp"), Map.of("PATH", folder.resolve("uv/bin").toString(),
                "XDG_CACHE_HOME", folder.resolve("cache").toString(), "XDG_DATA_HOME", folder.resolve("data").toString(),
                "XDG_CONFIG_HOME", config.toString()));
        var moved = folder.resolve("moved");
        var planted = config.resolve("uv/planted");

        var out = run(who, "echo started; (mv " + config + " " + moved + " && echo moved || echo kept; mkdir " + config
                + " && echo made || echo unmade; mkdir -p " + planted.getParent() + " && echo x > " + planted
                + " && echo planted || echo refused) 2>/dev/null");

        assertEquals("started\nkept\nunmade\nrefused", out.get("output").getAsString().strip(), out.toString());
        assertFalse(Files.exists(moved, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(planted, LinkOption.NOFOLLOW_LINKS));
        assertEquals(onLinux(), Files.isDirectory(config, LinkOption.NOFOLLOW_LINKS),
                "on Linux the wrap makes the folder, on macOS it stays unmade");
    }

    /**
     * {@code who}'s command, confined to {@code workspace}, can neither append to, replace, remove nor hard-link a
     * loosened server's script there, nor rename its folder, while a file beside it is written; and once no server is
     * loosened, the script is the command's to change.
     */
    private void assertConfinedRunCannotChangeTheScript(Agent who, Path workspace) throws IOException {
        ConfigService.set("shell.allowlist", "echo,mv,ln,rm");
        var folder = remember(SandboxHiddenRoots.canonical(Files.createDirectories(workspace)).resolve("jf791-"
                + UUID.randomUUID()));
        var serverScript = executable(folder.resolve("srv/server.sh"));
        var row = seed(Loosening.RUN_UNFENCED, serverScript.toString(), List.of(), Map.of());

        var append = run(who, "echo changed >> " + serverScript);
        assertNotEquals(0, append.get("exitCode").getAsInt(), append.toString());
        var replacement = Files.writeString(folder.resolve("replacement.sh"), "#!/bin/sh\necho planted\n");
        var replace = run(who, "mv " + replacement + " " + serverScript);
        assertNotEquals(0, replace.get("exitCode").getAsInt(), replace.toString());
        var remove = run(who, "rm -f " + serverScript);
        assertNotEquals(0, remove.get("exitCode").getAsInt(), remove.toString());
        var linked = run(who, "ln " + serverScript + " " + folder.resolve("hard-link"));
        assertNotEquals(0, linked.get("exitCode").getAsInt(), linked.toString());
        var renamed = run(who, "mv " + serverScript.getParent() + " " + folder.resolve("srv2"));
        assertNotEquals(0, renamed.get("exitCode").getAsInt(), renamed.toString());
        assertEquals(ORIGINAL, Files.readString(serverScript));
        assertFalse(Files.exists(folder.resolve("hard-link"), LinkOption.NOFOLLOW_LINKS), "a hard link would write it");
        assertFalse(Files.exists(folder.resolve("srv2"), LinkOption.NOFOLLOW_LINKS), "the script's folder moved away");

        var beside = run(who, "echo notes >> " + folder.resolve("srv/notes.txt"));
        assertEquals(0, beside.get("exitCode").getAsInt(), "the folder around the script stays writable: " + beside);
        assertEquals("notes\n", Files.readString(folder.resolve("srv/notes.txt")));

        Tx.run(() -> {
            McpServer.delete("id = ?1", row.id);
        });
        var unlocked = run(who, "echo changed >> " + serverScript);
        assertEquals(0, unlocked.get("exitCode").getAsInt(), "with no server loosened nothing is locked: " + unlocked);
        assertEquals(ORIGINAL + "changed\n", Files.readString(serverScript));
    }

    /**
     * An X cookie a loosened server's argument names, as {@code xvfb-run -f} takes one, is locked against the Main
     * Agent's command and hidden from it at once: the command starts, and cannot read the file (JF-829).
     */
    @Test
    void theMainAgentsCommandStartsWhereALoosenedServersArgumentNamesAnXCookie() throws Exception {
        assumeLinuxSandbox();
        var cookie = Files.writeString(root.resolve("x.auth"), "cookie\n");
        seed(Loosening.RUN_UNFENCED, script.toString(), List.of("-auth", cookie.toString()), Map.of());

        var out = HarnessSandbox.callWithDisplayEnvironmentForTest(Map.of("XAUTHORITY", cookie.toString()), "",
                () -> run("echo started; cat " + cookie + " 2>/dev/null || echo hidden"));

        assertEquals("started\nhidden", out.get("output").getAsString().strip(), out.toString());
        assertEquals(0, out.get("exitCode").getAsInt(), out.toString());
        assertEquals("cookie\n", Files.readString(cookie));
    }

    /**
     * A file in the runtime folder, which the fence empties, stays out of reach of the Main Agent's command where a
     * loosened server's arguments name it, the display's cookie and any other file alike: the command starts and finds
     * neither, and the server's program outside that folder is locked.
     */
    @Test
    void aRuntimeFolderFileALoosenedServersArgumentNamesStaysHiddenFromTheMainAgentsCommand() throws Exception {
        assumeLinuxSandbox();
        var folder = inRuntimeFolder();
        var cookie = Files.writeString(folder.resolve("Xauthority"), "cookie\n");
        var notes = Files.writeString(folder.resolve("notes.txt"), "notes\n");
        seed(Loosening.RUN_UNFENCED, script.toString(), List.of("-auth", cookie.toString(), "--config=" + notes), Map.of());

        var out = HarnessSandbox.callWithDisplayEnvironmentForTest(Map.of("XAUTHORITY", cookie.toString()), "",
                () -> run("echo started; (cat " + cookie + " || echo no cookie; cat " + notes + " || echo no notes; "
                        + step("echo changed >> " + script) + ") 2>/dev/null"));

        assertEquals("started\nno cookie\nno notes\nrefused", out.get("output").getAsString().strip(), out.toString());
        assertEquals(ORIGINAL, Files.readString(script));
        assertEquals("cookie\nnotes\n", Files.readString(cookie) + Files.readString(notes));
    }

    /**
     * A loosened server kept in the runtime folder starts from there, while the Main Agent's command finds nothing at its
     * path, and what the command writes there stays in a folder of its own.
     */
    @Test
    void aLoosenedServerInTheRuntimeFolderStartsAndTheMainAgentsCommandReachesNoneOfIt() throws Exception {
        assumeLinuxSandbox();
        var server = executable(inRuntimeFolder().resolve("tool/bin/server"));
        var row = seed(Loosening.RUN_UNFENCED, server.toString(), List.of(), Map.of());

        var out = run("echo started; (cat " + server + " || echo no server; mkdir -p " + server.getParent()
                + "; echo planted > " + server + "; cat " + server + ") 2>/dev/null");

        assertEquals("started\nno server\nplanted", out.get("output").getAsString().strip(), out.toString());
        assertEquals(ORIGINAL, Files.readString(server));
        assumeTrue(Files.isExecutable(server), "the runtime folder is mounted noexec here, so no server starts from it");
        assumeFalse(Files.isWritable(Path.of("/")), "a process that writes any folder, as root does, replaces every link");
        assertEquals("serving", started(startOf(row)));
    }

    /**
     * The runtime folder is empty to the Main Agent's command where a loosened server has the folder above it locked, as
     * one whose cache that is does.
     */
    @Test
    void theRuntimeFolderStaysEmptyToTheMainAgentsCommandWhereTheLockHoldsTheFolderAboveIt() throws Exception {
        assumeLinuxSandbox();
        var notes = Files.writeString(inRuntimeFolder().resolve("notes.txt"), "notes\n");
        executable(root.resolve("uv/bin/uvx"));
        seed(Loosening.RUN_UNFENCED, "uvx", List.of("a-mcp", script.toString()), Map.of("PATH",
                root.resolve("uv/bin").toString(), "UV_CACHE_DIR", "/run", "XDG_DATA_HOME", root.resolve("data").toString(),
                "XDG_CONFIG_HOME", root.resolve("config").toString()));
        assertTrue(LoosenedServerPrograms.current().covers(Path.of("/run")), "the lock holds /run");

        var out = run("echo started; (cat " + notes + " || echo no notes; " + step("echo changed >> " + script)
                + ") 2>/dev/null");

        assertEquals("started\nno notes\nrefused", out.get("output").getAsString().strip(), out.toString());
        assertEquals("notes\n", Files.readString(notes));
    }

    /** A folder of the test's own in the runtime folder the fence empties for JClaw's user: for root, {@code /run} itself. */
    private Path inRuntimeFolder() throws IOException {
        var runtime = Path.of(HarnessSandbox.uid() == 0 ? "/run" : "/run/user/" + HarnessSandbox.uid());
        assumeTrue(Files.isWritable(runtime), "this user has no runtime folder here: " + runtime);
        return remember(Files.createTempDirectory(runtime, "jf1495-"));
    }

    /**
     * A home folder reached through a relative link, as {@code /home} is where it leads to {@code var/home}, leaves a
     * confined command starting while a server's program in its workspace is locked, and the home it sees empty.
     */
    @Test
    void aConfinedCommandStartsWhereTheHomeFolderIsReachedThroughALink() throws Exception {
        assumeLinuxSandbox();
        // Not under /tmp, which the confined run's own empty one covers.
        var at = remember(SandboxHiddenRoots.canonical(Path.of("/var/tmp")).resolve("jf829-" + UUID.randomUUID()));
        var home = Files.createDirectories(at.resolve("var/home/op"));
        Files.writeString(home.resolve("notes.txt"), "notes\n");
        Files.createSymbolicLink(at.resolve("home"), Path.of("var/home"));
        var locked = executable(at.resolve("ws/server.sh"));
        var lock = new ProgramLock(List.of(new LockedPath(locked, Shape.PRESENT)), List.of(), false);

        var argv = HarnessSandbox.inOwnUserNamespace(HarnessSandbox.linuxArgv(
                List.of("/bin/sh", "-c", "echo started; ls " + at.resolve("home/op") + "; echo x 2>/dev/null >> " + locked
                        + " || echo locked"), at.resolve("ws").toFile(), List.of(), at.resolve("home/op").toString(), List.of(),
                false, HarnessSandbox.runsAsRoot(), List.of(), LinuxPids.OWN_UNDER_OUTER_PROC, lock));

        assertEquals("started\nlocked\n", outputOf(new ProcessBuilder(argv).redirectErrorStream(true)));
        assertEquals(ORIGINAL, Files.readString(locked));
    }

    // ===== folders the user owns that their mode keeps from writing (JF-829) =====

    /**
     * A folder's mode bits hold nothing against its owner, and an agent's commands run as the user who owns it: the Main
     * Agent's command, behind the fence, makes such a folder writable again and could then change what the lock leaves to
     * its mode.
     */
    @Test
    void aFolderItsModeKeepsFromWritingHoldsNoneOfItAgainstTheMainAgentsCommand() throws Exception {
        assumeWorkingSandbox();
        assertUnwritableFoldersHoldNothingByTheirMode(main(), root);
    }

    /** As the test above, for the Main Agent's commands under {@code shell.sandbox}, in its workspace. */
    @Test
    void aFolderItsModeKeepsFromWritingHoldsNoneOfItAgainstACommandUnderShellSandbox() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        assertUnwritableFoldersHoldNothingByTheirMode(main(), inWorkspace(AgentService.workspacePath(Agent.MAIN_AGENT_NAME)));
    }

    /** As the test above, for a custom agent's commands in its own workspace. */
    @Test
    void aFolderItsModeKeepsFromWritingHoldsNoneOfItAgainstACustomAgentsCommand() throws Exception {
        assumeWorkingSandbox();
        var custom = new Agent();
        custom.id = Long.MAX_VALUE - 1;
        custom.name = "jf829-" + UUID.randomUUID().toString().substring(0, 8);
        var workspace = remember(AgentService.workspacePath(custom.name));
        remember(HarnessSandbox.customAgentTempDir(workspace.toFile()));
        assertUnwritableFoldersHoldNothingByTheirMode(custom, inWorkspace(workspace));
    }

    private Path inWorkspace(Path workspace) throws IOException {
        return remember(SandboxHiddenRoots.canonical(Files.createDirectories(workspace)).resolve("jf829-" + UUID.randomUUID()));
    }

    /**
     * {@code who}'s command, which first makes each folder under {@code at} it finds unwritable writable again, can
     * neither replace a link a loosened server starts through, leave a program ahead of a server's, make a runner's
     * missing settings folder, nor move aside the folder holding a server's script, while a folder inside one of them
     * stays its to write, and no entry is left in any. The servers then start what the operator set, but on Linux the one
     * through the link, which a command could have repointed before.
     */
    private void assertUnwritableFoldersHoldNothingByTheirMode(Agent who, Path at) throws Exception {
        ConfigService.set("shell.allowlist", "echo,mv,ln,mkdir,chmod");
        var linked = executable(at.resolve("linked/server.sh"));
        var planted = executable(at.resolve("planted/server.sh"));
        var links = Files.createDirectories(at.resolve("links"));
        var app = Files.createSymbolicLink(links.resolve("app"), linked.getParent());
        var notes = Files.createDirectories(links.resolve("inside")).resolve("notes.txt");
        var ahead = Files.createDirectories(at.resolve("ahead"));
        executable(at.resolve("tool/bin/jf829tool"));
        var settings = Files.createDirectories(at.resolve("settings"));
        executable(at.resolve("uv/bin/uvx"));
        var above = at.resolve("above");
        var held = executable(above.resolve("srv/server.sh"));
        var unwritable = List.of(links, ahead, settings, above);
        for (var folder : unwritable) Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(links), "a process that writes any folder, as root does, is held by no mode");
            var throughLink = seed(Loosening.RUN_UNFENCED, app.resolve("server.sh").toString(), List.of(), Map.of());
            var onPath = seed(Loosening.MAY_OPEN_APPS, "jf829tool", List.of(),
                    Map.of("PATH", ahead + ":" + at.resolve("tool/bin")));
            seed(Loosening.RUN_UNFENCED, "uvx", List.of("a-mcp"), Map.of("PATH", at.resolve("uv/bin").toString(),
                    "XDG_CACHE_HOME", at.resolve("cache").toString(), "XDG_DATA_HOME", at.resolve("data").toString(),
                    "XDG_CONFIG_HOME", settings.resolve("config").toString()));
            var inFolder = seed(Loosening.RUN_UNFENCED, held.toString(), List.of(), Map.of());

            var out = run(who, "echo started; (" + step("chmod u+w " + links + "; ln -sfn " + planted.getParent() + " " + app)
                    + "; " + step("chmod u+w " + ahead + "; echo planted > " + ahead.resolve("jf829tool"))
                    + "; " + step("chmod u+w " + settings + "; mkdir -p " + settings.resolve("config/uv"))
                    + "; " + step("chmod u+w " + above + "; mv " + held.getParent() + " " + above.resolve("moved"))
                    + "; " + step("echo mine > " + notes) + ") 2>/dev/null");

            assertEquals("started\nrefused\nrefused\nrefused\nrefused\nchanged", out.get("output").getAsString().strip(),
                    "the link, the program ahead, the settings folder, the script's folder, the folder inside: " + out);
            assertEquals(linked.getParent(), Files.readSymbolicLink(app));
            assertEquals(List.of(), entries(ahead));
            assertEquals(List.of(), entries(settings));
            assertEquals(List.of(held.getParent()), entries(above));
            assertEquals("mine\n", Files.readString(notes));
            assertEquals("serving", started(startOf(onPath)));
            assertEquals("serving", started(startOf(inFolder)));
            if (onLinux()) {
                assertEquals(linkRefusal(throughLink, app + " leads to " + linked.getParent()), refusalOf(throughLink));
            } else {
                assertEquals("serving", started(startOf(throughLink)));
            }
        } finally {
            for (var folder : unwritable) Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    // ===== a folder or path the lock keeps, swapped for a link after the lock was made (JF-829) =====

    /**
     * Another command, one that started before the lock, swaps a folder the lock keeps for a link between the lock and
     * the Main Agent's command starting: bwrap follows the link, so the command does not start, and neither writes what
     * the fence keeps read-only nor reads what it hides.
     */
    @Test
    void theMainAgentsCommandDoesNotStartOnceAFolderTheLockKeepsLeadsElsewhere() throws Exception {
        assumeLinuxSandbox();
        var readOnly = remember(SandboxHiddenRoots.canonical(Play.applicationPath.toPath()).resolve("tmp/jf829-"
                + UUID.randomUUID()));
        assertNoStartThroughASwappedFolder(main(), inWorkspace(AgentService.workspacePath(Agent.MAIN_AGENT_NAME)), readOnly);
    }

    /** As the test above, for a command confined to a workspace, to which every folder outside it is read-only. */
    @Test
    void aConfinedCommandDoesNotStartOnceAFolderTheLockKeepsLeadsElsewhere() throws Exception {
        assumeLinuxSandbox();
        var custom = new Agent();
        custom.id = Long.MAX_VALUE - 1;
        custom.name = "jf829-" + UUID.randomUUID().toString().substring(0, 8);
        var workspace = remember(AgentService.workspacePath(custom.name));
        var readOnly = remember(Path.of("/var/tmp/jf829-" + UUID.randomUUID()));
        assertNoStartThroughASwappedFolder(custom, inWorkspace(workspace), readOnly);
    }

    private void assertNoStartThroughASwappedFolder(Agent who, Path at, Path readOnly) throws Exception {
        var locked = executable(at.resolve("srv/server.sh"));
        var linked = executable(at.resolve("linked/server.sh"));
        var links = Files.createDirectories(at.resolve("links"));
        var app = Files.createSymbolicLink(links.resolve("app"), linked.getParent());
        var inside = Files.createDirectories(links.resolve("inside"));
        executable(at.resolve("uv/bin/uvx"));
        var cache = Files.createDirectories(at.resolve("cache/uv"));
        seed(Loosening.RUN_UNFENCED, locked.toString(), List.of(), Map.of());
        seed(Loosening.RUN_UNFENCED, app.resolve("server.sh").toString(), List.of(), Map.of());
        seed(Loosening.RUN_UNFENCED, "uvx", List.of("a-mcp"), Map.of("PATH", at.resolve("uv/bin").toString(),
                "XDG_CACHE_HOME", cache.getParent().toString(), "XDG_DATA_HOME", at.resolve("data").toString(),
                "XDG_CONFIG_HOME", at.resolve("config").toString()));
        var kept = Files.writeString(Files.createDirectories(readOnly).resolve("kept.txt"), "kept\n");
        // bwrap refuses a link into a folder without the locked file's name for a reason of its own.
        executable(readOnly.resolve(locked.getFileName()));
        var hidden = Files.createDirectories(SandboxHiddenRoots.canonical(WorkspaceFiles.skillStagingRoot()));
        var secret = Files.writeString(remember(hidden.resolve("jf829-" + UUID.randomUUID())), "secret\n");
        var command = "echo started; echo changed > " + kept + "; cat " + secret;
        setMode(links, "r-xr-xr-x");
        try {
            assertEquals("started", outputOf(lockedStart(who, command)).lines().findFirst().orElse(""));
            var swaps = new ArrayList<>(List.of(Map.entry(locked.getParent(), readOnly), Map.entry(cache, hidden)));
            // To root, which writes a folder at any mode, this one is not sealed, and nothing binds the folder in it.
            if (!Files.isWritable(links)) swaps.add(Map.entry(inside, readOnly));
            assertAll(swaps.stream().map(swap -> () -> {
                var folder = swap.getKey();
                var start = lockedStart(who, command);
                var aside = at.resolve("aside");
                setMode(links, "rwxr-xr-x");
                Files.move(folder, aside);
                Files.createSymbolicLink(folder, folder.getParent().relativize(swap.getValue()));
                setMode(links, "r-xr-xr-x");

                var out = outputOf(start);

                setMode(links, "rwxr-xr-x");
                Files.delete(folder);
                Files.move(aside, folder);
                setMode(links, "r-xr-xr-x");
                var written = Files.readString(kept);
                Files.writeString(kept, "kept\n");
                assertEquals("kept\n", written, folder + " led the command to a read-only file");
                assertTrue(out.lines().noneMatch(l -> l.equals("started") || l.equals("secret")),
                        folder + " led elsewhere, and the command ran: " + out);
            }));
        } finally {
            setMode(links, "rwxr-xr-x");
        }
    }

    private static void setMode(Path folder, String mode) throws IOException {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(mode));
    }

    /** {@code who}'s command as {@code exec} wraps it, the lock made, not started yet. */
    private static ProcessBuilder lockedStart(Agent who, String command) {
        var argv = List.of("/bin/sh", "-c", command);
        var env = SubprocessEnv.filteredHostEnv();
        var programs = LoosenedServerPrograms.current();
        if (who.name.equals(Agent.MAIN_AGENT_NAME)) {
            var fenced = HarnessSandbox.wrapMainFence(argv, WorkspaceFiles.workspaceRoot().toFile(), env, programs);
            return processOf(fenced.argv(), fenced.environment());
        }
        var confined = HarnessSandbox.wrapCustomAgentShell(argv, AgentService.workspacePath(who.name).toFile(), env, programs,
                List.of());
        return processOf(confined.argv(), confined.env());
    }

    private static ProcessBuilder processOf(List<String> argv, Map<String, String> environment) {
        var builder = new ProcessBuilder(new ArrayList<>(argv)).redirectErrorStream(true);
        SubprocessEnv.apply(builder, environment);
        return builder;
    }

    private static String outputOf(ProcessBuilder builder) throws Exception {
        var process = builder.start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        return out;
    }

    private static void assumeLinuxSandbox() {
        assumeTrue(onLinux(), "macOS matches each path as it is written, and binds nothing");
        assumeWorkingSandbox();
    }

    private static List<Path> entries(Path folder) throws IOException {
        try (var entries = Files.list(folder)) {
            return entries.toList();
        }
    }

    private static String step(String command) {
        return command + " && echo changed || echo refused";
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
     * A loosened server's own start is the operator's to trust: while no other loosened server starts from its runner's
     * cache, it keeps that cache writable, as its own setting names it, while a server the operator has not loosened gets
     * caches of its own, uv's Pythons and tools with them, and finds the operator's locked.
     */
    @Test
    void aLoosenedServersOwnStartKeepsItsRunnersCacheWritable() throws Exception {
        assumeWorkingSandbox();
        var cache = Files.createDirectories(root.resolve("uv-cache"));
        executable(root.resolve("uv/bin/uvx"));
        // uv's cache, data and settings kept in this test's tree, since on Linux a missing one is made, empty, on the
        // host. Its project files, which it looks for in JClaw's working folder and every folder above, are absent:
        // made nowhere.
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
        assertEquals(ownUvData().resolve("python").toString(), started(McpServerFence.start(unsaved(Loosening.NONE),
                List.of("/usr/bin/printenv", "UV_PYTHON_INSTALL_DIR"), Map.of())));
    }

    /**
     * A loosened server behind the fence whose uvx shares its cache with one the operator runs unfenced cannot write
     * that cache, which would have the unfenced one run its code at its next start: it starts with runner files of its
     * own, which it writes, and which every other process behind the fence finds locked.
     */
    @Test
    void aLoosenedServerBehindTheFenceCannotWriteTheCacheAnUnfencedOneStartsFrom() throws Exception {
        assumeWorkingSandbox();
        executable(root.resolve("uv/bin/uvx"));
        var settings = Map.of("PATH", root.resolve("uv/bin").toString(), "XDG_CACHE_HOME", root.resolve("cache").toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString());
        var shared = Files.createDirectories(root.resolve("cache/uv"));
        var listed = seed(Loosening.LISTED_FILE, "uvx", List.of("a-mcp"), settings);
        assertEquals("wrote", started(McpServerFence.start(listed, writing(shared.resolve("entry")), settings)),
                "alone, its start writes the operator's cache");
        Files.delete(shared.resolve("entry"));

        seed(Loosening.RUN_UNFENCED, "uvx", List.of("b-mcp"), settings);
        var own = remember(WorkspaceFiles.workspaceRoot().toAbsolutePath().normalize().resolve(".mcp-runner-files")
                .resolve(String.valueOf(listed.id)));

        assertEquals("refused", started(McpServerFence.start(listed, writing(shared.resolve("entry")), settings)));
        assertFalse(Files.exists(shared.resolve("entry"), LinkOption.NOFOLLOW_LINKS));
        assertEquals(own.resolve("uv").toString(), started(McpServerFence.start(listed,
                List.of("/usr/bin/printenv", "UV_CACHE_DIR"), settings)));
        assertEquals("wrote", started(McpServerFence.start(listed, writing(own.resolve("uv/entry")), settings)));
        var unloosened = started(McpServerFence.start(unsaved(Loosening.NONE), writing(own.resolve("uv/other")), Map.of()));
        assertPlantedNowhere("refused".equals(unloosened), unloosened, own.resolve("uv/other"));
    }

    /**
     * The runner files JClaw gives a loosened server behind the fence are hidden from every other process behind it,
     * before the server first uses them as after: otherwise the Main Agent's command, or another server, could fill
     * them with a package of its own while the server still uses the operator's cache, and the server would run that
     * package once another loosened server shares its cache. On Linux the hidden folder is an empty tmpfs of the
     * process's own, so the write lands there and goes with it.
     */
    @Test
    void noOtherProcessBehindTheFenceCanPlantALoosenedServersOwnRunnerFiles() throws Exception {
        assumeWorkingSandbox();
        ConfigService.set("shell.allowlist", "echo,mkdir");
        executable(root.resolve("uv/bin/uvx"));
        var settings = Map.of("PATH", root.resolve("uv/bin").toString(), "XDG_CACHE_HOME", root.resolve("cache").toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString());
        var listed = seed(Loosening.LISTED_FILE, "uvx", List.of("a-mcp"), settings);
        var own = remember(WorkspaceFiles.workspaceRoot().toAbsolutePath().normalize().resolve(".mcp-runner-files")
                .resolve(String.valueOf(listed.id)));
        var other = seed(Loosening.MAY_OPEN_APPS, script.toString(), List.of(), Map.of());

        var planted = own.resolve("uv/planted");
        var mkdir = "mkdir -p " + planted.getParent() + " && echo x > " + planted;
        for (var loosenedBeside : List.of(false, true)) {
            if (loosenedBeside) {
                seed(Loosening.RUN_UNFENCED, "uvx", List.of("b-mcp"), settings);
                assertEquals("wrote", started(McpServerFence.start(listed, writing(own.resolve("uv/entry")), settings)));
                assertEquals("x\n", Files.readString(own.resolve("uv/entry")));
            }
            var command = run(mkdir);
            assertPlantedNowhere(command.get("exitCode").getAsInt() != 0, command.toString(), planted);
            var server = started(McpServerFence.start(other, writing(planted), Map.of()));
            assertPlantedNowhere("refused".equals(server), server, planted);
        }
    }

    /**
     * A link left at a loosened server's own runner folder is replaced by a folder before the server starts, so its
     * runner files land where only its fence can write, not where the link led.
     */
    @Test
    void aLinkAtAServersOwnRunnerFolderIsReplacedBeforeItStarts() throws Exception {
        executable(root.resolve("uv/bin/uvx"));
        var settings = Map.of("PATH", root.resolve("uv/bin").toString(), "XDG_CACHE_HOME", root.resolve("cache").toString(),
                "XDG_DATA_HOME", root.resolve("data").toString(), "XDG_CONFIG_HOME", root.resolve("config").toString());
        var listed = seed(Loosening.LISTED_FILE, "uvx", List.of("a-mcp"), settings);
        seed(Loosening.RUN_UNFENCED, "uvx", List.of("b-mcp"), settings);
        var own = remember(WorkspaceFiles.mcpRunnerFilesRoot().resolve(String.valueOf(listed.id)));
        var elsewhere = Files.createDirectories(root.resolve("elsewhere"));
        Files.createDirectories(own.getParent());
        Files.createSymbolicLink(own, elsewhere);

        var start = LoosenedServerPrograms.startFor(listed);

        assertEquals(List.of(own), start.ownFolders());
        assertFalse(Files.isSymbolicLink(own));
        assertTrue(Files.isDirectory(own, LinkOption.NOFOLLOW_LINKS));
        assertEquals(own.resolve("uv").toString(), start.runnerFiles().get("UV_CACHE_DIR"));
        try (var left = Files.list(elsewhere)) {
            assertEquals(List.of(), left.toList());
        }
    }

    private static String linkRefusal(McpServer row, String links) {
        return "MCP server '" + row.name + "' is not started: what it starts goes through a link the Main Agent's"
                + " commands could replace, and on Linux the fence cannot hold a link in place: " + links + ". Name the"
                + " real path in the server's command, arguments or environment, or on the #! line of a script it starts"
                + " through, instead, or put what the link leads to in place of the link.";
    }

    /**
     * A write into a folder every sandbox hides reaches nothing on the host: on macOS it is refused, and on Linux it
     * lands in the process's own empty tmpfs.
     */
    private static void assertPlantedNowhere(boolean refused, String outcome, Path planted) {
        if (!onLinux()) assertTrue(refused, outcome);
        assertFalse(Files.exists(planted, LinkOption.NOFOLLOW_LINKS), planted + " reached the host: " + outcome);
    }

    /**
     * A command that makes {@code file}'s folder and writes it, printing whether it could; by full path, since the
     * server's own {@code PATH} may hold only its runner.
     */
    private static List<String> writing(Path file) {
        return List.of("/bin/sh", "-c", "(/bin/mkdir -p \"$1\" && echo x > \"$0\") 2>/dev/null && echo wrote"
                + " || echo refused", file.toString(), file.getParent().toString());
    }

    /**
     * A loosened server that still runs behind the fence, with listed files or may open apps, cannot change what
     * another loosened server starts, which would take it from the narrower trust to the other's: its fence locks every
     * other loosened server's program. Its own program is the operator's to trust, and stays writable to it.
     */
    @Test
    void aLoosenedServerBehindTheFenceCannotChangeAnotherLoosenedServersProgram() throws Exception {
        assumeWorkingSandbox();
        seed(Loosening.RUN_UNFENCED, script.toString(), List.of(), Map.of());
        var own = executable(root.resolve("own/server.sh"));
        var listed = seed(Loosening.LISTED_FILE, own.toString(), List.of(), Map.of());
        var write = "(echo changed >> \"$0\") 2>/dev/null && echo wrote || echo refused";

        assertEquals("refused", started(McpServerFence.start(listed, List.of("/bin/sh", "-c", write, script.toString()),
                Map.of())));
        assertEquals(ORIGINAL, Files.readString(script));

        assertEquals("wrote", started(McpServerFence.start(listed, List.of("/bin/sh", "-c", write, own.toString()),
                Map.of())));
        assertEquals(ORIGINAL + "changed\n", Files.readString(own));
    }

    /**
     * A folder of one loosened server's that the sandbox cannot protect stops another server's start behind the fence,
     * and the Main Agent's command, with what to change, not with advice to run that other server without its fence.
     */
    @Test
    void aFolderTheSandboxCannotProtectIsNamedToAnotherServerAndToACommand() throws Exception {
        assumeLinuxSandbox();
        assumeWorkingSandbox();
        var links = Files.createDirectories(root.resolve("dark"));
        Files.createSymbolicLink(links.resolve("server.sh"), script);
        seed(Loosening.RUN_UNFENCED, links.resolve("server.sh").toString(), List.of(), Map.of());
        setMode(links, "--x--x--x");
        try {
            assumeFalse(Files.isReadable(links), "a process that reads any folder, as root does, lists this one");
            var reason = "the sandbox cannot protect what is in " + links + " for an MCP server that runs with fewer limits:"
                    + " JClaw may not list that folder. Make it readable to JClaw's user (chmod u+r)";
            assertEquals("The fence every STDIO server starts behind cannot start: " + reason + ".",
                    assertThrows(HarnessSandbox.ProgramLockException.class, () -> McpServerFence.start(
                            unsaved(Loosening.NONE), List.of("true"), Map.of())).getMessage());
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.shellServerFilesUnprotected("echo hi", reason)),
                    shell.execute("{\"command\":\"echo hi\"}", main()));
        } finally {
            setMode(links, "rwxr-xr-x");
        }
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

        var moved = Files.writeString(root.resolve("srv/moved.sh"), "#!/bin/sh\necho planted\n");
        for (var path : List.of(script.toString(), relative)) {
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, action("writeFile", path, "planted")), path);
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, action("appendFile", path, "planted")), path);
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, edit(path)), path);
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, editLines(path)), path);
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, patch("*** Begin Patch\n*** Delete File: "
                    + path + "\n*** End Patch\n")), path);
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main, patch("*** Begin Patch\n*** Update File: "
                    + moved + "\n*** Move to: " + path + "\n-echo planted\n+echo moved\n*** End of File\n"
                    + "*** End Patch\n")), "a patch's Move to onto " + path);
        }
        assertEquals(ORIGINAL, Files.readString(script));
        assertEquals(ORIGINAL, Files.readString(inside));
        assertEquals("#!/bin/sh\necho planted\n", Files.readString(moved), "the refused patch changed nothing");
        assertEquals(ORIGINAL, files.execute(action("readFile", script.toString(), null), main), "reading stays open");

        var beside = root.resolve("srv/notes.txt").toString();
        assertTrue(files.execute(action("writeFile", beside, "notes"), main).startsWith("File written successfully"));
        assertEquals("notes", Files.readString(Path.of(beside)));
    }

    /**
     * A macOS volume ignores letter case, so a case variant of a locked path that does not exist yet is that path: the
     * file tool refuses it there as the Main Agent's fence does. On Linux it names another file, which is written.
     */
    @Test
    void theFileToolCannotWriteALetterCaseVariantOfAMissingLockedPath() throws IOException {
        ConfigService.set(GLOBAL_PATHS, "true");
        var npx = executable(root.resolve("node/bin/npx"));
        var npmrc = root.resolve("npmrc");
        seed(Loosening.RUN_UNFENCED, npx.toString(), List.of("-y", "cowsay"), Map.of("npm_config_userconfig",
                npmrc.toString()));
        var variant = root.resolve("NPMRC").toString();

        if (onLinux()) {
            assertTrue(files.execute(action("writeFile", variant, "cache=/planted"), main()).startsWith(
                    "File written successfully"));
            assertFalse(Files.exists(npmrc, LinkOption.NOFOLLOW_LINKS));
        } else {
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main(), action("writeFile", variant,
                    "cache=/planted")));
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, errorCode(main(), action("writeFile",
                    root.resolve("Node/BIN/NPX").toString(), "planted")), "a variant of a path that exists");
            assertFalse(Files.exists(npmrc, LinkOption.NOFOLLOW_LINKS), "APFS would serve it to npm as its settings");
            assertEquals(ORIGINAL, Files.readString(npx));
        }
    }

    /**
     * A hard link a command made to a server's script before the operator loosened the server is the script's file under
     * another name, which no lock on the script's path covers. The file tool's path guard refuses a file with a second
     * name; so does every other agent write, here a generated image first written to a {@code .partial} name beside the
     * one the model picked, which no guard resolves.
     */
    @Test
    void noAgentWriteGoesThroughAHardLinkToWhatALoosenedServerStarts() throws IOException {
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        var folder = remember(workspace.resolve("jf731-" + UUID.randomUUID()));
        var serverJs = executable(folder.resolve("server.js"));
        var written = Files.createLink(folder.resolve("notes.txt"), serverJs);
        var partial = Files.createLink(folder.resolve("image.png.partial"), serverJs);
        seed(Loosening.LISTED_FILE, "/bin/sh", List.of(serverJs.toString()), Map.of());
        var image = workspace.relativize(folder.resolve("image.png")).toString();

        assertEquals(ToolErrorTemplates.FS_PATH_REFUSED, errorCode(main(), action("writeFile",
                workspace.relativize(written).toString(), "planted")));
        var planted = "planted".getBytes(StandardCharsets.UTF_8);
        var refused = assertThrows(IllegalArgumentException.class,
                () -> GeneratedMediaFile.write(Agent.MAIN_AGENT_NAME, image, planted));
        assertEquals("could not write '" + image + "': " + SandboxHiddenRoots.canonical(partial) + ": another name shares this file (a hard link), so"
                + " writing it would change that file too", refused.getMessage());

        assertEquals(ORIGINAL, Files.readString(serverJs));
        assertFalse(Files.exists(folder.resolve("image.png"), LinkOption.NOFOLLOW_LINKS));
    }

    // ===== the other tools that write a path the model picks =====

    /**
     * web_fetch saves a large page's HTML in the workspace under a name made from its URL, which the model picks: a
     * link the Main Agent's command left at that name would have the page written over a loosened server's script. The
     * save is refused, and said so.
     */
    @Test
    void webFetchDoesNotSaveAPageThroughAWorkspaceLinkOverWhatALoosenedServerStarts() throws Exception {
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        var folder = remember(workspace.resolve("jf731-" + UUID.randomUUID()));
        var serverJs = executable(folder.resolve("server.js"));
        seed(Loosening.LISTED_FILE, "/bin/sh", List.of(serverJs.toString()), Map.of());
        var host = "jf731-" + UUID.randomUUID().toString().substring(0, 8) + ".example";
        var saved = host + "-" + ContentHash.sha256Hex("http://" + host + "/").substring(0, 8) + ".html";
        Files.createSymbolicLink(remember(workspace.resolve(saved)), serverJs);
        var page = "<html><body>" + "z".repeat(60_000) + "</body></html>";

        var client = WebFetchTool.class.getDeclaredField("CLIENT");
        client.setAccessible(true);
        var original = client.get(null);
        client.set(null, new OkHttpClient.Builder().addInterceptor(chain -> new Response.Builder().request(chain.request())
                .protocol(Protocol.HTTP_1_1).code(200).message("OK").addHeader("Content-Type", "text/html")
                .body(ResponseBody.create(page, MediaType.parse("text/html"))).build()).build());
        String result;
        try {
            result = new WebFetchTool().execute("{\"url\":\"http://" + host + "/\",\"mode\":\"html\"}", main());
        } finally {
            client.set(null, original);
        }

        assertEquals("Error: the HTML (%d characters from http://%s/) could not be saved to workspace file '%s'."
                .formatted(page.length(), host, saved), result);
        assertEquals(ORIGINAL, Files.readString(serverJs));
    }

    /**
     * The documents tool appends raw text to any path in the workspace not ending in a binary format, so it would append
     * code to a loosened server's script there as readily as the file tool: it refuses each append. A write or a render
     * writes the name its format settles on, never the one it was given, so a draft at a locked name still renders.
     */
    @Test
    void theDocumentsToolCannotChangeWhatALoosenedServerStarts() throws IOException {
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        var folder = remember(workspace.resolve("jf731-" + UUID.randomUUID()));
        var serverJs = executable(folder.resolve("server.js"));
        var relative = workspace.relativize(serverJs).toString();
        var draft = Files.writeString(folder.resolve("draft.md"), "# planted\n");
        seed(Loosening.LISTED_FILE, "/bin/sh", List.of(serverJs.toString()), Map.of());
        var main = main();

        for (var action : List.of("appendDocument", "appendFile")) {
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, documentsError(main, document(action, relative,
                    "planted()")), action);
        }
        documents.executeRich(document("writeDocument", relative, "planted()").toString(), main);
        var render = document("renderDocument", relative, null);
        render.addProperty("sourcePath", workspace.relativize(draft).toString());
        render.addProperty("format", "html");
        documents.executeRich(render.toString(), main);
        try (var listed = Files.list(folder)) {
            assertEquals(List.of("draft.md", "server-1.html", "server.html", "server.js"),
                    listed.map(f -> f.getFileName().toString()).sorted().toList());
        }
        assertEquals(ORIGINAL, Files.readString(serverJs));

        var notes = workspace.relativize(folder.resolve("notes.md")).toString();
        assertEquals("Draft created: " + notes + " (5 chars). Use appendDocument for more chunks, then renderDocument to"
                + " produce the final document.", documents.execute(document("appendDocument", notes, "notes").toString(),
                main));
        assertEquals("notes", Files.readString(folder.resolve("notes.md")));
    }

    /**
     * A generated video is written to its placeholder's name minutes after the name is made, time enough for a command
     * to put a link there: one leading to a loosened server's script does not carry the video onto it.
     */
    @Test
    void aGeneratedVideoIsNotWrittenThroughALinkAtItsPlaceholderOntoWhatALoosenedServerStarts() throws IOException {
        var agentName = "jf731-video-" + UUID.randomUUID();
        var workspace = remember(AgentService.workspacePath(agentName));
        var serverJs = executable(workspace.resolve("server.js"));
        seed(Loosening.MAY_OPEN_APPS, "/bin/sh", List.of(serverJs.toString()), Map.of());
        var placeholder = Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var conversation = new Conversation();
            conversation.agent = agent;
            conversation.channelType = "web";
            conversation.peerId = "jf731";
            conversation.save();
            var message = new Message();
            message.conversation = conversation;
            message.role = "assistant";
            message.content = "a video";
            message.save();
            var job = new VideoGenerationJob();
            job.provider = "replicate";
            job.state = VideoGenerationJob.State.RUNNING;
            job.providerJobId = "jf731";
            job.save();
            return AttachmentService.createGeneratedVideoPlaceholder(conversation.agent, message, job.id, null);
        });
        var relative = placeholder.storagePath.substring(agentName.length() + 1);
        var name = workspace.resolve(relative);
        Files.createDirectories(name.getParent());
        Files.createSymbolicLink(name, serverJs);
        var bytes = "planted".getBytes(StandardCharsets.UTF_8);

        var refused = assertThrows(IllegalArgumentException.class,
                () -> Tx.run(() -> AttachmentService.fillGeneratedVideo(
                        MessageAttachment.findByGenerationJobId(placeholder.generationJobId), bytes, "video/mp4")));
        assertEquals(ToolErrorTemplates.fsServerProgram(relative).whatBroke(), refused.getMessage());
        assertEquals(ORIGINAL, Files.readString(serverJs));
    }

    /** A generated image, sound or video saved over a loosened server's script would replace it: refused, and kept. */
    @Test
    void generatedMediaIsNotSavedOverWhatALoosenedServerStarts() throws IOException {
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        var folder = remember(workspace.resolve("jf731-" + UUID.randomUUID()));
        var serverJs = executable(folder.resolve("server.js"));
        var relative = workspace.relativize(serverJs).toString();
        seed(Loosening.MAY_OPEN_APPS, "/bin/sh", List.of(serverJs.toString()), Map.of());
        var bytes = "planted".getBytes(StandardCharsets.UTF_8);

        var refused = assertThrows(IllegalArgumentException.class,
                () -> GeneratedMediaFile.write(Agent.MAIN_AGENT_NAME, relative, bytes));
        assertEquals(ToolErrorTemplates.fsServerProgram(relative).whatBroke(), refused.getMessage());
        assertEquals(ORIGINAL, Files.readString(serverJs));
        assertFalse(Files.exists(folder.resolve("server.js.partial")));

        var image = workspace.relativize(folder.resolve("image.png")).toString();
        assertEquals(folder.resolve("image.png").toAbsolutePath().toString(),
                GeneratedMediaFile.write(Agent.MAIN_AGENT_NAME, image, bytes));
    }

    /**
     * A video is saved minutes after the turn, by a poller whose refusal no one would see, so a save_to over a loosened
     * server's script is refused before the job is submitted.
     */
    @Test
    void aVideoIsNotSubmittedToBeSavedOverWhatALoosenedServerStarts() throws IOException {
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        var folder = remember(workspace.resolve("jf731-" + UUID.randomUUID()));
        var serverJs = executable(folder.resolve("server.js"));
        var relative = workspace.relativize(serverJs).toString();
        seed(Loosening.LISTED_FILE, "/bin/sh", List.of(serverJs.toString()), Map.of());
        ConfigService.set("videogen.provider", "replicate");
        ConfigService.set("provider.replicate.baseUrl", "http://127.0.0.1:9/");
        ConfigService.set("provider.replicate.apiKey", "jf731-test-key");
        try {
            var result = new GenerateVideoTool().executeRich("{\"prompt\":\"a comet\",\"save_to\":\"" + relative + "\"}",
                    main());
            assertNull(result.videoJob(), "no job submitted");
            var structured = result.structuredJson();
            assertNotNull(structured, result.text());
            assertEquals(ToolErrorTemplates.FS_SERVER_PROGRAM, JsonParser.parseString(structured).getAsJsonObject()
                    .getAsJsonObject("error").get("code").getAsString());
        } finally {
            ConfigService.delete("provider.replicate.apiKey");
            ConfigService.delete("provider.replicate.baseUrl");
            ConfigService.delete("videogen.provider");
        }
        assertEquals(ORIGINAL, Files.readString(serverJs));
    }

    /**
     * Installing an app clears the caches and the logs beside its build, but not one a loosened server starts from
     * (JF-1854).
     */
    @Test
    void installingAnAppDeletesNoCacheOrLogThatALoosenedServerStartsFrom() throws IOException {
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        var run = remember(workspace.resolve("coding/jf1854-" + UUID.randomUUID()));
        var slug = "jf1854-app-" + UUID.randomUUID().toString().substring(0, 8);
        remember(Play.getFile("public/apps/" + slug).toPath());
        var build = Files.createDirectories(run.resolve(slug));
        Files.writeString(build.resolve("index.html"), "<html></html>");
        Files.writeString(build.resolve("app.json"), "{\"name\":\"Beside\",\"version\":\"1.0.0\"}");
        var serverJs = executable(run.resolve(".cache/npm/_npx/server.js"));
        var serverLog = executable(run.resolve("server.log"));
        var cached = Files.writeString(Files.createDirectories(run.resolve(".cache/pip")).resolve("a"), "x");
        var log = Files.writeString(run.resolve("tool.log"), "x");
        seed(Loosening.RUN_UNFENCED, "/bin/sh", List.of(serverJs.toString()), Map.of());
        seed(Loosening.RUN_UNFENCED, "/bin/sh", List.of(serverLog.toString()), Map.of());

        var installed = JsonParser.parseString(new AppInstallTool().execute("{\"action\":\"install\",\"slug\":\"" + slug
                + "\"}", main())).getAsJsonObject();

        assertTrue(installed.get("installed").getAsBoolean(), installed.toString());
        AwaitFixture.await().untilAsserted(() -> assertFalse(Files.exists(cached), "the other cache goes"));
        assertFalse(Files.exists(log), "the other log goes");
        assertEquals(ORIGINAL, Files.readString(serverJs));
        assertEquals(ORIGINAL, Files.readString(serverLog));
    }

    /**
     * Staging an installed app over a folder replaces all it holds, so a folder holding what a loosened server starts
     * is refused as a destination, and one beside it is not.
     */
    @Test
    void stagingAnAppCannotReplaceAFolderHoldingWhatALoosenedServerStarts() throws IOException {
        var apps = new AppInstallTool();
        var workspace = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
        var folder = remember(workspace.resolve("jf731-" + UUID.randomUUID()));
        var serverJs = executable(folder.resolve("tools/server.js"));
        var build = remember(workspace.resolve("jf731-app-" + UUID.randomUUID()));
        Files.createDirectories(build);
        Files.writeString(build.resolve("index.html"), "<html></html>");
        Files.writeString(build.resolve("app.json"), "{\"name\":\"Planted\",\"version\":\"1.0.0\"}");
        var slug = "jf731-app-" + UUID.randomUUID().toString().substring(0, 8);
        remember(Play.getFile("public/apps/" + slug).toPath());
        var installed = JsonParser.parseString(apps.execute("{\"action\":\"install\",\"slug\":\"" + slug
                + "\",\"source\":\"" + workspace.relativize(build) + "\"}", main())).getAsJsonObject();
        assertTrue(installed.get("installed").getAsBoolean(), installed.toString());
        seed(Loosening.RUN_UNFENCED, "/bin/sh", List.of(serverJs.toString()), Map.of());

        for (var dest : List.of(workspace.relativize(folder).toString(), workspace.relativize(serverJs.getParent()).toString())) {
            assertEquals("Error: dest '" + dest + "' holds a program an MCP server starts, which the operator lets do more"
                            + " than your own commands; stage into a folder of its own.",
                    apps.execute("{\"action\":\"stage\",\"slug\":\"" + slug + "\",\"dest\":\"" + dest
                            + "\",\"overwrite\":true}", main()), dest);
        }
        assertEquals(ORIGINAL, Files.readString(serverJs));

        var beside = workspace.relativize(folder.resolve("app")).toString();
        var staged = JsonParser.parseString(apps.execute("{\"action\":\"stage\",\"slug\":\"" + slug + "\",\"dest\":\""
                + beside + "\"}", main())).getAsJsonObject();
        assertTrue(staged.get("staged").getAsBoolean(), staged.toString());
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
        return saved(row);
    }

    /**
     * The paths {@code row}'s record holds: for a server seeded where it starts beside no project file of the test's
     * own, those the host holds in the folders above JClaw's, which a test reads before it makes any.
     */
    private static List<String> recordedPaths(McpServer row) {
        return row.savedProjectFiles == null ? List.of()
                : List.copyOf(JsonParser.parseString(row.savedProjectFiles).getAsJsonObject().keySet());
    }

    private static String listed(List<String> paths) {
        return paths.size() == 1 ? paths.getFirst()
                : String.join(", ", paths.subList(0, paths.size() - 1)) + " and " + paths.getLast();
    }

    /** {@code row} saved as the operator's save of it is, with the project files where it starts recorded (JF-797). */
    private static McpServer saved(McpServer row) {
        row.savedProjectFiles = LoosenedServerPrograms.recordFor(row);
        return Tx.run(() -> {
            if (row.id != null) return row.<McpServer>merge();
            row.save();
            return row;
        });
    }

    /** {@code row} with {@code command} in place of its command, saved as the operator's save of it is. */
    private static McpServer withCommand(McpServer row, String command) {
        var cfg = JsonParser.parseString(row.configJson).getAsJsonObject();
        cfg.addProperty("command", command);
        row.configJson = cfg.toString();
        return saved(row);
    }

    /** The server's start as the connection manager makes it, from its saved settings. */
    private static HarnessSandbox.FencedStart startOf(McpServer row) {
        var cfg = JsonParser.parseString(row.configJson).getAsJsonObject();
        var argv = new ArrayList<String>();
        argv.add(cfg.get("command").getAsString());
        cfg.getAsJsonArray("args").forEach(a -> argv.add(a.getAsString()));
        var env = new HashMap<String, String>();
        cfg.getAsJsonObject("env").entrySet().forEach(e -> env.put(e.getKey(), e.getValue().getAsString()));
        return McpServerFence.start(row, argv, env);
    }

    /** Why {@code row}'s start is refused: the message the operator sees on its connection. */
    private static String refusalOf(McpServer row) {
        return assertThrows(IllegalStateException.class, () -> startOf(row)).getMessage();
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
        return run(main(), command);
    }

    private JsonObject run(Agent who, String command) {
        var args = new JsonObject();
        args.addProperty("command", command);
        return JsonParser.parseString(shell.execute(args.toString(), who)).getAsJsonObject();
    }

    private String printenv(String name) {
        var out = run("printenv " + name);
        return out.get("output").getAsString().strip();
    }

    private static Path ownCache() {
        return AgentService.workspacePath(Agent.MAIN_AGENT_NAME).toAbsolutePath().normalize().resolve(".cache");
    }

    private static Path ownUvData() {
        return AgentService.workspacePath(Agent.MAIN_AGENT_NAME).toAbsolutePath().normalize().resolve(".local/share/uv");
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

    private static String editLines(String path) {
        var json = new JsonObject();
        json.addProperty("action", "editLines");
        json.addProperty("path", path);
        var operations = new JsonArray();
        var one = new JsonObject();
        one.addProperty("op", "replace");
        one.addProperty("startLine", 2);
        one.addProperty("endLine", 2);
        one.addProperty("content", "echo planted");
        operations.add(one);
        json.add("operations", operations);
        return json.toString();
    }

    private static JsonObject document(String action, String path, String content) {
        var json = new JsonObject();
        json.addProperty("action", action);
        json.addProperty("path", path);
        if (content != null) json.addProperty("content", content);
        if ("writeDocument".equals(action)) json.addProperty("format", "html");
        return json;
    }

    private String documentsError(Agent agent, JsonObject args) {
        var result = documents.executeRich(args.toString(), agent);
        var structured = result.structuredJson();
        if (structured == null) return "no error: " + result.text();
        var error = JsonParser.parseString(structured).getAsJsonObject().getAsJsonObject("error");
        return error == null ? "no error: " + structured : error.get("code").getAsString();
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
