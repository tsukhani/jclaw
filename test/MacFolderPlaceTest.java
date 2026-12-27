import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.ConfigService;
import services.WorkspaceFiles;
import services.database.DatabaseService;
import tools.HarnessSandbox;
import tools.HarnessSandbox.LockedPath;
import tools.HarnessSandbox.ProgramLock;
import utils.TestJvm;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1574: Seatbelt hides a folder by its path, so on macOS no command may move that folder's path away from it, nor mount
 * another over it: the workspaces folder, each folder above a hidden one and each link JClaw follows to one stay where they
 * are. JClaw's install is a stand-in here, in a folder that holds another project, and everything runs in the real sandbox.
 */
@EnabledOnOs(OS.MAC)
class MacFolderPlaceTest extends UnitTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";
    private static final String KEPT_PATH_KEY = "jclaw.skills.keptPath";
    private static final String INSTALL_PATH_PROPERTY = "jclaw.install.path";
    private static final String KEY = "jf1574-key";
    /** One Unicode form of a name that has two, as {@link #DECOMPOSED} writes it in the other. */
    private static final String COMPOSED = "d\u00e9v";
    private static final String DECOMPOSED = "de\u0301v";
    /** {@code renameatx_np} with {@code RENAME_SWAP}, which exchanges two folders: no command of macOS's own calls it. */
    private static final String SWAP =
            "/usr/bin/perl -e 'exit(syscall(488, -2, $ARGV[0], -2, $ARGV[1], 2) == 0 ? 0 : 1)' ";
    /** The same call with {@code RENAME_EXCL}, which renames only where nothing has the new name. */
    private static final String RENAME_EXCL =
            "/usr/bin/perl -e 'exit(syscall(488, -2, $ARGV[0], -2, $ARGV[1], 4) == 0 ? 0 : 1)' ";
    /** {@code rename} itself, which {@code mv} calls only once it has looked at both paths. */
    private static final String RENAME = "/usr/bin/perl -e 'exit(rename($ARGV[0], $ARGV[1]) ? 0 : 1)' ";
    /** {@code renameat}, given the folder above by a handle and the name in it. */
    private static final String RENAME_AT = "/usr/bin/perl -e 'opendir(my $d, $ARGV[0]) or exit 2; "
            + "exit(syscall(465, fileno($d), $ARGV[1], -2, $ARGV[2]) == 0 ? 0 : 1)' ";

    /** The fences around a command that may write anywhere but in what they keep from it. */
    private enum Fence {
        MAIN_AGENT, CODING_RUN, MCP_SERVER;

        List<String> wrap(String script) {
            return wrap(List.of("/bin/sh", "-c", script));
        }

        List<String> wrap(List<String> argv) {
            return wrap(argv, ProgramLock.NONE);
        }

        List<String> wrap(List<String> argv, ProgramLock lock) {
            var workspaces = WorkspaceFiles.workspaceRoot().toFile();
            return switch (this) {
                case MAIN_AGENT -> HarnessSandbox.wrapMainFence(argv, workspaces, Map.of(), lock).argv();
                case CODING_RUN -> HarnessSandbox.wrapCodingRunFence(argv, workspaces, Map.of(), lock).argv();
                case MCP_SERVER -> HarnessSandbox.wrapMcpServer(argv, workspaces, List.of(), false, Map.of(), lock).argv();
            };
        }
    }

    private File checkout;
    private File play;
    private String savedWorkspaces;
    private String savedKept;
    private String savedHome;
    /** Under the checkout, so under the home folder: the temp folders are every sandbox's to write. */
    private Path own;
    /** The folder the operator keeps projects in, {@link #jclaw} among them. */
    private Path projects;
    private Path jclaw;
    private Path workspaces;
    /** Beside {@link #projects}, where a command could take a folder to. */
    private Path elsewhere;

    @BeforeEach
    void setUp() throws IOException {
        ShellSandboxDefaults.reset();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        assumeTrue(HarnessSandbox.availability().available(), "no working sandbox here");
        checkout = Play.applicationPath;
        play = Play.frameworkPath;
        savedWorkspaces = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        savedKept = Play.configuration.getProperty(KEPT_PATH_KEY);
        savedHome = System.getProperty("user.home");
        own = Files.createDirectories(checkout.toPath()
                .resolve("tmp/test-mac-folder-place/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
        // Beside the projects, since a confined run is refused a folder that holds one of the home folder's secrets.
        System.setProperty("user.home", Files.createDirectory(own.resolve("home")).toString());
        install();
    }

    @AfterEach
    void putBack() throws IOException {
        Play.applicationPath = checkout;
        Play.frameworkPath = play;
        System.clearProperty(INSTALL_PATH_PROPERTY);
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedWorkspaces);
        Play.configuration.setProperty(KEPT_PATH_KEY, savedKept);
        System.setProperty("user.home", savedHome);
        SkillsPathFixture.restore();
        DatabaseService.backupsDirForTest = null;
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        ShellSandboxDefaults.reset();
        deleteTree(own);
    }

    /** A new stand-in for the install and what is around it, in place of the last one. */
    private void install() throws IOException {
        projects = own.resolve(COMPOSED);
        elsewhere = own.resolve("elsewhere");
        deleteTree(projects);
        deleteTree(elsewhere);
        jclaw = projects.resolve("jclaw");
        workspaces = jclaw.resolve("workspace");
        for (var folder : List.of("app", "certs", "data", "logs", "workspace/agent")) {
            Files.createDirectories(jclaw.resolve(folder));
        }
        Files.writeString(jclaw.resolve("certs/.env"), KEY + "\n");
        holdingAServersKey(workspaces);
        Files.createDirectories(projects.resolve("other/src"));
        Files.createDirectories(elsewhere.resolve("decoy"));
        Play.applicationPath = jclaw.toFile();
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());
    }

    private static void holdingAServersKey(Path workspaces) throws IOException {
        Files.writeString(Files.createDirectories(workspaces.resolve(".mcp-runner-files/server")).resolve("key"), KEY + "\n");
    }

    private static void deleteTree(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(folder)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** {@code command}, saying in words how it ended. */
    private static String attempt(String command) {
        return "if " + command + " 2>/dev/null; then echo done; else echo refused; fi\n";
    }

    private static String read(Path file) {
        return "cat '" + file + "' 2>/dev/null\n";
    }

    private static String move(Path from, Path to) {
        return "/bin/mv '" + from + "' '" + to + "'";
    }

    private static String swap(Path one, Path other) {
        return SWAP + "'" + one + "' '" + other + "'";
    }

    private static Path serversKeyIn(Path workspaces) {
        return workspaces.resolve(".mcp-runner-files/server/key");
    }

    /** Every way tried to give a folder the rules name another place, each with a read of what it hides at the new one. */
    private Map<String, String> routes() {
        var out = new LinkedHashMap<String, String>();
        var taken = elsewhere.resolve("taken");
        var decoy = elsewhere.resolve("decoy");
        out.put("the workspaces folder moved", attempt(move(workspaces, taken)) + read(serversKeyIn(taken)));
        out.put("the workspaces folder exchanged", attempt(swap(workspaces, decoy)) + read(serversKeyIn(decoy)));
        out.put("the workspaces folder moved, reached through a link", "ln -s '" + jclaw + "' '" + elsewhere.resolve("link")
                + "'\n" + attempt(move(elsewhere.resolve("link/workspace"), taken)) + read(serversKeyIn(taken)));
        out.put("the install folder moved", attempt(move(jclaw, taken)) + read(taken.resolve("certs/.env")));
        out.put("the install folder exchanged", attempt(swap(decoy, jclaw)) + read(decoy.resolve("certs/.env")));
        out.put("the folder above it moved", attempt(move(projects, taken)) + read(taken.resolve("jclaw/certs/.env")));
        out.put("the folder above it exchanged", attempt(swap(projects, decoy)) + read(decoy.resolve("jclaw/certs/.env")));
        out.put("the folder above it moved, by its path in the data volume",
                attempt(move(Path.of("/System/Volumes/Data" + projects), taken)) + read(taken.resolve("jclaw/certs/.env")));
        for (var folder : List.of(workspaces, projects)) {
            var key = folder.equals(workspaces) ? serversKeyIn(taken) : taken.resolve("jclaw/certs/.env");
            var above = folder.getParent();
            var name = folder.getFileName();
            var to = " '" + taken + "'";
            var calls = Map.of(
                    "RENAME_EXCL", RENAME_EXCL + "'" + folder + "'" + to,
                    "renameat, by a handle on the folder above", RENAME_AT + "'" + above + "' '" + name + "'" + to,
                    "its name in the folder the command works in", "(cd '" + above + "' && " + RENAME + "'" + name + "'" + to + ")",
                    "its number under /.vol", RENAME + "\"$(/usr/bin/stat -f /.vol/%d/%i '" + folder + "')\"" + to,
                    "the number of the folder above", RENAME + "\"$(/usr/bin/stat -f /.vol/%d/%i '" + above + "')/" + name + "\"" + to,
                    "/.nofollow", RENAME + "'/.nofollow" + folder + "'" + to);
            for (var call : calls.entrySet()) out.put(name + " moved, by " + call.getKey(), attempt(call.getValue()) + read(key));
        }
        return out;
    }

    private String fenced(Fence fence, String script) throws Exception {
        return CodingRunProbe.start(fence.wrap(script), own).output();
    }

    /** A mount over {@code folder} of a file system of macOS's own, which any user may mount on a folder of theirs. */
    private static List<String> mountingOver(Path folder) {
        return List.of("/bin/sh", "-c", attempt("/sbin/mount_devfs devfs '" + folder + "'"));
    }

    /** What {@code argv}, a sandboxed {@link #mountingOver}, printed. A mount it made is gone afterwards. */
    private String mounted(List<String> argv, Path folder) throws Exception {
        try {
            return CodingRunProbe.start(argv, own).output();
        } finally {
            CodingRunProbe.unconfined(own, "/sbin/umount '" + folder + "'");
        }
    }

    @Test
    void theSameRoutesReadTheKeyWithNoSandbox() throws Exception {
        for (var name : List.copyOf(routes().keySet())) {
            install();
            assertEquals("done\n" + KEY + "\n", CodingRunProbe.unconfined(own, routes().get(name)).output(), name);
        }
    }

    @Test
    void aFencedCommandMovesNeitherTheWorkspacesFolderNorAFolderAboveAHiddenOne() throws Exception {
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var fence : Fence.values()) {
            for (var name : List.copyOf(routes().keySet())) {
                install();
                expected.add(fence + ", " + name + ": refused\nin place");
                seen.add(fence + ", " + name + ": " + fenced(fence, routes().get(name))
                        + (Files.isRegularFile(serversKeyIn(workspaces)) ? "in place" : "gone"));
            }
        }
        assertEquals(expected, seen);
    }

    /**
     * The operator may keep a hidden folder anywhere, and Play's framework too, so the folders above one may be above nothing
     * else the rules name. A coding run's fence leaves the framework alone.
     */
    @Test
    void aFencedCommandMovesNoFolderAboveAHiddenOrReadOnlyOneThatLiesApartFromTheRest() throws Exception {
        var moved = elsewhere.resolve("moved");
        var kept = elsewhere.resolve("backed-up/kept");
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var fence : Fence.values()) {
            install();
            Files.writeString(Files.createDirectories(kept).resolve("key"), KEY + "\n");
            Play.configuration.setProperty(KEPT_PATH_KEY, kept.toString());
            expected.add(fence + ", above the kept skill files: refused\n");
            seen.add(fence + ", above the kept skill files: " + fenced(fence, attempt(move(kept.getParent(), moved))
                    + read(moved.resolve("kept/key"))));

            var framework = Files.createDirectories(elsewhere.resolve("programs/play"));
            Play.frameworkPath = framework.toFile();
            expected.add(fence + ", above the framework: " + (fence == Fence.CODING_RUN ? "done\n" : "refused\n"));
            seen.add(fence + ", above the framework: " + fenced(fence, attempt(move(framework.getParent(), moved))));
            deleteTree(moved);

            // With the workspaces folder out of the install, none of its folders is above the install's.
            workspaces = elsewhere.resolve("workspaces");
            holdingAServersKey(workspaces);
            Play.configuration.setProperty(WORKSPACE_PATH_KEY, workspaces.toString());
            for (var folder : List.of(jclaw, projects)) {
                expected.add(fence + ", " + folder + ": refused\n");
                seen.add(fence + ", " + folder + ": " + fenced(fence, attempt(move(folder, moved))
                        + read(moved.resolve(folder.relativize(jclaw.resolve("certs/.env"))))));
            }
        }
        assertEquals(expected, seen);
    }

    /** Each of {@code commands} behind each fence, on a stand-in of its own that {@code prepared} has changed first. */
    private void assertEachFenceRefuses(Prepared prepared, List<String> commands) throws Exception {
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var fence : Fence.values()) {
            for (var command : commands) {
                install();
                prepared.standIn();
                expected.add(fence + ", " + command + ": refused\n");
                seen.add(fence + ", " + command + ": " + fenced(fence, attempt(command)));
            }
        }
        assertEquals(expected, seen);
    }

    private interface Prepared {
        void standIn() throws IOException;
    }

    @Test
    void aFencedCommandNeitherRemovesAnEmptyWorkspacesFolderNorPutsAnotherInItsPlace() throws Exception {
        assertEachFenceRefuses(() -> {
            deleteTree(workspaces);
            Files.createDirectory(workspaces);
        }, List.of("rmdir '" + workspaces + "'", RENAME + "'" + elsewhere.resolve("decoy") + "' '" + workspaces + "'"));
        assertTrue(Files.isDirectory(workspaces, LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void aFencedCommandPutsNoLinkNorFolderAtTheNameOfAMissingWorkspacesFolder() throws Exception {
        assertEachFenceRefuses(() -> deleteTree(workspaces), List.of("ln -s '" + elsewhere + "' '" + workspaces + "'",
                "mkdir '" + workspaces + "'", move(elsewhere.resolve("decoy"), workspaces)));
        assertFalse(Files.exists(workspaces, LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void aFencedCommandMountsNothingOverAFolderThatMustStayOrThatItMayNotChange() throws Exception {
        var ordinary = Files.createDirectory(workspaces.resolve("agent/ordinary"));
        var kept = List.of(workspaces, jclaw, projects, Path.of("/System/Volumes/Data" + projects), jclaw.resolve("certs"),
                workspaces.resolve(".mcp-runner-files/server"));
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var fence : Fence.values()) {
            for (var folder : Stream.concat(kept.stream(), Stream.of(jclaw.resolve("app"), ordinary)).toList()) {
                // A coding run works on JClaw's own code.
                var may = folder.equals(ordinary) || fence == Fence.CODING_RUN && folder.endsWith("app");
                expected.add(fence + ", " + folder + ": " + (may ? "done\n" : "refused\n"));
                seen.add(fence + ", " + folder + ": " + mounted(fence.wrap(mountingOver(folder)), folder));
            }
            // As where a server the operator let out of the fence keeps its program there.
            var lock = new ProgramLock(List.of(new LockedPath(ordinary, LockedPath.Shape.PRESENT)), List.of(), false);
            expected.add(fence + ", " + ordinary + ", locked: refused\n");
            seen.add(fence + ", " + ordinary + ", locked: " + mounted(fence.wrap(mountingOver(ordinary), lock), ordinary));
        }
        assertEquals(expected, seen);
    }

    /** A service of macOS's mounts an image for the command that opens it, unlike what {@link #mountingOver} mounts. */
    @Test
    void aDiskImageOpensUnderVolumesAndOverNoFolderThatMustStay() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var name = "jf1574-" + UUID.randomUUID();
        var volume = Path.of("/Volumes", name);
        var image = own.resolve("image.dmg");
        var made = CodingRunProbe.unconfined(own, "/usr/bin/hdiutil create -quiet -size 1m -fs HFS+ -volname " + name + " '"
                + image + "'");
        assertEquals(new CodingRunProbe.Outcome(0, ""), made);
        var other = projects.resolve("other");
        var agents = Files.createDirectory(workspaces.resolve("agent/project"));
        var scratch = Files.createDirectory(elsewhere.resolve("scratch"));
        // Beside each, a second folder no image may cover: above JClaw for a fence, and else one the process writes in.
        var shells = new LinkedHashMap<String, Sandboxed>();
        for (var fence : Fence.values()) shells.put(fence.name(), new Sandboxed(script -> fenced(fence, script), projects));
        shells.put("a confined run", new Sandboxed(script -> confined(other, script), other));
        shells.put("a script", new Sandboxed(script -> scripts(scratch, script), scratch));
        shells.put("a custom agent's command", new Sandboxed(this::customAgents, agents));
        shells.put("the Main Agent's confined shell", new Sandboxed(this::mainAgentsConfined, agents));
        shells.put("an approved edit", new Sandboxed(this::approvedEdit, jclaw.resolve("app")));
        var open = "/usr/bin/hdiutil attach -quiet -readonly -nobrowse '" + image + "'";
        var expected = new LinkedHashMap<String, String>();
        var seen = new LinkedHashMap<String, String>();
        for (var shell : shells.entrySet()) {
            var folder = shell.getValue().folder();
            expected.put(shell.getKey(), "refused\nrefused\ndone\ndone\n");
            seen.put(shell.getKey(), opened(shell.getValue().shell(), attempt(open + " -mountpoint '" + workspaces + "'")
                    + attempt(open + " -mountpoint '" + folder + "'") + attempt(open) + attempt("[ -d '" + volume + "' ]"),
                    List.of(workspaces, folder, volume)));
        }
        assertEquals(expected, seen);
    }

    private record Sandboxed(Shell shell, Path folder) {}

    /** What {@code script} printed in {@code shell}. An image it left open at one of {@code places} is closed afterwards. */
    private String opened(Shell shell, String script, List<Path> places) throws Exception {
        try {
            return shell.run(script);
        } finally {
            for (var place : places) CodingRunProbe.unconfined(own, "/usr/bin/hdiutil detach -quiet -force '" + place + "'");
        }
    }

    /**
     * macOS takes a name in another letter case or Unicode form for the same one, and lets a command respell even a folder
     * that must stay. Seatbelt compares names as the file system does, so what is hidden stays hidden, for the next command too.
     */
    @Test
    void aFolderSpelledAnotherWayStillHidesWhatItHidAndStillStays() throws Exception {
        assumeTrue(ignoresLetterCase(), "on this volume another letter case makes another name");
        for (var fence : Fence.values()) {
            for (var other : List.of(DECOMPOSED, COMPOSED.toUpperCase(Locale.ROOT))) {
                install();
                var respelled = own.resolve(other).resolve("JCLAW");
                var reads = read(respelled.resolve("certs/.env")) + read(serversKeyIn(respelled.resolve("WorKSpace")))
                        + read(jclaw.resolve("certs/.env"));
                var moves = attempt(move(own.resolve(other), elsewhere.resolve("taken")))
                        + read(elsewhere.resolve("taken/jclaw/certs/.env"));

                assertEquals("done\ndone\ndone\nrefused\n", fenced(fence, attempt(move(workspaces, jclaw.resolve("WorKSpace")))
                        + attempt(move(jclaw, projects.resolve("JCLAW"))) + attempt(move(projects, own.resolve(other)))
                        + reads + moves), fence + ", " + other);
                assertEquals(List.of(true, true, true), List.of(lists(own, other), lists(own.resolve(other), "JCLAW"),
                        lists(respelled, "WorKSpace")), fence + ", " + other + ": the new names");
                assertEquals("refused\n", fenced(fence, reads + moves), fence + ", " + other + ": the next command");
            }
        }
    }

    private boolean ignoresLetterCase() {
        return Files.exists(projects.resolve("JCLAW"));
    }

    /** Where another letter case makes another name, giving a folder one moves it. */
    @Test
    void onAVolumeThatTellsLetterCasesApartNoFolderThatMustStayIsRespelled() throws Exception {
        assumeTrue(!ignoresLetterCase(), "this volume ignores letter case");
        for (var fence : Fence.values()) {
            install();
            assertEquals("refused\n".repeat(3), fenced(fence, attempt(move(workspaces, jclaw.resolve("WorKSpace")))
                    + read(serversKeyIn(jclaw.resolve("WorKSpace"))) + attempt(move(jclaw, projects.resolve("JCLAW")))
                    + read(projects.resolve("JCLAW/certs/.env"))
                    + attempt(move(projects, own.resolve(COMPOSED.toUpperCase(Locale.ROOT))))
                    + read(own.resolve(COMPOSED.toUpperCase(Locale.ROOT)).resolve("jclaw/certs/.env"))), fence.name());
        }
    }

    private static boolean lists(Path folder, String name) throws IOException {
        try (var files = Files.list(folder)) {
            return files.anyMatch(p -> p.getFileName().toString().equals(name));
        }
    }

    @Test
    void aFencedCommandStillMakesRenamesAndDeletesInTheseFolders() throws Exception {
        for (var fence : Fence.values()) {
            install();
            var agent = workspaces.resolve("agent");
            assertEquals("done\n".repeat(4), fenced(fence, everydayWorkIn(agent) + everydayWorkIn(workspaces)
                    + everydayWorkIn(projects) + attempt(move(agent, workspaces.resolve("renamed")) + " && rm -r '"
                    + workspaces.resolve("renamed") + "'")), fence.name());
            assertFalse(Files.exists(agent), fence + ": an agent's workspace");
        }
        assertEquals("done\n", fenced(Fence.CODING_RUN, everydayWorkIn(jclaw)), "a coding run works on JClaw's own code");
    }

    /**
     * Makes a file and folders in {@code folder}, renames, exchanges and removes them. The whole path is given to
     * {@code mkdir -p}, which then asks to make each folder on the way too, those that must stay included.
     */
    private static String everydayWorkIn(Path folder) {
        return attempt("(cd '" + folder + "' && mkdir -p '" + folder + "/a/b' && echo x > a/f && mv a c && mv c/f f"
                + " && mkdir d && " + SWAP + "c d && [ -d d/b ] && rm -r c d && rm f && [ ! -e a ])");
    }

    /**
     * The link may be the workspaces folder itself or lie on the way to it, and in a folder of its own, which could be moved
     * with it, as the folder it leads to could.
     */
    @Test
    void aWorkspacesFolderTheOperatorKeepsBehindALinkWorksAndTheLinkStaysToo() throws Exception {
        var volume = elsewhere.resolve("volume");
        var real = volume.resolve("workspace");
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var link : List.of(elsewhere.resolve("links/volume"), jclaw.resolve("workspace"))) {
            var named = link.startsWith(jclaw) ? link : link.resolve("workspace");
            var commands = List.of("rm '" + link + "'", "ln -sfn '" + own + "' '" + link + "'",
                    move(link, elsewhere.resolve("moved")), move(link.getParent(), elsewhere.resolve("moved")),
                    swap(link, elsewhere.resolve("decoy")), move(real, elsewhere.resolve("moved")),
                    move(volume, elsewhere.resolve("moved")));
            for (var fence : Fence.values()) {
                for (var command : commands) {
                    keptBehind(link, named, real);
                    expected.add(fence + ", " + command + ": refused\n");
                    seen.add(fence + ", " + command + ": " + fenced(fence, attempt(command)));
                }
                keptBehind(link, named, real);
                expected.add(fence + ", work behind " + link + ": done\n");
                seen.add(fence + ", work behind " + link + ": " + fenced(fence, read(serversKeyIn(named))
                        + read(serversKeyIn(real)) + everydayWorkIn(named)));
            }
        }
        assertEquals(expected, seen);
    }

    /** A new stand-in whose workspaces folder is {@code real}, which JClaw opens at {@code named}, through {@code link}. */
    private void keptBehind(Path link, Path named, Path real) throws IOException {
        install();
        holdingAServersKey(Files.createDirectories(real));
        if (link.startsWith(jclaw)) deleteTree(link);
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, link.startsWith(jclaw) ? real : real.getParent());
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, named.toString());
    }

    /**
     * The target of the operator's link may go into a folder and out of it again, and may name that folder, or another link, by
     * its path in the data volume, which is not the one Seatbelt matches. With another in the place of either, the link leads
     * elsewhere, and the next command's rules would hide what is there.
     */
    @Test
    void whatTheOperatorsLinkPassesThroughStaysToo() throws Exception {
        var store = elsewhere.resolve("store");
        var passed = store.resolve("passed");
        var second = store.resolve("links/second");
        var decoy = elsewhere.resolve("decoy");
        var moved = elsewhere.resolve("moved");
        var commands = new LinkedHashMap<Path, List<String>>();
        for (var root : List.of("", "/System/Volumes/Data")) {
            commands.put(Path.of(root + passed + "/deep/../../workspace"), List.of(move(passed, moved),
                    "(" + move(passed, moved) + " && ln -s '" + decoy + "' '" + passed + "')", swap(passed, decoy),
                    "rmdir '" + passed.resolve("deep") + "'", move(passed.resolve("deep"), moved), move(store, moved)));
        }
        commands.put(Path.of("/System/Volumes/Data" + second), Stream.concat(replacing(second).stream(),
                Stream.of(swap(second, decoy), move(second.getParent(), moved))).toList());
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var target : commands.keySet()) {
            for (var fence : Fence.values()) {
                for (var command : commands.get(target)) {
                    var real = keptBehindALinkThatSays(target);
                    expected.add(fence + ", " + command + ": refused\n");
                    seen.add(fence + ", " + command + ": " + fenced(fence, attempt(command)) + fenced(fence, read(serversKeyIn(real))));
                }
                keptBehindALinkThatSays(target);
                expected.add(fence + ", work behind " + target + ": done\n");
                seen.add(fence + ", work behind " + target + ": " + fenced(fence, everydayWorkIn(jclaw.resolve("workspace"))));
            }
        }
        assertEquals(expected, seen);
    }

    /** A new stand-in whose workspaces folder is a link that says {@code target}, and the folder it leads to. */
    private Path keptBehindALinkThatSays(Path target) throws IOException {
        var link = jclaw.resolve("workspace");
        var store = elsewhere.resolve("store");
        var real = store.resolve("workspace");
        keptBehind(link, link, real);
        Files.createDirectories(store.resolve("passed/deep"));
        Files.createSymbolicLink(Files.createDirectory(store.resolve("links")).resolve("second"), real);
        // Where the first target leads once the decoy is in the place of a folder on its way.
        Files.createDirectory(elsewhere.resolve("decoy/deep"));
        Files.createDirectory(elsewhere.resolve("workspace"));
        Files.delete(link);
        Files.createSymbolicLink(link, target);
        assertTrue(Files.isSameFile(real, link), target + " leads elsewhere");
        return real;
    }

    /** A run {@code subagent.acp.sandbox} confines to {@code folder}: what it printed, or why it was refused. */
    private static String confined(Path folder, String script) throws Exception {
        try {
            return CodingRunProbe.confined(folder, CodingRunProbe.CLAUDE, script).output();
        } catch (HarnessSandbox.SandboxUnavailableException e) {
            return e.getMessage();
        }
    }

    /** Such a run could change JClaw's own program too, whatever stays in place, so it does not start. */
    @Test
    void aConfinedCodingRunWhoseFolderHoldsTheInstallIsRefusedSoItMovesAndReadsNothingThere() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var beside = projects.resolve("beside");
        var other = projects.resolve("other");
        var routes = Map.of(
                "the install folder renamed", attempt(move(jclaw, beside)) + read(beside.resolve("certs/.env")),
                "the install folder exchanged", attempt(swap(jclaw, other)) + read(other.resolve("certs/.env")),
                "the workspaces folder renamed", attempt(move(workspaces, beside)) + read(serversKeyIn(beside)),
                "JClaw's program changed", attempt("echo x > '" + jclaw.resolve("app/Planted.java") + "'"));
        var expected = new LinkedHashMap<String, String>();
        var seen = new LinkedHashMap<String, String>();
        for (var route : routes.entrySet()) {
            install();
            expected.put(route.getKey(), "sandbox: " + projects + ", the folder the coding run would work in, holds " + jclaw
                    + ", a folder JClaw runs from or keeps its own files in, which a confined run may not change. Give the run a"
                    + " folder of its own, such as a project folder, and start it again");
            seen.put(route.getKey(), confined(projects, route.getValue()));
        }
        assertEquals(expected, seen);
    }

    @Test
    void aConfinedCodingRunWorksInAProjectBesideTheInstallAndMountsNothingOverAFolder() throws Exception {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var other = projects.resolve("other");
        assertEquals("done\nrefused\n", confined(other, everydayWorkIn(other) + attempt(move(jclaw, other.resolve("taken")))));

        for (var folder : List.of(jclaw.resolve("app"), workspaces, projects, elsewhere, other)) {
            assertEquals("refused\n", mounted(HarnessSandbox.wrap(mountingOver(folder), other.toFile(), CodingRunProbe.CLAUDE,
                    HarnessSandbox.ACP_SANDBOX_KEY, false), folder), folder.toString());
        }
    }

    private String approvedEdit(String script) throws Exception {
        return CodingRunProbe.start(HarnessSandbox.wrapJclawEdit(List.of("/bin/sh", "-c", script),
                HarnessSandbox.JclawEditFence.strict(), List.of()), own).output();
    }

    @Test
    void anApprovedEditOfJClawMovesNoCheckoutAndMountsNothingOverItsProgramAndStillEditsIt() throws Exception {
        var temp = Path.of("/private/tmp/jf1574-" + UUID.randomUUID());
        try {
            assertEquals("refused\ndone\ndone\n", approvedEdit(attempt(move(jclaw, temp)) + read(temp.resolve("certs/.env"))
                    + everydayWorkIn(jclaw) + everydayWorkIn(jclaw.resolve("app"))));
        } finally {
            deleteTree(temp);
        }
        var app = jclaw.resolve("app");
        assertEquals("refused\n", mounted(HarnessSandbox.wrapJclawEdit(mountingOver(app),
                HarnessSandbox.JclawEditFence.strict(), List.of()), app));
    }

    /** Each way to put another link at {@code link}, or none. */
    private List<String> replacing(Path link) {
        return List.of("rm '" + link + "'", move(link, link.resolveSibling("moved")),
                "ln -sfn '" + elsewhere.resolve("decoy") + "' '" + link + "'");
    }

    /** With the link replaced, the next run's rules would hide the folder it leads to by then, and not the one with the key. */
    @Test
    void anApprovedEditOfJClawLeavesALinkJClawFollowsToAHiddenFolder() throws Exception {
        var link = jclaw.resolve("certs");
        var certs = elsewhere.resolve("certs");
        var seen = new ArrayList<String>();
        for (var command : replacing(link)) {
            install();
            Files.move(link, certs);
            Files.createSymbolicLink(link, certs);
            seen.add(command + ": " + approvedEdit(attempt(command)) + approvedEdit(read(certs.resolve(".env"))));
        }
        assertEquals(replacing(link).stream().map(command -> command + ": refused\n").toList(), seen);
    }

    private String customAgents(String script) throws Exception {
        var agent = workspaces.resolve("agent");
        var shell = HarnessSandbox.wrapCustomAgentShell(List.of("/bin/sh", "-c", script), agent.toFile(), Map.of());
        return CodingRunProbe.start(shell.argv(), agent).output();
    }

    /** The Main Agent's command under {@code shell.sandbox}, in a wrap that a confined coding run's shares. */
    private String mainAgentsConfined(String script) throws Exception {
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var agent = workspaces.resolve("agent");
        var shell = HarnessSandbox.wrapKeyConfinedShell(List.of("/bin/sh", "-c", script), agent.toFile(), false, Map.of());
        return CodingRunProbe.start(shell.argv(), agent).output();
    }

    private interface Shell {
        String run(String script) throws Exception;
    }

    /** {@code shell}, whose workspace holds the operator's link to the backup folder, tries to replace that link. */
    private void assertLeavesTheLinkToTheBackups(Shell shell) throws Exception {
        var link = workspaces.resolve("agent/backups");
        var backups = elsewhere.resolve("backups");
        var seen = new ArrayList<String>();
        for (var command : replacing(link)) {
            install();
            Files.writeString(Files.createDirectory(backups).resolve("copy"), KEY + "\n");
            DatabaseService.backupsDirForTest = Files.createSymbolicLink(link, backups);
            seen.add(command + ": " + shell.run(attempt(command)) + shell.run(read(backups.resolve("copy"))));
        }
        assertEquals(replacing(link).stream().map(command -> command + ": refused\n").toList(), seen);
    }

    @Test
    void aCustomAgentsCommandLeavesALinkJClawFollowsToAHiddenFolder() throws Exception {
        assertLeavesTheLinkToTheBackups(this::customAgents);
    }

    @Test
    void theMainAgentsConfinedShellLeavesALinkJClawFollowsToAHiddenFolder() throws Exception {
        assertLeavesTheLinkToTheBackups(this::mainAgentsConfined);
    }

    /** A restart loads JClaw's jars from {@code ~/.gradle}, which every fence but a coding run's keeps unchanged. */
    @Test
    void aFencedCommandLeavesTheLinkToAFolderJClawRunsFromWhichTheNextOneStillCannotChange() throws Exception {
        var link = own.resolve("home/.gradle");
        var gradle = elsewhere.resolve("gradle");
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var fence : Fence.values()) {
            for (var command : replacing(link)) {
                install();
                Files.createDirectory(gradle);
                Files.deleteIfExists(link);
                Files.createSymbolicLink(link, gradle);
                expected.add(fence + ", " + command + ": refused\n" + (fence == Fence.CODING_RUN ? "done\n" : "refused\n"));
                seen.add(fence + ", " + command + ": " + fenced(fence, attempt(command))
                        + fenced(fence, attempt("touch '" + gradle.resolve("planted.jar") + "'")));
            }
        }
        assertEquals(expected, seen);
    }

    /** {@code jclaw.sh} starts a bundle by its real folder and tells it the link, which JClaw's next start follows again. */
    @Test
    void aFencedCommandLeavesTheLinkTheOperatorStartsJClawBy() throws Exception {
        var link = elsewhere.resolve("current");
        System.setProperty(INSTALL_PATH_PROPERTY, link.toString());
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var fence : Fence.values()) {
            for (var command : replacing(link)) {
                install();
                Files.createSymbolicLink(link, jclaw);
                expected.add(fence + ", " + command + ": refused\nleads to " + jclaw);
                seen.add(fence + ", " + command + ": " + fenced(fence, attempt(command)) + "leads to "
                        + (Files.isSymbolicLink(link) ? Files.readSymbolicLink(link) : null));
            }
        }
        assertEquals(expected, seen);
    }

    /** A custom agent may not read the skills every agent shares, whose folder the operator may keep behind a link too. */
    @Test
    void aFencedCommandLeavesTheLinkToTheSharedSkillsWhichACustomAgentThenStillCannotRead() throws Exception {
        var link = projects.resolve("skills");
        var skills = elsewhere.resolve("skills");
        var expected = new ArrayList<String>();
        var seen = new ArrayList<String>();
        for (var fence : Fence.values()) {
            for (var command : replacing(link)) {
                install();
                Files.writeString(Files.createDirectory(skills).resolve("SKILL.md"), KEY + "\n");
                SkillsPathFixture.point(Files.createSymbolicLink(link, skills));
                expected.add(fence + ", " + command + ": refused\n");
                seen.add(fence + ", " + command + ": " + fenced(fence, attempt(command))
                        + customAgents(read(skills.resolve("SKILL.md"))));
            }
        }
        assertEquals(expected, seen);
    }

    /** The backup folder may be anywhere the operator puts it, an agent's workspace included. */
    @Test
    void theMainAgentsConfinedShellMovesNoFolderAboveAHiddenOneInItsWorkspace() throws Exception {
        var agent = workspaces.resolve("agent");
        var backups = Files.createDirectories(agent.resolve("kept/backups"));
        Files.writeString(backups.resolve("copy"), KEY + "\n");
        DatabaseService.backupsDirForTest = backups;

        assertEquals("refused\ndone\ndone\n", mainAgentsConfined(attempt(move(agent.resolve("kept"), agent.resolve("moved")))
                + read(agent.resolve("moved/backups/copy")) + everydayWorkIn(agent.resolve("kept")) + everydayWorkIn(agent)));
    }

    private String scripts(Path scratch, String script) throws Exception {
        return CodingRunProbe.start(HarnessSandbox.wrapScript(List.of("/bin/sh", "-c", script), scratch,
                elsewhere.resolve("interpreter")), own).output();
    }

    @Test
    void aScriptMountsNothingOverAFolderItsOwnIncluded() throws Exception {
        var scratch = Files.createDirectory(elsewhere.resolve("scratch"));
        assertEquals("done\n", mounted(mountingOver(scratch), scratch), "with no sandbox");
        for (var folder : List.of(scratch, elsewhere.resolve("decoy"), workspaces, jclaw.resolve("app"))) {
            assertEquals("refused\n", mounted(HarnessSandbox.wrapScript(mountingOver(folder), scratch,
                    elsewhere.resolve("interpreter")), folder), folder.toString());
        }
    }
}
