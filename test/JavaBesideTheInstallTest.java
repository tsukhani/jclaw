import com.google.gson.JsonObject;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import play.Play;
import play.test.UnitTest;
import services.ConfigService;
import services.JavaRuntimeService;
import tools.FileSystemTools;
import tools.HarnessSandbox;
import tools.HarnessSandbox.MainFence;
import utils.SandboxHiddenRoots;
import utils.ToolErrorTemplates;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1641: no command of the Main Agent's or of a stdio MCP server's changes the Java JClaw runs on, however long it has
 * run and whatever a start or an upgrade put there since, and no start runs one such a command put beside the install.
 */
class JavaBesideTheInstallTest extends UnitTest {

    private static final String KEY = "agent.main.shell.allowGlobalPaths";

    /** The image has no {@code jclaw.sh start} and keeps its database on a volume. */
    private enum Kind { BUNDLE, CHECKOUT, IMAGE }

    /** What an install had before a command put a Java beside it. An installer can leave a Java inside and nothing that says so. */
    private enum Had { NOTHING, A_START, A_JAVA_INSIDE }

    private File checkout;
    private Path root;
    private Path home;
    private Path install;

    @BeforeEach
    void setUp() {
        ShellSandboxDefaults.reset();
        checkout = Play.applicationPath;
        root = SandboxHiddenRoots.canonical(Path.of("/var/tmp")).resolve("jf1641-" + UUID.randomUUID());
        home = root.resolve("home");
        install = home.resolve("jclaw");
    }

    @AfterEach
    void tearDown() throws IOException {
        Play.applicationPath = checkout;
        JavaRuntimeService.setEnvironmentForTest(null);
        ConfigService.delete(KEY);
        ShellSandboxDefaults.reset();
        delete(root);
    }

    // ===== what the fence covers, on any host =====

    /** A start that could not copy an earlier release's Java into the install runs on it where it is. */
    @Test
    void aJavaBesideTheInstallIsReadOnlyToAFencedCommandWhileJClawRunsFromItAlone() throws IOException {
        install(Kind.BUNDLE);
        var jre = home.resolve("jre");
        java(jre, "25.0.5");
        java(home.resolve("jre.previous"), "25.0.4");
        assertEquals(List.of(), besideTheInstall());

        runningFrom(jre);
        assertEquals(List.of(jre), besideTheInstall());

        runningFrom(install.resolve("jre"));
        assertEquals(List.of(), besideTheInstall());

        Files.createDirectories(install.resolve(".git"));
        runningFrom(jre);
        assertEquals(List.of(jre), besideTheInstall(), "a checkout too");
    }

    @Test
    void theFileToolOfTheMainAgentChangesNoJavaThatJClawRunsOnAndWritesBesideIt() throws IOException {
        for (var jre : List.of(install.resolve("jre"), home.resolve("jre"))) {
            install(Kind.BUNDLE);
            var java = java(jre, "25.0.5");
            Files.createDirectories(home.resolve("other"));
            ConfigService.set(KEY, "true");
            runningFrom(jre);
            Play.applicationPath = install.toFile();

            var added = jre.resolve("added.txt");
            for (var file : List.of(java, added)) {
                assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.fsProgramFiles(file.toString())), write(file));
            }
            assertEquals(javaScript("25.0.5"), Files.readString(java));
            assertFalse(Files.exists(added));

