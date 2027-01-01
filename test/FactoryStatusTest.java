import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.ConfigService;
import services.factory.FactoryHome;
import services.factory.FactoryProcess;
import services.factory.FactoryStatus;
import utils.AppClock;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

/**
 * The Software Factory status service (JCLAW-1391) against a temporary factory home and a fake
 * command runner: no Docker, no launchd, never the real {@code ~/.jclaw-factory}.
 */
class FactoryStatusTest extends UnitTest {

    private static final String MAC = "Mac OS X";
    private static final String KEY = "jclaw-JF-7";

    @TempDir
    Path dir;

    private Path home;
    private Path repository;

    private final ApiFactoryControllerTest.FakeRunner runner = new ApiFactoryControllerTest.FakeRunner();

    @BeforeEach
    void setup() throws Exception {
        home = Files.createDirectory(dir.resolve(".jclaw-factory"));
        repository = home.resolve("repositories/jclaw");
        FactoryHome.setHomeForTest(home);
        FactoryProcess.setRunnerForTest(runner);
        FactoryStatus.clearCache();
        Files.createDirectories(repository.resolve("logs"));
        Files.writeString(home.resolve("served.json"), """
                {"schema": 1, "repositories": [{"name": "jclaw", "board": "repositories/jclaw/board.json",
                                                "tickets": {"project": "JF"}}]}
                """);
    }

    @AfterEach
    void clearSeams() {
        FactoryHome.setHomeForTest(null);
        FactoryProcess.setRunnerForTest(null);
    }

    private static FactoryProcess.ExecResult ok(String output) {
        return new FactoryProcess.ExecResult(0, output, false);
    }

    private static final FactoryProcess.ExecResult TIMED_OUT = new FactoryProcess.ExecResult(-1, "", true);
    private static final FactoryProcess.ExecResult NOT_STARTED = new FactoryProcess.ExecResult(-1, "No such file", false);

    private static String launchdList(String pidLine) {
        return "{\n\t\"Label\" = \"com.jclaw.factory\";\n\t\"LastExitStatus\" = 0;\n" + pidLine + "};\n";
    }

    private static FactoryStatus.RepositoryView jclaw(FactoryStatus.StatusView s) {
        return s.repositories().getFirst();
    }

    private void board(String stories) throws Exception {
        board(stories, null);
    }

    private void board(String stories, String blockers) throws Exception {
        Files.writeString(repository.resolve("board.json"), """
                {"schema": 1, "updatedAt": "2026-10-05T09:12:44.120Z",
                 "harness": {"pid": 4242, "startedAt": "2026-10-05T08:00:01.002Z", "main": null},
                 "settings": {"FACTORY_MAX_PARALLEL": 2, "FACTORY_POLL_SECONDS": 120, "FACTORY_MODEL": "claude-opus-5-5"},
                 "stories": [%s]%s}
                """.formatted(stories, blockers == null ? "" : ", \"blockers\": [" + blockers + "]"));
    }

    private void boardListing(String... logs) throws Exception {
        var quoted = String.join(", ", Arrays.stream(logs).map(l -> "\"" + l.replace("\\", "\\\\") + "\"").toList());
        board("""
                {"key": "jclaw-JF-7", "summary": "s", "source": "jira", "autoMerge": false, "state": "review",
                 "since": "2026-10-05T08:31:40.007Z", "logs": [%s]},
                {"key": "jclaw-JF-8", "summary": "t", "source": "jira", "autoMerge": true, "state": "running",
                 "phase": "gate-1", "phaseStartedAt": "2026-10-05T09:10:02.311Z", "since": "2026-10-05T08:31:40.007Z",
                 "logs": ["jclaw-JF-8-implement.log"]}
                """.formatted(quoted));
    }

    // --- probes ---

