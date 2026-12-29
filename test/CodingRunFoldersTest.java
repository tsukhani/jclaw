import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.test.UnitTest;
import services.CodingRunFolders;
import tools.HarnessSandbox;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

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

    private static void allow(Path folder, String permissions) throws IOException {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(permissions));
    }

    /** {@code folder}'s run fails with {@code reason} and leaves {@code within} as it was. */
    private static void assertNotOpened(String reason, Path coding, String name, Path within) throws IOException {
        var before = in(within);
        var e = assertThrows(IOException.class, () -> CodingRunFolders.open(coding, "task", name));
        assertEquals(reason, e.getMessage());
        assertEquals(before, in(within));
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aFolderOfTheUsersOwnThatJClawMayNotReadFailsTheRunNamingIt() throws Exception {
        assumeFalse(HarnessSandbox.runsAsRoot(), "root may read every folder");
        var way = Files.createDirectory(parent.resolve("way"));
        var coding = Files.createDirectory(way.resolve("coding"));
        var there = Files.createDirectory(coding.resolve("there"));
        for (var closed : List.of(way, coding, there)) {
            allow(closed, "-wx--x--x");
            try {
                for (var name : closed.equals(there) ? new String[] {"there"} : new String[] {"there", "named", null}) {
                    var e = assertThrows(IOException.class, () -> CodingRunFolders.open(coding, "task", name));
                    assertEquals("JClaw may not read the folder " + closed, e.getMessage());
                }
            } finally {
                allow(closed, "rwx------");
            }
            assertEquals(List.of(there), in(coding), "something was made below " + closed);
        }
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aFolderJClawMayNotWriteInFailsTheRunNamingIt() throws Exception {
        assumeFalse(HarnessSandbox.runsAsRoot(), "root may write in every folder");
        var coding = Files.createDirectory(parent.resolve("coding"));
        allow(coding, "r-x------");
        try {
            assertNotOpened("JClaw may not write in the folder " + coding, coding, null, coding);
        } finally {
            allow(coding, "rwx------");
        }
    }

    @Test
    void aFileWhereAFolderShouldBeFailsTheRunNamingIt() throws Exception {
        var file = Files.createFile(parent.resolve("file"));

        assertNotOpened(file + " is not a folder", file, "named", parent);
        assertNotOpened(file + " is not a folder", file.resolve("coding"), null, parent);
        assertNotOpened(file + " is not a folder", parent, "file", parent);
    }

    /** A program that opens the folder {@code args[1]} in {@code args[0]}, removes it again, and prints what each left there. */
    public static final class OpensAndRemoves {
        public static void main(String[] args) throws Exception {
            var coding = Path.of(args[0]);
            try {
                var folder = CodingRunFolders.open(coding, "task", args[1]);
                System.out.println(List.of(coding.toFile().list()) + " " + folder.existing());
                var removed = CodingRunFolders.Folder.class.getMethod("removeMade").invoke(folder);
                System.out.println(List.of(coding.toFile().list()) + " " + removed);
            } catch (IOException e) {
                System.out.println(e.getMessage());
            }
        }
    }

    /** What {@link OpensAndRemoves} prints for the folder "named" in {@link #parent}, started where a sandbox denies {@code rules}. */
    private String openedWhereDenied(String... rules) throws Exception {
        var closed = List.of("/usr/bin/sandbox-exec", "-p", "(version 1)(allow default)" + String.join("", rules));
        var opened = ran(closed, Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                String.join(File.pathSeparator, Path.of("build/classes/java/main").toAbsolutePath().toString(),
                        Path.of("build/classes/java/test").toAbsolutePath().toString(), System.getProperty("java.class.path")),
                OpensAndRemoves.class.getName(), parent.toString(), "named");
        assertEquals(0, opened.exit());
        return opened.output();
    }

    /**
     * As some systems keep {@code /home}. The sandbox stands in for a folder's mode, since a test can make no folder of
     * another user's: the temp folder lies below {@code /private}, which is root's.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void aFolderBelowOneOfRootsThatJClawMayOnlyPassThroughIsMadeAndRemoved() throws Exception {
        assumeFalse(HarnessSandbox.runsAsRoot(), "root could change every folder on the way");
        assertTrue(parent.startsWith("/private"), parent.toString());
        var rule = "(deny file-read-data (literal \"/private\"))";
        assertNotEquals(0, ran(List.of("/usr/bin/sandbox-exec", "-p", "(version 1)(allow default)" + rule), "/bin/ls", "/private").exit(),
                "the stand-in lets /private be listed");

        assertEquals("[named] false\n[] true\n", openedWhereDenied(rule));
    }

    /** Its owner could make it writable, and then put a link on the way. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aFolderOfTheUsersOwnThatJClawMayNeitherReadNorWriteInIsNotPassedOver() throws Exception {
        var above = parent.getParent();
        var own = Stream.iterate(above, p -> p != null && HarnessSandbox.couldWrite(p, HarnessSandbox.uid()), Path::getParent)
                .map("(literal \"%s\")"::formatted).collect(Collectors.joining());
        assumeFalse(own.isEmpty(), "the temp folder is another user's");

        assertEquals("JClaw could not read the folder " + above + ": Operation not permitted\n",
                openedWhereDenied("(deny file-read-data (literal \"" + above + "\"))", "(deny file-write* " + own + ")"));
        assertEquals(List.of(), in(parent));
    }

    private record Ended(int exit, String output) {}

    private static Ended ran(List<String> within, String... command) throws Exception {
        var argv = new ArrayList<>(within);
        argv.addAll(List.of(command));
        var process = new ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(Duration.ofSeconds(60)), "still running: " + argv);
        return new Ended(process.exitValue(), output);
    }

    /** Opening one waits for a writer that never comes. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aFifoInPlaceOfTheFolderAboveHoldsTheRunUpNoTime() throws Exception {
        var coding = fifo(parent.resolve("coding"));

        var opening = CompletableFuture.runAsync(() -> assertDoesNotThrow(
                () -> assertNotOpened(coding + " is not a folder", coding, "named", parent)));

        opening.get(30, TimeUnit.SECONDS);
    }

    private static Path fifo(Path path) throws Exception {
        assertEquals(0, new ProcessBuilder("mkfifo", path.toString()).start().waitFor());
        return path;
    }

    @Test
    void aRunThatFailsHalfwayLeavesNoneOfTheFoldersMadeAboveItsOwn() throws Exception {
        var tooLong = parent.resolve("made/" + "x".repeat(300));

        assertThrows(IOException.class, () -> CodingRunFolders.open(tooLong, "task", null));

        assertEquals(List.of(), in(parent));
    }

    @Test
    void aNewFolderTakesNoNameALinkToNowhereHas() throws Exception {
        var link = Files.createSymbolicLink(parent.resolve("task"), parent.resolve("nowhere"));

        var folder = CodingRunFolders.open(parent, "task", null);

        assertEquals(parent.resolve("task-2"), folder.dir());
        assertEquals(List.of(link, folder.dir()), in(parent));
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

    /** {@code open} with a judge, by reflection, so this class also compiles over the code before JF-1545 and fails there. */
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

            assertEquals("a link was put on the way to " + coding + " while the folder was opened", e.getMessage());
            assertEquals(List.of(), in(outside));
        }
    }

    /** What the link leads to may not be listed, so nothing there can be looked at to tell that it is another folder. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aLinkToAFolderThatCannotBeReadPutOnTheWayAfterItWasJudgedFailsTheRunLeavingNothing() throws Exception {
        var behind = Files.createDirectory(outside.resolve("coding"));
        for (var name : new String[] {"named", null}) {
            var way = Files.createDirectory(parent.resolve("way-" + name));
            var coding = Files.createDirectory(way.resolve("coding"));
            allow(outside, "-wx--x--x");
            try {
                var e = assertThrows(IOException.class, () -> openJudged(coding, name, _ -> {
                    assertTrue(way.toFile().renameTo(parent.resolve("aside-" + name).toFile()));
                    assertDoesNotThrow(() -> Files.createSymbolicLink(way, outside));
                }));
                assertEquals("a link was put on the way to " + way + " while the folder was opened", e.getMessage());
            } finally {
                allow(outside, "rwx------");
            }
            assertEquals(List.of(), in(behind), "made behind the link");
        }
    }

    @Test
    void aFolderFoundBehindALinkPutInPlaceAfterItWasJudgedFailsTheRunAndStays() throws Exception {
        var coding = Files.createDirectory(parent.resolve("coding"));
        var found = Files.createDirectory(outside.resolve("named"));

        var e = assertThrows(IOException.class, () -> openJudged(coding, "named", _ -> relink(coding, outside)));

        assertEquals("a link was put on the way to " + coding + " while the folder was opened", e.getMessage());
        assertEquals(List.of(found), in(outside));
    }

    @Test
    void aFolderTheJudgeRefusesIsNotMadeNorIsItsParent() {
        var refusal = new IllegalStateException("refused");
        var seen = new ArrayList<Path>();

        var missing = parent.resolve("not/yet");
        var thrown = assertThrows(IllegalStateException.class, () -> openJudged(missing, null, dir -> {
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
    void runsOfOneTaskStartedAtOnceEachGetAFolderOfTheirOwn() throws Exception {
        try (var threads = Executors.newFixedThreadPool(8)) {
            var opening = IntStream.range(0, 400).mapToObj(_ -> threads.submit(() -> CodingRunFolders.open(parent, "task", null))).toList();
            var dirs = new HashSet<Path>();
            for (var folder : opening) {
                assertFalse(folder.get(30, TimeUnit.SECONDS).existing());
                assertTrue(dirs.add(folder.get().dir()), "two runs were given " + folder.get().dir());
            }
            assertEquals(dirs, Set.copyOf(in(parent)));
        }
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

    /** One system call that gives two paths each other's place, which Java has no method for and any other process can make. */
    private static final MethodHandle EXCHANGE = OS.WINDOWS.isCurrentOs() ? null : Linker.nativeLinker().downcallHandle(
            Linker.nativeLinker().defaultLookup().findOrThrow(OS.MAC.isCurrentOs() ? "renameatx_np" : "renameat2"),
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT));

    private static void exchange(Path one, Path other) {
        var workingFolder = OS.MAC.isCurrentOs() ? -2 : -100;
        try (var arena = Arena.ofConfined()) {
            var result = (int) EXCHANGE.invokeExact(workingFolder, arena.allocateFrom(one.toString()),
                    workingFolder, arena.allocateFrom(other.toString()), 2);
            assertEquals(0, result, "the two were not exchanged");
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** The folder {@code real} and a link to {@link #outside} taking each other's place, over and over from start to stop. */
    private final class Swaps {
        private final Path real;
        private final Path link;
        private final AtomicBoolean stop = new AtomicBoolean();
        private CompletableFuture<Void> running = CompletableFuture.completedFuture(null);

        Swaps(Path real) throws IOException {
            this.real = real;
            link = Files.createSymbolicLink(real.resolveSibling("link-" + real.getFileName()), outside);
        }

        /** Returns once they have begun. */
        void start() {
            var swapped = new CompletableFuture<Void>();
            running = CompletableFuture.runAsync(() -> {
                try {
                    while (!stop.get()) {
                        exchange(link, real);
                        exchange(link, real);
                        swapped.complete(null);
                    }
                } finally {
                    swapped.complete(null);
                }
            });
            swapped.orTimeout(30, TimeUnit.SECONDS).join();
        }

        void stop() throws Exception {
            stop.set(true);
            running.get(30, TimeUnit.SECONDS);
        }
    }

    private Path codingFor(Path run) throws IOException {
        return Files.createDirectories(parent.resolve("for-" + run.getFileName() + "/coding"));
    }

    private List<Path> runsOutside(int count) {
        return IntStream.range(0, count).mapToObj("run-%04d"::formatted).map(outside::resolve).toList();
    }

    /** Whether {@code refused} says that JClaw made {@code folder}, still under a name of its own, behind a link. */
    private static boolean strayed(IOException refused, Path folder) {
        return ("a link was put on the way to " + folder + " while the folder was opened").equals(refused.getMessage());
    }

    private static boolean isDraft(Path path) {
        return path.getFileName().toString().startsWith(".jclaw-new-");
    }

    /** {@code folder}, which a link led to, holds what it held before, {@code kept}, and nothing of the name a run asked for. */
    private static void assertHoldsOnly(List<Path> kept, Path folder) throws IOException {
        assertEquals(List.of(), kept.stream().filter(p -> !Files.exists(p)).toList(), "taken from behind the link");
        assertEquals(kept.size(), in(folder).stream().filter(p -> !isDraft(p)).count(), "made behind the link");
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void removingWhatWasMadeTakesNoFileBehindALinkPutInPlaceOfTheFolderAbove() throws Exception {
        var files = runsOutside(1000);
        for (var file : files) Files.writeString(file, "kept");

        for (var i = 0; i < files.size(); i++) {
            var name = files.get(i).getFileName().toString();
            var coding = codingFor(files.get(i));
            var folder = CodingRunFolders.open(coding, "task", name);
            var link = Files.createSymbolicLink(coding.resolveSibling("link"), outside);
            var started = new CountDownLatch(1);
            var swap = CompletableFuture.runAsync(() -> {
                started.countDown();
                exchange(link, coding);
            });
            assertTrue(started.await(30, TimeUnit.SECONDS));
            // The removal takes a few microseconds, so each starts a little later against the swap than the one before.
            for (var n = i % 200; n > 0; n--) Files.exists(outside);
            removeMade(folder);
            swap.get(30, TimeUnit.SECONDS);
        }

        assertEquals(files, in(outside));
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void openingAFolderTakesNoEmptyOneBehindALinkPutInPlaceOfTheFolderAbove() throws Exception {
        var folders = runsOutside(300);
        for (var empty : folders) Files.createDirectory(empty);

        for (var empty : folders) {
            var coding = codingFor(empty);
            var swaps = new Swaps(coding);
            swaps.start();
            try {
                CodingRunFolders.open(coding, "task", empty.getFileName().toString());
            } catch (IOException _) {
                // Refused for the link.
            } finally {
                swaps.stop();
            }
        }

        assertHoldsOnly(folders, outside);
    }

    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aFolderJudgedWhereItsNameLedIsMadeNowhereElseWhileALinkKeepsTakingTheFolderAboves() throws Exception {
        // What the path leads to while the folder above "coding" is the one swapped.
        var behind = Files.createDirectory(outside.resolve("coding"));
        var strays = 0;
        var above = false;
        for (var run : runsOutside(300)) {
            var coding = codingFor(run);
            var folder = coding.resolve(run.getFileName());
            var swaps = new Swaps(above ? coding.getParent() : coding);
            above = !above;
            try {
                openJudged(coding, run.getFileName().toString(), _ -> swaps.start());
            } catch (IOException e) {
                if (strayed(e, folder)) strays++;
            } finally {
                swaps.stop();
            }
        }

        assertHoldsOnly(List.of(behind), outside);
        assertHoldsOnly(List.of(), behind);
        assertTrue(strays >= 10, "only " + strays + " folders were made behind the link, too few to judge their removal by");
        var left = Stream.concat(in(outside).stream(), in(behind).stream()).filter(CodingRunFoldersTest::isDraft).count();
        // Each is removed unless the link stays away all the while JClaw looks for it, as it may on a busy host.
        assertTrue(left * 2 < strays, left + " of the " + strays + " folders made behind the link were left there");
    }

    @Test
    void aNameTakenByAFileWhileTheFolderIsJudgedFailsTheRunLeavingNothingBesideIt() throws Exception {
        var taken = parent.resolve("taken");

        var e = assertThrows(IOException.class, () -> openJudged(parent, "taken", dir -> {
            try {
                Files.writeString(dir, "another's");
            } catch (IOException x) {
                throw new UncheckedIOException(x);
            }
        }));

        assertEquals(taken + " is not a folder", e.getMessage());
        assertEquals(List.of(taken), in(parent));
        assertEquals("another's", Files.readString(taken));
    }

    /** Opening one waits for a writer that never comes. */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void aFifoPutInPlaceOfTheFolderAboveHoldsTheRemovalUpNoTime() throws Exception {
        var coding = Files.createDirectory(parent.resolve("coding"));
        var folder = CodingRunFolders.open(coding, "task", "made");
        Files.move(coding, parent.resolve("aside"));
        fifo(coding);

        var removal = CompletableFuture.supplyAsync(() -> {
            try {
                return removeMade(folder);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        // The run's folder is gone from its path, whoever took it from there.
        assertTrue(removal.get(30, TimeUnit.SECONDS));
        assertTrue(Files.isDirectory(parent.resolve("aside/made")));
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
