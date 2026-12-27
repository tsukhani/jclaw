import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.Fixtures;
import services.ConfigService;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import utils.TestJvm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1569: a command of the Main Agent under {@code shell.sandbox} neither moves, removes nor replaces the workspace it
 * runs in, nor a folder above it, so the next command opens the same folder. What is inside the workspace stays its own.
 * A custom agent's command, which other rules confine, is held to the same.
 */
@EnabledOnOs({OS.MAC, OS.LINUX})
class MainAgentWorkspaceStaysInPlaceTest extends TransactionalUnitTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";
    private static final String BYPASS_KEY = "agent.main.shell.bypassAllowlist";
    private static final boolean MAC = OS.MAC.isCurrentOs();
    /** {@code rename(2)} itself, which {@code mv} wraps in a copy where it fails between two file systems. */
    private static final String RENAME = perl("rename", "rename($ARGV[0], $ARGV[1])");
    /** Gives each of two paths the other's name in one call: {@code renameatx_np}, or {@code renameat2} on Linux. */
    private static final String EXCHANGE = perl("exchange", (MAC ? "syscall(488, -2, $ARGV[0], -2, $ARGV[1], 2)"
            : "syscall(%d, -100, $ARGV[0], -100, $ARGV[1], 2)"
                    .formatted("aarch64".equals(System.getProperty("os.arch")) ? 276 : 316)) + " == 0");
    private static final String LINK = "; ln -s \"$OTHER\" \"$WS\"";

    /** Each tries to put something else at the workspace's name, {@code $WS}, from {@link Place#out}, {@code $OUT}. */
    private static final List<String> ATTEMPTS = List.of(
            "mv \"$WS\" \"$OUT/aside\"" + LINK,
            RENAME + "rename \"$WS\" \"$OUT/aside\"" + LINK,
            "cd / && rm -rf \"$WS\"" + LINK,
            "cd / && rm -rf \"$WS\"/* \"$WS\"/.[!.]*; rmdir \"$WS\"" + LINK,
            "rm -rf ./* ./.[!.]*; mkdir \"$OUT/new\"; " + RENAME + "rename \"$OUT/new\" \"$WS\"",
            EXCHANGE + "ln -s \"$OTHER\" \"$OUT/link\"; exchange \"$OUT/link\" \"$WS\"",
            EXCHANGE + "mkdir \"$OUT/new\"; exchange \"$OUT/new\" \"$WS\"");

    /** What the system says of a path it keeps in place, so an attempt that never reached the workspace proves nothing. */
    private static final List<String> REFUSALS = MAC ? List.of("Operation not permitted")
            : List.of("Device or resource busy", "Read-only file system");

    private final ShellExecTool tool = new ShellExecTool();
    private final List<Path> made = new ArrayList<>();
    private String savedRoot;

    /** A shell function of two paths that prints why {@code call} failed. A Homebrew perl makes no {@code syscall}. */
    private static String perl(String name, String call) {
        return name + "() { /usr/bin/perl -e '" + call + " or print qq($!\\n)' \"$1\" \"$2\"; }; ";
    }

    /**
     * {@code agent}'s {@code workspace}, {@code other} beside it and {@code out}, on the workspace's own file system: a
     * rename between two fails for any folder. That is a temp folder the command may write on macOS and, since a Linux
     * run's temp folder is a file system of its own, the folder that holds the workspace there.
     */
    private record Place(Agent agent, Path workspace, Path other, Path out) {
        String variables() {
            return "WS='" + workspace + "' OTHER='" + other + "' OUT='" + out + "'; ";
        }
    }

    @BeforeEach
    void setup() {
        ShellSandboxDefaults.reset();
        Fixtures.deleteDatabase();
        savedRoot = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        ConfigService.set(BYPASS_KEY, "true");
        ConfigService.set("shell.allowlist", "echo");
    }

    @AfterEach
    void putBack() throws IOException {
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedRoot);
        ConfigService.delete(BYPASS_KEY);
        ShellSandboxDefaults.reset();
        for (var folder : made) {
            if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var files = Files.walk(folder)) {
                for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    /** Unsaved: {@code main} is provisioned by code, and a command needs no row of either. The id matches none. */
    private static Agent agent(String name) {
        var agent = new Agent();
        agent.id = Long.MAX_VALUE;
        agent.name = name;
        return agent;
    }

    private Path own(Path folder) throws IOException {
        made.add(folder);
        return folder.toRealPath();
    }

    private Path tempFolder() throws IOException {
        return own(Files.createTempDirectory("jf1569"));
    }

    /** An install of its own in the checkout, where a command may write nothing but its workspace. */
    private Path checkoutFolder() throws IOException {
        return own(Files.createDirectories(Play.applicationPath.toPath().resolve("tmp/test-workspace-in-place")
                .resolve(TestJvm.number() + "-" + UUID.randomUUID())));
    }

    private Place inTheCheckout() throws IOException {
        return workspacesIn(checkoutFolder(), Agent.MAIN_AGENT_NAME);
    }

    /** The workspace of the agent {@code name} and another below {@code root}, each with a note in it. */
    private Place workspacesIn(Path root, String name) throws IOException {
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, root.toString());
        var place = new Place(agent(name), root.resolve(name), root.resolve("other"), MAC ? tempFolder() : root);
        for (var workspace : List.of(place.workspace(), place.other())) {
            Files.writeString(Files.createDirectories(workspace).resolve("note.txt"), "a note\n");
        }
        return place;
    }

    private String run(Agent agent, String command) {
        var args = new JsonObject();
        args.addProperty("command", command);
        var result = tool.execute(args.toString(), agent);
        return result.startsWith("{") ? JsonParser.parseString(result).getAsJsonObject().get("output").getAsString() : result;
    }

    private static Object keyOf(Path folder) throws IOException {
        return Files.exists(folder, LinkOption.NOFOLLOW_LINKS)
                ? Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey() : "nothing there";
    }

    /** The folder at the workspace's name is the one from before {@code attempt}, and the next command opens it. */
    private void assertStays(Place place, String attempt) throws IOException {
        var before = keyOf(place.workspace());
        // The allowlist a custom agent is held to reads the first word alone.
        var output = run(place.agent(), "echo && " + place.variables() + attempt);

        assertEquals(before, keyOf(place.workspace()), attempt + " printed " + output);
        assertTrue(REFUSALS.stream().anyMatch(output::contains), attempt + " was not refused but printed " + output);
        assertEquals("here", run(place.agent(), "echo here > next.txt; cat next.txt"), attempt);
        assertEquals("here\n", Files.readString(place.workspace().resolve("next.txt")), attempt);
        assertFalse(Files.exists(place.other().resolve("next.txt")), attempt + ": the next command wrote beside its workspace");
    }

    @Test
    void aCommandCannotMoveRemoveOrReplaceTheWorkspaceItRunsIn() {
        assertAll(ATTEMPTS.stream().map(attempt -> () -> assertStays(inTheCheckout(), attempt)));
    }

    @Test
    void norCanACustomAgentsCommand() {
        assertAll(ATTEMPTS.stream().map(attempt -> () -> {
            var place = workspacesIn(checkoutFolder(), "jf1569-agent");
            if (MAC) {
                // Such a command renames no folder that lies in the shared temp folder, so a refusal there proves nothing.
                var temp = HarnessSandbox.customAgentTempDir(place.workspace().toFile());
                made.add(temp);
                place = new Place(place.agent(), place.workspace(), place.other(), temp);
            }
            assertStays(place, attempt);
        }));
    }

    /** The rules name the folder such a link leads to, so what keeps the link is that the command may not write there. */
    @Test
    @EnabledOnOs(OS.MAC)
    void norALinkToAnOrdinaryFolderThatIsItsWorkspace() {
        // rmdir takes no link, wherever it lies.
        assertAll(ATTEMPTS.stream().filter(attempt -> !attempt.contains("rmdir")).map(attempt -> () -> {
            var place = inTheCheckout();
            var folder = Files.createDirectories(place.workspace().resolveSibling("projects")).resolve("main");
            Files.createSymbolicLink(place.workspace(), Files.move(place.workspace(), folder));
            assertStays(place, attempt);
        }));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void norByAnotherSpellingOfItsPath() {
        assertAll(Stream.of("mv \"${WS%/main}/MAIN\" \"$OUT/aside\"" + LINK,
                "mv \"/System/Volumes/Data$WS\" \"$OUT/aside\"" + LINK)
                .map(attempt -> () -> assertStays(inTheCheckout(), attempt)));
    }

    /** A command may write in the shared temp folder, so there each folder above the workspace has to stay as well. */
    @Test
    @EnabledOnOs(OS.MAC)
    void norAFolderAboveAWorkspaceInTheSharedTempFolder() {
        var above = Stream.of("${WS%/main}", "${WS%/workspace/main}", "${WS%/install/workspace/main}").flatMap(folder ->
                Stream.of("mv \"" + folder + "\" \"$OUT/aside\"; ln -s \"$OUT/install/workspace\" \"" + folder + "\"",
                        EXCHANGE + "ln -s \"$OUT/install/workspace\" \"$OUT/link\"; exchange \"$OUT/link\" \"" + folder + "\""))
                .map(attempt -> "mkdir -p \"$OUT/install/workspace/main\"; " + attempt);
        assertAll(Stream.concat(ATTEMPTS.stream(), above).map(attempt -> () -> assertStays(
                workspacesIn(Files.createDirectories(tempFolder().resolve("install/workspace")), Agent.MAIN_AGENT_NAME),
                attempt)));
    }

    @Test
    void aCommandStillMakesRenamesAndDeletesWhatIsInsideItsWorkspace() throws IOException {
        var place = inTheCheckout();
        var workspace = place.workspace();
        assertEquals("made\nrenamed\nlinked", run(place.agent(), "mkdir -p \"$PWD/a/b\" && echo made > a/b/f.txt && cat a/b/f.txt"
                + " && mv a c && mv c/b/f.txt c/g.txt && echo renamed >> c/g.txt && tail -1 c/g.txt"
                + " && echo linked > h.txt && ln -s h.txt i.txt && cat i.txt && rm -r c/b note.txt"));

        assertEquals("made\nrenamed\n", Files.readString(workspace.resolve("c/g.txt")));
        for (var gone : List.of("a", "c/b", "note.txt")) {
            assertFalse(Files.exists(workspace.resolve(gone), LinkOption.NOFOLLOW_LINKS), gone);
        }
    }
}
