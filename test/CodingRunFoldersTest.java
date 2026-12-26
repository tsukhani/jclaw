import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.CodingRunFolders;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/** One folder per coding run under a parent directory, and a named folder a run continues in. */
class CodingRunFoldersTest extends UnitTest {

    private Path parent;
    private Path outside;

    @BeforeEach
    void setup() throws IOException {
        parent = Files.createTempDirectory("jclaw-coding-parent-").toRealPath();
        outside = Files.createTempDirectory("jclaw-coding-outside-").toRealPath();
    }

    @AfterEach
    void teardown() throws IOException {
        for (var root : new Path[] {parent, outside}) {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void anUnnamedRunGetsANewFolderNamedFromItsTask() throws IOException {
        var first = CodingRunFolders.open(parent, "Create Fibonacci program!", null);
        var second = CodingRunFolders.open(parent, "Create Fibonacci program!", null);

        assertEquals(parent.resolve("create-fibonacci-program"), first.dir());
        assertEquals(parent.resolve("create-fibonacci-program-2"), second.dir(),
                "a new folder never takes an existing name");
        assertFalse(first.existing());
        assertFalse(second.existing());
        assertTrue(Files.isDirectory(second.dir()));
    }

    @Test
    void aNamedFolderIsCreatedOnceAndContinuedInAfterwards() throws IOException {
        var created = CodingRunFolders.open(parent, "any task", "fibonacci");
        Files.writeString(created.dir().resolve("fib.py"), "print(1)\n");

        var continued = CodingRunFolders.open(parent, "a different task", " fibonacci ");

        assertFalse(created.existing(), "the first run makes the folder");
        assertTrue(continued.existing(), "the second run finds it");
        assertEquals(created.dir(), continued.dir());
        assertTrue(Files.exists(continued.dir().resolve("fib.py")), "the earlier run's file is still there");
    }

    @Test
    void theParentIsCreatedWhenItDoesNotExistYet() throws IOException {
        var fresh = parent.resolve("not/yet/there");

        var run = CodingRunFolders.open(fresh, "task one", null);

        assertEquals(fresh.resolve("task-one"), run.dir());
        assertTrue(Files.isDirectory(run.dir()));
    }

    @Test
    void aNameThatLeavesTheParentThroughASymlinkIsRefused() throws IOException {
        Files.createSymbolicLink(parent.resolve("escape"), outside);

        var e = assertThrows(IOException.class, () -> CodingRunFolders.open(parent, "task", "escape"));

        assertTrue(e.getMessage().contains("does not resolve inside"), e.getMessage());
        try (var listing = Files.list(outside)) {
            assertEquals(0, listing.count(), "nothing may be created through the link");
        }
    }

    /** {@code open} with a judge, by reflection: {@code land.mjs red} compiles this class over the code before JF-1545. */
    private static CodingRunFolders.Folder openJudged(Path parent, String name, Consumer<Path> judge) throws Exception {
        try {
            return (CodingRunFolders.Folder) CodingRunFolders.class.getMethod("open", Path.class, String.class, String.class, Consumer.class)
                    .invoke(null, parent, "task", name, judge);
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    private static boolean removeMade(CodingRunFolders.Folder folder) throws Exception {
        return (boolean) CodingRunFolders.Folder.class.getMethod("removeMade").invoke(folder);
    }

    private static void relink(Path link, Path target) {
        try {
            Files.delete(link);
            Files.createSymbolicLink(link, target);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Path> in(Path folder) throws IOException {
        try (var listing = Files.list(folder)) {
            return listing.sorted().toList();
        }
    }

    @Test
    void aLinkChangedAfterTheFolderWasJudgedLeadsItNowhereElse() throws Exception {
        for (var name : new String[] {"named", null}) {
            var judged = Files.createDirectories(parent.resolve("judged-" + name));
            var coding = Files.createSymbolicLink(parent.resolve("coding-" + name), judged);

            var folder = openJudged(coding, name, _ -> relink(coding, outside));

            assertEquals(judged.resolve(name == null ? "task" : name), folder.dir());
            assertEquals(List.of(folder.dir()), in(judged));
            assertEquals(List.of(), in(outside), "the folder was made behind the changed link");
        }
    }

    @Test
    void aLinkPutInPlaceOfAFolderAfterItWasJudgedFailsTheRunLeavingNothing() throws Exception {
        for (var name : new String[] {"named", null}) {
            var coding = Files.createDirectory(parent.resolve("coding-" + name));

            var e = assertThrows(IOException.class, () -> openJudged(coding, name, _ -> relink(coding, outside)));

            assertEquals("a link was put on the way to " + coding.resolve(name == null ? "task" : name)
                    + " while the folder was opened", e.getMessage());
            assertEquals(List.of(), in(outside));
        }
    }

    @Test
    void aFolderTheJudgeRefusesIsNotMadeNorIsItsParent() {
        var refusal = new IllegalStateException("refused");
        var seen = new ArrayList<Path>();

        var thrown = assertThrows(IllegalStateException.class, () -> openJudged(parent.resolve("not/yet"), null, dir -> {
            seen.add(dir);
            throw refusal;
        }));

        assertSame(refusal, thrown);
        assertEquals(List.of(parent.resolve("not/yet/task")), seen);
        assertFalse(Files.exists(parent.resolve("not")));
    }

    @Test
    void aNameAnotherRunTakesWhileTheFolderIsJudgedIsLeftToIt() throws Exception {
        var judged = new ArrayList<Path>();

        var folder = openJudged(parent, null, dir -> {
            judged.add(dir);
            if (judged.size() == 1) assertTrue(dir.toFile().mkdir());
        });

        assertEquals(parent.resolve("task-2"), folder.dir());
        assertFalse(folder.existing());
        assertEquals(List.of(parent.resolve("task"), parent.resolve("task-2")), judged, "each folder is judged before it is made");
    }

    @Test
    void whatWasMadeForARefusedRunIsRemovedWithTheFoldersMadeAboveIt() throws Exception {
        var folder = CodingRunFolders.open(parent.resolve("not/yet"), "task", null);

        assertTrue(removeMade(folder));
        assertEquals(List.of(), in(parent));
    }

    @Test
    void aRefusedRunRemovesNoFolderItDidNotMakeOrThatHoldsSomething() throws Exception {
        Files.createDirectory(parent.resolve("there"));
        assertFalse(removeMade(CodingRunFolders.open(parent, "task", "there")));

        var filled = CodingRunFolders.open(parent.resolve("coding"), "task", "filled");
        Files.writeString(filled.dir().resolve("a.txt"), "a");
        assertFalse(removeMade(filled));

        var replaced = CodingRunFolders.open(parent, "task", "replaced");
        // Kept beside it, so the new folder cannot get the old one's inode number.
        Files.move(replaced.dir(), parent.resolve("moved"));
        Files.createDirectory(replaced.dir());
        assertFalse(removeMade(replaced));

        assertEquals(List.of("coding", "moved", "replaced", "there"),
                in(parent).stream().map(p -> p.getFileName().toString()).toList());
        assertEquals("a", Files.readString(filled.dir().resolve("a.txt")));
    }

    @Test
    void aFolderNameIsOneNameNeverAPath() {
        for (var ok : new String[] {"fibonacci", "my project", "v2.1_final", " padded "}) {
            assertNull(CodingRunFolders.nameRejection(ok), ok);
        }
        for (var bad : new String[] {"", "  ", ".", "..", "a/b", "../up", "/abs", "a\\b", "~home", "x".repeat(101)}) {
            assertEquals("'folder' must be one folder name of at most 100 characters, not a path.",
                    CodingRunFolders.nameRejection(bad), "name: [" + bad + "]");
        }
    }

    @Test
    void theParentSettingTakesAnAbsolutePathOrOneUnderHome() throws IOException {
        for (var ok : new String[] {"", "  ", "~", "~/coding-runs", parent.toString(), parent.resolve("new").toString()}) {
            assertNull(CodingRunFolders.parentRejection(ok), ok);
        }
        assertEquals("subagent.acp.workdir must be an absolute path or start with ~/; blank means each agent's "
                + "own workspace.", CodingRunFolders.parentRejection("relative/coding"));
        var file = Files.createFile(parent.resolve("a-file"));
        assertEquals("subagent.acp.workdir names a file, not a directory.",
                CodingRunFolders.parentRejection(file.toString()));
    }

    @Test
    void aLeadingTildeIsTheHomeDirectory() {
        var home = Path.of("/home/operator");

        assertEquals(home, CodingRunFolders.expand("~", home));
        assertEquals(home.resolve("Programming"), CodingRunFolders.expand("~/Programming", home));
        assertEquals(Path.of("/srv/coding"), CodingRunFolders.expand("/srv/coding", home));
        assertEquals(Path.of("~odd"), CodingRunFolders.expand("~odd", home), "only ~ and ~/ are the home directory");
    }
}
