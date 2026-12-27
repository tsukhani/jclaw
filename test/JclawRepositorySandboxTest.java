import agents.SkillLoader;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.ConfigService;
import services.KeptSkillFiles;
import services.WorkspaceFiles;
import services.database.DatabaseService;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;
import utils.SubprocessEnv;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1241: JClaw's own {@code .git} and {@code .claude} are out of reach of every process whose sandbox is on, while a
 * coding run the ACP sandbox leaves alone starts behind a fence that hides only JClaw's secret folders, so it can work
 * on JClaw as a developer's session does. The live checks run against this checkout, whose {@code .git} is a folder
 * or, in a worktree, a file, and read a file inside each hidden folder: on Linux a hidden folder is an empty tmpfs,
 * which lists without error.
 */
class JclawRepositorySandboxTest extends UnitTest {

    private static final List<String> PROBE = List.of("/bin/sh", "-c",
            "{ cat \"$1\" >/dev/null 2>&1 || ls \"$1\" >/dev/null 2>&1; } && echo read || echo refused", "probe");

    private Path app;
    private Path git;
    private Path claude;
    private Path session;

    @BeforeEach
    void setup() throws IOException {
        ConfigService.clearCache();
        ShellSandboxDefaults.reset();
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        app = SandboxHiddenRoots.canonical(Play.applicationPath.toPath());
        git = app.resolve(".git");
        claude = app.resolve(".claude");
        session = Files.createTempDirectory("jf1241-session-");
    }