    @Test
    void onMacItReportsTheHarnessGatewayAndRunningSandboxes() {
        runner.replies.put("launchctl list com.jclaw.factory", ok(launchdList("\t\"PID\" = 4242;\n")));
        runner.replies.put("docker ps", ok("""
                jclaw-factory-gateway-jclaw\trunning\tUp 3 hours
                sandcastle-a\trunning\tUp 12 minutes
                sandcastle-b\trunning\tUp About a minute
                sandcastle-c\texited\tExited (0) 2 hours ago
                postgres\trunning\tUp 2 days
                WARNING: a line docker printed on stderr\
                """));
        var clone = "/Users/op/.jclaw-factory/repositories/jclaw/clone";
        runner.replies.put("docker inspect", ok("/sandcastle-a\t" + clone + "/.sandcastle/worktrees/agent-jclaw-JF-7\t"
                + clone + "/.git\n/sandcastle-b\t/tmp/plan\n"));

        var s = FactoryStatus.read(MAC);

        assertTrue(s.supported());
        assertNull(s.reason());
        assertEquals(new FactoryStatus.HarnessView("running", 4242L), s.harness());
        assertEquals("running", s.gateway().state());
        assertEquals(List.of(new FactoryStatus.SandboxView("sandcastle-a", KEY, "12 minutes"),
                new FactoryStatus.SandboxView("sandcastle-b", null, "About a minute")), s.sandboxes());
        assertTrue(runner.calls.contains(List.of("docker", "inspect", "--format",
                "{{.Name}}{{range .Mounts}}\t{{.Source}}{{end}}", "sandcastle-a", "sandcastle-b")), runner.calls::toString);
    }

    @Test
    void aStoppedGatewayReportsItsStateAndAMissingOneIsAbsent() {
        runner.replies.put("docker ps", ok("jclaw-factory-gateway-jclaw\texited\tExited (0) 1 minute ago\n"));
        assertEquals("exited", FactoryStatus.read(MAC).gateway().state());
        runner.replies.put("docker ps", ok(""));
        var s = FactoryStatus.read(MAC);
        assertEquals("absent", s.gateway().state());
        assertEquals(List.of(), s.sandboxes());
        assertFalse(runner.ranPrefix("docker inspect"), "no sandbox, no inspect");
    }

    @Test
    void onlyTheGatewaysNamedAfterThisHomeCount() throws Exception {
        runner.replies.put("docker ps", ok("other-gateway-jclaw\trunning\tUp 3 hours\n"));
        assertEquals("absent", FactoryStatus.read(MAC).gateway().state());
        FactoryHome.setHomeForTest(Files.createDirectory(dir.resolve("other")));
        assertEquals("running", FactoryStatus.read(MAC).gateway().state());
    }

    @Test
    void theGatewaysOfSeveralRepositoriesReadAsPausedOnlyOnceNoneRuns() {
        runner.replies.put("docker ps", ok("""
                jclaw-factory-gateway-jclaw\texited\tExited (0) 1 minute ago
                jclaw-factory-gateway-ontology\trunning\tUp 3 hours
                """));
        assertEquals("running", FactoryStatus.read(MAC).gateway().state());

        FactoryStatus.clearCache();
        runner.replies.put("docker ps", ok("""
                jclaw-factory-gateway-jclaw\texited\tExited (0) 1 minute ago
                jclaw-factory-gateway-ontology\texited\tExited (0) 1 minute ago
                """));
        assertEquals("exited", FactoryStatus.read(MAC).gateway().state());
    }

    @Test
    void theHarnessIsStoppedWhenLaunchdHasNoPidOrNoAgentAndUnknownWhenLaunchctlFails() {
        runner.replies.put("launchctl", ok(launchdList("")));
        assertEquals(new FactoryStatus.HarnessView("stopped", null), FactoryStatus.read(MAC).harness());
        runner.replies.put("launchctl", new FactoryProcess.ExecResult(113, "Could not find service", false));
        assertEquals(new FactoryStatus.HarnessView("stopped", null), FactoryStatus.read(MAC).harness());
        runner.replies.put("launchctl", TIMED_OUT);
        assertEquals(new FactoryStatus.HarnessView("unknown", null), FactoryStatus.read(MAC).harness());
        runner.replies.put("launchctl", NOT_STARTED);
        assertEquals(new FactoryStatus.HarnessView("unknown", null), FactoryStatus.read(MAC).harness());
    }

    @Test
    void dockerThatTimesOutFailsOrIsMissingIsUnsupportedWithAReasonAndUnknownState() {
        runner.replies.put("docker ps", TIMED_OUT);
        var timedOut = FactoryStatus.read(MAC);
        assertFalse(timedOut.supported());
        assertTrue(timedOut.reason().contains("did not answer"), timedOut.reason());
        assertEquals("unknown", timedOut.gateway().state());
        assertNull(timedOut.sandboxes());

        runner.replies.put("docker ps", new FactoryProcess.ExecResult(1,
                "Cannot connect to the Docker daemon at unix:///var/run/docker.sock.\n", false));
        var down = FactoryStatus.read(MAC);
        assertFalse(down.supported());
        assertTrue(down.reason().contains("Cannot connect to the Docker daemon"), down.reason());

        runner.replies.put("docker ps", NOT_STARTED);
        assertTrue(FactoryStatus.read(MAC).reason().contains("not installed"));
    }

