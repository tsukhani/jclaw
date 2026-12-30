import agents.SkillLoader;
import jobs.OwnFoldersJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.Play;
import play.test.UnitTest;
import services.ConfigService;
import services.KeptSkillFiles;
import services.RestartService;
import services.UpgradeService;
import services.WorkspaceFiles;
import services.database.DatabaseService;
import services.secrets.SecretProxy;
import tools.HarnessSandbox;
import tools.HarnessSandbox.FencedStart;
import tools.HarnessSandbox.MainFence;
import tools.HarnessSandbox.ProgramLock;
import tools.MainFenceLandlock;
import tools.MainFenceSignalFilter;
import utils.OwnFolders;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.File;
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
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1611: an operator may name JClaw's own folders by paths with links in them. JClaw and every sandbox it builds go on
 * using the folders those links led to when it started, whatever a command makes of the links meanwhile.
 */
class LinkedOwnFoldersTest extends UnitTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";
    private static final String KEPT_PATH_KEY = "jclaw.skills.keptPath";
    private static final String INSTALL_PATH_PROPERTY = "jclaw.install.path";

    /** Each folder of JClaw's own that a stand-in install here is given through a link. */
    private enum Own {
        INSTALL("links/jclaw"), FRAMEWORK("links/play"), GRADLE("home/.gradle"), WORKSPACES("links/workspaces"),
        SKILLS("links/skills"), KEPT("links/kept"), BACKUPS("links/backups");

        private final String link;

        Own(String link) {
            this.link = link;
        }
    }

    private Path root;
    private File checkout;
    private File framework;
    private String savedHome;
    private String savedWorkspaces;
    private String savedKept;

    @BeforeEach
    void setUp() throws IOException {
        ShellSandboxDefaults.reset();
        checkout = Play.applicationPath;
        framework = Play.frameworkPath;
        savedHome = System.getProperty("user.home");
        savedWorkspaces = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        savedKept = Play.configuration.getProperty(KEPT_PATH_KEY);
        root = SandboxHiddenRoots.canonical(Path.of("/var/tmp")).resolve("jf1611-" + UUID.randomUUID());
        for (var own : Own.values()) {
            Files.createDirectories(real(own));
            Files.createDirectories(link(own).getParent());
            Files.createSymbolicLink(link(own), real(own));
            Files.writeString(real(own).resolve("kept.txt"), "JClaw's own\n");
        }
        for (var name : List.of("data", "certs", "logs", ".git")) Files.createDirectory(real(Own.INSTALL).resolve(name));
        Files.writeString(real(Own.INSTALL).resolve("data/notes.txt"), "secret\n");
        Files.createDirectory(real(Own.WORKSPACES).resolve("main"));
        var script = Files.writeString(real(Own.INSTALL).resolve("jclaw.sh"), "#!/bin/sh\n");
        assertTrue(script.toFile().setExecutable(true));

        Play.applicationPath = link(Own.INSTALL).toFile();
        Play.frameworkPath = link(Own.FRAMEWORK).toFile();
        System.setProperty("user.home", root.resolve("home").toString());
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, link(Own.WORKSPACES).toString());
        Play.configuration.setProperty(KEPT_PATH_KEY, link(Own.KEPT).toString());
        SkillsPathFixture.point(link(Own.SKILLS));
        DatabaseService.backupsDirForTest = link(Own.BACKUPS);
    }

    @AfterEach
    void tearDown() throws IOException {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        Play.applicationPath = checkout;
        Play.frameworkPath = framework;
        System.setProperty("user.home", savedHome);
        System.clearProperty(INSTALL_PATH_PROPERTY);
        putBack(WORKSPACE_PATH_KEY, savedWorkspaces);
        putBack(KEPT_PATH_KEY, savedKept);
        SkillsPathFixture.restore();
        DatabaseService.backupsDirForTest = null;
        ShellSandboxDefaults.reset();
        delete(root);
    }

    private static void delete(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(folder)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    private static void putBack(String key, String value) {
        if (value == null) Play.configuration.remove(key);
        else Play.configuration.setProperty(key, value);
    }

    private Path link(Own own) {
        return root.resolve(own.link);
    }

    private Path real(Own own) {
        return root.resolve("real").resolve(own.name().toLowerCase(Locale.ROOT));
    }

    /** What a command that may write where the link is can make of it: a folder of its own, by the same name. */
    private Path replaced(Own own) throws IOException {
        Files.delete(link(own));
        return Files.createDirectory(link(own));
    }

    // ===== what JClaw and its sandboxes go by, on any host =====

    private record Seen(MainFence main, MainFence codingRun, MainFence codingRunInAContainer, List<Path> confined, List<Path> customAgent, List<Path> own,
                        List<Path> used) {
        static Seen now() {
            var workspaces = WorkspaceFiles.workspaceRoot().toFile();
            return new Seen(MainFence.mainAgent(workspaces), MainFence.codingRun(workspaces),
                    MainFence.codingRun(workspaces, true), SandboxHiddenRoots.confined(),
                    HarnessSandbox.customAgentHiddenRoots(), HarnessSandbox.ownSecretFolders(),
                    List.of(WorkspaceFiles.workspaceRoot(), SkillLoader.globalSkillsPath(), KeptSkillFiles.root(),
                            DatabaseService.backupsDir()));
        }
    }

    @Test
    void aReplacedLinkChangesNeitherWhatASandboxCoversNorTheFoldersJClawUses() throws IOException {
        var before = Seen.now();
        assertEquals(List.of(real(Own.WORKSPACES), real(Own.SKILLS), real(Own.KEPT), real(Own.BACKUPS)), before.used());
        assertEquals(List.of(real(Own.INSTALL), real(Own.FRAMEWORK), real(Own.GRADLE)), before.main().readOnly().subList(0, 3));

        for (var own : Own.values()) {
            replaced(own);
            assertEquals(before, Seen.now(), own + " replaced by a folder");
        }
    }

    /** JF-1744: a run works on JClaw's code in a dev container, whose install is a checkout, and never in the image. */
    @Test
    void inAContainerACodingRunChangesACheckoutAndOnlyReadsAnInstalledJClaw() throws IOException {
        var workspaces = WorkspaceFiles.workspaceRoot().toFile();
        assertEquals(proxyTrust(), MainFence.codingRun(workspaces, true).readOnly(), "a checkout");

        Files.delete(real(Own.INSTALL).resolve(".git"));

        assertEquals(Stream.concat(Stream.of(real(Own.INSTALL)), proxyTrust().stream()).toList(),
                MainFence.codingRun(workspaces, true).readOnly(), "an install in a container");
        assertNotEquals(List.of(), MainFence.codingRun(workspaces, true).openAsRoot());
        assertEquals(proxyTrust(), MainFence.codingRun(workspaces, false).readOnly(), "an install on a machine");
        assertEquals(List.of(), MainFence.codingRun(workspaces, false).openAsRoot());
    }

    @Test
    void everyLinkIsFollowedAtTheStart() throws IOException {
        new OwnFoldersJob().doJob();

        for (var own : Own.values()) {
            replaced(own);
            assertEquals(real(own), OwnFolders.at(link(own)));
        }
    }

    @Test
    void aCodingRunIsRefusedTheFolderJClawRunsFromWhereverItsLinkLeadsNow() throws IOException {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        Seen.now();
        for (var own : List.of(Own.INSTALL, Own.FRAMEWORK, Own.GRADLE, Own.KEPT, Own.BACKUPS)) {
            replaced(own);
            var folder = real(own).toFile();
            var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class, () -> HarnessSandbox.wrap(
                    List.of("true"), folder, List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true), own.name());
            assertEquals(("sandbox: %1$s, the folder the coding run would work in, is %1$s, a folder JClaw runs from or keeps its"
                    + " own files in, which a confined run may not change. Give the run a folder of its own, such as a project"
                    + " folder, and start it again").formatted(real(own)), refused.getMessage());
        }
    }

    /** The operator moved the folder and set the link to where it is now: no command can move a folder a sandbox covers. */
    @Test
    void aFolderTheOperatorMovedIsUsedWhereTheLinkLeadsSince() throws IOException {
        Seen.now();
        var moved = Files.move(real(Own.WORKSPACES), root.resolve("moved"));
        Files.delete(link(Own.WORKSPACES));
        Files.createSymbolicLink(link(Own.WORKSPACES), moved);

        assertEquals(moved, WorkspaceFiles.workspaceRoot());
        assertEquals(moved, MainFence.current(WorkspaceFiles.workspaceRoot().toFile()).writable());
    }

    /** One JClaw cannot look at is not gone. */
    @Test
    void aLinkIsNotFollowedAnewWhileJClawCannotLookAtTheFolderItLedTo() throws IOException {
        assumeFalse(HarnessSandbox.runsAsRoot(), "root looks into any folder");
        var closed = Files.createDirectory(root.resolve("closed"));
        var backups = Files.createDirectory(closed.resolve("backups"));
        var link = Files.createSymbolicLink(root.resolve("links/closed"), backups);
        DatabaseService.backupsDirForTest = link;
        Seen.now();
        Files.delete(link);
        var decoy = Files.createDirectory(link);

        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"));
        try {
            assertEquals(backups, DatabaseService.backupsDir());
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }

        Files.delete(backups);
        assertEquals(decoy, DatabaseService.backupsDir(), "once it is gone");
    }

    /** No sandbox hides what a command puts at that name since. */
    @Test
    void theFilterAndTheLandlockStepASandboxStartsFromAreKeptInTheDataFolderJClawFoundFirst() throws IOException {
        var data = real(Own.INSTALL).resolve("data");
        var state = Files.move(data, root.resolve("real/state"));
        Files.createSymbolicLink(data, state);
        Seen.now();
        Files.delete(data);
        Files.createDirectory(data);

        assertEquals(List.of(state, state), List.of(MainFenceSignalFilter.mountNamespacesOnly().getParent(),
                MainFenceLandlock.launcherJar().getParent()));
    }

    /** The operator moved the folder and left a link where it was. Seatbelt matches no rule on a path with a link in it. */
    @Test
    void aFolderTheOperatorLeftALinkInPlaceOfIsCoveredWhereItIsNow() throws IOException {
        var before = mainFence();
        assertEquals(real(Own.INSTALL), before.readOnly().getFirst());
        assertTrue(before.hidden().contains(real(Own.INSTALL).resolve("data")), before.hidden().toString());
        var moved = Files.move(real(Own.INSTALL), root.resolve("moved"));
        Files.createSymbolicLink(real(Own.INSTALL), moved);

        assertEquals(moved, OwnFolders.real(link(Own.INSTALL)));
        var since = mainFence();
        assertEquals(inPlaceOf(before.readOnly(), moved), since.readOnly());
        assertEquals(inPlaceOf(before.hidden(), moved), since.hidden());
    }

    /** {@code folders}, each in the install by the install's new place. */
    private List<Path> inPlaceOf(List<Path> folders, Path moved) {
        return folders.stream().map(p -> p.startsWith(real(Own.INSTALL))
                ? moved.resolve(real(Own.INSTALL).relativize(p)) : p).toList();
    }

    @Test
    void aBackupFolderSetWhileJClawRunsIsUsedAtOnce() throws IOException {
        Seen.now();
        var other = Files.createDirectory(root.resolve("other"));
        DatabaseService.backupsDirForTest = Files.createSymbolicLink(root.resolve("links/other"), other);

        assertEquals(other, DatabaseService.backupsDir());
        assertEquals(other, mainFence().readOnly().getLast());
    }

    /** What the fence keeps read-only but for a backup folder: the program, and the proxy's trust folder once a class made it. */
    private List<Path> readOnlyAnyway() {
        return Stream.concat(Stream.of(real(Own.INSTALL), real(Own.FRAMEWORK), real(Own.GRADLE)), proxyTrust().stream())
                .toList();
    }

    /** The proxy's trust folder, which stays, read-only in every fence, once any class in this JVM starts the proxy. */
    private static List<Path> proxyTrust() {
        var trust = SecretProxy.trustFolder();
        return trust == null ? List.of() : List.of(SandboxHiddenRoots.canonical(trust));
    }

    private static MainFence mainFence() {
        return MainFence.current(WorkspaceFiles.workspaceRoot().toFile());
    }

    @Test
    void aBackupFolderInAFolderJClawHidesIsReopenedAndOneElsewhereIsReadOnly() throws IOException {
        var elsewhere = mainFence();
        assertEquals(Stream.concat(readOnlyAnyway().stream(), Stream.of(real(Own.BACKUPS))).toList(), elsewhere.readOnly());
        assertEquals(List.of(), elsewhere.readable());

        // As jclaw.sh starts it: the program in the real folder, the name it was started by beside it.
        Play.applicationPath = real(Own.INSTALL).toFile();
        System.setProperty(INSTALL_PATH_PROPERTY, link(Own.INSTALL).toString());
        var inData = Files.createDirectory(real(Own.INSTALL).resolve("data/backups"));
        for (var named : List.of(inData, link(Own.INSTALL).resolve("data/backups"))) {
            DatabaseService.backupsDirForTest = named;
            assertEquals(readOnlyAnyway(), mainFence().readOnly());
            assertEquals(List.of(inData), mainFence().readable(), "named " + named);
            assertEquals(elsewhere.hidden(), mainFence().hidden());
        }
    }

    @Test
    void aBackupFolderThatIsOrHoldsAFolderJClawHidesOpensNothing() throws IOException {
        var hidden = mainFence().hidden();
        assertTrue(hidden.containsAll(List.of(real(Own.INSTALL).resolve("data"), real(Own.INSTALL).resolve("certs"),
                real(Own.INSTALL).resolve("logs"), real(Own.KEPT))), hidden.toString());

        for (var folder : List.of(real(Own.INSTALL).resolve("data"), real(Own.INSTALL).resolve("certs"),
                real(Own.INSTALL).resolve("logs"), real(Own.KEPT), real(Own.INSTALL), root.resolve("real"))) {
            for (var linked : List.of(false, true)) {
                var link = root.resolve("links/to-" + UUID.randomUUID());
                DatabaseService.backupsDirForTest = linked ? Files.createSymbolicLink(link, folder) : folder;
                var fence = mainFence();
                assertEquals(hidden, fence.hidden(), folder + ", linked: " + linked);
                assertEquals(List.of(), fence.readable(), folder + ", linked: " + linked);
                assertEquals(readOnlyAnyway(), fence.readOnly(), folder + ", linked: " + linked);
            }
        }
    }

    /** An operator may keep {@code data} behind a link of its own, and name the backup folder by where that leads. */
    @Test
    void aBackupFolderNamedByTheRealPathOfASecretFolderIsReopened() throws IOException {
        var data = real(Own.INSTALL).resolve("data");
        var state = Files.move(data, root.resolve("real/state"));
        Files.createSymbolicLink(data, state);
        var inState = Files.createDirectory(state.resolve("backups"));
        DatabaseService.backupsDirForTest = inState;

        assertEquals(List.of(inState), mainFence().readable());
        assertEquals(readOnlyAnyway(), mainFence().readOnly());
        assertTrue(mainFence().hidden().contains(state), mainFence().hidden().toString());
    }

    /** A command may have made that link, where the backup folder lies in a place it may change. */
    @Test
    void aBackupFolderNamedElsewhereOpensNoFolderInsideAHiddenOneItsLinkLeadsTo() throws IOException {
        var hidden = mainFence().hidden();
        var inner = Files.createDirectories(real(Own.INSTALL).resolve("data/inner/backups"));
        DatabaseService.backupsDirForTest = Files.createSymbolicLink(root.resolve("links/inner"), inner);

        assertEquals(inner, DatabaseService.backupsDir());
        assertEquals(List.of(), mainFence().readable());
        assertEquals(hidden, mainFence().hidden());
    }

    /** Read-only, the home folder or the temp folder would stop most commands. */
    @Test
    void aBackupFolderThatHoldsWhatEveryCommandWritesStaysWritable() {
        for (var folder : List.of(root.resolve("home"), Path.of(System.getProperty("java.io.tmpdir")),
                real(Own.WORKSPACES).resolve("main"))) {
            DatabaseService.backupsDirForTest = folder;
            assertEquals(readOnlyAnyway(), mainFence().readOnly(), folder.toString());
        }
    }

    /** Read-only, it would stop whatever else a command does in it. */
    @Test
    void aBackupFolderThatHoldsAFolderTheFenceCoversStaysWritable() throws IOException {
        for (var own : List.of(Own.INSTALL, Own.FRAMEWORK, Own.KEPT)) {
            var above = Files.createDirectory(root.resolve("above-" + own));
            var moved = Files.move(real(own), above.resolve("folder"));
            Files.delete(link(own));
            Files.createSymbolicLink(link(own), moved);
            DatabaseService.backupsDirForTest = real(Own.BACKUPS);
            var elsewhere = mainFence();
            assertEquals(real(Own.BACKUPS), elsewhere.readOnly().getLast());

            DatabaseService.backupsDirForTest = above;
            assertEquals(elsewhere.readOnly().subList(0, elsewhere.readOnly().size() - 1), mainFence().readOnly(), own + "");
            assertEquals(elsewhere.hidden(), mainFence().hidden(), own + "");
        }
    }

    /** JF-1767: the Main Agent reads the logs. An MCP server, a coding run and a custom agent still do not. */
    @Test
    void theLogsOpenReadOnlyForTheMainAgentAlone() {
        var workspaces = WorkspaceFiles.workspaceRoot().toFile();
        var install = real(Own.INSTALL);
        var logs = install.resolve("logs");

        var main = MainFence.mainAgent(workspaces);

        assertFalse(main.hidden().contains(logs));
        assertTrue(main.hidden().containsAll(List.of(install.resolve("data"), install.resolve("certs"), real(Own.KEPT))));
        assertTrue(main.readOnly().stream().anyMatch(logs::startsWith));
        assertTrue(MainFence.current(workspaces).hidden().contains(logs), "what an MCP server's fence is made from");
        assertTrue(MainFence.codingRun(workspaces).hidden().contains(logs));
        assertTrue(HarnessSandbox.customAgentHiddenRoots().contains(logs));
    }

    @Test
    void logsTheOperatorKeepsElsewhereAreReadOnlyThere() throws IOException {
        var elsewhere = Files.createDirectory(root.resolve("logs-elsewhere"));
        linkLogsTo(elsewhere);

        var main = MainFence.mainAgent(WorkspaceFiles.workspaceRoot().toFile());

        assertFalse(main.hidden().contains(elsewhere));
        assertTrue(main.readOnly().contains(elsewhere));
    }

    /** The data folder, a folder in it, one a command may write, and one that holds JClaw's own. */
    @ParameterizedTest
    @ValueSource(strings = {"real/install/data", "real/install/data/logs", "real/workspaces/main", "."})
    void logsThatLeadIntoAClosedFolderOrToOneInUseStayHidden(String place) throws IOException {
        var target = Files.createDirectories(root.resolve(place).normalize());
        linkLogsTo(target);

        var main = MainFence.mainAgent(WorkspaceFiles.workspaceRoot().toFile());

        assertTrue(main.hidden().contains(target));
        assertFalse(main.readOnly().contains(target));
    }

    private void linkLogsTo(Path folder) throws IOException {
        var logs = real(Own.INSTALL).resolve("logs");
        Files.delete(logs);
        Files.createSymbolicLink(logs, folder);
    }

    @Test
    void aFolderNamedWithNoLinkOnTheWayIsUsedAsItIsWritten() {
        Play.configuration.setProperty(WORKSPACE_PATH_KEY, "workspace");

        assertEquals(Path.of("workspace"), WorkspaceFiles.workspaceRoot());
    }

    // ===== a restart JClaw starts itself, on any host =====

    @Test
    void jclawRestartsOrUpgradesItselfThroughNoLinkThatHasChanged() throws IOException {
        // As jclaw.sh starts it: the program in the real folder, the name it was started by beside it.
        Play.applicationPath = real(Own.INSTALL).toFile();
        System.setProperty(INSTALL_PATH_PROPERTY, link(Own.INSTALL).toString());
        Seen.now();
        assertNull(RestartService.unavailableReason());

        for (var own : Own.values()) {
            var now = replaced(own);
            var why = ("%1$s led to %2$s when JClaw started and leads to %3$s now. JClaw still uses %2$s, and neither restarts"
                    + " nor upgrades itself until you settle this. If you changed the link, run jclaw.sh restart in a"
                    + " terminal, and JClaw uses the new folder. If you did not, point the link at %2$s again.")
                    .formatted(link(own), real(own), now);
            assertEquals(why, RestartService.unavailableReason());
            assertEquals(why, UpgradeService.unavailableReason(false, false));
            Files.delete(now);
            Files.createSymbolicLink(now, real(own));
            assertNull(RestartService.unavailableReason(), own + " put back");
        }
    }

    // ===== real runs =====

    private enum Fence { MAIN, MCP_SERVER, CODING_RUN }

    /** What JClaw kept in {@code own} as a second command reads it, and as the host has it once that command wrote to it. */
    private String nextCommandGetsAt(Fence fence, Own own) throws Exception {
        assertEquals("replaced\nexit 0", fenced(fence, "rm %1$s && mkdir %1$s && echo mine > %1$s/kept.txt && echo replaced"
                .formatted(link(own))), "the link is the operator's, in a folder a command may write");
        var kept = real(own).resolve("kept.txt");
        var read = fenced(fence, "cat %1$s 2>/dev/null || echo unread; (echo changed > %1$s) 2>/dev/null; true".formatted(kept));
        return read + ", then " + Files.readString(kept);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aCommandThatReplacesALinkGivesTheNextOneNoMoreThanItHadItself() throws Exception {
        assumeWorkingSandbox();
        for (var fence : List.of(Fence.MAIN, Fence.MCP_SERVER)) {
            for (var own : List.of(Own.INSTALL, Own.FRAMEWORK, Own.GRADLE, Own.BACKUPS)) {
                assertEquals("JClaw's own\nexit 0, then JClaw's own\n", nextCommandGetsAt(fence, own), fence + ", " + own);
                assertHiddenStaysHidden(fence, own);
            }
        }
        for (var fence : Fence.values()) {
            assertEquals("unread\nexit 0, then JClaw's own\n", nextCommandGetsAt(fence, Own.KEPT), fence + ", KEPT");
            assertHiddenStaysHidden(fence, Own.KEPT);
        }
        assertEquals("unread\nexit 0, then JClaw's own\n", nextCommandGetsAt(Fence.CODING_RUN, Own.BACKUPS));
        assertHiddenStaysHidden(Fence.CODING_RUN, Own.BACKUPS);
        // The rest of the install is a coding run's to change.
        nextCommandGetsAt(Fence.CODING_RUN, Own.INSTALL);
        assertHiddenStaysHidden(Fence.CODING_RUN, Own.INSTALL);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void whatJClawHidesInTheWorkspacesStaysHiddenOnceTheirLinkIsReplaced() throws Exception {
        assumeWorkingSandbox();
        for (var fence : Fence.values()) {
            fenced(fence, "true");
            var staged = Files.writeString(real(Own.WORKSPACES).resolve(".skill-staging/key.txt"), "secret\n");
            nextCommandGetsAt(fence, Own.WORKSPACES);
            assertEquals("unread\nexit 0", fenced(fence, "cat %s 2>/dev/null || echo unread".formatted(staged)), fence + "");
            assertHiddenStaysHidden(fence, Own.WORKSPACES);
        }
    }

    /** Puts {@code own}'s link back after a look at the install's secrets, which no fence shows. */
    private void assertHiddenStaysHidden(Fence fence, Own own) throws Exception {
        assertEquals("unread\nexit 0", fenced(fence, "cat %s 2>/dev/null || echo unread"
                .formatted(real(Own.INSTALL).resolve("data/notes.txt"))), fence + ", " + own);
        delete(link(own));
        Files.createSymbolicLink(link(own), real(own));
        Files.writeString(real(own).resolve("kept.txt"), "JClaw's own\n");
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void theMainAgentReadsTheLogsAndChangesNothingInThem() throws Exception {
        assumeWorkingSandbox();
        var install = real(Own.INSTALL);
        var elsewhere = Files.createDirectory(root.resolve("logs-elsewhere"));
        for (var logs : List.of(install.resolve("logs"), elsewhere)) {
            if (logs.equals(elsewhere)) {
                Files.delete(install.resolve("logs/application.log"));
                linkLogsTo(elsewhere);
            }
            var log = Files.writeString(logs.resolve("application.log"), "a line\n");
            var changes = """
                    cat %1$s/application.log
                    (echo changed > %1$s/application.log) 2>/dev/null
                    rm -f %1$s/application.log 2>/dev/null
                    mv %1$s/application.log %1$s/moved.log 2>/dev/null
                    (echo forged > %1$s/system-events.json) 2>/dev/null
                    mv %1$s %1$s.old 2>/dev/null
                    true""".formatted(logs);

            assertEquals("a line\nexit 0", fenced(Fence.MAIN, changes), logs + "");

            assertEquals("a line\n", Files.readString(log));
            try (var left = Files.list(logs)) {
                assertEquals(List.of(log), left.toList());
            }
            for (var fence : List.of(Fence.MCP_SERVER, Fence.CODING_RUN)) {
                assertEquals("unread\nexit 0", fenced(fence, "cat %s 2>/dev/null || echo unread".formatted(log)), fence + "");
            }
            assertEquals("unread\nexit 0", fenced(Fence.MAIN, "cat %s 2>/dev/null || echo unread"
                    .formatted(install.resolve("data/notes.txt"))));
        }
    }

    /** With the folder moved away, a link at its name would have JClaw take the folder that leads to for the backups. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aBackupFolderKeptElsewhereStaysThereAndIsReadAndNotChanged() throws Exception {
        assumeWorkingSandbox();
        Files.writeString(real(Own.INSTALL).resolve("certs/notes.txt"), "secret\n");
        var backups = real(Own.BACKUPS);
        for (var fence : List.of(Fence.MAIN, Fence.MCP_SERVER)) {
            for (var named : List.of(backups, link(Own.BACKUPS))) {
                DatabaseService.backupsDirForTest = named;
                for (var secret : List.of("data", "certs")) {
                    var folder = real(Own.INSTALL).resolve(secret);
                    fenced(fence, "mv %1$s %1$s.old; rm -f %2$s; ln -s %3$s %1$s; ln -s %3$s %2$s; true"
                            .formatted(backups, link(Own.BACKUPS), folder));
                    assertEquals("unread\nexit 0", fenced(fence, "cat %s 2>/dev/null || echo unread"
                            .formatted(folder.resolve("notes.txt"))), fence + ", " + named + " to " + secret);
                    Files.deleteIfExists(link(Own.BACKUPS));
                    Files.createSymbolicLink(link(Own.BACKUPS), backups);
                }
                var zip = Files.writeString(DatabaseService.backupsDir().resolve("new.zip"), "a backup\n");
                assertEquals(backups.resolve("new.zip"), zip);
                assertEquals("a backup\nexit 0", fenced(fence, ("cat %1$s; (echo changed > %1$s) 2>/dev/null; rm -f %1$s 2>/dev/null;"
                        + " true").formatted(zip)));
                assertEquals("a backup\n", Files.readString(zip));
            }
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void noCommandMakesABackupFolderKeptElsewhereThatIsMissing() throws Exception {
        assumeWorkingSandbox();
        var backups = real(Own.BACKUPS);
        for (var fence : List.of(Fence.MAIN, Fence.MCP_SERVER)) {
            assertEquals(backups, DatabaseService.backupsDir());
            delete(backups);
            fenced(fence, "rmdir %2$s; ln -s %1$s %2$s; true".formatted(real(Own.INSTALL).resolve("data"), backups));

            assertFalse(Files.isSymbolicLink(backups), fence + "");
            assertEquals(backups, DatabaseService.backupsDir());
        }
    }

    /** A command may move that folder and leave a link at its name, which JClaw then follows for its backups. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aBackupFolderInTheWorkspacesOpensNothingOnceALinkIsLeftAtItsName() throws Exception {
        assumeWorkingSandbox();
        var secret = Files.writeString(Files.createDirectory(real(Own.INSTALL).resolve("data/inner")).resolve("notes.txt"), "secret\n");
        for (var fence : List.of(Fence.MAIN, Fence.MCP_SERVER)) {
            var backups = Files.createDirectory(real(Own.WORKSPACES).resolve("main/" + fence));
            DatabaseService.backupsDirForTest = backups;
            assertEquals("exit 0", fenced(fence, "mv %1$s %1$s.old && ln -s %2$s %1$s".formatted(backups, secret.getParent())));

            assertEquals("unread\nexit 0", fenced(fence, "cat %s 2>/dev/null || echo unread".formatted(secret)), fence + "");
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void commandsRunInAnInstallKeptBehindLinks() throws Exception {
        assumeWorkingSandbox();
        for (var fence : Fence.values()) {
            assertEquals("JClaw's own\nunread\nexit 0", fenced(fence, ("cat %1$s/kept.txt; cat %1$s/data/notes.txt 2>/dev/null"
                    + " || echo unread; echo %3$s > %2$s/main/mine.txt").formatted(link(Own.INSTALL), link(Own.WORKSPACES), fence)));
            assertEquals(fence + "\n", Files.readString(real(Own.WORKSPACES).resolve("main/mine.txt")));
        }
    }

    /** Nothing is left there to hide, and an operator may have removed it on purpose. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aHiddenFolderThatIsGoneStopsNoCommandAndIsHiddenAgainOnceItIsBack() throws Exception {
        assumeWorkingSandbox();
        var certs = real(Own.INSTALL).resolve("certs");
        for (var fence : Fence.values()) {
            assertEquals("exit 0", fenced(fence, "true"));
            Files.delete(certs);
            delete(real(Own.KEPT));

            assertEquals("started\nexit 0", fenced(fence, "echo started"), fence + "");

            var key = Files.writeString(Files.createDirectory(certs).resolve("key.txt"), "secret\n");
            var kept = Files.writeString(Files.createDirectories(real(Own.KEPT)).resolve("kept.txt"), "secret\n");
            assertEquals("unread\nunread\nexit 0", fenced(fence, "cat %s 2>/dev/null || echo unread; cat %s 2>/dev/null || echo unread"
                    .formatted(key, kept)), fence + "");
            Files.delete(key);
        }
    }

    /** A mount needs the folder there. On macOS a rule names the path, missing or not. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aFolderJClawKeepsSecretsInThatIsGoneIsMadeAgainBeforeACommandStarts() throws Exception {
        assumeWorkingSandbox();
        new OwnFoldersJob().doJob();
        for (var fence : Fence.values()) {
            delete(real(Own.KEPT));

            assertEquals("exit 0", fenced(fence, "true"));

            assertTrue(Files.isDirectory(real(Own.KEPT)), fence + "");
        }
    }

    private String fenced(Fence fence, String script) throws Exception {
        var start = start(fence, List.of("/bin/sh", "-c", script));
        var builder = new ProcessBuilder(new ArrayList<>(start.argv())).redirectErrorStream(true).directory(new File("/"));
        SubprocessEnv.apply(builder, start.environment());
        var process = builder.start();
        process.getOutputStream().close();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return out + "exit " + process.waitFor();
    }

    private static FencedStart start(Fence fence, List<String> argv) {
        var workspaces = WorkspaceFiles.workspaceRoot().toFile();
        var environment = SubprocessEnv.filteredHostEnv();
        return switch (fence) {
            case MAIN -> HarnessSandbox.wrapMainFence(argv, workspaces, environment);
            case MCP_SERVER -> HarnessSandbox.wrapMcpServer(argv, workspaces, List.of(), false, environment);
            case CODING_RUN -> HarnessSandbox.wrapCodingRunFence(argv, workspaces, environment, ProgramLock.NONE);
        };
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }
}
