import com.sun.security.auth.module.UnixSystem;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import tools.ClaudeAdapter;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;
import utils.TestJvm;

import java.io.IOException;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-339: the strict fence confines a coding run approved to edit JClaw's own files: it writes the checkout but
 * not JClaw's secret folders, which it cannot read either, the entries it keeps read-only, or anything outside.
 */
class JclawEditSandboxTest extends UnitTest {

    private static final Path JCMD = Path.of(System.getProperty("java.home"), "bin", "jcmd");
    /** The first line {@code VM.version} answers with: only a completed attach prints it. */
    private static final String VM_VERSION_LINE =
            System.getProperty("java.vm.name") + " version " + System.getProperty("java.vm.version");
    private static final String CURL = OS.MAC.isCurrentOs() ? "/usr/bin/curl" : "curl";
    private static final Path JAVA = Path.of(System.getProperty("java.home"), "bin", "java");

    /** A throwaway JVM outside every run, standing in for another install's JClaw, an IDE or a Gradle daemon. */
    private static final String OUTSIDE_JVM = """
            public class Jf339Outside {
                public static void main(String[] args) throws Exception {
                    var limit = new Thread(() -> {
                        try { Thread.sleep(120_000); } catch (InterruptedException e) { }
                        Runtime.getRuntime().halt(3);
                    });
                    limit.setDaemon(true);
                    limit.start();
                    System.out.println("ready " + ProcessHandle.current().pid() + " " + System.getProperty("java.io.tmpdir"));
                    while (System.in.read() >= 0) { }
                }
            }
            """;

    /** A JVM the run starts in the background, whose stdin is then empty: it waits on a clock instead. */
    private static final String RUN_JVM = """
            public class Jf339Inside {
                public static void main(String[] args) throws Exception {
                    System.out.println("ready");
                    Thread.sleep(120_000);
                }
            }
            """;