    @Test
    void anInspectThatTimesOutLeavesTheStoryUnknown() {
        runner.replies.put("docker ps", ok("sandcastle-a\trunning\tUp 1 second\n"));
        runner.replies.put("docker inspect", TIMED_OUT);
        assertEquals(List.of(new FactoryStatus.SandboxView("sandcastle-a", null, "1 second")),
                FactoryStatus.read(MAC).sandboxes());
    }

    @Test
    void offMacOsItIsUnsupportedAndProbesNothing() {
        var s = FactoryStatus.read("Linux");
        assertFalse(s.supported());
        assertTrue(s.reason().contains("only on macOS"), s.reason());
        assertEquals("stopped", s.harness().state());
        assertTrue(runner.calls.isEmpty(), runner.calls::toString);
    }

    @Test
    void probesAreReusedWithinTheTtlAndAskedAgainAfterItOrAClear() {
        var t0 = Instant.parse("2026-10-05T09:00:00Z");
        assertEquals(1, dockerPsCountAfterStatusAt(t0));
        assertEquals(1, dockerPsCountAfterStatusAt(t0.plusMillis(4999)), "within the TTL");
        assertEquals(2, dockerPsCountAfterStatusAt(t0.plusSeconds(5)), "at the TTL");
        assertEquals(2, dockerPsCountAfterStatusAt(t0.plusSeconds(6)));
        FactoryStatus.clearCache();
        assertEquals(3, dockerPsCountAfterStatusAt(t0.plusSeconds(6)), "after a clear");
    }

    private long dockerPsCountAfterStatusAt(Instant at) {
        AppClock.runWith(Clock.fixed(at, ZoneOffset.UTC), () -> FactoryStatus.current(MAC));
        return runner.calls.stream().filter(c -> String.join(" ", c).startsWith("docker ps")).count();
    }

    @Test
    void installedNeedsTheHomeAndTheCheckoutsRunSh() {
        assertTrue(FactoryStatus.read("Linux").installed(), "the checkout carries .sandcastle/run.sh");
        FactoryHome.setHomeForTest(home.resolve("missing"));
        assertFalse(FactoryStatus.read("Linux").installed());
    }

    // --- board ---

    @Test
    void theBoardIsParsedWithItsStoriesAndSettings() throws Exception {
        boardListing("jclaw-JF-7-implement.log");
        var s = FactoryStatus.read("Linux");
        assertNull(jclaw(s).boardReason());
        var board = jclaw(s).board();
        assertEquals(1, board.schema());
        assertEquals(4242L, board.harness().pid());
        assertEquals(new FactoryStatus.BoardSettings(2, 120, "claude-opus-5-5"), board.settings());
        assertEquals(2, board.stories().size());
        var running = board.stories().get(1);
        assertEquals("running", running.state());
        assertEquals("gate-1", running.phase());
        assertTrue(running.autoMerge());
        assertEquals(List.of("jclaw-JF-7-implement.log"), board.stories().getFirst().logs());
    }

    @Test
    void aWaitingStorysBlockersAndTheStoriesTheFactoryWillNotBuildAreParsed() throws Exception {
        board("""
                {"key": "jclaw-JF-1346", "summary": "Graph population", "source": "jira", "autoMerge": false,
                 "state": "waiting", "reason": "blocked by jclaw-JF-1380 (To Do)", "blockedBy": ["jclaw-JF-1380"],
                 "since": "2026-10-05T08:31:40.007Z", "logs": []}
                """, """
                {"key": "jclaw-JF-1380", "summary": "Certify under schema v3", "status": "To Do",
                 "reason": "labelled no-afk", "blockedBy": ["jclaw-JF-1377", "jclaw-JF-1378"]},
                {"key": "jclaw-JF-1377", "summary": "Must-not-write strata", "status": "In Progress",
                 "reason": "labelled no-afk", "blockedBy": []}
                """);
        var s = FactoryStatus.read("Linux");
        assertNull(jclaw(s).boardReason());
        assertEquals(List.of("jclaw-JF-1380"), jclaw(s).board().stories().getFirst().blockedBy());
        assertEquals(List.of(
                new FactoryStatus.BoardBlocker("jclaw-JF-1380", "JF-1380", "jclaw", "Certify under schema v3", "To Do", "labelled no-afk",
                        List.of("jclaw-JF-1377", "jclaw-JF-1378")),
                new FactoryStatus.BoardBlocker("jclaw-JF-1377", "JF-1377", "jclaw", "Must-not-write strata", "In Progress",
                        "labelled no-afk", List.of())), jclaw(s).board().blockers());
    }

