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

    /** Each tries to put something else at the workspace's name, {@code $WS}, from a folder it may write, {@code $OUT}. */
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
            : List.of("Device or resource busy", "Invalid cross-device link", "Read-only file system");

    private final ShellExecTool tool = new ShellExecTool();
    private final List<Path> made = new ArrayList<>();
    private String savedRoot;

    /** A shell function of two paths that prints why {@code call} failed. A Homebrew perl makes no {@code syscall}. */
    private static String perl(String name, String call) {
        return name + "() { /usr/bin/perl -e '" + call + " or print qq($!\\n)' \"$1\" \"$2\"; }; ";
    }

    /** The Main Agent's {@code workspace}, {@code other} beside it and {@code out}, a temp folder a command may write. */
    private record Place(Path workspace, Path other, Path out) {
        /** A Linux run has a temp folder of its own, where {@code out} does not exist. */
        String variables() {
            return "WS='" + workspace + "' OTHER='" + other + "' OUT=" + (MAC ? "'" + out + "'" : "$(mktemp -d)") + "; ";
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

    /** {@code main}, unsaved: it is provisioned by code, and its id matches no row. */
    private static Agent main() {
        var main = new Agent();
        main.id = Long.MAX_VALUE;
        main.name = Agent.MAIN_AGENT_NAME;
        return main;
    }

    private Path own(Path folder) throws IOException {
        made.add(folder);
        return folder.toRealPath();
    }

    private Path tempFolder() throws IOException {
        return own(Files.createTempDirectory("jf1569"));
    }

    /** An install of its own in the checkout, where a command may write nothing but its workspace. */
    private Place inTheCheckout() throws IOException {
        return workspacesIn(own(Files.createDirectories(Play.applicationPath.toPath().resolve("tmp/test-workspace-in-place")
                .resolve(TestJvm.number() + "-" + UUID.randomUUID()))));
    }

    /** The Main Agent's workspace and another below {@code root}, each with a note in it. */
    private Place workspacesIn(Path root) throws IOException {
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, root.toString());
        var place = new Place(root.resolve("main"), root.resolve("other"), tempFolder());
        for (var workspace : List.of(place.workspace(), place.other())) {
            Files.writeString(Files.createDirectories(workspace).resolve("note.txt"), "a note\n");
        }
        return place;
    }

    private String run(String command) {
        var args = new JsonObject();
        args.addProperty("command", command);
        var result = tool.execute(args.toString(), main());
        return result.startsWith("{") ? JsonParser.parseString(result).getAsJsonObject().get("output").getAsString() : result;
    }

    private static Object keyOf(Path folder) throws IOException {
        return Files.exists(folder, LinkOption.NOFOLLOW_LINKS)
                ? Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey() : "nothing there";
    }

    /** The folder at the workspace's name is the one from before {@code attempt}, and the next command opens it. */
    private void assertStays(Place place, String attempt) throws IOException {
        var before = keyOf(place.workspace());
        var output = run(place.variables() + attempt);

        assertEquals(before, keyOf(place.workspace()), attempt + " printed " + output);
        assertTrue(REFUSALS.stream().anyMatch(output::contains), attempt + " was not refused but printed " + output);
        assertEquals("here", run("echo here > next.txt; cat next.txt"), attempt);
        assertEquals("here\n", Files.readString(place.workspace().resolve("next.txt")), attempt);
        assertFalse(Files.exists(place.other().resolve("next.txt")), attempt + ": the next command wrote beside its workspace");
    }

    @Test
    void aCommandCannotMoveRemoveOrReplaceTheWorkspaceItRunsIn() {
        assertAll(ATTEMPTS.stream().map(attempt -> () -> assertStays(inTheCheckout(), attempt)));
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
                workspacesIn(Files.createDirectories(tempFolder().resolve("install/workspace"))), attempt)));
    }

    @Test
    void aCommandStillMakesRenamesAndDeletesWhatIsInsideItsWorkspace() throws IOException {
        var workspace = inTheCheckout().workspace();
        assertEquals("made\nrenamed\nlinked", run("mkdir -p \"$PWD/a/b\" && echo made > a/b/f.txt && cat a/b/f.txt"
                + " && mv a c && mv c/b/f.txt c/g.txt && echo renamed >> c/g.txt && tail -1 c/g.txt"
                + " && echo linked > h.txt && ln -s h.txt i.txt && cat i.txt && rm -r c/b note.txt"));

        assertEquals("made\nrenamed\n", Files.readString(workspace.resolve("c/g.txt")));
        for (var gone : List.of("a", "c/b", "note.txt")) {
            assertFalse(Files.exists(workspace.resolve(gone), LinkOption.NOFOLLOW_LINKS), gone);
        }
    }
}