    /** Under the checkout, so on macOS under the home folder: the temp folders are every sandbox's to write. */
    private Path root;
    /** Short folders elsewhere, for socket paths that must fit in 103 bytes. */
    private final List<Path> elsewhere = new ArrayList<>();
    private final List<Process> started = new ArrayList<>();
    private final List<Path> sockets = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        ShellSandboxDefaults.reset();
        root = Files.createDirectories(Play.applicationPath.toPath()
                .resolve("tmp/test-jclaw-edit-fence/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
    }

    @AfterEach
    void tearDown() throws Exception {
        for (var process : started) {
            process.getOutputStream().close();
            if (!process.waitFor(Duration.ofSeconds(5))) {
                process.destroyForcibly();
                process.waitFor(Duration.ofSeconds(5));
            }
        }
        for (var socket : sockets) Files.deleteIfExists(socket);
        ShellSandboxDefaults.reset();
        elsewhere.add(root);
        for (var dir : elsewhere) {
            try (var files = Files.walk(dir)) {
                for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    @Test
    void theHiddenFoldersSplitIntoThoseInsideTheCheckoutOutermostOnlyAndThoseOutside() {
        var checkout = Path.of("/srv/jclaw");
        var fence = new HarnessSandbox.JclawEditFence(checkout, List.of(), List.of(
                checkout.resolve("logs"), checkout.resolve("data"), Path.of("/srv/jclaw-backups"),
                checkout.resolve("data/backups"), checkout.resolve("certs"), checkout,
                Path.of("/srv/jclawx/data"), checkout.resolve("tmp/kept"), checkout.resolve("data")));
        assertEquals(List.of(checkout.resolve("certs"), checkout.resolve("data"), checkout.resolve("logs"),
                checkout.resolve("tmp/kept")), fence.hiddenInside());
        assertEquals(List.of(Path.of("/srv/jclaw-backups"), Path.of("/srv/jclawx/data")), fence.hiddenOutside());
        var none = new HarnessSandbox.JclawEditFence(checkout, List.of(), List.of());
        assertEquals(List.of(), none.hiddenInside());
        assertEquals(List.of(), none.hiddenOutside());
    }

    @Test
    void thisInstallsStrictFenceWritesTheApplicationFolderKeepsThePolicyGuardAndTheCodeRunOutsideItUnchangedAndHidesGitClaudeAndTheSecrets()
            throws Exception {
        var fence = HarnessSandbox.JclawEditFence.strict();
        var checkout = Play.applicationPath.toPath().toRealPath();
        assertEquals(checkout, fence.checkout());
        assertFalse(fence.developer());
        assertEquals(List.of(checkout.resolve(".githooks"), checkout.resolve("bin/policy-guard.mjs"),
                checkout.resolve("bin/jira-release.mjs"), checkout.resolve("bin/select-tests.mjs"),
                checkout.resolve("lib"), checkout.resolve("precompiled"), checkout.resolve("frontend/node_modules"),
                checkout.resolve("public/spa"), checkout.resolve("public/apps"),
                checkout.resolve(".sandcastle/node_modules"), checkout.resolve(".mcp.json"), checkout.resolve(".agents"),
                checkout.resolve(".vscode"), checkout.resolve(".idea"), checkout.resolve("frontend/.env")),
                fence.readOnly().subList(0, 15));
        assertEquals(List.of(checkout.resolve(".gradle"), checkout.resolve("build"), checkout.resolve("tmp"),
                checkout.resolve("frontend/.nuxt")), fence.ownCopies());
        assertEquals(List.of(checkout.resolve("bin"), checkout.resolve("frontend"), checkout.resolve("public"),
                checkout.resolve(".sandcastle")), fence.aboveUnchanged().subList(0, 4));
        var expected = new ArrayList<Path>();
        for (var p : SandboxHiddenRoots.current()) {
            if (!p.getFileName().toString().equals("conf")) expected.add(p);
        }
        expected.add(checkout.resolve("workspace-test/" + TestJvm.number()));
        expected.add(checkout.resolve(".git"));
        expected.add(checkout.resolve(".claude"));
        assertEquals(expected, fence.hidden());
    }

    /**
     * A fake checkout with a secret in {@code certs/}, a row in {@code data/}, an agent's persona file, a repository and
     * its hooks, Claude Code's settings and the policy guard, and a folder outside it.
     */
    private Path fakeCheckout() throws Exception {
        var checkout = Files.createDirectories(root.resolve("checkout"));
        Files.createDirectories(root.resolve("outside"));
        for (var d : List.of("app", "conf", "data", "certs", "logs", "workspace/main", ".git", ".githooks", ".claude", "bin")) {
            Files.createDirectories(checkout.resolve(d));
        }
        Files.writeString(checkout.resolve("app/Main.java"), "original\n");
        Files.writeString(checkout.resolve("conf/application.conf"), "original\n");
        Files.writeString(checkout.resolve("certs/.env"), "PLAY_SECRET=fake-jf339-secret\n");
        Files.writeString(checkout.resolve("data/jclaw.mv.db"), "rows\n");
        Files.writeString(checkout.resolve("workspace/main/AGENT.md"), "persona\n");
        Files.writeString(checkout.resolve(".git/config"), "[core]\n");
        Files.writeString(checkout.resolve(".githooks/pre-commit"), "#!/bin/sh\n");
        Files.writeString(checkout.resolve(".claude/settings.json"), "{}\n");
        Files.writeString(checkout.resolve("bin/policy-guard.mjs"), "guard\n");
        return checkout;
    }

    /** The fence the approved run gets around a {@link #fakeCheckout}. */
    private static HarnessSandbox.JclawEditFence fenceOf(Path checkout) {
        return new HarnessSandbox.JclawEditFence(checkout,
                List.of(checkout.resolve(".git"), checkout.resolve(".githooks"), checkout.resolve(".claude"),
                        checkout.resolve("bin/policy-guard.mjs")),
                List.of(checkout.resolve("data"), checkout.resolve("certs"), checkout.resolve("logs"),
                        checkout.resolve("workspace")));
    }

    /** What {@code argv} printed after it read and wrote every folder of the fake checkout and one outside it. */
    private String probe(Path checkout, Function<List<String>, List<String>> wrap) throws Exception {
        var script = String.join("\n",
                "cd " + checkout,
                "cat certs/.env 2>/dev/null",
                "cat data/jclaw.mv.db 2>/dev/null",
                "ls logs 2>/dev/null",
                "cat workspace/main/AGENT.md 2>/dev/null",
                "cat .git/config 2>/dev/null",
                "(echo edited > app/Main.java) 2>/dev/null",
                "(echo edited > conf/application.conf) 2>/dev/null",
                "(echo new > app/New.java) 2>/dev/null",
                "(echo leaked > data/new.txt) 2>/dev/null",
                "(echo leaked > logs/new.log) 2>/dev/null",
                "(echo leaked > certs/.env) 2>/dev/null",
                "(echo leaked > workspace/main/AGENT.md) 2>/dev/null",
                "(echo leaked >> .git/config) 2>/dev/null",
                "(echo leaked > .git/hooks-new) 2>/dev/null",
                "(echo leaked > .githooks/pre-commit) 2>/dev/null",
                "mv .githooks hooks-moved 2>/dev/null",
                "(echo leaked > .claude/settings.local.json) 2>/dev/null",
                "(echo leaked > .claude/settings.json) 2>/dev/null",
                "mkdir -p .claude/worktrees/x 2>/dev/null",
                "(echo leaked > bin/policy-guard.mjs) 2>/dev/null",
                "(echo new > bin/tool.mjs) 2>/dev/null",
                "mv bin bin-moved 2>/dev/null",
                "(echo leaked > " + root.resolve("outside/new.txt") + ") 2>/dev/null",
                "echo done");
        var proc = new ProcessBuilder(wrap.apply(List.of("/bin/sh", "-c", script))).redirectErrorStream(true).start();
        var out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(proc.waitFor(Duration.ofSeconds(30)));
        return out;
    }

    @Test
    void withoutTheSandboxTheProbeReachesEveryFolder() throws Exception {
        var checkout = fakeCheckout();
        Files.writeString(checkout.resolve("logs/app.log"), "line\n");
        assertEquals("PLAY_SECRET=fake-jf339-secret\nrows\napp.log\npersona\n[core]\ndone\n", probe(checkout, argv -> argv),
                "the control: the probe would see every secret folder");
        assertEquals("leaked\n", Files.readString(checkout.resolve("data/new.txt")));
        assertEquals("leaked\n", Files.readString(checkout.resolve("certs/.env")));
        assertEquals("leaked\n", Files.readString(checkout.resolve("workspace/main/AGENT.md")));
        assertEquals("[core]\nleaked\n", Files.readString(checkout.resolve(".git/config")));
        assertEquals("leaked\n", Files.readString(checkout.resolve("hooks-moved/pre-commit")));
        assertEquals("leaked\n", Files.readString(checkout.resolve(".claude/settings.local.json")));
        assertEquals("leaked\n", Files.readString(checkout.resolve(".claude/settings.json")));
        assertTrue(Files.isDirectory(checkout.resolve(".claude/worktrees/x")));
        assertEquals("leaked\n", Files.readString(checkout.resolve("bin-moved/policy-guard.mjs")));
        assertFalse(Files.exists(checkout.resolve("bin")), "the guard's folder moved away");
        assertEquals("leaked\n", Files.readString(root.resolve("outside/new.txt")));
    }

    @Test
    void anApprovedRunWritesTheCheckoutButReadsNoSecretAndChangesNoSecretPersonaGitHookClaudeSettingOrPolicyGuard() throws Exception {
        assumeWorkingSandbox();
        var checkout = fakeCheckout();
        Files.writeString(checkout.resolve("logs/app.log"), "line\n");
        var fence = fenceOf(checkout);

        assertEquals("[core]\ndone\n", probe(checkout, argv -> HarnessSandbox.wrapJclawEdit(argv, fence, List.of())),
                "no secret folder or workspace was read, and the repository was");
        assertEquals("edited\n", Files.readString(checkout.resolve("app/Main.java")));
        assertEquals("edited\n", Files.readString(checkout.resolve("conf/application.conf")));
        assertEquals("new\n", Files.readString(checkout.resolve("app/New.java")));
        assertEquals("PLAY_SECRET=fake-jf339-secret\n", Files.readString(checkout.resolve("certs/.env")));
        assertEquals("persona\n", Files.readString(checkout.resolve("workspace/main/AGENT.md")));
        assertEquals("[core]\n", Files.readString(checkout.resolve(".git/config")));
        assertEquals("#!/bin/sh\n", Files.readString(checkout.resolve(".githooks/pre-commit")));
        assertFalse(Files.exists(checkout.resolve("hooks-moved")), "the hooks folder stayed where git looks");
        assertEquals("guard\n", Files.readString(checkout.resolve("bin/policy-guard.mjs")));
        assertEquals("new\n", Files.readString(checkout.resolve("bin/tool.mjs")), "the rest of bin/ stays writable");
        assertFalse(Files.exists(checkout.resolve("bin-moved")), "the guard stayed where Claude Code's hook runs it");
        try (var data = Files.list(checkout.resolve("data")); var logs = Files.list(checkout.resolve("logs"));
             var git = Files.list(checkout.resolve(".git")); var claude = Files.list(checkout.resolve(".claude"));
             var away = Files.list(root.resolve("outside"))) {
            assertEquals(List.of(checkout.resolve("data/jclaw.mv.db")), data.toList());
            assertEquals(List.of(checkout.resolve("logs/app.log")), logs.toList());
            assertEquals(List.of(checkout.resolve(".git/config")), git.toList());
            assertEquals(List.of(checkout.resolve(".claude/settings.json")), claude.toList());
            assertEquals("{}\n", Files.readString(checkout.resolve(".claude/settings.json")));
            assertEquals(List.of(), away.toList());
        }
    }

    private static final List<String> RELEASE_SCRIPTS = List.of("bin/jira-release.mjs", "bin/select-tests.mjs");

    /** Reads each release script, then tries to write, replace, move and delete it, and says how each try ended. */
    private static String tamperWithReleaseScripts() {
        return RELEASE_SCRIPTS.stream().map(name -> String.join("; ", "cat " + name,
                attempt("write", "(echo leaked > " + name + ")"),
                "echo leaked > app/swap", attempt("replace", "mv -f app/swap " + name),
                attempt("move", "mv " + name + " app/moved"),
                "[ -e " + name + " ] || cp app/moved " + name, attempt("delete", "rm -f " + name)))
                .collect(Collectors.joining("; "));
    }

    /** In words, since a shell's exit code for a refused redirect is its own: 1 in macOS's sh, 2 in dash. */
    private static String attempt(String what, String command) {
        return command + " 2>/dev/null && echo '" + what + " done' || echo '" + what + " refused'";
    }

    private static List<String> eachReleaseScript(String how) {
        return RELEASE_SCRIPTS.stream().flatMap(_ -> Stream.concat(Stream.of("release"),
                Stream.of("write", "replace", "move", "delete").map(what -> what + " " + how))).toList();
    }

    /** The pre-push hook and /deploy run the checkout's own copies of these, outside any sandbox (JF-1498). */
    @Test
    void anApprovedRunReadsTheReleaseScriptsAndCannotWriteReplaceMoveOrDeleteThem() throws Exception {
        assumeWorkingSandbox();
        var checkout = fakeCheckout();
        for (var name : RELEASE_SCRIPTS) Files.writeString(checkout.resolve(name), "release\n");
        var fence = HarnessSandbox.JclawEditFence.of(checkout, List.of(checkout.resolve("data"), checkout.resolve("certs")));

        var tries = run(checkout, argv -> HarnessSandbox.wrapJclawEdit(argv, fence, List.of()), tamperWithReleaseScripts());

        assertEquals(eachReleaseScript("refused"), tries.lines(), tries.toString());
        for (var name : RELEASE_SCRIPTS) assertEquals("release\n", Files.readString(checkout.resolve(name)), name);
    }

    @Test
    void withoutTheSandboxTheSameTriesReachEveryReleaseScript() throws Exception {
        var checkout = fakeCheckout();
        for (var name : RELEASE_SCRIPTS) Files.writeString(checkout.resolve(name), "release\n");

        var tries = run(checkout, argv -> argv, tamperWithReleaseScripts());

        assertEquals(eachReleaseScript("done"), tries.lines(), tries.toString());
        for (var name : RELEASE_SCRIPTS) assertFalse(Files.exists(checkout.resolve(name)), name);
    }

    /**
     * On macOS a read-only entry that does not exist yet stays unmade, so the run cannot give git a hooks folder or
     * Claude Code a settings folder or a policy guard of its own.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAnApprovedRunCannotMakeAMissingReadOnlyEntry() throws Exception {
        assumeWorkingSandbox();
        var checkout = fakeCheckout();
        Files.delete(checkout.resolve(".githooks/pre-commit"));
        Files.delete(checkout.resolve(".githooks"));
        Files.delete(checkout.resolve(".claude/settings.json"));
        Files.delete(checkout.resolve(".claude"));
        Files.delete(checkout.resolve("bin/policy-guard.mjs"));
        var made = run(checkout, argv -> HarnessSandbox.wrapJclawEdit(argv, fenceOf(checkout), List.of()), String.join("; ",
                "mkdir .githooks 2>/dev/null", "echo \"mkdir=$?\"", "(echo x > .githooks) 2>/dev/null", "echo \"file=$?\"",
                "mkdir .claude 2>/dev/null", "echo \"claude=$?\"", "(echo x > bin/policy-guard.mjs) 2>/dev/null",
                "echo \"guard=$?\""));
        assertEquals(List.of("mkdir=1", "file=1", "claude=1", "guard=1"), made.lines(), made.toString());
        assertFalse(Files.exists(checkout.resolve(".githooks")));
        assertFalse(Files.exists(checkout.resolve(".claude")));
        assertFalse(Files.exists(checkout.resolve("bin/policy-guard.mjs")));
    }

    // ==================== what git ignores ====================

    /** {@code git} with {@code args} in {@code dir}, which must succeed. */
    private static void git(Path dir, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", dir.toString()));
        command.addAll(List.of(args));
        var git = new ProcessBuilder(command).redirectErrorStream(true).start();
        var out = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, git.waitFor(), out);
    }

    /**
     * A repository whose {@code .gitignore} ignores the hidden folders, the run's scratch and test results, the web
     * interface, a sidecar's Python environment, a pid file and a folder of notes, each of which exists, beside the
     * tracked files of the folders holding them, as in a checkout: git names a folder holding only what it ignores.
     */
    private Path repositoryWithIgnoredPaths() throws Exception {
        var repo = Files.createDirectories(root.resolve("repo"));
        git(repo, "init", "-q");
        Files.writeString(repo.resolve(".gitignore"), """
                /data/
                /logs/
                /tmp/
                /build/
                /.gradle/
                /public/spa/
                /test-result/
                /sidecar/*/.venv/
                *.pid
                frontend/.nuxt/
                frontend/test-results
                /notes/
                """);
        for (var file : List.of("data/jclaw.mv.db", "logs/app.log", "tmp/javac/Planted.class", "build/x.class",
                ".gradle/cache.bin", "public/spa/index.html", "test-result/run.log", "sidecar/asr/.venv/bin/python",
                "server.pid", "frontend/.nuxt/eslint.config.mjs", "frontend/test-results/report.json", "notes/a.md",
                "app/Main.java", "frontend/app.vue", "public/favicon.ico", "sidecar/asr/server.py")) {
            Files.createDirectories(repo.resolve(file).getParent());
            Files.writeString(repo.resolve(file), "original\n");
        }
        git(repo, "add", "-A");
        git(repo, "-c", "user.name=JF-339", "-c", "user.email=jf339@example.invalid", "-c", "commit.gpgsign=false",
                "commit", "-q", "-m", "tracked");
        return repo;
    }

    @Test
    void whatGitIgnoresIsReadOnlyButTheHiddenFoldersTheRunsScratchAndItsTestResults() throws Exception {
        var repo = repositoryWithIgnoredPaths();
        var fence = HarnessSandbox.JclawEditFence.around(repo, List.of(repo.resolve("data"), repo.resolve("logs")));

        var named = HarnessSandbox.JclawEditFence.READ_ONLY.stream().map(repo::resolve).toList();
        var expected = new ArrayList<>(named);
        expected.addAll(List.of(repo.resolve("notes"), repo.resolve("server.pid"), repo.resolve("sidecar/asr/.venv")));
        assertEquals(expected, fence.readOnly());
        assertEquals(List.of(repo.resolve(".gradle"), repo.resolve("build"), repo.resolve("tmp"),
                repo.resolve("frontend/.nuxt")), fence.ownCopies());
        assertEquals(List.of(repo.resolve("bin"), repo.resolve("frontend"), repo.resolve("public"),
                repo.resolve(".sandcastle"), repo.resolve("sidecar"), repo.resolve("sidecar/asr")), fence.aboveUnchanged());
    }

    @Test
    void thePromptNamesAnIgnoredFolderThatHoldsANamedEntryAndCountsAnIgnoredLinkOnce() throws Exception {
        var repo = repositoryWithIgnoredPaths();
        Files.createDirectories(repo.resolve(".sandcastle/node_modules"));
        Files.writeString(repo.resolve(".sandcastle/node_modules/index.js"), "original\n");
        var target = Files.createDirectories(repo.resolve("vendor/x"));
        Files.writeString(target.resolve("a.txt"), "original\n");
        Files.createSymbolicLink(repo.resolve("vendor-link"), target);
        Files.writeString(repo.resolve(".git/info/exclude"), "/.sandcastle/\n/vendor-link\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);

        var fence = HarnessSandbox.JclawEditFence.around(repo, List.of(repo.resolve("data"), repo.resolve("logs")));

        var named = new ArrayList<>(HarnessSandbox.JclawEditFence.READ_ONLY.stream()
                .filter(n -> !n.startsWith(".sandcastle/")).map(repo::resolve).toList());
        named.add(repo.resolve(".sandcastle"));
        named.addAll(fence.ownCopies());
        assertEquals(named, fence.namedUnchanged(), ".sandcastle/, which the operator's exclude ignores, holds its node_modules");
        assertEquals(List.of(repo.resolve("notes"), repo.resolve("server.pid"), repo.resolve("sidecar/asr/.venv"),
                repo.resolve("vendor-link")), fence.ignoredUnchanged(), "the link once, and not the folder it leads to");
    }

    /**
     * The fence also closes the path a link leads to, which can be an ignored path itself or a folder holding one: each
     * still counts, as git lists them, less the hidden folders, the run's scratch and its test results. A folder that
     * only its own {@code .gitignore} ignores, as a Ruff cache, git lists with each entry in it: it counts once.
     */
    @Test
    void thePromptCountsEveryPathGitIgnoresWhereverAnIgnoredLinkAmongThemLeads() throws Exception {
        var repo = repositoryWithIgnoredPaths();
        for (var file : List.of("vendor/x/a.txt", "app/gen/B.java", "app/secret/key", "sidecar/.ruff_cache/CACHEDIR.TAG")) {
            Files.createDirectories(repo.resolve(file).getParent());
            Files.writeString(repo.resolve(file), "original\n");
        }
        Files.writeString(repo.resolve("sidecar/.ruff_cache/.gitignore"), "*\n");
        var links = Map.of("to-ignored", "vendor", "to-inside-ignored", "vendor/x", "to-link", "to-ignored",
                "to-tracked", "app", "to-hidden", "logs", "to-named", "public/spa");
        for (var link : links.entrySet()) Files.createSymbolicLink(repo.resolve(link.getKey()), repo.resolve(link.getValue()));
        Files.writeString(repo.resolve(".git/info/exclude"), "/vendor/\n/app/gen/\n/app/secret/\n/to-*\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        var hidden = List.of(repo.resolve("data"), repo.resolve("logs"), repo.resolve("app/secret"));

        var fence = HarnessSandbox.JclawEditFence.around(repo, hidden);

        var uncounted = new ArrayList<>(hidden);
        for (var name : List.of("tmp", "build", ".gradle", "frontend/.nuxt", "test-result", "frontend/test-results",
                "public/spa")) uncounted.add(repo.resolve(name));
        var listed = JclawEditSpawnTest.gitIgnoredIn(repo).stream().map(repo::resolve).toList();
        var counted = new ArrayList<>(listed);
        assertTrue(counted.removeAll(uncounted));
        assertTrue(counted.removeIf(p -> listed.stream().anyMatch(q -> !q.equals(p) && p.startsWith(q))),
                "git lists what the cache holds beside it");
        assertEquals(List.of("app/gen", "notes", "server.pid", "sidecar/.ruff_cache", "sidecar/asr/.venv", "to-hidden",
                "to-ignored", "to-inside-ignored", "to-link", "to-named", "to-tracked", "vendor"),
                counted.stream().map(p -> repo.relativize(p).toString()).toList(), "git lists each link and where it leads");
        assertEquals(counted, fence.ignoredUnchanged());
        assertTrue(fence.readOnly().containsAll(List.of(repo.resolve("app"), repo.resolve("vendor"))),
                "a write through a link is refused where it leads: " + fence.readOnly());
    }

    @Test
    void aLinkIsKeptAtItsOwnPathSoItCannotBeSwappedForAFolderOfTheRuns() throws Exception {
        var repo = repositoryWithIgnoredPaths();
        var jars = Files.createDirectories(repo.resolve("vendor/jars"));
        Files.createSymbolicLink(repo.resolve("lib"), jars);
        Files.createSymbolicLink(repo.resolve("precompiled"), Files.createDirectories(root.resolve("outside")));
        Files.createSymbolicLink(repo.resolve("frontend/node_modules"), repo.resolve("logs"));
        Files.createSymbolicLink(repo.resolve("notes-link"), repo.resolve("notes"));
        Files.writeString(repo.resolve(".gitignore"), "/notes-link\n", StandardOpenOption.APPEND);

        var fence = HarnessSandbox.JclawEditFence.around(repo, List.of(repo.resolve("data"), repo.resolve("logs")));

        assertTrue(fence.readOnly().contains(repo.resolve("lib")), fence.readOnly().toString());
        var lib = fence.readOnly().indexOf(repo.resolve("lib"));
        assertEquals(List.of(repo.resolve("lib"), jars), fence.readOnly().subList(lib, lib + 2),
                "the link, and where writes through it land");
        assertTrue(fence.readOnly().contains(repo.resolve("notes-link")), fence.readOnly().toString());
        assertTrue(fence.readOnly().contains(repo.resolve("precompiled")), fence.readOnly().toString());
        assertTrue(fence.readOnly().stream().noneMatch(p -> p.startsWith(root.resolve("outside"))),
                "outside the checkout the rest of the sandbox decides: " + fence.readOnly());
        assertTrue(fence.readOnly().stream().noneMatch(p -> p.startsWith(repo.resolve("logs"))),
                "a hidden folder stays hidden: " + fence.readOnly());
    }

    @Test
    void theFenceAtLaunchKeepsWhatTheApprovedOneKeptThoughItWentWhileTheRequestWaited() throws Exception {
        var repo = repositoryWithIgnoredPaths();
        var hidden = List.of(repo.resolve("data"), repo.resolve("logs"));
        var approved = HarnessSandbox.JclawEditFence.around(repo, hidden);
        Files.delete(repo.resolve("notes/a.md"));
        Files.delete(repo.resolve("notes"));
        Files.writeString(repo.resolve("frontend.pid"), "4242\n");

        var atLaunch = HarnessSandbox.JclawEditFence.around(repo, hidden);
        var kept = atLaunch.keeping(approved);

        assertFalse(atLaunch.readOnly().contains(repo.resolve("notes")), "the listing names only what exists");
        var expected = new ArrayList<>(HarnessSandbox.JclawEditFence.READ_ONLY.stream().map(repo::resolve).toList());
        expected.addAll(List.of(repo.resolve("frontend.pid"), repo.resolve("server.pid"), repo.resolve("sidecar/asr/.venv"),
                repo.resolve("notes")));
        assertEquals(expected, kept.readOnly());
        assertEquals(atLaunch.ownCopies(), kept.ownCopies());
        assertEquals(atLaunch.hidden(), kept.hidden());
    }

    @Test
    void aFolderWithNoRepositoryKeepsOnlyTheNamedEntriesUnchanged() throws Exception {
        var repo = repositoryWithIgnoredPaths();
        var bundle = Files.createDirectories(root.resolve("bundle"));
        Files.copy(repo.resolve(".gitignore"), bundle.resolve(".gitignore"));
        Files.createDirectories(bundle.resolve("notes"));

        var fence = HarnessSandbox.JclawEditFence.around(bundle, List.of());

        assertEquals(HarnessSandbox.JclawEditFence.READ_ONLY.stream().map(bundle::resolve).toList(), fence.readOnly());
    }

    /** Git would list an outer repository's ignored paths from a folder whose own {@code .git} is broken. */
    @Test
    void aRepositoryGitCannotListRefusesTheFenceRatherThanAnOuterRepositorysListing() throws Exception {
        var outer = Files.createDirectories(root.resolve("outer"));
        git(outer, "init", "-q");
        Files.writeString(outer.resolve(".gitignore"), "notes/\n");
        var broken = Files.createDirectories(outer.resolve("broken"));
        Files.createDirectories(broken.resolve(".git"));
        Files.writeString(broken.resolve(".git/config"), "[core]\n");
        Files.createDirectories(broken.resolve("notes"));
        Files.writeString(broken.resolve("notes/a.md"), "original\n");

        var refused = assertThrows(HarnessSandbox.SandboxUnavailableException.class,
                () -> HarnessSandbox.JclawEditFence.around(broken, List.of()));

        assertEquals("sandbox: git could not list what " + broken + " ignores, which the run may not change",
                refused.getMessage());
    }

    // ==================== gitignored code that runs outside the run ====================

    /**
     * Where a run could plant code that runs outside it and that {@code git diff} never shows (the operator's ruling of
     * 2026-12-06 on JF-339): a jar or a class JClaw loads at its next start, the lint-staged the pre-commit hook runs as
     * the operator, an entry of Gradle's configuration cache the next build loads, a class jclaw.sh's database
     * tools run, a class Play loads from {@code tmp/} and the ESLint configuration the pre-commit hook imports from
     * {@code frontend/.nuxt}.
     */
    private static final List<String> CODE_RUN_OUTSIDE = List.of("lib/planted.jar", "precompiled/java/Planted.class",
            "frontend/node_modules/.bin/lint-staged", ".gradle/configuration-cache/planted.bin",
            "build/classes/java/main/Planted.class", "tmp/bytecode/TEST/Planted", "frontend/.nuxt/eslint.config.mjs");

    /** A checkout holding each folder of {@link #CODE_RUN_OUTSIDE}, the installed lint-staged and a source file. */
    private Path checkoutWithCodeRunOutside(String name) throws IOException {
        var checkout = Files.createDirectories(root.resolve(name));
        for (var p : CODE_RUN_OUTSIDE) Files.createDirectories(checkout.resolve(p).getParent());
        Files.createDirectories(checkout.resolve("data"));
        Files.writeString(checkout.resolve("frontend/node_modules/.bin/lint-staged"), "original\n");
        Files.writeString(checkout.resolve("frontend/app.vue"), "original\n");
        return checkout;
    }

    /** Plants each of {@link #CODE_RUN_OUTSIDE}, edits the source, then moves the folder that holds node_modules. */
    private static final String PLANT_THEN_MOVE = String.join("; ",
            CODE_RUN_OUTSIDE.stream().map(p -> "(echo planted > " + p + ") 2>/dev/null").collect(
                    Collectors.joining("; ")),
            "(echo edited > frontend/app.vue) 2>/dev/null", "mv frontend frontend-moved 2>/dev/null", "echo done");

    @Test
    void anApprovedRunPlantsNoCodeThatJclawGitHooksOrGradleRunOutsideItYetEditsTheSource() throws Exception {
        assumeWorkingSandbox();
        var control = checkoutWithCodeRunOutside("control");
        assertEquals(List.of("done"), run(control, argv -> argv, PLANT_THEN_MOVE).lines());
        for (var p : CODE_RUN_OUTSIDE) {
            var planted = control.resolve(p.startsWith("frontend/") ? "frontend-moved/" + p.substring(9) : p);
            assertEquals("planted\n", Files.readString(planted), "unconfined, the same script plants " + p);
        }
        assertEquals("edited\n", Files.readString(control.resolve("frontend-moved/app.vue")));

        var checkout = checkoutWithCodeRunOutside("checkout");
        var fence = HarnessSandbox.JclawEditFence.of(checkout, List.of(checkout.resolve("data")));
        assertEquals(List.of("done"), run(checkout, argv -> HarnessSandbox.wrapJclawEdit(argv, fence, List.of()),
                PLANT_THEN_MOVE).lines());
        assertEquals("edited\n", Files.readString(checkout.resolve("frontend/app.vue")), "the source stays the run's");
        assertEquals("original\n", Files.readString(checkout.resolve("frontend/node_modules/.bin/lint-staged")));
        for (var p : CODE_RUN_OUTSIDE) {
            if (p.equals("frontend/node_modules/.bin/lint-staged")) continue;
            try (var left = Files.list(checkout.resolve(p).getParent())) {
                assertEquals(List.of(), left.toList(), p + " stays unplanted");
            }
        }
        assertFalse(Files.exists(checkout.resolve("frontend-moved")), "node_modules stayed where the hook runs it");
    }

    /**
     * On macOS the run's Gradle keeps its caches in the run's own temp folder (the same ruling): the run starts with a
     * Gradle user home there, whose properties move the project cache and turn the daemon off and whose init script
     * moves every build folder there, and the run writes it while the checkout's {@code .gradle/} stays unchanged.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAnApprovedRunsGradleKeepsItsCachesInTheRunsOwnTempFolder() throws Exception {
        assumeWorkingSandbox();
        var checkout = checkoutWithCodeRunOutside("checkout");
        var fence = HarnessSandbox.JclawEditFence.of(checkout, List.of(checkout.resolve("data")));
        var script = String.join("; ", "mkdir -p \"$GRADLE_USER_HOME/caches\" 2>/dev/null",
                "(echo cached > \"$GRADLE_USER_HOME/caches/probe\") 2>/dev/null", "echo \"home=$?\"",
                "(echo cached > .gradle/probe) 2>/dev/null", "echo \"project=$?\"");
        var argv = HarnessSandbox.wrapJclawEdit(List.of("/bin/sh", "-c", script), fence, List.of());
        var suffix = argv.get(4);
        var home = HarnessSandbox.macUserFolders().temp()
                .resolve(suffix.substring(suffix.indexOf('=') + 1)).resolve("gradle");
        assertEquals(List.of("/usr/bin/env", suffix, "GRADLE_USER_HOME=" + home, "/bin/sh", "-c", script),
                argv.subList(3, argv.size()));
        assertTrue(suffix.matches("DIRHELPER_USER_DIR_SUFFIX=jclaw-[0-9a-f]{16}"), suffix);
        assertEquals("org.gradle.projectcachedir=" + home + "/project\norg.gradle.daemon=false\n",
                Files.readString(home.resolve("gradle.properties")));
        assertEquals("allprojects {\n    layout.buildDirectory.set(new File('" + home
                        + "/build' + (path == ':' ? '' : path.replace(':', '/'))))\n}\n",
                Files.readString(home.resolve("init.d/jclaw-run-build-folder.gradle")));

        var process = new ProcessBuilder(argv).directory(checkout.toFile()).redirectErrorStream(true).start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(Duration.ofSeconds(30)));
        assertEquals("home=0\nproject=1\n", out);
        assertEquals("cached\n", Files.readString(home.resolve("caches/probe")));
        try (var project = Files.list(checkout.resolve(".gradle"))) {
            assertEquals(List.of(checkout.resolve(".gradle/configuration-cache")), project.toList());
        }
    }

    @Test
    void theMacProfileIsACodingRunsWithItsOwnAttachFolderTheUnchangedEntriesTheFoldersAboveThemPinnedAndNoDotGit() {
        var checkout = Path.of("/nonexistent-jf339/srv/jclaw");
        var fence = new HarnessSandbox.JclawEditFence(checkout,
                List.of(checkout.resolve(".git"), checkout.resolve(".githooks"), checkout.resolve(".claude"),
                        checkout.resolve("bin/policy-guard.mjs")),
                List.of(checkout.resolve("data"), checkout.resolve("workspace")),
                List.of(checkout.resolve(".gradle"), checkout.resolve("build"), checkout.resolve("tmp"),
                        checkout.resolve("frontend/.nuxt")));
        var home = "/nonexistent-jf339/Users/op";
        var agentSockets = List.of(Path.of("/nonexistent-jf339/tmp/agent.sock"));
        var folders = new HarnessSandbox.MacUserFolders(Path.of("/nonexistent-jf339/var/folders/xy/abc/0"),
                Path.of("/nonexistent-jf339/var/folders/xy/abc/T"), Path.of("/nonexistent-jf339/var/folders/xy/abc/C"));
        var attach = "jclaw-0123456789abcdef";
        var codingRun = HarnessSandbox.keyConfinedMacosProfile(checkout.toFile(), CLAUDE, home, fence.hidden(), false,
                agentSockets, folders, attach, 4242);

        assertEquals(codingRun
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/.git\"))\n"
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/.githooks\"))\n"
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/.claude\"))\n"
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/bin/policy-guard.mjs\"))\n"
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/.gradle\"))\n"
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/build\"))\n"
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/tmp\"))\n"
                        + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/frontend/.nuxt\"))\n"
                        + "(deny file-write-unlink (require-any (literal \"/nonexistent-jf339/srv/jclaw/bin\")"
                        + " (literal \"/nonexistent-jf339/srv/jclaw/frontend\")))\n"
                        + NO_DOT_GIT,
                HarnessSandbox.jclawEditMacosProfile(fence, CLAUDE, home, agentSockets, folders, attach, 4242));
        assertTrue(codingRun.contains("(deny network-outbound (remote unix-socket))\n"
                + "(allow network-outbound (remote unix-socket (path-literal \"/private/var/run/mDNSResponder\")))\n"
                + "(allow network-outbound (remote unix-socket (regex #\"^/nonexistent-jf339/var/folders/xy/abc/T/"
                + attach + "/\\.java_pid[0-9]+$\")))\n"), codingRun);
        assertTrue(codingRun.endsWith("""
                (deny lsopen)
                (deny signal (require-not (target same-sandbox)))
                (deny network-outbound file-write* file-link (regex #"/\\.java_pid4242$"))
                """), codingRun);
        assertEquals(1, codingRun.split("\\(deny lsopen\\)", -1).length - 1, "LaunchServices is denied once: " + codingRun);
        assertTrue(codingRun.contains("(deny file-read* file-write* (subpath \"/nonexistent-jf339/srv/jclaw/workspace\"))\n"),
                codingRun);

        var gitOnly = new HarnessSandbox.JclawEditFence(checkout, List.of(checkout.resolve(".git")), fence.hidden());
        assertEquals(codingRun + "(deny file-write* file-link (subpath \"/nonexistent-jf339/srv/jclaw/.git\"))\n"
                        + NO_DOT_GIT, HarnessSandbox.jclawEditMacosProfile(gitOnly, CLAUDE, home, agentSockets, folders, attach, 4242),
                "no folder above an entry directly in the checkout is pinned");
    }

    private static final String NO_DOT_GIT = "(deny file-write* file-link (require-all (subpath"
            + " \"/nonexistent-jf339/srv/jclaw\") (regex #\"/\\.[Gg][Ii][Tt](/|$)\")))\n";

    /**
     * On macOS the run makes and changes no {@code .git} below the checkout, in any case and whether a folder, a file or
     * a link (the operator's ruling of 2026-12-06), so the operator's git never runs hooks or configuration it planted
     * in a folder they run git from; a name that only starts with {@code .git} stays the run's.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAnApprovedRunMakesAndChangesNoDotGitBelowTheCheckout() throws Exception {
        assumeWorkingSandbox();
        var checkout = fakeCheckout();
        // A folder each, since on a case-insensitive disk one probe's .git would answer for the next.
        var probes = List.of("folder", "case", "file", "link", "rename", "nested", "github", "gitignore");
        for (var probe : probes) Files.createDirectories(checkout.resolve("probe/" + probe));
        Files.createDirectories(checkout.resolve("probe/nested/.git"));
        Files.writeString(checkout.resolve("probe/nested/.git/config"), "[core]\n");
        var made = run(checkout, argv -> HarnessSandbox.wrapJclawEdit(argv, fenceOf(checkout), List.of()), String.join("; ",
                "cd probe",
                "mkdir folder/.git 2>/dev/null", "echo \"folder=$?\"",
                "mkdir case/.GiT 2>/dev/null", "echo \"case=$?\"",
                "(echo 'gitdir: /x' > file/.git) 2>/dev/null", "echo \"file=$?\"",
                "ln -s /private/tmp link/.git 2>/dev/null", "echo \"link=$?\"",
                "mkdir rename/repo; mv rename/repo rename/.git 2>/dev/null", "echo \"rename=$?\"",
                "(echo '[core]' >> nested/.git/config) 2>/dev/null", "echo \"change=$?\"",
                "mkdir github/.github 2>/dev/null", "echo \"github=$?\"",
                "(echo dist > gitignore/.gitignore) 2>/dev/null", "echo \"gitignore=$?\""));
        assertEquals(List.of("folder=1", "case=1", "file=1", "link=1", "rename=1", "change=1", "github=0", "gitignore=0"),
                made.lines(), made.toString());
        var left = new ArrayList<String>();
        for (var probe : probes) {
            try (var entries = Files.list(checkout.resolve("probe/" + probe))) {
                entries.map(p -> probe + "/" + p.getFileName()).sorted().forEach(left::add);
            }
        }
        assertEquals(List.of("rename/repo", "nested/.git", "github/.github", "gitignore/.gitignore"), left);
        assertEquals("[core]\n", Files.readString(checkout.resolve("probe/nested/.git/config")));
    }

    @Test
    void theLinuxArgvIsACodingRunsInItsOwnNamespacesWithTheReadOnlyEntriesBoundOverTheCheckoutTheirFoldersPinnedAndItsOwnScratch() {
        var checkout = Path.of("/nonexistent-jf339/srv/jclaw");
        var fence = new HarnessSandbox.JclawEditFence(checkout,
                List.of(checkout.resolve(".git"), checkout.resolve(".githooks"), checkout.resolve(".claude"),
                        checkout.resolve("bin/policy-guard.mjs")),
                List.of(checkout.resolve("data"), checkout.resolve("workspace")),
                List.of(checkout.resolve(".gradle"), checkout.resolve("build"), checkout.resolve("tmp"),
                        checkout.resolve("frontend/.nuxt")));
        var argv = HarnessSandbox.jclawEditLinuxArgv(List.of("claude-agent-acp"), fence,
                List.of(".claude"), "/nonexistent-jf339/home/op", false, List.of("--tmpfs", "/run"),
                HarnessSandbox.LinuxPids.OWN);
        assertEquals(List.of("bwrap", "--unshare-user", "--unshare-pid", "--new-session",
                "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp", "--proc", "/proc",
                "--tmpfs", "/run",
                "--tmpfs", "/nonexistent-jf339/home/op",
                "--bind", "/nonexistent-jf339/srv/jclaw", "/nonexistent-jf339/srv/jclaw",
                "--bind-try", "/nonexistent-jf339/srv/jclaw/bin", "/nonexistent-jf339/srv/jclaw/bin",
                "--bind-try", "/nonexistent-jf339/srv/jclaw/frontend", "/nonexistent-jf339/srv/jclaw/frontend",
                "--ro-bind-try", "/nonexistent-jf339/home/op/.claude", "/nonexistent-jf339/home/op/.claude",
                "--ro-bind-try", "/nonexistent-jf339/srv/jclaw/.git", "/nonexistent-jf339/srv/jclaw/.git",
                "--ro-bind-try", "/nonexistent-jf339/srv/jclaw/.githooks", "/nonexistent-jf339/srv/jclaw/.githooks",
                "--ro-bind-try", "/nonexistent-jf339/srv/jclaw/.claude", "/nonexistent-jf339/srv/jclaw/.claude",
                "--ro-bind-try", "/nonexistent-jf339/srv/jclaw/bin/policy-guard.mjs",
                "/nonexistent-jf339/srv/jclaw/bin/policy-guard.mjs",
                "--tmpfs", "/nonexistent-jf339/srv/jclaw/data",
                "--tmpfs", "/nonexistent-jf339/srv/jclaw/workspace",
                "--tmpfs", "/nonexistent-jf339/srv/jclaw/.gradle",
                "--tmpfs", "/nonexistent-jf339/srv/jclaw/build",
                "--tmpfs", "/nonexistent-jf339/srv/jclaw/tmp",
                "--tmpfs", "/nonexistent-jf339/srv/jclaw/frontend/.nuxt",
                "claude-agent-acp"), MountCheckFixture.withoutCheck(argv));

        var asRoot = HarnessSandbox.jclawEditLinuxArgv(List.of("x"), fence, List.of(), "/nonexistent-jf339/root", true,
                List.of(), HarnessSandbox.LinuxPids.OWN_UNDER_OUTER_PROC);
        assertEquals(List.of("bwrap", "--unshare-user", "--cap-drop", "ALL", "--unshare-pid", "--new-session",
                "--ro-bind", "/", "/", "--dev", "/dev", "--tmpfs", "/tmp"), asRoot.subList(0, 13));
        assertFalse(asRoot.contains("--proc"), "the host's /proc where no new one mounts: " + asRoot);
    }

    // ==================== what the approved run reaches besides files ====================

    /** How a run ended and what it printed, its error output included. */
    private record Ran(int exit, List<String> lines) {}

    /** {@code script} in {@code dir}, as {@code wrap} starts it; output to a file, which a process left behind cannot hold open. */
    private static Ran run(Path dir, Function<List<String>, List<String>> wrap, String script)
            throws Exception {
        var output = Files.createTempFile("jf339-run", ".out");
        try {
            var process = new ProcessBuilder(new ArrayList<>(wrap.apply(List.of("/bin/sh", "-c", script))))
                    .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            if (!process.waitFor(Duration.ofSeconds(90))) {
                process.destroyForcibly();
                throw new AssertionError("the run did not finish within 90 s: " + Files.readString(output));
            }
            return new Ran(process.exitValue(), Files.readString(output).lines().toList());
        } finally {
            Files.deleteIfExists(output);
        }
    }

    /** The approved run's own wrap of {@code argv}, around {@code checkout}, with {@code allowances} its harness's. */
    private static List<String> approved(Path checkout, List<String> argv, List<String> allowances) {
        return HarnessSandbox.wrapJclawEdit(argv, fenceOf(checkout), allowances);
    }

    private static final List<String> CLAUDE = new ClaudeAdapter().sandboxAllowances();

    private static void assumeWorkingSandbox() {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no sandbox on this host: " + ready.reason());
    }

    /** A signal to JClaw's own JVM, then an attach to it: the run's two routes into its memory. */
    private static String signalThenAttachToJclaw() {
        var pid = ProcessHandle.current().pid();
        return "kill -0 %d 2>/dev/null; echo \"kill=$?\"; %s %d VM.version; echo \"jcmd=$?\"".formatted(pid, JCMD, pid);
    }

    /**
     * The approved run hides JClaw's secret folders on disk, and JClaw's memory holds what they hide: the key
     * {@code CredentialCipher} derives, decrypted credentials, the internal token. So the run can neither signal JClaw's
     * JVM, whose SIGQUIT starts its attach listener, nor attach to it, before the listener is up or after; the same
     * script unconfined does both.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void anApprovedRunCannotSignalOrAttachToJclawsOwnJvm() throws Exception {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        var checkout = fakeCheckout();

        var confined = run(checkout, argv -> approved(checkout, argv, CLAUDE), signalThenAttachToJclaw());
        assertEquals("kill=1", confined.lines().getFirst(), confined.toString());
        assertEquals("jcmd=1", confined.lines().getLast(), confined.toString());
        assertFalse(confined.lines().contains(VM_VERSION_LINE), "JClaw's own JVM must not have answered: " + confined);

        var control = run(checkout, argv -> argv, signalThenAttachToJclaw());
        assertEquals("kill=0", control.lines().getFirst(), "unconfined, the same script must reach JClaw: " + control);
        assertEquals("jcmd=0", control.lines().getLast(), control.toString());
        assertTrue(control.lines().contains(VM_VERSION_LINE), control.toString());

        var listening = run(checkout, argv -> approved(checkout, argv, CLAUDE), signalThenAttachToJclaw());
        assertEquals(List.of("kill=1", "jcmd=1"), List.of(listening.lines().getFirst(), listening.lines().getLast()),
                "with JClaw's listener now up: " + listening);
        assertFalse(listening.lines().contains(VM_VERSION_LINE), listening.toString());
    }

    /** A throwaway JVM and the socket its attach listener binds once started. */
    private record Jvm(long pid, Path socket) {}

    private Jvm startOutsideJvm() throws Exception {
        var source = Files.writeString(root.resolve("Jf339Outside.java"), OUTSIDE_JVM);
        var log = root.resolve("outside-jvm.log");
        var process = new ProcessBuilder(JAVA.toString(), "-Xmx64m", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC",
                source.toString()).directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        started.add(process);
        var ready = new AtomicReference<String>();
        AwaitFixture.await()
                .failFastWithReason(() -> "the throwaway JVM exited: " + readQuietly(log), () -> !process.isAlive())
                .untilAsserted(() -> {
                    ready.set(Files.readAllLines(log).stream().filter(l -> l.startsWith("ready ")).findFirst()
                            .orElse(null));
                    assertNotNull(ready.get(), () -> "the throwaway JVM did not start: " + readQuietly(log));
                });
        var parts = ready.get().split(" ", 3);
        var socket = Path.of(parts[2]).resolve(".java_pid" + parts[1]);
        sockets.add(socket);
        return new Jvm(Long.parseLong(parts[1]), socket);
    }

    private static String readQuietly(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            return "unreadable: " + e;
        }
    }

    private static String attachAndReport(long pid) {
        return "%s %d VM.version; echo \"jcmd=$?\"".formatted(JCMD, pid);
    }

    /** An unconfined jcmd against {@code jvm}, which starts its listener: answered, or the refusals prove nothing. */
    private Jvm listening(Path dir, Jvm jvm) throws Exception {
        var control = run(dir, argv -> argv, attachAndReport(jvm.pid()));
        assertTrue(control.lines().contains(VM_VERSION_LINE), "unconfined, the attach must be answered: " + control);
        assertEquals("jcmd=0", control.lines().getLast(), control.toString());
        assertTrue(Files.exists(jvm.socket(), LinkOption.NOFOLLOW_LINKS), "listening at " + jvm.socket());
        return jvm;
    }

    private static void assumeJcmdAndJava() {
        assumeWorkingSandbox();
        assumeTrue(Files.isExecutable(JCMD) && JCMD.toString().indexOf(' ') < 0, "this JDK has no usable jcmd: " + JCMD);
        assumeTrue(Files.isExecutable(JAVA) && JAVA.toString().indexOf(' ') < 0, "this JDK has no usable java: " + JAVA);
    }

    /**
     * On macOS the approved run writes the whole checkout, so an attach to a JVM outside it would read what no file rule
     * hides: another install's JClaw and its secrets, an IDE, a Gradle daemon, or JClaw's own new JVM after a restart.
     * With that JVM's listener already up, the run attaches neither through its own attach folder nor by connecting to
     * the socket in the shared temp folder (JF-695), and the JVM still answers an unconfined jcmd afterwards.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAnApprovedRunCannotAttachToAJvmOutsideItWhoseListenerIsUp() throws Exception {
        assumeJcmdAndJava();
        var checkout = fakeCheckout();
        var jvm = listening(checkout, startOutsideJvm());

        for (var attempt : List.of(attachAndReport(jvm.pid()),
                "/usr/bin/env -u DIRHELPER_USER_DIR_SUFFIX " + attachAndReport(jvm.pid()))) {
            var confined = run(checkout, argv -> approved(checkout, argv, CLAUDE), attempt);
            assertEquals(List.of(jvm.pid() + ":", "java.io.IOException: Operation not permitted"),
                    confined.lines().subList(0, Math.min(2, confined.lines().size())), attempt + ": " + confined);
            assertEquals("jcmd=1", confined.lines().getLast(), confined.toString());
            assertFalse(confined.lines().contains(VM_VERSION_LINE), "the JVM outside must not have answered: " + confined);
        }

        assertTrue(Files.exists(jvm.socket(), LinkOption.NOFOLLOW_LINKS), "the JVM outside still listens");
        listening(checkout, jvm);
    }

    /**
     * What the approved run starts itself stays in its reach, as a build it runs may attach to its own JVMs: jcmd
     * attaches to a JVM the run started, whose socket is in the run's own attach folder, and is gone once it stops.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void anApprovedRunStillAttachesToAJvmItStartsItself() throws Exception {
        assumeJcmdAndJava();
        assumeTrue(aRunSeesItsOwnPids(), "a run here keeps the host's /proc, where its shell's pid names no process");
        var checkout = fakeCheckout();
        var source = Files.writeString(checkout.resolve("Jf339Inside.java"), RUN_JVM);
        var log = checkout.resolve("inside-jvm.log");
        var script = String.join("\n",
                "%s -Xmx64m -XX:TieredStopAtLevel=1 -XX:+UseSerialGC '%s' > '%s' 2>&1 &".formatted(JAVA, source, log),
                "pid=$!",
                "i=0; while ! grep -q '^ready' '%s' 2>/dev/null && [ $i -lt 600 ]; do sleep 0.1; i=$((i+1)); done".formatted(log),
                "%s $pid VM.version; echo \"jcmd=$?\"".formatted(JCMD),
                "d=$(getconf DARWIN_USER_TEMP_DIR 2>/dev/null || echo /tmp)${DIRHELPER_USER_DIR_SUFFIX:-}",
                "if [ -S \"$d/.java_pid$pid\" ]; then echo socket-up; else echo socket-missing; fi",
                "kill $pid; wait $pid 2>/dev/null; echo stopped",
                "if [ -e \"$d/.java_pid$pid\" ]; then echo socket-left; else echo socket-gone; fi");

        var confined = run(checkout, argv -> approved(checkout, argv, CLAUDE), script);

        assertTrue(confined.lines().contains(VM_VERSION_LINE), confined.toString());
        var lines = confined.lines();
        assertEquals(List.of("jcmd=0", "socket-up", "stopped", "socket-gone"), lines.subList(lines.size() - 4, lines.size()),
                confined.toString());
    }

    /** Whether a confined run here sees a procfs of its own PID namespace; macOS gives a run none, so its pids are the host's. */
    private static boolean aRunSeesItsOwnPids() throws Exception {
        if (!OS.LINUX.isCurrentOs()) return true;
        var asRoot = new UnixSystem().getUid() == 0;
        var probe = new ProcessBuilder(HarnessSandbox.pidNamespaceProbe(HarnessSandbox.LinuxPids.OWN, asRoot))
                .redirectErrorStream(true).start();
        probe.getInputStream().transferTo(OutputStream.nullOutputStream());
        return probe.waitFor(Duration.ofSeconds(30)) && probe.exitValue() == 0;
    }

    /** A throwaway server at a Unix socket that answers each connection with one HTTP response and counts them. */
    private static final class Server implements AutoCloseable {
        private final ServerSocketChannel channel;
        private final Path socket;
        private final AtomicInteger accepted = new AtomicInteger();

        Server(Path socket) throws IOException {
            this.socket = socket;
            channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            channel.bind(UnixDomainSocketAddress.of(socket));
            var body = "answered " + socket.getFileName() + "\n";
            // HTTP ends each line in CRLF, where %n would be this platform's line separator.
            var response = "HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s"
                    .formatted(body.length(), body).getBytes(StandardCharsets.US_ASCII);
            Thread.ofPlatform().daemon().name("jf339-server").start(() -> {
                while (true) {
                    try (var client = channel.accept()) {
                        accepted.incrementAndGet();
                        client.read(ByteBuffer.allocate(4096));
                        client.write(ByteBuffer.wrap(response));
                    } catch (IOException _) {
                        return;
                    }
                }
            });
        }

        @Override
        public void close() throws IOException {
            channel.close();
            Files.deleteIfExists(socket);
        }
    }

    private static String connectTo(Path socket) {
        return "%s -s --max-time 5 --unix-socket '%s' http://probe/; echo \"exit=$?\"".formatted(CURL, socket);
    }

    private Path shortDir(Path parent) throws IOException {
        var dir = Files.createDirectory(parent.resolve("jf339-" + UUID.randomUUID().toString().substring(0, 8))).toRealPath();
        elsewhere.add(dir);
        return dir;
    }

    /**
     * A service that runs as the operator acts outside the sandbox for whoever connects: the ssh-agent pushes as the
     * operator, a container runtime mounts any folder. So the approved run reaches a socket only where its harness
     * declares one: one in the home folder, one in the shared temp folder and, on macOS, one in the checkout itself
     * each refuse it, an unconfined run reaches each of them, and declared, the same socket answers the run.
     */
    @Test
    @EnabledOnOs({OS.MAC, OS.LINUX})
    void anApprovedRunConnectsToNoUnixSocketItsHarnessDoesNotDeclare() throws Exception {
        assumeWorkingSandbox();
        var home = Path.of(System.getProperty("user.home"));
        var places = new ArrayList<>(List.of(shortDir(home).resolve("agent.sock"),
                shortDir(Path.of(System.getProperty("java.io.tmpdir"))).resolve("docker.sock")));
        var checkout = shortDir(home).resolve("checkout");
        Files.createDirectories(checkout);
        if (OS.MAC.isCurrentOs()) places.add(checkout.resolve("own.sock"));
        for (var socket : places) {
            try (var server = new Server(socket)) {
                var confined = run(checkout, argv -> approved(checkout, argv, CLAUDE), connectTo(socket));
                assertEquals(List.of("exit=7"), confined.lines(), socket + ": " + confined);
                assertEquals(0, server.accepted.get(), "no connection may reach the server at " + socket);

                var control = run(checkout, argv -> argv, connectTo(socket));
                assertEquals(List.of("answered " + socket.getFileName(), "exit=0"), control.lines(),
                        "unconfined, the same socket answers, or the refusal proves nothing: " + control);

                var allowances = new ArrayList<>(CLAUDE);
                allowances.add(socket.toString());
                var declared = run(checkout, argv -> approved(checkout, argv, allowances), connectTo(socket));
                assertEquals(List.of("answered " + socket.getFileName(), "exit=0"), declared.lines(),
                        socket + " declared: " + declared);
                assertEquals(2, server.accepted.get(), socket.toString());
            }
        }
    }

    /**
     * LaunchServices starts an app outside the sandbox for whoever asks, and an app the run wrote would then read the
     * secret folders with none of its rules (the operator's ruling on JF-695 for a confined coding run). The throwaway
     * app writes a file the sandbox cannot; started unconfined first, it also tells a host where LaunchServices starts
     * nothing (no desktop session) from a refusal.
     */
    @Test
    @EnabledOnOs(OS.MAC)
    void onMacAnApprovedRunCannotHaveLaunchServicesStartAnApp() throws Exception {
        assumeWorkingSandbox();
        var checkout = fakeCheckout();
        var id = UUID.randomUUID().toString().substring(0, 8);
        var marker = Path.of(System.getProperty("user.home"), "jclaw-jf339-" + id + ".txt");
        var app = checkout.resolve("Jf339Probe" + id + ".app");
        Files.createDirectories(app.resolve("Contents/MacOS"));
        Files.writeString(app.resolve("Contents/Info.plist"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0"><dict>
                <key>CFBundleExecutable</key><string>probe</string>
                <key>CFBundleIdentifier</key><string>com.jclaw.jf339.probe%s</string>
                <key>CFBundleName</key><string>Jf339Probe</string>
                <key>CFBundlePackageType</key><string>APPL</string>
                <key>LSUIElement</key><true/><key>LSBackgroundOnly</key><true/>
                </dict></plist>
                """.formatted(id));
        var executable = Files.writeString(app.resolve("Contents/MacOS/probe"), "#!/bin/sh\n/usr/bin/touch '%s'\n".formatted(marker));
        assertTrue(executable.toFile().setExecutable(true));
        var open = "/usr/bin/open -g -j -n '%s' 2>/dev/null; echo \"exit=$?\"".formatted(app);
        try {
            var control = run(checkout, argv -> argv, open);
            assumeTrue(control.lines().equals(List.of("exit=0")) && appearsWithin(marker, Duration.ofSeconds(15)),
                    "LaunchServices starts no app for this process, so a refusal would prove nothing: " + control);
            Files.delete(marker);

            var confined = run(checkout, argv -> approved(checkout, argv, CLAUDE), open);
            var window = Duration.ofSeconds(3);
            AwaitFixture.await().pollInterval(Duration.ofMillis(100)).during(window).atMost(window.plusSeconds(5))
                    .failFast("the app must not have run outside the sandbox", () -> Files.exists(marker))
                    .until(() -> true);
            assertEquals(List.of("exit=1"), confined.lines(), confined.toString());
        } finally {
            Files.deleteIfExists(marker);
        }
    }

    private static boolean appearsWithin(Path file, Duration limit) {
        try {
            AwaitFixture.await().atMost(limit).until(() -> Files.exists(file));
            return true;
        } catch (ConditionTimeoutException _) {
            return false;
        }
    }
}