    @Test
    void aBoardFromAFactoryWithoutBlockersReadsThemAsEmpty() throws Exception {
        boardListing("jclaw-JF-7-implement.log");
        var board = jclaw(FactoryStatus.read("Linux")).board();
        assertEquals(List.of(), board.blockers());
        assertEquals(List.of(List.of(), List.of()), board.stories().stream().map(FactoryStatus.BoardStory::blockedBy).toList());

        board("", "{\"key\": \"jclaw-JF-1380\"}");
        assertEquals(List.of(new FactoryStatus.BoardBlocker("jclaw-JF-1380", "JF-1380", "jclaw", null, null, null, List.of())),
                jclaw(FactoryStatus.read("Linux")).board().blockers());
    }

    @Test
    void aBlockerWithoutAKeyMakesTheBoardUnreadableWithAReason() throws Exception {
        for (var blockers : List.of("{\"summary\": \"x\", \"reason\": \"labelled no-afk\", \"blockedBy\": []}", "null")) {
            board("", blockers);
            var s = FactoryStatus.read("Linux");
            assertNull(jclaw(s).board(), blockers);
            assertEquals("board.json has a blocker without a key.", jclaw(s).boardReason(), blockers);
        }
    }

    @Test
    void anAbsentUnreadableOrForeignBoardIsNullWithAReason() throws Exception {
        assertNull(jclaw(FactoryStatus.read("Linux")).board());
        assertTrue(jclaw(FactoryStatus.read("Linux")).boardReason().contains("no board.json"));

        Files.writeString(repository.resolve("board.json"), "{not json");
        assertNull(jclaw(FactoryStatus.read("Linux")).board());
        assertTrue(jclaw(FactoryStatus.read("Linux")).boardReason().contains("not valid JSON"));

        Files.writeString(repository.resolve("board.json"), "{\"schema\": 2, \"stories\": []}");
        assertTrue(jclaw(FactoryStatus.read("Linux")).boardReason().contains("schema 2"));

        Files.writeString(repository.resolve("board.json"), "{\"schema\": 1}");
        assertTrue(jclaw(FactoryStatus.read("Linux")).boardReason().contains("without a key or logs"));

        Files.writeString(repository.resolve("board.json"), "{\"schema\": 1, \"stories\": [{\"key\": \"jclaw-JF-1\"}]}");
        assertTrue(jclaw(FactoryStatus.read("Linux")).boardReason().contains("without a key or logs"));
    }

    // --- logs ---

    @Test
    void aListedLogIsServedWhole() throws Exception {
        boardListing("jclaw-JF-7-implement.log");
        Files.writeString(repository.resolve("logs/jclaw-JF-7-implement.log"), "line one\nline two\n");
        var view = FactoryStatus.log(KEY, "jclaw-JF-7-implement.log");
        assertEquals("line one\nline two\n", view.text());
        assertEquals(18, view.size());
        assertFalse(view.truncated());
        assertEquals(Files.getLastModifiedTime(repository.resolve("logs/jclaw-JF-7-implement.log")).toInstant(), view.modifiedAt());
    }

    @Test
    void aLogOfExactlyTheCapIsWholeAndOneByteMoreIsItsTail() throws Exception {
        boardListing("jclaw-JF-7-a.log", "jclaw-JF-7-b.log");
        var cap = FactoryStatus.LOG_TAIL_BYTES;
        Files.write(repository.resolve("logs/jclaw-JF-7-a.log"), ("x".repeat(cap - 1) + "y").getBytes(StandardCharsets.UTF_8));
        Files.write(repository.resolve("logs/jclaw-JF-7-b.log"), ("z" + "x".repeat(cap - 1) + "y").getBytes(StandardCharsets.UTF_8));

        var exact = FactoryStatus.log(KEY, "jclaw-JF-7-a.log");
        assertFalse(exact.truncated());
        assertEquals(cap, exact.text().length());

        var over = FactoryStatus.log(KEY, "jclaw-JF-7-b.log");
        assertTrue(over.truncated());
        assertEquals(cap + 1L, over.size());
        assertEquals(cap, over.text().length());
        assertFalse(over.text().contains("z"));
        assertTrue(over.text().endsWith("y"));
    }

