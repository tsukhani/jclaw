import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import models.Agent;
import models.McpServer;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.CodingRunFolders;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.SubagentRegistry;
import services.Tx;
import tools.SubagentSpawnTool;
import utils.GsonHolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What a coding run downloads for itself goes with it, and nothing else in its folder does (JF-1854). */
class CodingRunCachesTest extends UnitTest {

    private static final long RUN = 7L;
    private static final long ANOTHER_RUN = 8L;
    private static final String NPX_SERVER = "run-caches-npx";

    private Path root;
    private Path dir;

    @BeforeEach
    void setup() throws IOException {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        new ToolRegistrationJob().doJob();
        root = Files.createTempDirectory("jclaw-run-caches-").toRealPath();
        dir = Files.createDirectories(root.resolve("coding/build"));
    }

    @AfterEach
    void teardown() throws IOException {
        for (var key : List.of(SubagentSpawnTool.ACP_COMMAND_KEY, SubagentSpawnTool.ACP_HARNESS_KEY,
                SubagentSpawnTool.ACP_MODE_KEY, SubagentSpawnTool.ACP_WORKDIR_KEY)) {
            ConfigService.delete(key);
        }
        Tx.run(() -> {
            McpServer.delete("name = ?1", NPX_SERVER);
        });
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private Path file(String path) throws IOException {
        var file = dir.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "x");
    }

    private static Set<String> filesIn(Path folder) {
        try (var walk = Files.walk(folder)) {
            return walk.filter(p -> !Files.isDirectory(p)).map(p -> folder.relativize(p).toString())
                    .collect(Collectors.toUnmodifiableSet());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void awaitGone(Path folder) {
        AwaitFixture.await().untilAsserted(() -> assertFalse(Files.exists(folder), folder + " is still there"));
    }

    @ParameterizedTest
    @CsvSource({"'', COMPLETED", "exit 3, FAILED", "exec sleep 60, TIMEOUT", "exec sleep 61, KILLED"})
    void aRunsOwnCachesGoHoweverItEnds(String end, SubagentRun.Status status) throws Exception {
        file(".cache/npm/the-projects-own");
        keepsItsOwnCaches("""
                mkdir -p "$npm_config_cache/_npx/1/node_modules/tool" "$UV_CACHE_DIR" "$PIP_CACHE_DIR" "$UV_TOOL_DIR/ruff" \
                  "$UV_PYTHON_INSTALL_DIR/cpython/bin" .venv/bin
                echo wheel > "$UV_CACHE_DIR/a"
                echo wheel > "$PIP_CACHE_DIR/b"
                echo tool > "$npm_config_cache/_npx/1/node_modules/tool/index.js"
                echo ruff > "$UV_TOOL_DIR/ruff/ruff"
                echo python > "$UV_PYTHON_INSTALL_DIR/cpython/bin/python"
                ln -s "$UV_PYTHON_INSTALL_DIR/cpython/bin/python" .venv/bin/python
                printf '%s' "$npm_config_cache" > where.txt
                echo mine > notes.txt
                """ + end + "\n");

        var ended = CompletableFuture.supplyAsync(() -> spawn(status == SubagentRun.Status.TIMEOUT ? 1 : 60),
                Thread::startVirtualThread);
        if (status == SubagentRun.Status.KILLED) {
            AwaitFixture.await().untilAsserted(() -> assertTrue(Files.exists(dir.resolve("notes.txt")), "the harness works"));
            assertTrue(SubagentRegistry.kill(onlyRun().id, "stopped by the test").killed());
        }
        ended.get(30, TimeUnit.SECONDS);

        var run = onlyRun();
        assertEquals(status, run.status, run.outcome);
        var caches = CodingRunFolders.runCaches(dir, run.id);
        assertEquals(dir.resolve(".cache/jclaw-run-" + run.id), caches);
        assertEquals(caches.resolve(".cache/npm").toString(), Files.readString(dir.resolve("where.txt")));
        awaitGone(caches);
        assertEquals(Set.of("notes.txt", "where.txt", ".cache/npm/the-projects-own", ".local/share/uv/tools/ruff/ruff",
                ".local/share/uv/python/cpython/bin/python", ".venv/bin/python"), filesIn(dir));
        assertEquals("python\n", Files.readString(dir.resolve(".venv/bin/python")), "what the run made still works");
    }

    @Test
    void onlyTheCachesOfTheRunThatEndedGoAndTheFolderThatHeldNothingElseWithThem() throws IOException {
        file(".cache/jclaw-run-7/.cache/npm/_npx/a");
        var other = file(".cache/jclaw-run-8/.cache/npm/_npx/b");

        CodingRunFolders.removeRunCaches(dir, RUN);
        awaitGone(CodingRunFolders.runCaches(dir, RUN));
        assertEquals(Set.of(".cache/jclaw-run-8/.cache/npm/_npx/b"), filesIn(dir));
        assertTrue(Files.exists(other));

        CodingRunFolders.removeRunCaches(dir, ANOTHER_RUN);
        awaitGone(dir.resolve(".cache"));
        assertTrue(Files.isDirectory(dir), "the run's folder itself stays");
    }

    @Test
    void aLinkInTheCachesIsRemovedAndNotWhatItLeadsTo() throws IOException {
        var outside = Files.writeString(Files.createDirectories(root.resolve("outside")).resolve("keep"), "x");
        file(".cache/jclaw-run-7/.cache/npm/a");
        Files.createSymbolicLink(dir.resolve(".cache/jclaw-run-7/out"), outside.getParent());

        CodingRunFolders.removeRunCaches(dir, RUN);

        awaitGone(dir.resolve(".cache"));
        assertTrue(Files.exists(outside));
    }

    @Test
    void aLinkOnTheWayToTheCachesLeadsTheRemovalNowhere() throws IOException {
        var outside = Files.createDirectories(root.resolve("outside/jclaw-run-7"));
        Files.writeString(outside.resolve("keep"), "x");
        Files.createSymbolicLink(dir.resolve(".cache"), outside.getParent());

        EventLogger.captureMatchingForTest(e -> e.message().contains(dir.toString()), logged -> {
            CodingRunFolders.removeRunCaches(dir, RUN);
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, logged.size()));
            assertTrue(logged.getFirst().message().startsWith("The download cache of a coding run in " + dir
                    + " was not deleted: a link was put on the way to "), logged.getFirst().message());
        });
        assertTrue(Files.exists(outside.resolve("keep")));
    }

