import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.WorkspaceFiles;
import tools.AppInstallTool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * JCLAW-768: {@link AppInstallTool} stages, validates, and installs hosted apps
 * between the agent workspace and {@code public/apps/}, so the app-creator flow
 * never writes {@code public/apps/} directly (which {@code WorkspacePathGuard}
 * forbids). Uses a transient {@link Agent} (name only) — {@code workspacePath}
 * resolves an uncommitted name verbatim — so the test keeps a zero-DB footprint,
 * and unique per-test slugs/agents keep it safe beside the other test JVMs, which share
 * {@code public/apps/}.
 */
class AppInstallToolTest extends UnitTest {

    private final AppInstallTool tool = new AppInstallTool();
    private Agent agent;
    private Path workspace;
    private final List<Path> cleanup = new ArrayList<>();

    @BeforeEach
    void setup() {
        agent = new Agent();
        agent.name = "appinstall-test-agent-" + UUID.randomUUID().toString().substring(0, 8);
        workspace = WorkspaceFiles.workspacePath(agent.name);
        cleanup.add(workspace);
    }

    @AfterEach
    void cleanupDirs() {
        cleanup.forEach(AppInstallToolTest::deleteDir);
    }

    /** A unique install slug, tracked for cleanup under public/apps/. */
    private String slug() {
        var s = "jclaw-test-app-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.add(Play.getFile("public/apps/" + s).toPath());
        return s;
    }

    private Path buildInWorkspace(String dir, String appJson) throws IOException {
        var d = workspace.resolve(dir);
        Files.createDirectories(d);
        Files.writeString(d.resolve("index.html"), "<html><body>app</body></html>");
        if (appJson != null) Files.writeString(d.resolve("app.json"), appJson);
        return d;
    }

    private static String manifest(String name, String version) {
        return "{\"name\":\"" + name + "\",\"version\":\"" + version + "\"}";
    }

    private String run(String json) {
        return tool.execute(json, agent);
    }

    @Test
    void validateAcceptsWellFormedApp() throws IOException {
        var slug = slug();
        buildInWorkspace(slug, manifest("Demo", "1.0.0"));
        var res = run("{\"action\":\"validate\",\"slug\":\"" + slug + "\"}");
        assertTrue(JsonParser.parseString(res).getAsJsonObject().get("valid").getAsBoolean(),
                "well-formed app is valid: " + res);
    }

    @Test
    void validateFlagsMissingVersion() throws IOException {
        var slug = slug();
        var d = workspace.resolve(slug);
        Files.createDirectories(d);
        Files.writeString(d.resolve("index.html"), "<html></html>");
        Files.writeString(d.resolve("app.json"), "{\"name\":\"NoVersion\"}");
        var res = run("{\"action\":\"validate\",\"slug\":\"" + slug + "\"}");
        assertFalse(JsonParser.parseString(res).getAsJsonObject().get("valid").getAsBoolean(),
                "missing version is invalid: " + res);
        assertTrue(res.contains("version"), "issue names version: " + res);
    }

    @Test
    void installPublishesWorkspaceAppToPublicApps() throws IOException {
        var slug = slug();
        buildInWorkspace(slug, manifest("Demo", "2.1.0"));
        var res = run("{\"action\":\"install\",\"slug\":\"" + slug + "\"}");
        var o = JsonParser.parseString(res).getAsJsonObject();
        assertTrue(o.get("installed").getAsBoolean(), "install ok: " + res);
        assertEquals("/apps/" + slug + "/", o.get("url").getAsString());
        assertEquals("http://127.0.0.1:" + Play.configuration.getProperty("http.port", "9000") + "/apps/" + slug + "/",
                o.get("local_url").getAsString());
        var installed = Play.getFile("public/apps/" + slug).toPath();
        assertTrue(Files.isRegularFile(installed.resolve("index.html")), "index.html installed");
        assertTrue(Files.isRegularFile(installed.resolve("app.json")), "app.json installed");
    }