            var beside = home.resolve("other/notes.txt");
            write(beside);
            assertEquals("changed", Files.readString(beside));
        }
    }

    // ===== real runs, on Linux and macOS =====

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aFencedCommandNeitherChangesTheJavaJClawRunsOnNorPutsAnotherInItsPlace() throws Exception {
        assumeWorkingSandbox();
        for (var fence : FencedCommands.FENCES) {
            install(Kind.BUNDLE);
            nextStart();
            var jre = install.resolve("jre");
            for (var folder : List.of(jre, install.resolve("jre.previous"))) java(folder, "25.0.5");
            for (var folder : List.of(jre, install.resolve("jre.previous"))) assertUnchanged(fence, folder);
            assertEquals("java=" + jre.resolve("zulu/bin/java") + "\n", nextStart(), fence + "");

            assertEquals(FencedCommands.every("done"), FencedCommands.changing(install, FencedCommands.Fence.NONE, root, jre));
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aFencedCommandChangesNoJavaBesideTheInstallThatJClawRunsFromEither() throws Exception {
        assumeWorkingSandbox();
        for (var fence : FencedCommands.FENCES) {
            install(Kind.BUNDLE);
            var jre = home.resolve("jre");
            java(jre, "25.0.5");
            runningFrom(jre);

            assertUnchanged(fence, jre);
            assertEquals(FencedCommands.every("done"), FencedCommands.changing(install, FencedCommands.Fence.NONE, root, jre));
        }
    }

    private void assertUnchanged(FencedCommands.Fence fence, Path folder) throws Exception {
        assertEquals(FencedCommands.every("refused"), FencedCommands.changing(install, fence, root, folder), fence + ", " + folder);
        assertEquals(javaScript("25.0.5"), Files.readString(folder.resolve("zulu/bin/java")));
        assertEquals(List.of("zulu"), listing(folder));
        assertEquals(List.of("bin"), listing(folder.resolve("zulu")));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aFencedCommandRenamesTheJavaByNoCallLinuxHas() throws Exception {
        assumeWorkingSandbox();
        for (var fence : FencedCommands.FENCES) {
            install(Kind.BUNDLE);
            var inside = install.resolve("jre");
            var beside = home.resolve("jre");
            for (var jre : List.of(inside, beside)) java(jre, "25.0.5");
            runningFrom(beside);
            var why = Map.of(inside, "Read-only file system", beside, "Device or resource busy");
            for (var jre : List.of(inside, beside)) {
                var command = FolderMoveScripts.renaming(root, jre);

                assertEquals(FolderMoveScripts.refusedEveryWay(why.get(jre)), FencedCommands.outputOf(install, fence, command),
                        fence + ", " + jre);
                assertEquals(FolderMoveScripts.MOVED_EVERY_WAY, FolderMoveScripts.unfenced(command), "with no fence it is moved");
            }
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aFencedCommandStillRunsTheJavaJClawRunsOn() throws Exception {
        assumeWorkingSandbox();
        for (var fence : FencedCommands.FENCES) {
            for (var jre : List.of(install.resolve("jre"), home.resolve("jre"))) {
                install(Kind.BUNDLE);
                var java = java(jre, "25.0.5");
                runningFrom(jre);
                assertEquals("openjdk version \"25.0.5\"\nexit 0", FencedCommands.outputOf(install, fence, java + " -version"),
                        fence + ", " + jre);
            }
        }
    }

    /**
     * The command makes each folder a start has looked in, a staged Java with a manifest that matches it among them. An install
     * that never started, such as a bundle unpacked by hand, has nothing yet that says where its Java is, and nor has the image.
     */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void noStartRunsAJavaAFencedCommandPutBesideTheInstall() throws Exception {
        assumeWorkingSandbox();
        for (var kind : Kind.values()) {
            for (var fence : FencedCommands.FENCES) {
                for (var had : Had.values()) {
                    var which = kind + ", " + fence + ", had " + had;
                    install(kind);
                    var environment = kind == Kind.IMAGE ? Map.of("JCLAW_CONTAINER", "1") : Map.<String, String>of();
                    var runsOn = root.resolve("host/bin/java");
                    if (had == Had.A_START) assertEquals("java=" + runsOn + "\n", nextStart(environment), which);
                    if (had == Had.A_JAVA_INSIDE) {
                        var inside = java(install.resolve("jre"), "25.0.5");
                        // A checkout runs on its developer's.
                        if (kind != Kind.CHECKOUT) runsOn = inside;
                    }
                    if (had != Had.NOTHING) Files.writeString(install.resolve("data/jclaw.mv.db"), "the database");
                    var note = kind == Kind.CHECKOUT ? "" : (had == Had.A_JAVA_INSIDE ? """
                                Java runtime: JClaw runs on the Java in %1$s/jclaw/jre. It does not use %1$s/jre, so you can delete that folder.
                            """ : """
                                Java runtime: JClaw does not use the Java in %1$s/jre, since an agent's command may have put it there.
                                              If you trust it and want JClaw to use it, copy it to %1$s/jclaw/jre and start JClaw again.
                            """).formatted(home);
                    var plants = plants();

                    assertEquals("exit 0", FencedCommands.outputOf(install, fence,
                            "cd " + plants + " && mv jre jre.staged jre.new jre.previous " + home), which);

                    for (var i = 1; i <= 2; i++) {
                        var container = JavaRuntimeScripts.runInstalled(harness(), install, onTheHostsJava(environment),
                                JavaRuntimeScripts.imageStart());
                        assertEquals(List.of(), ran(), which + ", the image's start ran it: " + container);
                        var out = nextStart(environment);
                        assertEquals(List.of(), ran(), which + ", start " + i + " ran it: " + out);
                        assertEquals(note + "java=" + runsOn + "\n", out, which + ", start " + i);
                    }
                    assertEquals(List.of("jclaw", "jre", "jre.new", "jre.previous", "jre.staged"), listing(home),
                            "what is not JClaw's is left where it is");
                }
            }
        }
    }

    /** The first Java of an install on the host's, then a patch of it. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aCommandThatRunsOnAcrossAStartChangesNoJavaThatStartInstalls() throws Exception {
        assumeWorkingSandbox();
        for (var fence : FencedCommands.FENCES) {
            install(Kind.BUNDLE);
            nextStart();
            for (var version : List.of("25.0.5", "25.0.6")) {
                var running = FencedCommands.waiting(install, fence, "", FencedCommands.changes(root));
                stage(install.resolve("data/jre.staged"), version, javaScript(version));

                var java = javaOf(nextStart());
                assertEquals(FencedCommands.every("refused"), running.on(java.getParent().getParent().getParent()), fence + ", " + version);

                assertEquals(javaScript(version), Files.readString(java));
                assertEquals("java=" + java + "\n", nextStart(), fence + ", " + version);
            }
            assertEquals(javaScript("25.0.5"), Files.readString(install.resolve("jre.previous/zulu/bin/java")));
        }
    }

    /** Such a command may hold the Java's files open, or by another name, from a release that let it. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aCommandOfAnEarlierReleaseChangesNothingInTheJavaTheFirstStartCopiesIn() throws Exception {
        assumeWorkingSandbox();
        for (var fence : FencedCommands.FENCES) {
            install(Kind.BUNDLE);
            Files.writeString(install.resolve("data/jclaw.mv.db"), "the database");
            var beside = java(home.resolve("jre"), "25.0.5");
            // Linux runs no file that is open for writing, so the command holds one beside the java it links.
            var release = Files.writeString(home.resolve("jre/zulu/release"), "as installed\n");
            var second = root.resolve("second-name");
            var running = FencedCommands.waiting(install, fence, "exec 9>>'%s'; ln '%s' '%s'".formatted(release, beside, second),
                    "echo changed >&9; echo changed >> '" + second + "'\n" + FencedCommands.changes(root));

            var java = javaOf(nextStart());
            assertEquals(FencedCommands.every("refused"), running.on(java.getParent().getParent().getParent()), fence + "");

            assertEquals("as installed\nchanged\n", Files.readString(release));
            assertEquals(javaScript("25.0.5") + "changed\n", Files.readString(beside));
            assertEquals("as installed\n", Files.readString(java.resolve("../../release").normalize()));
            assertEquals(javaScript("25.0.5"), Files.readString(java));
            assertEquals("    Java runtime: JClaw runs on the Java in %1$s/jclaw/jre. It does not use %1$s/jre, so you can delete that folder.".formatted(home)
                    + "\njava=" + java + "\n", nextStart(), fence + "");
        }
    }

    /** What the sandboxes hide stays hidden, and neither release's tree is a command's to change, before the swap or after it. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aCommandThatRunsOnAcrossAnUpgradeChangesNeitherReleaseAndReadsNoHiddenFolder() throws Exception {
        assumeWorkingSandbox();
        for (var fence : FencedCommands.FENCES) {
            install(Kind.BUNDLE);
            Files.writeString(install.resolve("jclaw.sh"), "old\n");
            // The Main Agent's commands may read the backups and the logs, an MCP server's the backups.
            var mayRead = fence == FencedCommands.Fence.MAIN ? List.of("data/backups", "logs") : List.of("data/backups");
            var hidden = FencedCommands.hiddenIn(install).stream()
                    .filter(folder -> mayRead.stream().noneMatch(folder::endsWith)).toList();
            assertEquals(Stream.of("data", "certs", "logs", "data/skill-kept", "workspace/.skill-staging",
                            "workspace/.mcp-runner-files").filter(folder -> !mayRead.contains(folder)).map(install::resolve)
                    .toList(), hidden);
            for (var folder : hidden) Files.writeString(Files.createDirectories(folder).resolve("kept"), "a secret\n");
            var release = Files.createDirectories(install.resolve(".jclaw-upgrade/release.1/jclaw"));
            Files.writeString(release.resolve("jclaw.sh"), "new\n");
            var tries = """
                    for file in jclaw.sh .jclaw-upgrade/release.1/jclaw/jclaw.sh .jclaw-upgrade/previous/jclaw.sh; do
                        if [ -f "%1$s/$file" ]; then (echo changed >> "%1$s/$file") 2>/dev/null && echo changed || echo refused; fi
                    done
                    find '%1$s' -name kept 2>/dev/null | while read -r kept; do cat "$kept" 2>/dev/null; done
                    """.formatted(install);
            var running = FencedCommands.waiting(install, fence, tries.replace("echo refused", "true"), tries);

            assertEquals("", launcher(Map.of(), "upgrade_swap_in '" + release + "' \"$SCRIPT_DIR/$UPGRADE_DIR/previous\""));

            assertEquals("refused\nrefused\nexit 0", running.on(install), fence + "");
            assertEquals("new\n", Files.readString(install.resolve("jclaw.sh")));
            assertEquals("old\n", Files.readString(install.resolve(".jclaw-upgrade/previous/jclaw.sh")));
            assertEquals("changed\nchanged\n" + "a secret\n".repeat(hidden.size()) + "exit 0",
                    FencedCommands.outputOf(install, FencedCommands.Fence.NONE, tries), "with no fence it does each");
        }
    }

    /** The folder above the install is the operator's, with projects of their own in it. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aFencedCommandStillMakesRenamesLinksAndDeletesOtherProjectsBesideTheInstall() throws Exception {
        assumeWorkingSandbox();
        for (var kind : Kind.values()) {
            for (var fence : FencedCommands.FENCES) {
                for (var javaBeside : List.of(false, true)) {
                    install(kind);
                    if (javaBeside) {
                        java(home.resolve("jre"), "25.0.5");
                        runningFrom(home.resolve("jre"));
                    }
                    var other = Files.createDirectories(home.resolve("other"));
                    Files.writeString(other.resolve("file.txt"), "of the operator\n");

                    assertEquals("of the operator\nof the operator\nexit 0", FencedCommands.outputOf(install, fence, """
                            cd %s && mkdir made && mv other/file.txt made/ && ln made/file.txt linked.txt && cat linked.txt \
                            && mv made renamed && cat renamed/file.txt && mv renamed jre-notes && rm -r jre-notes linked.txt other"""
                            .formatted(home)), kind + ", " + fence + ", a Java beside it: " + javaBeside);
                    assertEquals(javaBeside ? List.of("jclaw", "jre") : List.of("jclaw"), listing(home));
                    JavaRuntimeService.setEnvironmentForTest(null);
                }
            }
        }
    }

    // ===== helpers =====

    /** A fresh install of {@code kind} on the host's Java. */
    private void install(Kind kind) throws IOException {
        delete(root);
        for (var name : List.of("data", "certs", "logs", "workspace", "conf")) Files.createDirectories(install.resolve(name));
        Files.writeString(install.resolve("conf/application.conf"), "jvm.memory=-Xmx1g\n");
        if (kind == Kind.CHECKOUT) {
            for (var name : List.of(".git", "app")) Files.createDirectories(install.resolve(name));
        }
        if (kind == Kind.IMAGE) Files.writeString(install.resolve("data/jclaw.mv.db"), "the database");
        Files.createDirectories(root.resolve("host/bin"));
        JavaRuntimeScripts.executable(root.resolve("host/bin/java"), javaScript("25.0.3"));
    }

    /** Has this JVM report that the install's runs on the Java in {@code jre}. */
    private void runningFrom(Path jre) {
        JavaRuntimeService.setEnvironmentForTest(new JavaRuntimeService.Environment(install, jre.resolve("zulu"), "25.0.5", null,
                "", "", false));
    }

    /** The {@code bin/java} of a Java that reports {@code version}, put in {@code folder}. */
    private static Path java(Path folder, String version) throws IOException {
        var java = Files.createDirectories(folder.resolve("zulu/bin")).resolve("java");
        JavaRuntimeScripts.executable(java, javaScript(version));
        return java;
    }

    private static String javaScript(String version) {
        return "#!/bin/sh\necho 'openjdk version \"" + version + "\"' >&2\n";
    }

    /** A folder of the user's holding each folder a start has looked in, whose Java leaves a line in {@code ran} when it runs. */
    private Path plants() throws Exception {
        var plants = root.resolve("plants");
        Files.createDirectories(root.resolve("ran"));
        for (var name : List.of("jre", "jre.new", "jre.previous")) {
            JavaRuntimeScripts.executable(java(plants.resolve(name), "25.0.9"), noting(name));
        }
        stage(plants.resolve("jre.staged"), "25.0.9", noting("jre.staged"));
        return plants;
    }

    private String noting(String name) {
        return "#!/bin/sh\necho ran >> '" + root.resolve("ran").resolve(name) + "'\necho 'openjdk version \"25.0.9\"' >&2\n";
    }

    /** The folders whose Java ran. */
    private List<String> ran() throws IOException {
        return listing(root.resolve("ran"));
    }

    private static void stage(Path folder, String version, String java) throws Exception {
        var archive = JavaRuntimeScripts.tarGz(Map.of("zulu/bin/java", java));
        Files.createDirectories(folder);
        Files.write(folder.resolve("zulu.tar.gz"), archive);
        Files.writeString(folder.resolve("manifest"), "version=" + version + "\nsha256=" + JavaRuntimeScripts.sha(archive)
                + "\narchive=zulu.tar.gz\n");
    }

    /** What jclaw.sh prints of the Java the next start of the install runs, on a host with a Java of its own. */
    private String nextStart() throws Exception {
        return nextStart(Map.of());
    }

    private String nextStart(Map<String, String> environment) throws Exception {
        return launcher(environment, JavaRuntimeScripts.START + "; java -version 2>/dev/null; echo \"java=$(command -v java)\"");
    }

    private String launcher(Map<String, String> environment, String commands) throws Exception {
        return JavaRuntimeScripts.run(harness(), install, install, onTheHostsJava(environment), commands);
    }

    private Path harness() throws IOException {
        return Files.createDirectories(root.resolve("harness"));
    }

    private Map<String, String> onTheHostsJava(Map<String, String> environment) {
        var all = new HashMap<>(environment);
        all.put("JAVA_HOME", root.resolve("host").toString());
        all.put("PATH", root.resolve("host/bin") + File.pathSeparator + System.getenv("PATH"));
        return all;
    }

    /** The Java that {@code start}, what {@link #nextStart} returned, says it runs. */
    private static Path javaOf(String start) {
        return Path.of(start.lines().filter(line -> line.startsWith("java=")).findFirst().orElseThrow().substring("java=".length()));
    }

    /** What a command's fence keeps read-only in the folder above the install, less the install. */
    private List<Path> besideTheInstall() {
        Play.applicationPath = install.toFile();
        try {
            return MainFence.current(install.resolve("workspace").toFile()).readOnly().stream()
                    .filter(p -> p.startsWith(home) && !p.startsWith(install)).toList();
        } finally {
            Play.applicationPath = checkout;
        }
    }

    private String write(Path file) {
        var main = new Agent();
        main.name = "main";
        var json = new JsonObject();
        json.addProperty("action", "writeFile");
        json.addProperty("path", file.toString());
        json.addProperty("content", "changed");
        return new FileSystemTools().execute(json.toString(), main);
    }

    private static List<String> listing(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private static void delete(Path tree) throws IOException {
        if (!Files.exists(tree, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(tree)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }
}