    /** A tool server that outlives its harness by a moment can still write in its cache. */
    @Test
    void cachesThatCannotBeRemovedAtOnceAreRemovedLater() throws IOException {
        var folder = file(".cache/jclaw-run-7/.cache/npm/a").getParent();
        assumeTrue(folder.toFile().setWritable(false) && !Files.isWritable(folder), "this user writes in every folder");
        var beside = file(".cache/jclaw-run-8/b");

        CodingRunFolders.removeRunCaches(dir, RUN);
        CodingRunFolders.removeRunCaches(dir, ANOTHER_RUN);
        awaitGone(beside);
        assertTrue(Files.exists(folder.resolve("a")));
        assertTrue(folder.toFile().setWritable(true));

        awaitGone(dir.resolve(".cache"));
    }

    private SubagentRun onlyRun() {
        return Tx.run(() -> {
            List<SubagentRun> runs = SubagentRun.findAll();
            assertEquals(1, runs.size());
            return runs.getFirst();
        });
    }

    /** A harness of {@code body} that works in {@link #dir}, while a loosened MCP server has npm's cache locked. */
    private void keepsItsOwnCaches(String body) throws IOException {
        var harness = Files.writeString(root.resolve("harness.sh"), "#!/bin/sh\ncat >/dev/null 2>&1\n" + body);
        assertTrue(harness.toFile().setExecutable(true, false));
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");
        ConfigService.set(SubagentSpawnTool.ACP_WORKDIR_KEY, dir.getParent().toString());
        var npx = Files.writeString(Files.createDirectories(root.resolve("node/bin")).resolve("npx"), "#!/bin/sh\n");
        assertTrue(npx.toFile().setExecutable(true, false));
        Tx.run(() -> {
            var row = new McpServer();
            row.name = NPX_SERVER;
            row.enabled = false;
            row.transport = McpServer.Transport.STDIO;
            row.runUnfenced = true;
            row.configJson = GsonHolder.GSON.toJson(Map.of("command", npx.toString(), "args", List.of("-y", "cowsay"), "env",
                    Map.of("npm_config_cache", root.resolve("npm-cache").toString(), "npm_config_userconfig",
                            root.resolve("npmrc").toString())));
            row.save();
        });
    }

    private String spawn(int idleSeconds) {
        var agent = Tx.run(() -> {
            var made = AgentService.create("run-caches-" + UUID.randomUUID(), "test-provider", "test-model");
            made.enabled = true;
            made.acpAllowed = true;
            made.save();
            ConversationService.create(made, "web", "admin");
            return made;
        });
        var parent = Tx.run(() -> (Agent) Agent.findById(agent.id));
        var answer = new SubagentSpawnTool().execute("{\"task\":\"go\",\"runtime\":\"acp\",\"folder\":\"build\",\"runTimeoutSeconds\":"
                + idleSeconds + "}", parent);
        return JsonParser.parseString(answer).getAsJsonObject().get("status").getAsString();
    }
}