    @Test
    void installRejectsMalformedAppWithoutWriting() throws IOException {
        var slug = slug();
        var d = workspace.resolve(slug);
        Files.createDirectories(d);
        Files.writeString(d.resolve("index.html"), "<html></html>"); // no app.json
        var res = run("{\"action\":\"install\",\"slug\":\"" + slug + "\"}");
        assertTrue(res.startsWith("Error:"), "rejected: " + res);
        assertFalse(Files.exists(Play.getFile("public/apps/" + slug).toPath()),
                "nothing written to public/apps on a rejected install");
    }

    @Test
    void installRejectsTraversalSlug() {
        var res = run("{\"action\":\"install\",\"slug\":\"../evil\"}");
        assertTrue(res.startsWith("Error:"), "traversal slug rejected: " + res);
    }

    @Test
    void installAutoLocatesAppFromCodingSession() throws IOException {
        var slug = slug();
        // Simulate a runtime=acp harness build: the app lands under a per-session
        // coding/<name>/<slug>/ dir (JCLAW-666), NOT the workspace root.
        var appDir = workspace.resolve("coding").resolve("build-" + slug).resolve(slug);
        Files.createDirectories(appDir);
        Files.writeString(appDir.resolve("index.html"), "<html><body>from coding</body></html>");
        Files.writeString(appDir.resolve("app.json"), manifest("FromCoding", "1.0.0"));
        // No workspace-root <slug>/ exists — install must auto-locate it under coding/.
        var res = run("{\"action\":\"install\",\"slug\":\"" + slug + "\"}");
        var o = JsonParser.parseString(res).getAsJsonObject();
        assertTrue(o.get("installed").getAsBoolean(), "auto-located coding build: " + res);
        assertTrue(o.get("source").getAsString().startsWith("coding/"), "source is the coding dir: " + res);
        assertTrue(Files.isRegularFile(Play.getFile("public/apps/" + slug).toPath().resolve("index.html")),
                "installed from the coding session");
    }

    @Test
    void installTakesTheHarnessBuildWrittenAfterTheCopyAtTheWorkspaceRoot() throws IOException {
        var slug = slug();
        writtenAt(NOON, buildInWorkspace(slug, manifest("Demo", "1.0.0")));
        writtenAt(NOON.plusSeconds(1), buildInWorkspace("coding/run/" + slug, manifest("Demo", "1.1.0")));
        writtenAt(NOON.minusSeconds(60), buildInWorkspace("coding/older/" + slug, manifest("Demo", "0.9.0")));

        var o = answer(install(slug));
        assertEquals("coding/run/" + slug, o.get("source").getAsString());
        assertEquals("1.1.0", o.get("version").getAsString());
        assertEquals("1.1.0", installedVersion(slug));
    }

    @Test
    void installTakesTheDirectBuildWrittenAfterAHarnessBuild() throws IOException {
        var slug = slug();
        writtenAt(NOON, buildInWorkspace("coding/run/" + slug, manifest("Demo", "1.0.0")));
        writtenAt(NOON.plusSeconds(1), buildInWorkspace(slug, manifest("Demo", "1.1.0")));

        assertEquals(slug, answer(install(slug)).get("source").getAsString());
        assertEquals("1.1.0", installedVersion(slug));
    }

    @Test
    void aFileEditedInPlaceMakesItsBuildTheNewest() throws IOException {
        var slug = slug();
        var edited = writtenAt(NOON.minusSeconds(60), buildInWorkspace("coding/run/" + slug, manifest("Demo", "1.1.0")));
        writtenAt(NOON, buildInWorkspace(slug, manifest("Demo", "1.0.0")));
        Files.setLastModifiedTime(edited.resolve("index.html"), FileTime.from(NOON.plusSeconds(1)));

        assertEquals("coding/run/" + slug, answer(install(slug)).get("source").getAsString());
    }