    @AfterEach
    void teardown() throws IOException {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "");
        ShellSandboxDefaults.reset();
        delete(session);
    }

    @Test
    void theRepositoryFoldersAreJclawsOwnGitAndClaudeAndASandboxedProcessHidesThemBesideTheStateFolders() {
        assertEquals(List.of(git, claude), SandboxHiddenRoots.repository());
        var confined = new LinkedHashSet<>(SandboxHiddenRoots.current());
        confined.add(git);
        confined.add(claude);
        assertEquals(List.copyOf(confined), SandboxHiddenRoots.confined());
    }

    /** What keeps the links to a hidden folder in place reads the second list, and what hides the folder the first. */
    @Test
    void theHiddenFoldersAndThePathsJClawOpensThemAtAreOneList() {
        assertEquals(SandboxHiddenRoots.confined(),
                SandboxHiddenRoots.confinedAsNamed().stream().map(SandboxHiddenRoots::canonical).distinct().toList());
    }

    /** The kernel would leave a link by the folder it leads to, and the rules leave it by the one it is in. */
    @Test
    void aConfiguredFolderIsOpenedWhereTheRulesNameItThoughItsPathPassesThroughALink() throws Exception {
        var own = Files.createTempDirectory("jf1574-named-").toRealPath();
        var deep = Files.createDirectories(own.resolve("elsewhere/deep"));
        var link = Files.createSymbolicLink(own.resolve("link"), deep);
        var saved = Play.configuration.getProperty("jclaw.workspace.path");
        try {
            Play.configuration.setProperty("jclaw.workspace.path", link + "/../workspaces");
            SkillsPathFixture.point(Path.of(link + "/../skills"));
            ConfigService.set(DatabaseService.KEY_DIR, link + "/../backups");

            assertEquals(List.of(own.resolve("workspaces"), own.resolve("skills"), own.resolve("backups")),
                    List.of(WorkspaceFiles.workspaceRoot(), SkillLoader.globalSkillsPath(), DatabaseService.backupsDir()));
        } finally {
            Play.configuration.setProperty("jclaw.workspace.path", saved);
            SkillsPathFixture.restore();
            ConfigService.delete(DatabaseService.KEY_DIR);
            for (var p : List.of(link, deep, deep.getParent(), own)) Files.delete(p);
        }
    }

    @Test
    void aFencedMcpServerHidesTheRepositoryFoldersWhileTheMainAgentsShellOnlyReadsThem() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        var mcp = mcpServer(List.of("/usr/bin/true"));
        var main = mainShell(List.of("/usr/bin/true"));
        if (ready.mechanism().equals("sandbox-exec")) {
            var mcpProfile = mcp.argv().get(2);
            var mainProfile = main.argv().get(2);
            for (var folder : List.of(git, claude)) {
                assertTrue(mcpProfile.contains(hiddenRule(folder)), folder + " hidden from a fenced server: " + mcpProfile);
                assertFalse(mainProfile.contains(hiddenRule(folder)), folder + " stays readable to the shell: " + mainProfile);
            }
            assertTrue(mainProfile.contains("(deny file-write* file-mount (subpath \"" + app + "\"))\n"),
                    "the shell's fence keeps JClaw's folder, .git and .claude in it, read-only: " + mainProfile);
        } else {
            assertTrue(tmpfsAt(mcp.argv(), claude), "a tmpfs hides .claude from a fenced server: " + mcp.argv());
            assertFalse(tmpfsAt(main.argv(), claude), "the shell's fence leaves .claude readable: " + main.argv());
        }
    }

    @Test
    void aCodingRunTheAcpSandboxLeavesAloneIsFencedFromTheSecretFoldersAlone() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        var run = codingRun(List.of("/usr/bin/true"));
        if (ready.mechanism().equals("sandbox-exec")) {
            var profile = run.argv().get(2);
            for (var secret : SandboxHiddenRoots.secrets()) {
                assertTrue(profile.contains(hiddenRule(secret)), secret + " hidden: " + profile);
            }
            for (var open : List.of(git, claude, app.resolve("conf"))) {
                assertFalse(profile.contains(hiddenRule(open)), open + " stays open: " + profile);
            }
            assertFalse(profile.contains("(deny file-write* file-mount (subpath \"" + app + "\"))"),
                    "JClaw's folder stays writable to the run: " + profile);
        } else {
            assertTrue(tmpfsAt(run.argv(), app.resolve("certs")), "a tmpfs hides certs/: " + run.argv());
            assertFalse(tmpfsAt(run.argv(), claude), ".claude stays open: " + run.argv());
            assertFalse(roBound(run.argv(), app), "JClaw's folder is not bound read-only: " + run.argv());
        }
    }

    @Test
    void eachFenceShapeKeepsATmuxFolderOfItsOwn() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available() && ready.mechanism().equals("sandbox-exec"), "tmux folders are macOS's: " + ready);
        var folders = List.of(tmuxFolder(mainShell(List.of("/usr/bin/true"))),
                tmuxFolder(mcpServer(List.of("/usr/bin/true"))), tmuxFolder(codingRun(List.of("/usr/bin/true"))));
        assertEquals(3, new LinkedHashSet<>(folders).size(),
                "no fence's command reaches a tmux server another fence started: " + folders);
    }

    @Test
    void onThisHostAFencedServerCannotReadTheRepositoryFoldersAndTheMainAgentsShellCan() throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        var settings = claude.resolve("settings.json");
        assertTrue(Files.isRegularFile(settings), settings + " is tracked, or this test measures nothing");
        for (var target : liveTargets(settings)) {
            assertEquals("read", run(probeOf(target), null), "unconfined control for " + target);
            assertEquals("refused", started(mcpServer(probeOf(target))), "a fenced server reads " + target);
            assertEquals("read", started(mainShell(probeOf(target))), "the Main Agent's shell reads " + target);
        }
    }

    @Test
    void onThisHostACodingRunTheAcpSandboxConfinesCannotReadTheRepositoryFolders() throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        for (var target : liveTargets(claude.resolve("settings.json"))) {
            var argv = HarnessSandbox.wrap(probeOf(target), session.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY,
                    true);
            assertEquals("refused", run(argv, null), "a sandboxed coding run reads " + target);
        }
    }

    /** A git command in the checkout, where a coding run's own folder lies, finds no repository once .git is hidden. */
    @Test
    void onThisHostGitInASandboxedProcessDoesNotFindJclawsRepository() throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        var gitBin = Path.of("/usr/bin/git");
        assumeTrue(Files.isExecutable(gitBin), "no git here");
        var toplevel = List.of("/bin/sh", "-c", "/usr/bin/git rev-parse --show-toplevel 2>/dev/null || echo none");
        var inside = app.resolve("app").toFile();
        assertEquals(app.toString(), SandboxHiddenRoots.canonical(run(toplevel, inside)).toString(),
                "unconfined control: git finds the checkout from inside it");
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var argv = HarnessSandbox.wrap(toplevel, session.toFile(), List.of(), HarnessSandbox.ACP_SANDBOX_KEY, true);
        assertNotEquals(app.toString(), run(argv, inside), "a sandboxed coding run finds JClaw's repository");
        assertNotEquals(app.toString(), started(mcpServer(toplevel), inside), "a fenced server finds JClaw's repository");
    }

    @Test
    void onThisHostACodingRunBehindTheFenceWritesTheRepositoryFoldersAndCannotReadTheSecrets() throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        var probe = claude.resolve("jf1241-probe-" + UUID.randomUUID());
        var secret = keptSecret();
        try {
            var write = List.of("/bin/sh", "-c", "touch \"$1\" 2>/dev/null && echo wrote || echo refused", "probe",
                    probe.toString());
            assertEquals("wrote", started(codingRun(write)), "the run writes .claude");
            assertTrue(Files.exists(probe), probe + " was made");
            for (var target : liveTargets(claude.resolve("settings.json"))) {
                assertEquals("read", started(codingRun(probeOf(target))), "the run reads " + target);
            }
            assertEquals("read", run(probeOf(secret), null), "unconfined control for " + secret);
            assertEquals("refused", started(codingRun(probeOf(secret))), "the run reads a secret folder's file");
        } finally {
            Files.deleteIfExists(probe);
            Files.deleteIfExists(secret);
        }
    }

    /** What a developer's session does first, which the strict fence refuses on macOS (JF-339). */
    @Test
    void onThisHostACodingRunBehindTheFenceMakesAGitWorktree() throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no working sandbox here: " + ready.reason());
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/git")), "no git here");
        var repo = Files.createDirectories(session.resolve("repo"));
        var script = """
                set -e
                g() { /usr/bin/git -c user.name=probe -c user.email=probe@example.invalid -c commit.gpgsign=false "$@"; }
                cd "$1"
                g init -q -b main
                echo one > file
                g add file
                g commit -q -m one
                g worktree add -q -b story/JF-0 .claude/worktrees/story/JF-0 HEAD
                cat .claude/worktrees/story/JF-0/file
                """;
        assertEquals("one", started(codingRun(List.of("/bin/sh", "-c", script, "probe", repo.toString()))));
    }

    @Test
    void anApprovedEditRunGetsTheStrictFenceWithTheAcpSandboxOnAndADevelopersWithItOff() {
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        var on = HarnessSandbox.JclawEditFence.current();
        assertFalse(on.developer());
        assertEquals(List.of(git, claude), on.hidden().stream().filter(List.of(git, claude)::contains).toList());
        assertEquals(List.of(), on.readOnly().stream().filter(p -> p.startsWith(git) || p.startsWith(claude)).toList());

        // The operator's own approved run is trusted, so untrusted confines it no more than off does.
        for (var value : List.of("untrusted", "", "false")) {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, value);
            assertEquals(new HarnessSandbox.JclawEditFence(app, List.of(), SandboxHiddenRoots.secrets(), List.of(),
                    List.of(), true), HarnessSandbox.JclawEditFence.current(), "'" + value + "': only the secret folders hidden");
        }
    }

    /**
     * The operator's ruling of 2026-12-18 (JF-1248): only a source checkout gets a developer's fence, since a bundle
     * install has no repository or source and would gain only writes to the code JClaw loads at its next start.
     */
    @Test
    void aDevelopersFenceNeedsTheAcpSandboxOffAndASourceCheckout() throws IOException {
        var bundle = Files.createDirectories(session.resolve("bundle"));
        Files.createDirectories(bundle.resolve("precompiled"));
        var checkout = repository(session.resolve("checkout"));
        var worktree = worktreeOf(checkout, Files.createDirectories(session.resolve("worktree")));

        for (var value : List.of("", "false", "untrusted", "true")) {
            ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, value);
            var off = !value.equals("true");
            assertFalse(HarnessSandbox.JclawEditFence.developersFenceApplies(bundle), "'" + value + "': a bundle");
            assertEquals(off, HarnessSandbox.JclawEditFence.developersFenceApplies(checkout), "'" + value + "': a checkout");
            assertEquals(off, HarnessSandbox.JclawEditFence.developersFenceApplies(worktree), "'" + value + "': a worktree");
        }
        assertFalse(HarnessSandbox.JclawEditFence.isSourceCheckout(bundle));
        assertTrue(HarnessSandbox.JclawEditFence.isSourceCheckout(checkout));
        assertTrue(HarnessSandbox.JclawEditFence.isSourceCheckout(worktree));
    }

    /**
     * The operator's ruling of 2026-12-24 (JF-1384): a {@code .git} that leads to no repository is no source checkout,
     * since a bundle install never has a {@code .git} at all.
     */
    @Test
    void aDotGitThatLeadsToNoRepositoryIsNoSourceCheckout() throws IOException {
        var empty = Files.createDirectories(session.resolve("empty/.git")).getParent();
        var configOnly = Files.createDirectories(session.resolve("config-only/.git")).getParent();
        Files.writeString(configOnly.resolve(".git/config"), "[core]\n");
        var dangling = Files.createDirectories(session.resolve("dangling"));
        Files.writeString(dangling.resolve(".git"), "gitdir: " + session.resolve("gone/.git/worktrees/x") + "\n");
        var noGitdir = Files.createDirectories(session.resolve("no-gitdir"));
        Files.writeString(noGitdir.resolve(".git"), "ref: refs/heads/main\n");
        var repository = repository(session.resolve("repository"));
        var absolute = worktreeOf(repository, Files.createDirectories(session.resolve("absolute")));
        var relative = Files.createDirectories(session.resolve("relative"));
        Files.createDirectories(repository.resolve(".git/worktrees/relative"));
        Files.writeString(repository.resolve(".git/worktrees/relative/HEAD"), "ref: refs/heads/relative\n");
        Files.writeString(relative.resolve(".git"), "gitdir: ../repository/.git/worktrees/relative\n");

        for (var folder : List.of(empty, configOnly, dangling, noGitdir)) {
            assertFalse(HarnessSandbox.JclawEditFence.isSourceCheckout(folder), folder.getFileName().toString());
        }
        for (var folder : List.of(repository, absolute, relative)) {
            assertTrue(HarnessSandbox.JclawEditFence.isSourceCheckout(folder), folder.getFileName().toString());
        }
    }

    /** {@code folder} as a clone's working tree looks to {@code isSourceCheckout}: a {@code .git} folder holding {@code HEAD}. */
    private static Path repository(Path folder) throws IOException {
        Files.createDirectories(folder.resolve(".git"));
        Files.writeString(folder.resolve(".git/HEAD"), "ref: refs/heads/main\n");
        return folder;
    }

    /** {@code folder} as a worktree of {@code repository}: a {@code .git} file naming its admin folder, which holds {@code HEAD}. */
    private static Path worktreeOf(Path repository, Path folder) throws IOException {
        var admin = Files.createDirectories(repository.resolve(".git/worktrees/" + folder.getFileName()));
        Files.writeString(admin.resolve("HEAD"), "ref: refs/heads/" + folder.getFileName() + "\n");
        Files.writeString(folder.resolve(".git"), "gitdir: " + admin + "\n");
        return folder;
    }

    @Test
    void anApprovedEditRunNeverStartsLooserThanTheFenceTheOperatorApproved() {
        var developer = HarnessSandbox.JclawEditFence.forDeveloper();
        var strict = HarnessSandbox.JclawEditFence.strict();

        assertEquals(developer, HarnessSandbox.JclawEditFence.launching(developer), "approved and launched with it off");
        var strictNowOff = HarnessSandbox.JclawEditFence.launching(strict);
        assertFalse(strictNowOff.developer(), "approved with it on, launched after it was turned off");
        assertEquals(strict.hidden(), strictNowOff.hidden());

        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        for (var approved : List.of(strict, developer)) {
            var launched = HarnessSandbox.JclawEditFence.launching(approved);
            assertFalse(launched.developer(), "approved developer=" + approved.developer() + ", launched with it on");
            assertEquals(strict.hidden(), launched.hidden(), "approved developer=" + approved.developer());
        }
    }

    @Test
    void aDevelopersFenceIsNeverWrappedAsTheStrictOne() {
        var developer = HarnessSandbox.JclawEditFence.forDeveloper();
        var command = List.of("/usr/bin/true");
        var thrown = assertThrows(IllegalArgumentException.class,
                () -> HarnessSandbox.wrapJclawEdit(command, developer, List.of()));
        assertEquals("a developer's fence starts behind wrapCodingRunFence", thrown.getMessage());
    }

    /**
     * A bundle's files are {@code git ls-files} less the {@code .distignore} prefixes, so its folder has no {@code .git},
     * which git never lists, and no {@code .claude}, which the file drops.
     */
    @Test
    void theBundleCarriesNoRepositoryFolder() throws Exception {
        var prefixes = Files.readAllLines(app.resolve(".distignore")).stream().map(String::strip)
                .filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
        assertTrue(prefixes.contains(".claude/"), ".distignore drops .claude/: " + prefixes);
        var tracked = run(List.of("/usr/bin/git", "ls-files"), app.toFile()).lines().toList();
        assertTrue(tracked.stream().anyMatch(f -> f.startsWith(".claude/")),
                "git tracks files in .claude/, or this test measures nothing");
        var bundled = tracked.stream().filter(f -> prefixes.stream().noneMatch(f::startsWith)).toList();
        assertEquals(List.of(), bundled.stream()
                .filter(f -> f.equals(".git") || f.startsWith(".git/") || f.startsWith(".claude/")).toList());
    }

    private HarnessSandbox.FencedStart mcpServer(List<String> argv) {
        return HarnessSandbox.wrapMcpServer(argv, WorkspaceFiles.workspaceRoot().toFile(), List.of(), false,
                SubprocessEnv.filteredHostEnv(), HarnessSandbox.ProgramLock.NONE, List.of());
    }

    private HarnessSandbox.FencedStart mainShell(List<String> argv) {
        return HarnessSandbox.wrapMainFence(argv, WorkspaceFiles.workspaceRoot().toFile(), SubprocessEnv.filteredHostEnv());
    }

    private HarnessSandbox.FencedStart codingRun(List<String> argv) {
        return HarnessSandbox.wrapCodingRunFence(argv, WorkspaceFiles.workspaceRoot().toFile(),
                SubprocessEnv.filteredHostEnv(), HarnessSandbox.ProgramLock.NONE);
    }

    /**
     * {@code settings}, and in {@code .git} its {@code HEAD} where it is a folder, or {@code .git} itself where it is a
     * file, as in a worktree, on macOS alone: a Linux tmpfs needs a folder to cover (JF-1241).
     */
    private List<Path> liveTargets(Path settings) {
        var out = new ArrayList<>(List.of(settings));
        if (Files.isDirectory(git, LinkOption.NOFOLLOW_LINKS)) {
            out.add(git.resolve("HEAD"));
        } else if (Files.isRegularFile(git, LinkOption.NOFOLLOW_LINKS)
                && HarnessSandbox.availability().mechanism().equals("sandbox-exec")) {
            out.add(git);
        }
        return out;
    }

    /** A file in the folder skill updates keep credentials in, one of JClaw's secret folders on every install. */
    private static Path keptSecret() throws IOException {
        var kept = Files.createDirectories(KeptSkillFiles.root());
        return Files.writeString(kept.resolve("jf1241-secret-" + UUID.randomUUID()), "secret");
    }

    private static List<String> probeOf(Path target) {
        var argv = new ArrayList<>(PROBE);
        argv.add(target.toString());
        return argv;
    }

    private static String hiddenRule(Path path) {
        return "(deny file-read* file-write* file-mount (subpath \"" + path + "\"))\n";
    }

    private static boolean tmpfsAt(List<String> argv, Path path) {
        for (int i = 0; i + 1 < argv.size(); i++) {
            if (argv.get(i).equals("--tmpfs") && argv.get(i + 1).equals(path.toString())) return true;
        }
        return false;
    }

    private static boolean roBound(List<String> argv, Path path) {
        for (int i = 0; i + 2 < argv.size(); i++) {
            if (argv.get(i).equals("--ro-bind-try") && argv.get(i + 1).equals(path.toString())) return true;
        }
        return false;
    }

    private static String tmuxFolder(HarnessSandbox.FencedStart start) {
        return start.argv().stream().filter(a -> a.startsWith("TMUX_TMPDIR=")).findFirst().orElse("none");
    }

    private static String started(HarnessSandbox.FencedStart start) throws Exception {
        return started(start, null);
    }

    private static String started(HarnessSandbox.FencedStart start, @Nullable File dir)
            throws Exception {
        var pb = new ProcessBuilder(new ArrayList<>(start.argv())).redirectErrorStream(true);
        if (dir != null) pb.directory(dir);
        pb.environment().clear();
        pb.environment().putAll(start.environment());
        return finish(pb.start());
    }

    private static String run(List<String> argv, @Nullable File dir) throws Exception {
        var pb = new ProcessBuilder(argv).redirectErrorStream(true);
        if (dir != null) pb.directory(dir);
        SubprocessEnv.apply(pb, Map.of());
        return finish(pb.start());
    }

    private static String finish(Process process) throws Exception {
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(process.waitFor(Duration.ofSeconds(60)), "the probe ended");
        return out;
    }

    private static void delete(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