    @Test
    void aTailCutInsideAUtf8CharacterDropsItsFragment() throws Exception {
        boardListing("jclaw-JF-7-a.log");
        var cap = FactoryStatus.LOG_TAIL_BYTES;
        // "é" is two bytes; the cut lands on its second byte.
        Files.write(repository.resolve("logs/jclaw-JF-7-a.log"), ("é" + "x".repeat(cap - 1)).getBytes(StandardCharsets.UTF_8));
        var view = FactoryStatus.log(KEY, "jclaw-JF-7-a.log");
        assertTrue(view.truncated());
        assertEquals("x".repeat(cap - 1), view.text());
    }

    @Test
    void aNameTheStoryDoesNotListIsRefused() throws Exception {
        boardListing("jclaw-JF-7-implement.log");
        Files.writeString(repository.resolve("logs/jclaw-JF-7-implement.log"), "x");
        Files.writeString(repository.resolve("logs/jclaw-JF-7-other.log"), "x");
        Files.writeString(repository.resolve("logs/jclaw-JF-8-implement.log"), "x");
        assertNull(FactoryStatus.log(KEY, "jclaw-JF-7-other.log"), "on disk, not on the board");
        assertNull(FactoryStatus.log(KEY, "jclaw-JF-8-implement.log"), "another story's log");
        assertNull(FactoryStatus.log("jclaw-JF-9", "jclaw-JF-7-implement.log"), "a story the board does not hold");
        assertNotNull(FactoryStatus.log("jclaw-JF-8", "jclaw-JF-8-implement.log"), "its own story still reads it");
    }

    @Test
    void aListedNameThatLeavesTheLogsDirectoryIsRefused() throws Exception {
        Files.writeString(home.resolve(".env"), "ANTHROPIC_API_KEY=sk-test");
        Files.writeString(home.resolve("jira.env"), "JIRA_PERSONAL_TOKEN=t");
        Files.writeString(repository.resolve("logs/.env"), "x");
        Files.writeString(repository.resolve("logs/settings.env"), "x");
        Files.writeString(repository.resolve("logs/..."), "x");
        Files.createDirectories(repository.resolve("logs/jclaw-JF-7-dir"));
        Files.writeString(repository.resolve("logs/jclaw-JF-7-dir/a.log"), "x");
        Files.createSymbolicLink(repository.resolve("logs/jclaw-JF-7-link.log"), home.resolve(".env"));
        var refused = List.of("../../../.env", "../../../jira.env", "../board.json", ".env", "settings.env", "jira.env",
                "github.env", ".", "..", "...", "jclaw-JF-7-dir/a.log", "jclaw-JF-7-dir\\a.log", "jclaw-JF-7-dir",
                "jclaw-JF-7-link.log", "/etc/passwd", "");
        boardListing(refused.toArray(String[]::new));
        for (var name : refused) assertNull(FactoryStatus.log(KEY, name), name);
    }

    @Test
    void aListedLogMissingOnDiskOrWithNoBoardIsRefused() throws Exception {
        assertNull(FactoryStatus.log(KEY, "jclaw-JF-7-implement.log"), "no board");
        boardListing("jclaw-JF-7-implement.log");
        assertNull(FactoryStatus.log(KEY, "jclaw-JF-7-implement.log"), "not on disk");
    }

    // --- home ---

    @Test
    void theHomeIsTheFactoryHomeConfigKeyWithTildeExpanded() {
        FactoryHome.setHomeForTest(null);
        try {
            ConfigService.set(FactoryHome.HOME_KEY, home.toString());
            assertEquals(home, FactoryHome.home());
            ConfigService.set(FactoryHome.HOME_KEY, "~/factory-elsewhere");
            assertEquals(Path.of(System.getProperty("user.home"), "factory-elsewhere"), FactoryHome.home());
        } finally {
            ConfigService.delete(FactoryHome.HOME_KEY);
        }
        if (System.getenv("FACTORY_HOME") == null) {
            assertEquals(Path.of(System.getProperty("user.home"), ".jclaw-factory"), FactoryHome.home());
        }
    }
}
