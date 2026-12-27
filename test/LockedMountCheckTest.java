import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.test.UnitTest;
import tools.HarnessSandbox;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.LockedPath.Shape;
import tools.HarnessSandbox.ProgramLock;
import tools.HarnessSandbox.SandboxUnavailableException;
import tools.HarnessSandbox.SealedFolder;
import tools.LockedMountCheck;
import utils.SandboxHiddenRoots;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The step ahead of a confined Linux command ({@link LockedMountCheck}, JF-829, JF-1491): what it is asked to find and
 * which commands start on a mount table, on any host, and, on Linux, what it does with bwrap's own mounts. What a folder
 * swapped before a command starts does to it, {@code SandboxMountSwapTest} and {@code LoosenedServerProgramLockTest} run
 * whole.
 */
class LockedMountCheckTest extends UnitTest {

    private static final String STARTED = "started\nexit 0";
    private static final String REFUSED = LockedMountCheck.REFUSAL + "\nexit 126";

    private Path root;

    @BeforeEach
    void setUp() throws IOException {
        root = SandboxHiddenRoots.canonical(Files.createTempDirectory("jf829-check-"));
    }

    @AfterEach
    void tearDown() throws IOException {
        try (var walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    // ===== what it is asked to find =====

    /**
     * Each mount asked of bwrap in its order, by kind: the lock's that are bound onto themselves first, each with the
     * device and inode that stand there. A folder the lock has bwrap make holds nothing to compare, and one
     * already gone answers to no inode, so the command does not start.
     */
    @Test
    void theCheckLooksForEachMountInItsOrderAndForWhatStoodAtTheLocksPaths() throws IOException {
        var pinned = Files.createDirectories(root.resolve("pinned"));
        var inside = Files.createDirectories(root.resolve("sealed/inside"));
        var program = Files.writeString(pinned.resolve("server"), "x");
        var gone = root.resolve("gone");
        var made = root.resolve("made");
        var lock = new ProgramLock(List.of(new LockedPath(program, Shape.PRESENT),
                new LockedPath(made, Shape.MISSING_FOLDER)), List.of(pinned, gone),
                List.of(new SealedFolder(inside.getParent(), List.of(inside))), false);

        var ahead = LockedMountCheck.ahead(List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/", "--tmpfs", "/run",
                "--bind", s(pinned), s(pinned), "--bind", s(gone), s(gone),
                "--ro-bind", s(inside.getParent()), s(inside.getParent()), "--bind", s(inside), s(inside),
                "--ro-bind-try", "/srv", "/srv", "--proc", "/proc", "--ro-bind", s(program), s(program),
                "--tmpfs", s(made), "--remount-ro", s(made)), lock, List.of());

        assertEquals(List.of("/bin/sh", "-c"), ahead.subList(0, 2));
        assertEquals(List.of("jclaw", "/usr/bin/awk", LockedMountCheck.MOUNTS, String.valueOf(ahead.size() - 4),
                LockedMountCheck.REFUSAL, "/proc/self/mountinfo", "/usr/bin/stat"), ahead.subList(3, 10));
        assertEquals(String.join(" ", id(pinned), "gone", id(inside.getParent()), id(inside), id(program)), ids(ahead));
        assertEquals("3w 4w 5r 6w 9r 1w 2h 7r? 8o 10h 11r!", words(ahead));
        assertEquals(List.of(s(pinned), s(gone), s(inside.getParent()), s(inside), s(program), "/", "/run", "/srv", "/proc",
                s(made), s(made)), paths(ahead));
    }

    private static String ids(List<String> ahead) {
        return ahead.get(10);
    }

    private static String words(List<String> ahead) {
        return ahead.get(11);
    }

    /** What follows the host's mounts, of which macOS has no table. */
    private static List<String> paths(List<String> ahead) {
        return ahead.subList(13 + Integer.parseInt(ahead.get(12)), ahead.size());
    }

    /** With no path of a lock's to look for, {@code stat} is not run. */
    @Test
    void aCommandNoLockIsHeldAgainstIsCheckedByAwkAlone() {
        var ahead = LockedMountCheck.ahead(List.of("bwrap", "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp",
                "--bind", s(root), s(root)), ProgramLock.NONE, List.of());

        assertEquals(List.of("", ""), ahead.subList(9, 11));
        assertEquals("1r 2o 3h 4w", words(ahead));
        assertEquals(List.of("/", "/dev", real("/tmp"), s(root)), paths(ahead));
    }

    /**
     * The system's own copy of a program, whatever the PATH names; without one, the first on the PATH that JClaw's user
     * could not replace, since an agent's command runs as that user; and with neither the reason, which a coding run's
     * error gives alone.
     */
    @Test
    void theChecksProgramsAreThoseNoCommandCouldReplace() throws Exception {
        assumeFalse(HarnessSandbox.runsAsRoot(), "root replaces any program");
        var own = Files.createSymbolicLink(root.resolve("awk"), Path.of("/usr/bin/awk"));
        var nowhere = List.of(s(root.resolve("none")), s(root.resolve("nor")));

        assertEquals("/usr/bin/awk", awkFrom(List.of(nowhere.getFirst(), "/usr/bin"), s(root)));
        assertEquals("/usr/bin/awk", awkFrom(nowhere, s(root) + ":bin::/usr/bin"));
        assertTrue(Files.isExecutable(own), "the one passed over runs");
        var ownPath = s(root);
        assertEquals("the sandbox needs awk, and this host has none in " + nowhere.getFirst() + " or " + nowhere.getLast()
                        + ", nor on JClaw's PATH where JClaw's user could not replace it",
                assertThrows(SandboxUnavailableException.class, () -> awkFrom(nowhere, ownPath)).getMessage());
        assertThrows(SandboxUnavailableException.class, () -> awkFrom(nowhere, ""));
    }

    private static String awkFrom(List<String> system, String pathEnv) throws Exception {
        var program = LockedMountCheck.class.getDeclaredMethod("program", String.class, List.class, String.class);
        program.setAccessible(true);
        try {
            return (String) program.invoke(null, "awk", system, pathEnv);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof SandboxUnavailableException refused ? refused : e;
        }
    }

    /**
     * NFS does not say which of its folders a mount shows, so what each path on it is bound to goes by its inode too, as a
     * lock's does. A path emptied later is not asked for, nor one of another file system, below it or beside it.
     */
    @Test
    void aPathOnNfsBoundOntoItselfIsLookedForByItsInode() throws IOException {
        // A JVM started with no locale makes no file of a name outside ASCII.
        var name = "UTF-8".equals(System.getProperty("sun.jnu.encoding")) ? "nfs \u00e9\\x" : "nfs \\x";
        var export = Files.createDirectories(root.resolve(name));
        var ws = Files.createDirectories(export.resolve("ws"));
        var emptied = Files.createDirectories(export.resolve("emptied"));
        var local = Files.createDirectories(export.resolve("local/state"));
        var beside = Files.createDirectories(root.resolve(name + "2"));
        var gone = export.resolve("gone");
        var swapped = Files.createSymbolicLink(export.resolve("swapped"), ws);
        var at = asTheTableWrites(export);
        var host = """
                29 1 8:1 / / rw - ext4 /dev/sda1 rw
                30 29 0:44 / EXPORT rw,relatime shared:7 - TYPE server:/x rw
                31 30 8:1 /local EXPORT/local rw - ext4 /dev/sda1 rw
                """.replace("EXPORT", at);
        var mounts = new ArrayList<>(List.of("bwrap", "--ro-bind", "/", "/"));
        for (var p : List.of(ws, emptied, local, beside)) mounts.addAll(List.of("--bind", s(p), s(p)));
        mounts.addAll(List.of("--ro-bind-try", s(gone), s(gone), "--ro-bind", "/dev/null", s(ws.resolve("x")), "--tmpfs", s(emptied),
                "--bind", s(swapped), s(swapped)));

        for (var type : List.of("nfs", "nfs4")) {
            var ahead = LockedMountCheck.ahead(mounts, ProgramLock.NONE, List.of(), host.replace("TYPE", type));
            assertEquals(id(ws) + " gone gone", ids(ahead), type);
            assertEquals("2w 6r? 9w 1r 3w 4w 5w 7r! 8h", words(ahead));
        }
        assertEquals("", ids(LockedMountCheck.ahead(mounts, ProgramLock.NONE, List.of(), host.replace("TYPE", "ext4"))));
    }

    /**
     * On NFS a path of no lock's below a folder of the user's own that it may pass through and not list refuses the command
     * and names the path; on another file system no inode is read, and nothing is refused.
     */
    @Test
    void aPathOnNfsBelowAFolderThatCannotBeListedIsNamed() throws IOException {
        var dark = root.resolve("dark");
        var ws = Files.createDirectories(dark.resolve("ws"));
        var mounts = List.of("bwrap", "--ro-bind", "/", "/", "--bind", s(ws), s(ws));
        var host = "29 1 8:1 / / rw - ext4 /dev/sda1 rw\n30 29 0:44 / " + asTheTableWrites(root) + " rw - TYPE server:/x rw\n";
        var onNfs = host.replace("TYPE", "nfs4");
        Files.setPosixFilePermissions(dark, PosixFilePermissions.fromString("-wx------"));
        try {
            assumeFalse(Files.isReadable(dark), "a process that reads any folder, as root does, lists this one");
            var refusal = assertThrows(SandboxUnavailableException.class,
                    () -> LockedMountCheck.ahead(mounts, ProgramLock.NONE, List.of(), onNfs));
            assertEquals("the sandbox cannot tell what is in a folder on the way to " + ws + ", on NFS: JClaw may not list it."
                    + " Make it readable to JClaw's user (chmod u+r)", refusal.getMessage());
            assertEquals("", ids(LockedMountCheck.ahead(mounts, ProgramLock.NONE, List.of(), host.replace("TYPE", "ext4"))));
        } finally {
            Files.setPosixFilePermissions(dark, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** {@code path} with its bytes as characters, and those a mount table escapes as octal digits. */
    private static String asTheTableWrites(Path path) {
        return new String(s(path).getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1).replace("\\", "\\134")
                .replace(" ", "\\040");
    }

    /** On NFS a mount of a folder other than the one the path held is refused, and one left out for want of any is not. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aPathOnNfsThatShowsAnotherFolderFails() throws Exception {
        var ws = Files.createDirectories(root.resolve("ws"));
        var gone = s(root.resolve("gone"));
        var table = "90 40 8:1 / / ro - ext4 /dev/sda1 rw\n91 90 0:44 / " + s(ws) + " rw - nfs4 server:/x rw\n";
        var host = List.of("/ 8:1 /", s(root) + " 0:44 /");
        assertEquals(STARTED, verdict(table, "2w 3r? 1r", List.of(s(ws), gone, "/"), host, id(ws) + " gone"));
        assertEquals(REFUSED, verdict(table, "2w 3r? 1r", List.of(s(ws), gone, "/"), host, id(root) + " gone"));
        Files.createDirectory(root.resolve("gone"));
        assertEquals(REFUSED, verdict(table + "92 90 0:44 / " + gone + " ro - nfs4 server:/x rw\n", "2w 3r? 1r",
                List.of(s(ws), gone, "/"), host, id(ws) + " gone"), "one made since the arguments were built");
        var asked = id(ws);
        Files.delete(ws);
        assertEquals(REFUSED, verdict(table, "2w 1r", List.of(s(ws), "/"), host, asked), "one moved away since the table was read");
    }

    /**
     * A path of the lock's is looked for by the name it was read at, even where a folder above it is a link by now: the
     * check would otherwise look for the stand-in where the link leads, and not miss the one at the lock's own path. Any
     * other path goes by its real one, where the table has it.
     */
    @Test
    void onlyAPathThatIsNotTheLocksIsFollowedThroughALink() throws IOException {
        Files.createDirectories(root.resolve("real"));
        var swapped = Files.createSymbolicLink(root.resolve("swapped"), Path.of("real"));
        var locked = swapped.resolve("server");
        var lock = new ProgramLock(List.of(new LockedPath(locked, Shape.MISSING_FILE)), List.of(), false);

        var ahead = LockedMountCheck.ahead(List.of("bwrap", "--dev-bind", "/", "/", "--ro-bind", "/dev/null", s(locked),
                "--ro-bind", "/dev/null", s(swapped.resolve("cookie"))), lock, List.of());

        assertEquals("1w 2r! 3r!", words(ahead));
        assertEquals(List.of("/", s(locked), s(root.resolve("real/cookie"))), paths(ahead));
    }

    /**
     * A folder of the command's PATH bound read-only at a name that is a link shows what the link leads to. Any other bind
     * went in at its real path, so a link there now was swapped in.
     */
    @Test
    void onlyALinkOnTheCommandsPathMayShowAnotherFolder() throws IOException {
        var pinned = Files.createDirectories(root.resolve("pinned"));
        var link = Files.createSymbolicLink(root.resolve("link"), Files.createDirectories(root.resolve("node")));
        var lock = new ProgramLock(List.of(), List.of(pinned), false);

        var mounts = List.of("bwrap", "--ro-bind", "/", "/", "--ro-bind-try", s(link), s(link),
                "--bind", s(link), s(link), "--bind", s(pinned), s(pinned));

        var ahead = LockedMountCheck.ahead(mounts, lock, List.of("--ro-bind-try", s(link), s(link)));
        assertEquals("4w 1r 2r!? 3w", words(ahead));
        assertEquals("4w 1r 2r? 3w", words(LockedMountCheck.ahead(mounts, lock, List.of())));
        assertEquals(List.of(s(pinned), "/", s(link), s(link)), paths(ahead));
    }

    /**
     * A folder pinned ahead of an empty folder mounted over it, as the fence mounts one over the folders of the user's
     * services, is out of the command's reach, so nothing looks for it there.
     */
    @Test
    void aFolderEmptiedAfterItsPinIsNotLookedFor() {
        var lock = new ProgramLock(List.of(), List.of(Path.of("/run/user/7/x"), Path.of("/srv/a")), false);
        var ahead = LockedMountCheck.ahead(List.of("bwrap", "--dev-bind", "/", "/", "--bind", "/run/user/7/x",
                "/run/user/7/x", "--bind", "/srv/a", "/srv/a", "--tmpfs", "/run/user"), lock, List.of());
        assertEquals("3w 1w 2w 4h", words(ahead));
        assertEquals("gone", ids(ahead), "the one folder looked for, which is not there");
    }

    /**
     * A locked file the fence covers with {@code /dev/null} afterwards, as it does the X cookie a loosened server's
     * {@code -auth} names, holds another file in the end, so its own inode is not looked for: only that a read-only mount
     * stands there. One covered by a later bind of itself is still looked for by its inode.
     */
    @Test
    void aLockedPathAnotherFileCoversAfterwardsIsNotLookedForByItsInode() throws IOException {
        var cookie = Files.writeString(root.resolve("x.auth"), "cookie");
        var twice = Files.createDirectories(root.resolve("twice"));
        var lock = new ProgramLock(List.of(new LockedPath(cookie, Shape.PRESENT)), List.of(twice), false);

        var ahead = LockedMountCheck.ahead(List.of("bwrap", "--dev-bind", "/", "/", "--bind", s(twice), s(twice),
                "--dev-bind-try", s(twice), s(twice), "--ro-bind", s(cookie), s(cookie),
                "--ro-bind", "/dev/null", s(cookie)), lock, List.of());

        assertEquals("2w 3w? 1w 4r 5r!", words(ahead));
        assertEquals(id(twice) + " " + id(twice), ids(ahead));
        assertEquals(List.of(s(twice), s(twice), "/", s(cookie), s(cookie)), paths(ahead));
    }

    /**
     * A folder above a pinned one that is a link while the inodes are read answers to none: what the link leads to would
     * otherwise count as what the lock saw.
     */
    @Test
    void aPinnedFolderReachedThroughALinkAnswersToNoInode() throws IOException {
        var pinned = Files.createDirectories(root.resolve("ws/parent/pinned"));
        Files.createDirectories(root.resolve("kept/pinned"));
        var lock = new ProgramLock(List.of(), List.of(pinned), false);
        var mounts = List.of("bwrap", "--dev-bind", "/", "/", "--bind", s(pinned), s(pinned));
        assertEquals(id(pinned), ids(LockedMountCheck.ahead(mounts, lock, List.of())));

        Files.move(root.resolve("ws/parent"), root.resolve("ws/aside"));
        Files.createSymbolicLink(root.resolve("ws/parent"), Path.of("../kept"));

        assertEquals("gone", ids(LockedMountCheck.ahead(mounts, lock, List.of())));
    }

    /**
     * A pinned folder that is itself a link while the inodes are read, and a folder in a sealed one that is, answer to
     * none: the link's own inode would match again once it was back in place, with what it leads to bound writable.
     */
    @Test
    void aPinnedFolderAndOneInASealedFolderThatAreLinksAnswerToNoInode() throws IOException {
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        var inside = Files.createDirectories(root.resolve("ws/sealed/inside"));
        var sealed = inside.getParent();
        var kept = Files.createDirectories(root.resolve("kept"));
        var lock = new ProgramLock(List.of(), List.of(pinned), List.of(new SealedFolder(sealed, List.of(inside))), false);
        var mounts = List.of("bwrap", "--dev-bind", "/", "/", "--bind", s(pinned), s(pinned), "--ro-bind", s(sealed),
                s(sealed), "--bind", s(inside), s(inside));
        assertEquals(id(pinned) + " " + id(sealed) + " " + id(inside), ids(LockedMountCheck.ahead(mounts, lock, List.of())));

        for (var folder : List.of(pinned, inside)) {
            Files.move(folder, root.resolve("aside-" + folder.getFileName()));
            Files.createSymbolicLink(folder, kept);
        }

        assertEquals("gone " + id(sealed) + " gone", ids(LockedMountCheck.ahead(mounts, lock, List.of())));
    }

    /**
     * A folder of the user's own that it may pass through and not list refuses the command by name, which trying again
     * would not help.
     */
    @Test
    void aFolderAboveAPinnedOneThatCannotBeListedIsNamed() throws IOException {
        var dark = root.resolve("dark");
        var pinned = Files.createDirectories(dark.resolve("pinned"));
        var lock = new ProgramLock(List.of(), List.of(pinned), false);
        var mounts = List.of("bwrap", "--dev-bind", "/", "/", "--bind", s(pinned), s(pinned));
        Files.setPosixFilePermissions(dark, PosixFilePermissions.fromString("-wx------"));
        try {
            assumeFalse(Files.isReadable(dark), "a process that reads any folder, as root does, lists this one");
            var refusal = assertThrows(SandboxUnavailableException.class,
                    () -> LockedMountCheck.ahead(mounts, lock, List.of()));
            assertEquals("the sandbox cannot protect what is in " + dark + " for an MCP server that runs with fewer limits:"
                    + " JClaw may not list that folder. Make it readable to JClaw's user (chmod u+r)", refusal.getMessage());
        } finally {
            Files.setPosixFilePermissions(dark, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** An inode past 2^63, as a FUSE or CIFS file system may have, reads as {@code stat} in the sandbox prints it. */
    @Test
    void aLargeInodeReadsAsStatPrintsIt() {
        assertEquals("66305:18446744073709551615", LockedMountCheck.asStatPrints(66305, -1));
        assertEquals("66305:9223372036854775807", LockedMountCheck.asStatPrints(66305, Long.MAX_VALUE));
    }

    // ===== what a mount table says =====

    /** The fence's shape: JClaw's folder read-only, the workspaces in it writable, and a folder pinned there. */
    private static final String WORDS = "1w 2r 3w 4w 5h";
    private static final List<String> PATHS = List.of("/", "/srv/jclaw", "/srv/jclaw/workspace",
            "/srv/jclaw/workspace/tools", "/srv/jclaw/data");
    private static final String FENCE = """
            90 40 8:1 / / rw,nosuid - ext4 /dev/sda1 rw
            91 90 8:1 /srv/jclaw /srv/jclaw ro,nosuid - ext4 /dev/sda1 rw
            92 91 8:1 /srv/jclaw/workspace /srv/jclaw/workspace rw,nosuid - ext4 /dev/sda1 rw
            93 92 8:1 /srv/jclaw/workspace/tools /srv/jclaw/workspace/tools rw,nosuid - ext4 /dev/sda1 rw
            94 91 0:50 / /srv/jclaw/data rw,nosuid - tmpfs tmpfs rw
            """;

    @Test
    void theMountsAskedForPass() throws Exception {
        assertEquals(STARTED, verdict(FENCE, WORDS, PATHS));
    }

    /** The lock's own mount somewhere else, as bwrap leaves it where a link stood in its place. */
    @Test
    void aPinThatLandedElsewhereFails() throws Exception {
        assertEquals(REFUSED, verdict(FENCE.replace("/srv/jclaw/workspace/tools rw", "/srv/jclaw/conf rw")
                .replace(" /srv/jclaw/workspace/tools ", " /srv/jclaw/conf "), WORDS, PATHS));
        assertEquals(REFUSED, verdict(FENCE.lines().filter(l -> !l.startsWith("93 ")).toList(), WORDS, PATHS));
    }

    /**
     * A mount that is to be read-only and is not, inside a read-only folder or the folder whole, refuses the command where
     * the command can reach it.
     */
    @Test
    void aWritableMountWhereAReadOnlyOneBelongsFailsWhereItCanBeReached() throws Exception {
        var app = s(Files.createDirectories(root.resolve("it's an app")));
        var paths = List.of("/", app);
        Files.createDirectories(root.resolve("it's an app/conf"));
        var table = """
                90 40 8:1 / / rw,nosuid - ext4 /dev/sda1 rw
                91 90 8:1 APP APP ro,nosuid - ext4 /dev/sda1 rw
                """;
        var inside = "95 91 8:1 APP/conf APP/conf rw,nosuid - ext4 /dev/sda1 rw\n";
        var escaped = app.replace(" ", "\\040");
        var host = List.of("/ 8:1 /", escaped + "/conf 8:1 " + escaped + "/conf");

        assertEquals(STARTED, verdict(table.replace("APP", escaped), "1w 2r", paths, host));
        assertEquals(REFUSED, verdict((table + inside).replace("APP", escaped), "1w 2r", paths, host));
        assertEquals(REFUSED, verdict(table.replace("APP ro", "APP rw").replace("APP", escaped), "1w 2r", paths, host));
        Files.delete(root.resolve("it's an app/conf"));
        assertEquals(STARTED, verdict((table + inside).replace("APP", escaped), "1w 2r", paths, host), "nothing to reach there");
    }

    /** Anything over an empty folder that hides one of JClaw's, or in it, shows what a command may not read. */
    @Test
    void aMountOverAFolderThatHidesOneFails() throws Exception {
        assertEquals(REFUSED,
                verdict(FENCE + "95 94 8:1 /srv/jclaw/data /srv/jclaw/data ro,nosuid - ext4 /dev/sda1 rw\n", WORDS, PATHS));
        assertEquals(REFUSED,
                verdict(FENCE + "95 94 8:1 /srv/jclaw/data/db /srv/jclaw/data/db ro,nosuid - ext4 /dev/sda1 rw\n", WORDS, PATHS));
        assertEquals(REFUSED, verdict(FENCE, WORDS, PATHS, List.of("/ 8:1 /", "/srv/jclaw/data 0:50 /")),
                "nor is the host's own folder an empty one for being held in memory too");
    }

    /**
     * A read-only bind of a folder above an emptied one, over itself, shows that one again: it leads where the host's path
     * does and is read-only as it was asked to be, so only the empty folder it covers tells, on a host that has a mount of
     * its own at that folder too.
     */
    @Test
    void aReadOnlyBindOverAFolderThatHidesOneFails() throws Exception {
        var paths = List.of("/", "/home/op", "/nonexistent-jf1491/skills/x");
        var table = """
                90 40 8:1 / / ro - ext4 /dev/sda1 rw
                91 90 0:50 / /home/op rw - tmpfs tmpfs rw
                """;
        var over = "92 90 8:1 /home /home ro - ext4 /dev/sda1 rw\n";
        assertEquals(STARTED, verdict(table, "1r 2h 3r?", paths));
        assertEquals(REFUSED, verdict(table + over, "1r 2h 3r?", paths));
        assertEquals(REFUSED, verdict(table + over, "1r 2h 3r?", paths, List.of("/ 8:1 /", "/home 8:1 /home")));
    }

    /** One neither asked for nor the host's own, though it leads where the host's path does: a bind that landed there. */
    @Test
    void aMountNobodyAskedForFails() throws Exception {
        var landed = FENCE + "95 92 8:1 /srv/jclaw/workspace/other /srv/jclaw/workspace/other rw - ext4 /dev/sda1 rw\n";
        assertEquals(REFUSED, verdict(landed, WORDS, PATHS));
        assertEquals(STARTED, verdict(landed, WORDS, PATHS,
                List.of("/ 8:1 /", "/srv/jclaw/workspace/other 8:1 /srv/jclaw/workspace/other")), "a mount of the host's own");
    }

    /** bwrap leaves an optional mount out where nothing stands at its path, so one missing where something does went elsewhere. */
    @Test
    void anOptionalMountMayBeMissingOnlyWhereNothingStandsAtItsPath() throws Exception {
        var there = s(Files.createDirectories(root.resolve("it's $there")));
        var missing = s(root.resolve("mis sing"));
        var table = "90 40 8:1 / / rw - ext4 /dev/sda1 rw\n";

        assertEquals(STARTED, verdict(table, "1w 2r? 3w?", List.of("/", missing, s(root.resolve("nor this")))));
        assertEquals(REFUSED, verdict(table, "1w 2r", List.of("/", missing)), "one bwrap was to make in any case");
        assertEquals(REFUSED, verdict(table, "1w 2r? 3r?", List.of("/", missing, there)));
        assertEquals(REFUSED, verdict(table, "1w 2r? 3r?", List.of("/", there, missing)));
    }

    /** What a later mount asked for above it covers is out of the command's reach; what an earlier one lies above is not. */
    @Test
    void aMountOneAskedForLaterCoversNeedNotStand() throws Exception {
        var table = "90 40 8:1 / / rw - ext4 /dev/sda1 rw\n91 90 0:50 / /run/user rw - tmpfs tmpfs rw\n";
        assertEquals(STARTED, verdict(table, "1w 2w 3h", List.of("/", "/run/user/7/x", "/run/user")));
        assertEquals(REFUSED, verdict(table, "1w 2h 3w", List.of("/", "/run/user", "/run/user/7/x")));
    }

    @Test
    void aTableWithNothingAtTheRootFails() throws Exception {
        assertEquals(REFUSED, verdict("", "1w", List.of("/")));
    }

    /**
     * A mount that leads elsewhere than the host's own path does shows a folder at another's name, as a bind does whose
     * source was a link while bwrap looked it up: at the pinned path itself, or, once that name was swapped away again, at
     * one nobody asked for, whatever stands at the pinned path by then.
     */
    @Test
    void aMountThatLeadsElsewhereThanTheHostsPathFails() throws Exception {
        assertEquals(REFUSED, verdict(FENCE.replace(" /srv/jclaw/workspace/tools /srv", " /srv/jclaw/conf /srv"), WORDS, PATHS));
        assertEquals(REFUSED, verdict(FENCE.replace("93 92 8:1", "93 92 8:2"), WORDS, PATHS));
        for (var shown : List.of("/srv/jclaw/conf", "/srv/jclaw/data")) {
            assertEquals(REFUSED, verdict(FENCE + "95 92 8:1 " + shown + " /srv/jclaw/workspace/other rw - ext4 /dev/sda1 rw\n",
                    WORDS, PATHS), shown);
        }
        assertEquals(REFUSED, verdict(FENCE, WORDS, PATHS, List.of()), "nor does anything where JClaw cannot read its own");
    }

    /**
     * The host's own mounts pass, each where it is: a file system whose root is a folder of its device, as btrfs has them,
     * and one that does not say what a mount leads to, where the device alone counts.
     */
    @Test
    void theHostsOwnMountsPass() throws Exception {
        var host = List.of("/ 8:1 /", "/srv/jclaw 0:31 /@jclaw", "/home 0:44 /");
        var subvolume = FENCE.replace("8:1 /srv/jclaw", "0:31 /@jclaw");
        var table = subvolume + "96 90 0:44 / /home rw - nfs4 server:/export rw\n97 96 0:44 / /home/op/x rw - nfs4 server:/export rw\n";
        var words = WORDS + " 6w";
        var paths = Stream.concat(PATHS.stream(), Stream.of("/home/op/x")).toList();
        assertEquals(STARTED, verdict(table, words, paths, host));
        assertEquals(REFUSED, verdict(table.replace("97 96 0:44", "97 96 8:1"), words, paths, host));
        assertEquals(REFUSED, verdict(table.replaceFirst("/@jclaw/workspace/tools", "/@other/workspace/tools"), words, paths, host));
    }

    /** A file's stand-in, which JClaw puts at a path itself, and a device of the host's in the sandbox's own folder. */
    @Test
    void aStandInIsNotLookedForOnTheHost() throws Exception {
        var paths = List.of("/", "/dev", "/home/op/.npmrc");
        var table = """
                90 40 8:1 / / rw - ext4 /dev/sda1 rw
                91 90 0:60 / /dev rw - tmpfs tmpfs rw
                92 91 0:5 /null /dev/null rw - devtmpfs dev rw
                93 90 0:5 /null /home/op/.npmrc ro - devtmpfs dev rw
                """;
        var host = List.of("/ 8:1 /", "/dev 0:5 /");
        assertEquals(STARTED, verdict(table, "1w 2o 3r!", paths, host));
        assertEquals(REFUSED, verdict(table, "1w 2o 3r", paths, host));
    }

    private static final String OWN_WORDS = "1w 2o 3o";
    private static final List<String> OWN_PATHS = List.of("/", "/dev", "/proc");
    private static final List<String> WITH_OWN_OF_THE_HOSTS = List.of("/ 8:1 /", "/dev 0:5 /", "/dev/shm 0:25 /",
            "/dev/pts 0:24 /", "/proc 0:4 /");
    private static final String OWN = """
            90 40 8:1 / / rw - ext4 /dev/sda1 rw
            91 90 0:60 / /dev rw - tmpfs tmpfs rw
            92 91 0:5 /null /dev/null rw - devtmpfs dev rw
            93 91 0:61 / /dev/pts rw - devpts devpts rw
            94 90 0:62 / /proc rw - proc proc rw
            95 94 0:62 /sys /proc/sys ro - proc proc rw
            """;

    /**
     * Below a device folder or a process list of the sandbox's own, only what bwrap itself puts there: a device of the
     * host's, a terminal folder, the terminal it was started from, and a part of that list bound read-only over itself.
     */
    @Test
    void aFolderShownBelowTheSandboxsOwnDeviceFolderFails() throws Exception {
        assertEquals(STARTED, verdict(OWN, OWN_WORDS, OWN_PATHS, WITH_OWN_OF_THE_HOSTS));
        assertEquals(STARTED, verdict(OWN + "96 91 0:24 /3 /dev/console rw - devpts devpts rw\n", OWN_WORDS, OWN_PATHS,
                WITH_OWN_OF_THE_HOSTS));
        for (var name : List.of("/dev/shm", "/dev/null", "/dev/console", "/proc/sys")) {
            var parent = name.startsWith("/proc") ? "95" : name.equals("/dev/null") ? "92" : "91";
            assertEquals(REFUSED, verdict(OWN + "96 " + parent + " 8:1 /srv/jclaw/data " + name + " ro - ext4 /dev/sda1 rw\n",
                    OWN_WORDS, OWN_PATHS, WITH_OWN_OF_THE_HOSTS), name);
        }
    }

    /**
     * The host's own process list, device folder, shared memory and terminals each lead where the host's path does, and are
     * not the sandbox's: a command that found one there would see the host's (JF-1491).
     */
    @Test
    void aFileSystemOfTheHostsWhereTheSandboxHasItsOwnFails() throws Exception {
        for (var shown : List.of("96 94 0:4 / /proc rw - proc proc rw", "96 91 0:5 / /dev rw - devtmpfs dev rw",
                "96 91 0:25 / /dev/shm rw - tmpfs tmpfs rw", "96 93 0:24 / /dev/pts rw - devpts devpts rw",
                "96 91 0:5 /kvm /dev/kvm rw - devtmpfs dev rw")) {
            assertEquals(REFUSED, verdict(OWN + shown + "\n", OWN_WORDS, OWN_PATHS, WITH_OWN_OF_THE_HOSTS), shown);
        }
    }

    /**
     * A file replaced on the host since bwrap bound it, as a harness replaces its settings, leaves the command starting:
     * the kernel still names where it was. One of another path's, replaced too, does not.
     */
    @Test
    void aFileReplacedSinceItWasBoundPasses() throws Exception {
        var paths = List.of("/", "/home/op", "/home/op/.claude.json");
        var table = """
                90 40 8:1 / / ro - ext4 /dev/sda1 rw
                91 90 0:50 / /home/op rw - tmpfs tmpfs rw
                92 91 8:1 /home/op/.claude.json//deleted /home/op/.claude.json ro - ext4 /dev/sda1 rw
                """;
        assertEquals(STARTED, verdict(table, "1r 2h 3r", paths));
        assertEquals(REFUSED, verdict(table.replace("/op/.claude.json//deleted", "/op/.netrc//deleted"), "1r 2h 3r", paths));
        assertEquals(STARTED, verdict("90 40 8:1 / / ro - ext4 /dev/sda1 rw\n91 90 8:2 /x//deleted /etc/hosts ro - ext4 d rw\n",
                "1r", List.of("/"), List.of("/ 8:1 /", "/etc/hosts 8:2 /x//deleted")), "so is one of the host's own mounts");
    }

    /** Each mount of the host's a path leads to, as its table writes them, without those another covers. */
    @Test
    void theHostsMountsAreThoseAPathLeadsTo() {
        assertEquals(List.of("/ 8:1 /", "/data 8:3 /", "/lib 8:4 /", "/a\\040b 8:1 /srv/a\\040b"), LockedMountCheck.hostMounts("""
                29 1 8:1 / / rw - ext4 /dev/sda1 rw
                30 29 8:2 / /data rw shared:1 - ext4 /dev/sdb1 rw
                31 30 8:3 / /data rw - ext4 /dev/sdc1 rw
                32 30 8:5 / /data/hidden rw - ext4 /dev/sde1 rw
                33 29 8:6 / /lib/cache rw - ext4 /dev/sdf1 rw
                34 29 8:4 / /lib rw - ext4 /dev/sdd1 rw
                35 29 8:1 /srv/a\\040b /a\\040b rw - ext4 /dev/sda1 rw
                """));
        assertEquals(List.of(), LockedMountCheck.hostMounts(""));
    }

    /**
     * A mount another one covers says nothing, whatever the table's order: the host's own under a folder the fence
     * empties, one beneath a mount over the folder above it, and the same path mounted twice.
     */
    @Test
    void aCoveredMountIsPassedOver() throws Exception {
        assertEquals(STARTED, verdict("""
                95 91 8:2 / /srv/jclaw/data rw,nosuid - ext4 /dev/sdb1 rw
                96 91 8:3 / /srv/jclaw/lib/cache rw,nosuid - ext4 /dev/sdc1 rw
                97 91 8:4 / /srv/jclaw/lib ro,nosuid - ext4 /dev/sdd1 rw
                98 95 0:50 / /srv/jclaw/data rw,nosuid - tmpfs tmpfs rw
                """ + FENCE.lines().filter(l -> !l.startsWith("94 ")).collect(Collectors.joining("\n", "", "\n")),
                WORDS, PATHS, List.of("/ 8:1 /", "/srv/jclaw/data 8:2 /", "/srv/jclaw/lib 8:4 /")));
    }

    /** The table writes a space, a tab, a line break and a backslash in a path as octal digits. */
    @Test
    void aPathTheTableEscapesIsFound() throws Exception {
        var paths = new ArrayList<>(PATHS);
        paths.set(3, "/srv/jclaw/workspace/a b\tc\nd\\e");
        assertEquals(STARTED, verdict(FENCE.replace("/workspace/tools", "/workspace/a\\040b\\011c\\012d\\134e"),
                WORDS, paths));
    }

    /**
     * A name of any bytes is one the table holds as it is, but for a space, a tab, a line break and a backslash, and each
     * of the host's reaches the check in ASCII and is found again.
     */
    @Test
    void aMountOfTheHostsIsFoundByANameOfAnyBytes() throws Exception {
        var bytes = new StringBuilder("/mnt/");
        for (char c = 1; c <= 0xFF; c++) if (" \t\n\\/".indexOf(c) < 0) bytes.append(c);
        var host = List.of("/ 8:1 /", bytes + " 0:44 /", "/mnt/a\\040b\\134c 0:45 /caf\u00e9");
        var table = "90 40 8:1 / / rw - ext4 /dev/sda1 rw\n91 90 0:44 / " + bytes + " rw - tmpfs t rw\n"
                + "92 90 0:45 /caf\u00e9 /mnt/a\\040b\\134c rw - tmpfs t rw\n";

        assertTrue(LockedMountCheck.tables(host).stream().allMatch(a -> a.chars().allMatch(c -> c == '\n' || c >= ' ' && c <= '~')),
                "ASCII alone");
        assertEquals(STARTED, verdict(table, "1w", List.of("/"), host));
        assertEquals(REFUSED, verdict(table, "1w", List.of("/"), List.of(host.getFirst(), host.getLast())));
        assertEquals(REFUSED, verdict(table.replace("0:45 /caf\u00e9", "0:45 /caf\u00e8"), "1w", List.of("/"), host));
    }

    /** bwrap takes no more than 9000 arguments, and Linux none of 128 KiB or more. */
    @Test
    void anyNumberOfHostMountsTakesAFewArguments() {
        var longest = "/" + "\u00e9".repeat(4094);
        var tables = LockedMountCheck.tables(IntStream.range(0, 9000).mapToObj(i -> "/mnt/" + i + " 0:" + i + " /").toList());

        assertEquals(3, tables.size());
        assertEquals(9000, tables.stream().mapToLong(t -> t.lines().count()).sum());
        assertTrue(LockedMountCheck.tables(Collections.nCopies(20, longest + " 0:1 " + longest)).stream()
                .allMatch(t -> t.length() < 128 << 10));
        assertEquals(List.of(), LockedMountCheck.tables(List.of()));
    }

    /** One mount with an odd name, wherever it is, refuses no command. */
    @Test
    void aMountWhoseNameIsInNoCharsetPasses() throws Exception {
        var odd = "95 90 0:44 / /mnt/caf\u00e9\r rw - tmpfs t rw\n";
        var host = LockedMountCheck.hostMounts("29 1 8:1 / / rw - ext4 /dev/sda1 rw\n30 29 0:44 / /mnt/caf\u00e9\r rw - tmpfs t rw\n");

        assertEquals(List.of("/ 8:1 /", "/mnt/caf\u00e9\r 0:44 /"), host);
        assertEquals(STARTED, verdict(FENCE + odd, WORDS, PATHS, host));
        assertEquals(REFUSED, verdict(FENCE + odd, WORDS, PATHS), "one the host does not have still does");
    }

    /** A mount may be bound writable inside a sealed folder and read-only again inside that, the last one asked for deciding. */
    @Test
    void theLastMountAskedForAtOrAboveAPathDecides() throws Exception {
        var words = "1r 2w 3r 4w 5r";
        var paths = List.of("/", "/w", "/w/links", "/w/links/a", "/w/links/a/server");
        var table = """
                90 40 8:1 / / ro,nosuid - ext4 /dev/sda1 rw
                91 90 8:1 /w /w rw,nosuid shared:1 master:2 - ext4 /dev/sda1 rw
                92 91 8:1 /w/links /w/links ro,nosuid - ext4 /dev/sda1 rw
                93 92 8:1 /w/links/a /w/links/a rw,nosuid - ext4 /dev/sda1 rw
                94 93 8:1 /w/links/a/server /w/links/a/server ro,nosuid - ext4 /dev/sda1 rw
                """;
        assertEquals(STARTED, verdict(table, words, paths));
        assertEquals(REFUSED, verdict(table.replace("8:1 /w/links/a/server", "8:1 /w/links/a/other"), words, paths));
    }

    private String verdict(List<String> table, String words, List<String> paths) throws Exception {
        return verdict(String.join("\n", table) + "\n", words, paths);
    }

    /** {@link #verdict(String, String, List, List)} on a host with one file system. */
    private String verdict(String table, String words, List<String> paths) throws Exception {
        return verdict(table, words, paths, List.of("/ 8:1 /"));
    }

    /**
     * What comes of a command behind the check where the sandbox's mounts are {@code table} and the host's {@code host}, each
     * character of both a byte, in this host's own shell and awk.
     */
    private String verdict(String table, String words, List<String> paths, List<String> host) throws Exception {
        return verdict(table, words, paths, host, "");
    }

    /** {@link #verdict(String, String, List, List)} where the first paths are to answer to the inodes {@code ids}. */
    private String verdict(String table, String words, List<String> paths, List<String> host, String ids) throws Exception {
        var mountinfo = Files.writeString(root.resolve("mountinfo"), table, StandardCharsets.ISO_8859_1);
        var tables = LockedMountCheck.tables(host);
        var argv = new ArrayList<>(LockedMountCheck.ahead(List.of("bwrap"), ProgramLock.NONE, List.of()).subList(0, 6));
        argv.addAll(List.of("", LockedMountCheck.REFUSAL, s(mountinfo), "/usr/bin/stat", ids, words, String.valueOf(tables.size())));
        argv.addAll(tables);
        argv.addAll(paths);
        argv.set(6, String.valueOf(argv.size() - 4));
        argv.addAll(List.of("echo", "started"));
        return run(new ProcessBuilder(argv));
    }

    private static String run(ProcessBuilder builder) throws Exception {
        var process = builder.redirectErrorStream(true).start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return out + "exit " + process.waitFor();
    }

    // ===== what it does with bwrap's mounts, on Linux =====

    /**
     * The command starts, its arguments and environment as given, where bwrap's mounts are those asked for: a variable
     * of the check's own never reaches it.
     */
    @Test
    void aCommandWhoseMountsAreAsAskedStarts() throws Exception {
        var kept = Files.createDirectories(root.resolve("kept dir"));
        var pinned = Files.createDirectories(root.resolve("ws/pinned $x \"y\""));
        assertEquals("a b|$c|mine|theirs|exit 0", start(mounts("--ro-bind", kept, pinned), mounts("--ro-bind", kept, pinned), pinned));
    }

    /** Nothing starts where a folder that is to be read-only came out writable. */
    @Test
    void aCommandWithAWritableMountWhereAReadOnlyOneBelongsDoesNotStart() throws Exception {
        var kept = Files.createDirectories(root.resolve("kept"));
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        assertEquals(REFUSED,
                start(mounts("--bind", kept, pinned), mounts("--ro-bind", kept, pinned), pinned));
    }

    /** Nor where another folder stands at a pinned one's path, the same mounts standing. */
    @Test
    void aCommandWithAnotherFolderAtAPinnedPathDoesNotStart() throws Exception {
        var kept = Files.createDirectories(root.resolve("kept"));
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        var bound = new ArrayList<>(mounts("--ro-bind", kept, pinned));
        bound.set(bound.size() - 2, s(kept));
        assertEquals(REFUSED, start(bound, mounts("--ro-bind", kept, pinned), pinned));
    }

    /**
     * Nor where a folder above a pinned one was a link while JClaw read the inodes and while bwrap looked up what to
     * bind, and real again for the mount: what stands there is then the read-only folder's, bound writable.
     */
    @Test
    void aCommandWhosePinnedFolderWasReadThroughALinkDoesNotStart() throws Exception {
        assumeLinuxSandbox();
        var kept = Files.createDirectories(root.resolve("kept/pinned"));
        var pinned = Files.createDirectories(root.resolve("ws/parent/pinned"));
        var asked = mounts("--ro-bind", kept, pinned);
        var bound = new ArrayList<>(asked);
        bound.set(bound.size() - 2, s(kept));
        Files.move(root.resolve("ws/parent"), root.resolve("ws/aside"));
        Files.createSymbolicLink(root.resolve("ws/parent"), Path.of("../kept"));
        var ahead = LockedMountCheck.ahead(asked, new ProgramLock(List.of(), List.of(pinned), false), List.of());
        Files.delete(root.resolve("ws/parent"));
        Files.move(root.resolve("ws/aside"), root.resolve("ws/parent"));

        assertEquals(REFUSED, started(bound, ahead, Map.of()));
    }

    /** A locked file covered afterwards by {@code /dev/null}, as a display's cookie is, leaves the command starting. */
    @Test
    void aCommandWhoseLockedFileIsCoveredAfterwardsStarts() throws Exception {
        assumeLinuxSandbox();
        var cookie = Files.writeString(root.resolve("x.auth"), "cookie");
        var mounts = List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/", "--ro-bind", s(cookie), s(cookie),
                "--ro-bind", "/dev/null", s(cookie));
        var ahead = LockedMountCheck.ahead(mounts, new ProgramLock(List.of(new LockedPath(cookie, Shape.PRESENT)), List.of(),
                false), List.of());
        assertEquals("a b|$c|||exit 0", started(mounts, ahead, Map.of()));
        var uncovered = mounts.subList(0, mounts.size() - 3);
        var writable = new ArrayList<>(uncovered);
        writable.set(writable.size() - 3, "--bind");
        assertEquals(REFUSED, started(writable, ahead, Map.of()), "a writable one refuses it");
    }

    /**
     * bwrap cannot make read-only a mount in a folder it may not search, such as another user's, and leaves it: the
     * command cannot reach it either, so it starts. Where it can, it does not.
     */
    @Test
    void aWritableMountTheCommandCannotReachLeavesItStarting() throws Exception {
        assumeLinuxSandbox();
        var kept = Files.createDirectories(root.resolve("kept"));
        var closed = Files.createDirectories(kept.resolve("closed"));
        var mount = Files.createDirectories(closed.resolve("mount"));
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        var asked = with(mounts("--ro-bind", kept, pinned), List.of("--ro-bind", s(mount), s(mount)));
        var bound = with(mounts("--ro-bind", kept, pinned), List.of("--bind", s(mount), s(mount)));

        assertEquals(REFUSED, start(bound, asked, pinned));

        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isExecutable(closed), "a process that searches any folder, as root does, reaches the mount");
            assertEquals("a b|$c|mine|theirs|exit 0", start(bound, asked, pinned));
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * gawk 5.2 and later keep their variables between runs in the file {@code GAWK_PERSIST_FILE} names, which an earlier
     * command can fill and this one's environment name: here with the answer that the writable folder was asked for so.
     */
    @Test
    void aFileOfAwkVariablesTheCommandNamesDoesNotChangeTheAnswer() throws Exception {
        assumeLinuxSandbox();
        var kept = Files.createDirectories(root.resolve("kept"));
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        var variables = Files.createFile(root.resolve("variables"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (var file = FileChannel.open(variables, StandardOpenOption.WRITE)) {
            file.write(ByteBuffer.allocate(1), (1L << 30) - 1);
        }
        var persisted = Map.of("GAWK_PERSIST_FILE", s(variables));
        var prepare = new ProcessBuilder("/usr/bin/awk", "BEGIN { last[ARGV[1]] = 99; kind[ARGV[1]] = \"w\" }", s(kept));
        prepare.environment().putAll(persisted);
        run(prepare);
        var read = new ProcessBuilder("/usr/bin/awk", "BEGIN { print kind[ARGV[1]] }", s(kept));
        read.environment().putAll(persisted);
        assumeTrue("w\nexit 0".equals(run(read)), "this host's awk keeps no variables between runs");

        assertEquals(REFUSED,
                start(mounts("--bind", kept, pinned), mounts("--ro-bind", kept, pinned), pinned, persisted));
    }

    /** No variable of the command's reaches the two programs the check runs, whichever awk and stat a host has. */
    @Test
    void theChecksProgramsStartWithNoVariableOfTheCommands() throws Exception {
        assumeLinuxSandbox();
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        for (var name : List.of("awk", "stat")) {
            var programs = Files.createDirectories(root.resolve("programs-" + name));
            for (var real : List.of("sh", "env", "cat", "awk")) Files.copy(Path.of("/usr/bin", real), programs.resolve(real));
            Files.deleteIfExists(programs.resolve(name));
            Files.writeString(programs.resolve(name), "#!/bin/sh\ncat /proc/$$/environ > '" + root.resolve(name) + "'\n");
            Files.setPosixFilePermissions(programs.resolve(name), PosixFilePermissions.fromString("rwxr-xr-x"));
            var asked = List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/", "--ro-bind", s(programs), "/usr/bin",
                    "--bind", s(pinned), s(pinned));

            start(asked, asked, pinned, Map.of("GAWK_PERSIST_FILE", "/x"));

            assertEquals(List.of("LC_ALL=C", "PATH=/usr/bin:/bin"), Arrays.stream(Files.readString(root.resolve(name)).split("\0"))
                    .filter(v -> !v.matches("(PWD|OLDPWD|SHLVL|_)=.*")).sorted().toList(), name + ", but for what a shell sets itself");
        }
    }

    /**
     * bash takes a builtin's name from a function its environment holds, {@code sh} too, but for the few POSIX calls
     * special. A command whose environment holds one for each other builtin is refused all the same.
     */
    @Test
    void aFunctionTheCommandsEnvironmentHoldsDoesNotChangeTheAnswer() throws Exception {
        assumeLinuxSandbox();
        var bash = Path.of("/usr/bin/bash");
        assumeTrue(Files.isExecutable(bash) && Files.isSymbolicLink(Path.of("/usr/bin/sh")), "a bash to be sh here");
        var kept = Files.createDirectories(root.resolve("kept"));
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        var functions = Stream.of("exit", "shift", "exec", "eval", "set", "printf", "echo", "test", "[", "command", "read",
                "local", "true", "false", "cd").collect(Collectors.toUnmodifiableMap(name -> "BASH_FUNC_" + name + "%%",
                name -> "() { /usr/bin/echo ran " + name + "; }"));
        var asBash = List.of("--ro-bind", s(bash), s(Path.of("/usr/bin/sh").toRealPath()));
        var asked = with(mounts("--ro-bind", kept, pinned), asBash);

        assertEquals("ran printf\nexit 0", run(builder(with(mounts("--ro-bind", kept, pinned), with(asBash,
                List.of("/bin/sh", "-c", "printf x"))), functions)), "or this bash takes none, and the rest proves nothing");
        assertEquals(REFUSED, start(with(mounts("--bind", kept, pinned), asBash), asked, pinned, functions));
    }

    private static List<String> with(List<String> first, List<String> second) {
        return Stream.concat(first.stream(), second.stream()).toList();
    }

    /**
     * A folder of the command's PATH below an emptied one is bound back at its own name, a link's too, as fnm leaves one
     * below the user's runtime folder: the command starts and reads it there. A link swapped in for any other folder bound
     * back there refuses it.
     */
    @Test
    void aFolderBoundBackAtALinksNameDoesNotRefuseTheCommand() throws Exception {
        assumeLinuxSandbox();
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        Files.writeString(Files.createDirectories(root.resolve("node/bin")).resolve("tool"), "tool");
        var runtime = Files.createDirectories(root.resolve("run"));
        var bin = Files.createSymbolicLink(runtime.resolve("shell"), Path.of("../node")).resolve("bin");
        var bound = List.of("bwrap", "--unshare-user", "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", s(runtime),
                "--ro-bind-try", s(bin), s(bin), "--bind", s(pinned), s(pinned));

        var lock = new ProgramLock(List.of(), List.of(pinned), false);
        var ownRuntime = List.of("--tmpfs", s(runtime), "--ro-bind-try", s(bin), s(bin));

        assertEquals("a b|$c|mine|theirs|exit 0", started(bound, LockedMountCheck.ahead(bound, lock, ownRuntime), VARIABLES));
        assertEquals(REFUSED,
                started(bound, LockedMountCheck.ahead(bound, lock, List.of()), VARIABLES));
    }

    private static List<String> mounts(String keptFlag, Path kept, Path pinned) {
        return List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/", keptFlag, s(kept), s(kept),
                "--bind", s(pinned), s(pinned));
    }

    /** Of the command's own, named as two of the check's are. */
    private static final Map<String, String> VARIABLES = Map.of("words", "mine", "paths", "theirs");

    /** What a command prints that {@code bound} starts behind the check for {@code asked}, {@code pinned} the lock's. */
    private static String start(List<String> bound, List<String> asked, Path pinned) throws Exception {
        assumeLinuxSandbox();
        return start(bound, asked, pinned, VARIABLES);
    }

    private static String start(List<String> bound, List<String> asked, Path pinned, Map<String, String> environment)
            throws Exception {
        return started(bound, LockedMountCheck.ahead(asked, new ProgramLock(List.of(), List.of(pinned), false), List.of()), environment);
    }

    /** What a command prints that {@code bound} starts behind {@code ahead}. */
    private static String started(List<String> bound, List<String> ahead, Map<String, String> environment) throws Exception {
        var argv = new ArrayList<>(bound);
        argv.addAll(ahead);
        argv.addAll(List.of("sh", "-c", "printf '%s|' \"$@\" \"$words\" \"$paths\"", "sh", "a b", "$c"));
        return run(builder(argv, environment));
    }

    private static ProcessBuilder builder(List<String> argv, Map<String, String> environment) {
        var builder = new ProcessBuilder(argv);
        builder.environment().putAll(environment);
        return builder;
    }

    private static void assumeLinuxSandbox() {
        assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux"), "bwrap runs on Linux");
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    private static String id(Path path) throws IOException {
        var found = Files.readAttributes(path, "unix:dev,ino", LinkOption.NOFOLLOW_LINKS);
        return found.get("dev") + ":" + found.get("ino");
    }

    private static String s(Path path) {
        return path.toString();
    }

    private static String real(String path) {
        return s(SandboxHiddenRoots.canonical(path));
    }
}