    @Test
    void installRefusesTheInstalledAppsOwnFilesAndLeavesThemInPlace() throws IOException {
        var slug = slug();
        buildInWorkspace(slug, manifest("Demo", "1.0.0"));
        answer(install(slug));
        run("{\"action\":\"stage\",\"slug\":\"" + slug + "\"}");

        assertEquals("Error: 'coding/" + slug + "/" + slug + "' holds the files already installed at /apps/" + slug
                + "/ (version 1.0.0), so there is nothing to install. An update's new files are somewhere else, or were"
                + " never written: look under coding/*/" + slug + "/ and pass that directory as 'source'.",
                run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\"coding/" + slug + "/" + slug + "\"}"));
        assertEquals("1.0.0", installedVersion(slug));
    }

    @Test
    void installSaysWhichVersionItReplacedAndWhenTheVersionWasNotBumped() throws IOException {
        var slug = slug();
        var app = buildInWorkspace(slug, manifest("Demo", "1.0.0"));
        var first = answer(install(slug));
        assertEquals("1.0.0", first.get("version").getAsString());
        assertFalse(first.has("replaced") || first.has("note"), first.toString());

        Files.writeString(app.resolve("index.html"), "<html><body>changed</body></html>");
        var unbumped = answer(install(slug));
        assertEquals("1.0.0", unbumped.get("replaced").getAsString());
        assertEquals("These files differ from the ones they replaced but carry the same version: bump app.json's version"
                + " and install again.", unbumped.get("note").getAsString());

        Files.writeString(app.resolve("app.json"), manifest("Demo", "1.0.1"));
        var bumped = answer(install(slug));
        assertEquals("1.0.1 for 1.0.0", bumped.get("version").getAsString() + " for " + bumped.get("replaced").getAsString());
        assertFalse(bumped.has("note"), bumped.toString());
    }

    @Test
    void validateNamesTheBuildItChecked() throws IOException {
        var slug = slug();
        buildInWorkspace("coding/run/" + slug, manifest("Demo", "1.1.0"));
        assertEquals("{\"valid\":true,\"issues\":[],\"source\":\"coding/run/" + slug + "\",\"version\":\"1.1.0\"}",
                run("{\"action\":\"validate\",\"slug\":\"" + slug + "\"}"));
    }

    @Test
    void stageCopiesTheInstalledAppToWhereACodingRunInItsFolderWorks() throws IOException {
        var slug = slug();
        var built = buildInWorkspace(slug, manifest("Demo", "1.0.0"));
        Files.writeString(built.resolve("icon.svg"), "<svg/>");
        answer(install(slug));

        var o = answer(run("{\"action\":\"stage\",\"slug\":\"" + slug + "\"}"));
        assertEquals("coding/" + slug + "/" + slug, o.get("workspacePath").getAsString());
        assertFalse(o.get("alreadyPresent").getAsBoolean(), "fresh stage: " + o);
        var staged = workspace.resolve("coding").resolve(slug).resolve(slug);
        for (var file : List.of("app.json", "index.html", "icon.svg")) {
            assertEquals(Files.readString(built.resolve(file)), Files.readString(staged.resolve(file)), file);
        }
    }

    @Test
    void stageKeepsAnEditedCopyUnlessToldToOverwriteIt() throws IOException {
        var slug = slug();
        buildInWorkspace(slug, manifest("Demo", "1.0.0"));
        answer(install(slug));
        run("{\"action\":\"stage\",\"slug\":\"" + slug + "\"}");
        var manifest = workspace.resolve("coding").resolve(slug).resolve(slug).resolve("app.json");
        Files.writeString(manifest, manifest("Demo", "1.1.0"));

        assertTrue(answer(run("{\"action\":\"stage\",\"slug\":\"" + slug + "\"}")).get("alreadyPresent").getAsBoolean());
        assertEquals(manifest("Demo", "1.1.0"), Files.readString(manifest));

        assertFalse(answer(run("{\"action\":\"stage\",\"slug\":\"" + slug + "\",\"overwrite\":true}"))
                .get("alreadyPresent").getAsBoolean());
        assertEquals(manifest("Demo", "1.0.0"), Files.readString(manifest));
    }

    @Test
    void aWorkingVersionKeptBeforeAnUpdateCanBePutBack() throws IOException {
        var slug = slug();
        buildInWorkspace(slug, manifest("Demo", "1.0.0"));
        answer(install(slug));
        var kept = "previous-apps/" + slug;
        cleanup.add(workspace.resolve(kept));
        run("{\"action\":\"stage\",\"slug\":\"" + slug + "\",\"overwrite\":true}");
        assertEquals(kept, answer(run("{\"action\":\"stage\",\"slug\":\"" + slug + "\",\"dest\":\"" + kept
                + "\",\"overwrite\":true}")).get("workspacePath").getAsString());
        var update = workspace.resolve("coding").resolve(slug).resolve(slug);
        Files.writeString(update.resolve("app.json"), manifest("Demo", "1.1.0"));
        Files.writeString(update.resolve("index.html"), "<html>broken</html>");
        answer(install(slug));
        assertEquals("1.1.0", installedVersion(slug));

        var back = answer(run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\"" + kept + "\"}"));
        assertEquals(List.of("1.0.0", "1.1.0"), List.of(back.get("version").getAsString(), back.get("replaced").getAsString()));
        assertEquals(Files.readString(workspace.resolve(slug).resolve("index.html")),
                Files.readString(Play.getFile("public/apps/" + slug).toPath().resolve("index.html")));

        assertEquals("coding/" + slug + "/" + slug, answer(install(slug)).get("source").getAsString(),
                "the kept copy is never taken for the newest build");
    }

    private static final Instant NOON = Instant.parse("2026-12-01T12:00:00Z");

    private String install(String slug) {
        return run("{\"action\":\"install\",\"slug\":\"" + slug + "\"}");
    }

    private static JsonObject answer(String result) {
        assertTrue(result.startsWith("{"), result);
        return JsonParser.parseString(result).getAsJsonObject();
    }

    private static String installedVersion(String slug) throws IOException {
        return JsonParser.parseString(Files.readString(Play.getFile("public/apps/" + slug).toPath().resolve("app.json")))
                .getAsJsonObject().get("version").getAsString();
    }

    private static Path writtenAt(Instant when, Path app) throws IOException {
        try (Stream<Path> files = Files.walk(app)) {
            for (var p : files.toList()) Files.setLastModifiedTime(p, FileTime.from(when));
        }
        return app;
    }

    // ============ JCLAW-773: install routes through DangerousActionGate ============

    private Path leave(String path) throws IOException {
        var file = workspace.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "x");
    }

    private static List<String> filesIn(Path folder) throws IOException {
        try (Stream<Path> walk = Files.walk(folder)) {
            return walk.filter(p -> !Files.isDirectory(p)).map(p -> folder.relativize(p).toString()).sorted().toList();
        }
    }

    @Test
    void installClearsWhatCodingRunsLeftBesideTheAppAndNothingElse() throws IOException {
        var slug = slug();
        buildInWorkspace("coding/build/" + slug, manifest("Demo", "1.0.0"));
        for (var left : List.of(".cache/npm/_npx/a", ".cache/uv/b", ".cache/pip/c", ".local/share/uv/tools/d",
                ".local/share/uv/python/e", "bitbucket.log", "SERVER.LOG")) {
            leave("coding/build/" + left);
        }
        for (var kept : List.of("coding/build/notes.txt", "coding/build/.cache/own/f", "coding/build/src/build.log",
                "coding/another/.cache/npm/g", "coding/another/tool.log")) {
            leave(kept);
        }

        var res = JsonParser.parseString(run("{\"action\":\"install\",\"slug\":\"" + slug + "\"}")).getAsJsonObject();

        assertEquals("coding/build/" + slug, res.get("source").getAsString(), res.toString());
        AwaitFixture.await().untilAsserted(() -> assertEquals(
                List.of(".cache/own/f", slug + "/app.json", slug + "/index.html", "notes.txt", "src/build.log"),
                filesIn(workspace.resolve("coding/build"))));
        AwaitFixture.await().untilAsserted(() -> assertFalse(Files.exists(workspace.resolve("coding/build/.local")),
                "the folders that held only those go too"));
        assertEquals(List.of(".cache/npm/g", "tool.log"), filesIn(workspace.resolve("coding/another")));
    }

    @Test
    void installOfAnAppBuiltAtTheWorkspaceRootLeavesTheAgentsOwnCachesAndLogs() throws IOException {
        var slug = slug();
        buildInWorkspace(slug, manifest("Demo", "1.0.0"));
        leave(".cache/npm/a");
        leave("agent.log");

        var res = JsonParser.parseString(run("{\"action\":\"install\",\"slug\":\"" + slug + "\"}")).getAsJsonObject();

        assertTrue(res.get("installed").getAsBoolean(), res.toString());
        assertEquals(List.of(".cache/npm/a", "agent.log", slug + "/app.json", slug + "/index.html"), filesIn(workspace));
    }

    @Test
    void hiddenFilesAndLogsAreNotPublishedAndTheAnswerNamesThem() throws IOException {
        var slug = slug();
        buildInWorkspace(slug, manifest("Demo", "1.0.0"));
        for (var file : List.of(".DS_Store", ".cache/a", "assets/.tmp", "build.log", "assets/data.json", "notes.txt", "blog")) {
            leave(slug + "/" + file);
        }
        var install = "{\"action\":\"install\",\"slug\":\"" + slug + "\"}";

        var res = JsonParser.parseString(run(install)).getAsJsonObject();

        var published = List.of("app.json", "assets/data.json", "blog", "index.html", "notes.txt");
        assertEquals(published, filesIn(Play.getFile("public/apps/" + slug).toPath()));
        assertEquals(published.size(), res.get("files").getAsInt(), res.toString());
        assertEquals("[\".DS_Store\",\".cache/a\",\"assets/.tmp\",\"build.log\"]", res.get("left_out").toString());
        var again = run(install);
        assertTrue(again.startsWith("Error:") && again.contains("there is nothing to install"),
                "what is left out makes no new version: " + again);
    }

    @Test
    void anAppWithNothingToLeaveOutSaysNothingOfIt() throws IOException {
        var slug = slug();
        buildInWorkspace(slug, manifest("Demo", "1.0.0"));

        var res = JsonParser.parseString(run("{\"action\":\"install\",\"slug\":\"" + slug + "\"}")).getAsJsonObject();

        assertFalse(res.has("left_out"), res.toString());
    }

    @Test
    void installIsDangerousAndStageValidateAreNot() {
        assertTrue(tool.dangerous("{\"action\":\"install\",\"slug\":\"demo\"}"),
                "install publishes same-origin HTML/JS and must be gated");
        assertFalse(tool.dangerous("{\"action\":\"validate\",\"slug\":\"demo\"}"),
                "validate writes nothing; gating it would prompt on a pure read");
        assertFalse(tool.dangerous("{\"action\":\"stage\",\"slug\":\"demo\"}"),
                "stage only writes the agent's own workspace");
    }

    @Test
    void notDangerousForMalformedOrActionlessArgs() {
        assertFalse(tool.dangerous(null), "null args -> no install -> not dangerous");
        assertFalse(tool.dangerous("not json"), "malformed args never reach install()");
        assertFalse(tool.dangerous("[1,2,3]"), "non-object JSON -> not dangerous");
        assertFalse(tool.dangerous("{\"slug\":\"demo\"}"), "action-less call is rejected by execute()");
    }

    private static void deleteDir(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException _) {
                    // best-effort cleanup
                }
            });
        } catch (IOException _) {
            // best-effort cleanup
        }
    }

    private Path seedSkillCredentials() throws IOException {
        var key = workspace.resolve("skills/demo/credentials/key.json");
        Files.createDirectories(key.getParent());
        Files.writeString(key, "{\"apiKey\":\"sk-test\"}");
        return key;
    }

    @Test
    void aSourceHoldingASkillsCredentialsFolderIsNeverPublished() throws IOException {
        var slug = slug();
        seedSkillCredentials();
        buildInWorkspace("skills/demo", manifest("Demo", "1.0.0"));
        assertEquals("Error: 'skills/demo' holds a skill's credentials or saved state, which is never published.",
                run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\"skills/demo\"}"));
        assertEquals("Error: 'skills' holds a skill's credentials or saved state, which is never published.",
                run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\"skills\"}"));
        assertEquals("Error: '.' holds a skill's credentials or saved state, which is never published.",
                run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\".\"}"));
        assertEquals("{\"valid\":false,\"issues\":[\"'skills/demo' holds a skill's credentials or saved state, which is never"
                        + " published.\"]}",
                run("{\"action\":\"validate\",\"slug\":\"" + slug + "\",\"source\":\"skills/demo\"}"));
        assertFalse(Files.exists(Play.getFile("public/apps/" + slug).toPath()));
    }

    @Test
    void anAppHoldingASymbolicOrHardLinkIsNeverPublished() throws IOException {
        var slug = slug();
        var key = seedSkillCredentials();
        var app = buildInWorkspace("linked", manifest("Linked", "1.0.0"));
        Files.createSymbolicLink(app.resolve("data.json"), key);
        assertEquals("Error: 'data.json' is a link, and an app is published only as plain files: build the app into a"
                        + " folder without links.",
                run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\"linked\"}"));

        Files.delete(app.resolve("data.json"));
        var other = workspace.resolve("other.txt");
        Files.writeString(other, "elsewhere");
        Files.createLink(app.resolve("copy.txt"), other);
        assertEquals("Error: 'copy.txt' is a link, and an app is published only as plain files: build the app into a"
                        + " folder without links.",
                run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\"linked\"}"));
        assertFalse(Files.exists(Play.getFile("public/apps/" + slug).toPath()));
    }

    @Test
    void anAppWithoutLinksStillInstallsBesideASkillsCredentials() throws IOException {
        var slug = slug();
        seedSkillCredentials();
        buildInWorkspace("plain", manifest("Plain", "1.0.0"));
        var o = JsonParser.parseString(
                run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\"plain\"}")).getAsJsonObject();
        assertTrue(o.get("installed").getAsBoolean(), o.toString());
        assertEquals(2, o.get("files").getAsInt());
    }

    @Test
    void stagingOverASkillsFolderIsRefusedAndLeavesItsCredentials() throws IOException {
        var slug = slug();
        buildInWorkspace("staged", manifest("Staged", "1.0.0"));
        var installed = JsonParser.parseString(
                run("{\"action\":\"install\",\"slug\":\"" + slug + "\",\"source\":\"staged\"}")).getAsJsonObject();
        assertTrue(installed.get("installed").getAsBoolean(), installed.toString());
        var key = seedSkillCredentials();
        for (var dest : List.of("skills/demo", "skills", "skills/demo/credentials")) {
            assertEquals("Error: dest '" + dest + "' would replace a skill's credentials or saved state; stage into a folder of"
                            + " its own.",
                    run("{\"action\":\"stage\",\"slug\":\"" + slug + "\",\"dest\":\"" + dest
                            + "\",\"overwrite\":true}"));
        }
        assertEquals("{\"apiKey\":\"sk-test\"}", Files.readString(key));
    }
}
