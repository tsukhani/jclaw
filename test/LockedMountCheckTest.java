import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The step ahead of a Linux command a lock is held against ({@link LockedMountCheck}, JF-829): what it is asked to find,
 * what its reading of a mount table says, on any host, and, on Linux, what it does with bwrap's own mounts. What a folder
 * swapped before a command starts does to it, {@code LoosenedServerProgramLockTest} runs whole.
 */
class LockedMountCheckTest extends UnitTest {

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
     * Each mount asked of bwrap in its order, by kind, the lock's in capitals: those bound onto themselves first, each
     * with the device and inode that stand there. A folder the lock has bwrap make holds nothing to compare, and one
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
        assertEquals("jclaw", ahead.get(3));
        assertEquals(List.of(LockedMountCheck.MOUNTS, "3W 4W 5R 6W 9R 1w 2h 7r 8w! 10h 11R!",
                        String.join("\n", id(pinned), "gone", id(inside.getParent()), id(inside), id(program)), "5", "11",
                        hosts(ahead), s(pinned), s(gone), s(inside.getParent()), s(inside), s(program), "/", "/run", "/srv", "/proc",
                        s(made), s(made)),
                ahead.subList(5, ahead.size() - Integer.parseInt(hosts(ahead))));
    }

    /** How many arguments the host's mounts take at the end of {@code ahead}: none on macOS, which has no such table. */
    private static String hosts(List<String> ahead) {
        return ahead.get(10);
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

        assertEquals("1w 2R! 3r!", ahead.get(6));
        assertEquals(List.of("/", s(locked), s(root.resolve("real/cookie"))),
                ahead.subList(11, ahead.size() - Integer.parseInt(hosts(ahead))));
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
        assertEquals("4W 1r 2r! 3w", ahead.get(6));
        assertEquals("4W 1r 2r 3w", LockedMountCheck.ahead(mounts, lock, List.of()).get(6));
        assertEquals(List.of(s(pinned), "/", s(link), s(link)),
                ahead.subList(11, ahead.size() - Integer.parseInt(hosts(ahead))));
    }

    /** A command no lock is held against, and one whose lock binds nothing here, starts with no step ahead of it. */
    @Test
    void aCommandWithNoMountOfTheLocksStartsAsBefore() {
        var mounts = List.of("bwrap", "--ro-bind", "/", "/", "--bind", "/srv/ws", "/srv/ws");
        assertEquals(List.of(), LockedMountCheck.ahead(mounts, ProgramLock.NONE, List.of()));
        assertEquals(List.of(), LockedMountCheck.ahead(mounts, new ProgramLock(
                List.of(new LockedPath(Path.of("/srv/ws/link"), Shape.LINK)), List.of(), true), List.of()));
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
        assertEquals("3W 1w 2w 4h", ahead.get(6));
        assertEquals("1", ahead.get(8));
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

        assertEquals(List.of(LockedMountCheck.MOUNTS, "2W 3W 1w 4R 5R!", id(twice) + "\n" + id(twice), "2", "5",
                hosts(ahead), s(twice), s(twice), "/", s(cookie), s(cookie)),
                ahead.subList(5, ahead.size() - Integer.parseInt(hosts(ahead))));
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
        assertEquals(id(pinned), LockedMountCheck.ahead(mounts, lock, List.of()).get(7));

        Files.move(root.resolve("ws/parent"), root.resolve("ws/aside"));
        Files.createSymbolicLink(root.resolve("ws/parent"), Path.of("../kept"));

        assertEquals("gone", LockedMountCheck.ahead(mounts, lock, List.of()).get(7));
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
        assertEquals(id(pinned) + "\n" + id(sealed) + "\n" + id(inside), LockedMountCheck.ahead(mounts, lock, List.of()).get(7));

        for (var folder : List.of(pinned, inside)) {
            Files.move(folder, root.resolve("aside-" + folder.getFileName()));
            Files.createSymbolicLink(folder, kept);
        }

        assertEquals("gone\n" + id(sealed) + "\ngone", LockedMountCheck.ahead(mounts, lock, List.of()).get(7));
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
        Files.setPosixFilePermissions(dark, PosixFilePermissions.fromString("-wx------"));
        try {
            assumeFalse(Files.isReadable(dark), "a process that reads any folder, as root does, lists this one");
            var refusal = assertThrows(SandboxUnavailableException.class, () -> LockedMountCheck.ahead(
                    List.of("bwrap", "--dev-bind", "/", "/", "--bind", s(pinned), s(pinned)), lock, List.of()));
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
    private static final String WORDS = "1w 2r 3w 4W 5h";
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
        assertEquals("exit 0", verdict(FENCE, WORDS, PATHS));
    }

    /** The lock's own mount somewhere else, as bwrap leaves it where a link stood in its place. */
    @Test
    void aPinThatLandedElsewhereFails() throws Exception {
        assertEquals("/srv/jclaw/conf\nexit 1", verdict(FENCE.replace("/srv/jclaw/workspace/tools rw", "/srv/jclaw/conf rw")
                .replace(" /srv/jclaw/workspace/tools ", " /srv/jclaw/conf "), WORDS, PATHS));
        assertEquals("exit 1", verdict(FENCE.lines().filter(l -> !l.startsWith("93 ")).toList(), WORDS, PATHS));
    }

    /**
     * A mount that is to be read-only and is not is named, for the shell to see whether it can be reached: a folder bound
     * writable over one of JClaw's, inside or whole, and JClaw's own bind remounted writable.
     */
    @Test
    void aWritableMountWhereAReadOnlyOneBelongsIsNamed() throws Exception {
        assertEquals("/srv/jclaw/conf\nexit 0",
                verdict(FENCE + "95 91 8:1 /srv/jclaw/conf /srv/jclaw/conf rw,nosuid - ext4 /dev/sda1 rw\n", WORDS, PATHS));
        assertEquals("/srv/jclaw\nexit 0",
                verdict(FENCE.replace("/srv/jclaw ro,nosuid", "/srv/jclaw rw,nosuid"), WORDS, PATHS));
    }

    /** Anything over an empty folder that hides one of JClaw's, or in it, shows what a command may not read. */
    @Test
    void aMountOverAFolderThatHidesOneFails() throws Exception {
        assertEquals("exit 1",
                verdict(FENCE + "95 94 8:1 /srv/jclaw/data /srv/jclaw/data ro,nosuid - ext4 /dev/sda1 rw\n", WORDS, PATHS));
        assertEquals("exit 1",
                verdict(FENCE + "95 94 8:1 /srv/jclaw/data/db /srv/jclaw/data/db ro,nosuid - ext4 /dev/sda1 rw\n", WORDS, PATHS));
        assertEquals("exit 1", verdict(FENCE, WORDS, PATHS, List.of("/ 8:1 /", "/srv/jclaw/data 0:50 /")),
                "nor is the host's own folder an empty one for being held in memory too");
    }

    /**
     * A mount that leads elsewhere than the host's own path does shows a folder at another's name, as a bind does whose
     * source was a link while bwrap looked it up: at the pinned path itself, or, once that name was swapped away again, at
     * one nobody asked for, whatever stands at the pinned path by then.
     */
    @Test
    void aMountThatLeadsElsewhereThanTheHostsPathFails() throws Exception {
        assertEquals("exit 1", verdict(FENCE.replace(" /srv/jclaw/workspace/tools /srv", " /srv/jclaw/conf /srv"), WORDS, PATHS));
        assertEquals("exit 1", verdict(FENCE.replace("93 92 8:1", "93 92 8:2"), WORDS, PATHS));
        for (var shown : List.of("/srv/jclaw/conf", "/srv/jclaw/data")) {
            assertEquals("exit 1", verdict(FENCE + "95 92 8:1 " + shown + " /srv/jclaw/workspace/other rw - ext4 /dev/sda1 rw\n",
                    WORDS, PATHS), shown);
        }
        assertEquals("exit 1", verdict(FENCE, WORDS, PATHS, List.of()), "nor does anything where JClaw cannot read its own");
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
        assertEquals("exit 0", verdict(table, WORDS, PATHS, host));
        assertEquals("exit 1", verdict(table.replace("97 96 0:44", "97 96 8:1"), WORDS, PATHS, host));
        assertEquals("exit 1", verdict(table.replaceFirst("/@jclaw/workspace/tools", "/@other/workspace/tools"), WORDS, PATHS, host));
    }

    /** What JClaw puts at a path itself, a file's stand-in or a device folder, leads elsewhere by design. */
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
        assertEquals("exit 0", verdict(table, "1w 2w! 3R!", paths, host));
        assertEquals("exit 1", verdict(table, "1w 2w! 3R", paths, host));
    }

    /**
     * Below a device folder or a process list of the sandbox's own, only what bwrap itself puts there: a device of the
     * host's, a terminal folder, and a part of that list bound read-only over itself.
     */
    @Test
    void aFolderShownBelowTheSandboxsOwnDeviceFolderFails() throws Exception {
        var paths = List.of("/", "/dev", "/proc");
        var table = """
                90 40 8:1 / / rw - ext4 /dev/sda1 rw
                91 90 0:60 / /dev rw - tmpfs tmpfs rw
                92 91 0:5 /null /dev/null rw - devtmpfs dev rw
                93 91 0:61 / /dev/pts rw - devpts devpts rw
                94 90 0:62 / /proc rw - proc proc rw
                95 94 0:62 /sys /proc/sys ro - proc proc rw
                """;
        var host = List.of("/ 8:1 /", "/dev 0:5 /", "/proc 0:4 /");
        assertEquals("exit 0", verdict(table, "1w 2w! 3w!", paths, host));
        for (var name : List.of("/dev/shm", "/proc/sys")) {
            assertEquals("exit 1", verdict(table + "96 9" + (name.startsWith("/dev") ? "1" : "5") + " 8:1 /srv/jclaw/data " + name
                    + " ro - ext4 /dev/sda1 rw\n", "1w 2w! 3w!", paths, host), name);
        }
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
        assertEquals("exit 0", verdict("""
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
        assertEquals("exit 0", verdict(FENCE.replace("/workspace/tools", "/workspace/a\\040b\\011c\\012d\\134e"),
                WORDS, paths));
    }

    /** A name of any bytes is one the table holds as it is, but for a space, a tab, a line break and a backslash. */
    @Test
    void theHostsMountsReachTheCheckByteForByte() throws Exception {
        var bytes = new StringBuilder("/mnt/");
        for (char c = 1; c <= 0xFF; c++) if (" \t\n\\/".indexOf(c) < 0) bytes.append(c);
        var mounts = List.of("/ 8:1 /", bytes + " 0:44 /", "/mnt/a\\040b\\134c 0:45 /caf\u00e9");
        var argv = new ArrayList<>(List.of("/bin/sh", "-c", "for table; do printf \"$table\"; done", "sh"));
        argv.addAll(LockedMountCheck.tables(mounts));

        assertTrue(argv.stream().skip(4).allMatch(a -> a.chars().allMatch(c -> c == '\n' || c >= ' ' && c <= '~')), "ASCII alone");
        var printed = new ProcessBuilder(argv).start().getInputStream().readAllBytes();
        assertEquals(String.join("\n", mounts) + "\n", new String(printed, StandardCharsets.ISO_8859_1));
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
        assertEquals("exit 0", verdict(FENCE + odd, WORDS, PATHS, host));
        assertEquals("exit 1", verdict(FENCE + odd, WORDS, PATHS), "one the host does not have still does");
    }

    /** A mount may be bound writable inside a sealed folder and read-only again inside that, the last one asked for deciding. */
    @Test
    void theLastMountAskedForAtOrAboveAPathDecides() throws Exception {
        var words = "1r 2w 3R 4W 5R";
        var paths = List.of("/", "/w", "/w/links", "/w/links/a", "/w/links/a/server");
        var table = """
                90 40 8:1 / / ro,nosuid - ext4 /dev/sda1 rw
                91 90 8:1 /w /w rw,nosuid shared:1 master:2 - ext4 /dev/sda1 rw
                92 91 8:1 /w/links /w/links ro,nosuid - ext4 /dev/sda1 rw
                93 92 8:1 /w/links/a /w/links/a rw,nosuid - ext4 /dev/sda1 rw
                94 93 8:1 /w/links/a/server /w/links/a/server ro,nosuid - ext4 /dev/sda1 rw
                """;
        assertEquals("exit 0", verdict(table, words, paths));
        assertEquals("/w/links/a/server\nexit 0", verdict(table.replace("server ro", "server rw"), words, paths));
    }

    private String verdict(List<String> table, String words, List<String> paths) throws Exception {
        return verdict(String.join("\n", table) + "\n", words, paths);
    }

    /** {@link #verdict(String, String, List, List)} on a host with one file system. */
    private String verdict(String table, String words, List<String> paths) throws Exception {
        return verdict(table, words, paths, List.of("/ 8:1 /"));
    }

    /**
     * What {@link LockedMountCheck#MOUNTS} prints for {@code table} on a host with the mounts {@code host}, each character
     * of both a byte, and how it exits, in this host's own awk.
     */
    private String verdict(String table, String words, List<String> paths, List<String> host) throws Exception {
        var argv = new ArrayList<>(List.of("awk", LockedMountCheck.MOUNTS, String.valueOf(paths.size()), words));
        argv.addAll(paths);
        argv.addAll(List.of("the host's mounts", "sh", "-c", "the command"));
        var hosts = host.stream().map(m -> m + "\n").collect(Collectors.joining());
        var tables = Files.writeString(root.resolve("tables"), hosts + "\n" + table, StandardCharsets.ISO_8859_1);
        var awk = new ProcessBuilder(argv).redirectInput(tables.toFile());
        awk.environment().put("LC_ALL", "C");
        return run(awk);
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
        assertEquals(LockedMountCheck.REFUSAL + "\nexit 126",
                start(mounts("--bind", kept, pinned), mounts("--ro-bind", kept, pinned), pinned));
    }

    /** Nor where another folder stands at a pinned one's path, the same mounts standing. */
    @Test
    void aCommandWithAnotherFolderAtAPinnedPathDoesNotStart() throws Exception {
        var kept = Files.createDirectories(root.resolve("kept"));
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        var bound = new ArrayList<>(mounts("--ro-bind", kept, pinned));
        bound.set(bound.size() - 2, s(kept));
        assertEquals(LockedMountCheck.REFUSAL + "\nexit 126", start(bound, mounts("--ro-bind", kept, pinned), pinned));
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

        assertEquals(LockedMountCheck.REFUSAL + "\nexit 126", started(bound, ahead, Map.of()));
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
        assertEquals(LockedMountCheck.REFUSAL + "\nexit 126", started(writable, ahead, Map.of()), "a writable one refuses it");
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
        var asked = mounts("--ro-bind", kept, pinned);
        var bound = new ArrayList<>(asked);
        bound.addAll(List.of("--bind", s(mount), s(mount)));

        assertEquals(LockedMountCheck.REFUSAL + "\nexit 126", start(bound, asked, pinned));

        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isExecutable(closed), "a process that searches any folder, as root does, reaches the mount");
            assertEquals("a b|$c|mine|theirs|exit 0", start(bound, asked, pinned));
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** A host with no awk where the check looks for it starts no command, and says which programs it needs. */
    @Test
    void aHostWithoutTheChecksProgramsStartsNothingAndNamesThem() throws Exception {
        assumeLinuxSandbox();
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        for (var missing : List.of("awk", "stat")) {
            var programs = Files.createDirectories(root.resolve("without-" + missing));
            for (var name : List.of("sh", "env", missing.equals("awk") ? "stat" : "awk")) {
                Files.copy(Path.of("/usr/bin", name), programs.resolve(name));
            }
            var bound = new ArrayList<>(mounts("--ro-bind", programs, pinned));
            bound.addAll(List.of("--ro-bind", s(programs), "/usr/bin"));
            if (!Files.isSymbolicLink(Path.of("/bin"))) bound.addAll(List.of("--ro-bind", s(programs), "/bin"));

            assertEquals(LockedMountCheck.TOOLS_MISSING + "\nexit 126",
                    start(bound, mounts("--ro-bind", programs, pinned), pinned), "without " + missing);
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

        assertEquals(LockedMountCheck.REFUSAL + "\nexit 126",
                start(mounts("--bind", kept, pinned), mounts("--ro-bind", kept, pinned), pinned, persisted));
    }

    /** No variable of the command's reaches the two programs the check runs, whichever awk and stat a host has. */
    @Test
    void theChecksProgramsStartWithNoVariableOfTheCommands() throws Exception {
        assumeLinuxSandbox();
        var pinned = Files.createDirectories(root.resolve("ws/pinned"));
        var programs = Files.createDirectories(root.resolve("programs"));
        for (var name : List.of("sh", "env", "cat")) Files.copy(Path.of("/usr/bin", name), programs.resolve(name));
        for (var name : List.of("awk", "stat")) {
            Files.writeString(programs.resolve(name), "#!/bin/sh\ncat /proc/$$/environ > '%s'\n".formatted(root.resolve(name)));
            Files.setPosixFilePermissions(programs.resolve(name), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        var bound = List.of("bwrap", "--unshare-user", "--dev-bind", "/", "/", "--ro-bind", s(programs), "/usr/bin");

        start(bound, mounts("--bind", pinned, pinned), pinned, Map.of("GAWK_PERSIST_FILE", "/x"));

        for (var name : List.of("awk", "stat")) {
            assertEquals(List.of("LC_ALL=C", "PATH=/usr/bin:/bin"), Arrays.stream(Files.readString(root.resolve(name)).split("\0"))
                    .filter(v -> !v.matches("(PWD|SHLVL|_)=.*")).sorted().toList(), name + ", but for what a shell sets itself");
        }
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
        var bound = List.of("bwrap", "--unshare-user", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                "--tmpfs", s(runtime), "--ro-bind-try", s(bin), s(bin), "--bind", s(pinned), s(pinned));

        var lock = new ProgramLock(List.of(), List.of(pinned), false);
        var ownRuntime = List.of("--tmpfs", s(runtime), "--ro-bind-try", s(bin), s(bin));

        assertEquals("a b|$c|mine|theirs|exit 0", started(bound, LockedMountCheck.ahead(bound, lock, ownRuntime), VARIABLES));
        assertEquals(LockedMountCheck.REFUSAL + "\nexit 126",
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
        var builder = new ProcessBuilder(argv);
        builder.environment().putAll(environment);
        return run(builder);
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
}
