import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.factory.FactoryHome;
import services.factory.FactoryProcess;
import services.factory.FactoryStatus;
import services.factory.FactoryStatus.BoardStory;
import services.factory.FactoryStatus.RepositoryView;
import services.factory.FactoryStatus.StatusView;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * The repositories on the Software Factory page (JF-1765), read from a temporary factory home laid out as
 * {@code .sandcastle/multi/contract.ts} says: {@code served.json}, and a board and logs for each repository.
 */
class FactoryRepositoriesTest extends UnitTest {

    private static final String GIT_REMOTE = "git remote get-url github";

    @TempDir
    Path home;

    private final ApiFactoryControllerTest.FakeRunner runner = new ApiFactoryControllerTest.FakeRunner();

    @BeforeEach
    void setup() {
        FactoryHome.setHomeForTest(home);
        FactoryProcess.setRunnerForTest(runner);
    }

    @AfterEach
    void clearSeams() {
        FactoryHome.setHomeForTest(null);
        FactoryProcess.setRunnerForTest(null);
    }

    private static StatusView read() {
        // Off macOS nothing is probed, so every command the runner records is one the boards asked for.
        return FactoryStatus.read("Linux");
    }

    private static RepositoryView repository(String name) {
        return read().repositories().stream().filter(r -> r.name().equals(name)).findFirst().orElseThrow();
    }

    private static List<String> names(StatusView s) {
        return s.repositories().stream().map(RepositoryView::name).toList();
    }

    private void served(String... entries) throws Exception {
        Files.writeString(home.resolve("served.json"), """
                {"schema": 1, "updatedAt": "2026-12-31T09:00:00.000Z", "repositories": [%s]}
                """.formatted(String.join(", ", entries)));
    }

    private static String github(String name, String repository) {
        return """
                {"name": "%s", "board": "repositories/%s/board.json", "tickets": {"source": "github", "repository": "%s"}}
                """.formatted(name, name, repository);
    }

    private static String jira(String name, String project) {
        return """
                {"name": "%s", "board": "repositories/%s/board.json", "tickets": {"source": "jira", "project": "%s"}}
                """.formatted(name, name, project);
    }

    private static String story(String key, String state) {
        return """
                {"key": "%s", "summary": "s", "source": "%s", "autoMerge": false, "state": "%s",
                 "since": "2026-12-31T08:00:00.000Z", "logs": ["%s-implement.log"]}
                """.formatted(key, key.contains("GH-") ? "github" : "jira", state, key);
    }

    private static String blocker(String key) {
        return "{\"key\": \"%s\", \"summary\": \"b\", \"status\": \"To Do\", \"reason\": \"labelled no-afk\", \"blockedBy\": []}"
                .formatted(key);
    }

    private static String board(List<String> stories, List<String> blockers) {
        return """
                {"schema": 1, "updatedAt": "2026-12-31T09:00:00.000Z",
                 "harness": {"pid": 1, "startedAt": "2026-12-31T08:00:00.000Z", "main": null},
                 "stories": [%s], "blockers": [%s]}
                """.formatted(String.join(", ", stories), String.join(", ", blockers));
    }

    private void checkoutBoard(String... stories) throws Exception {
        Files.writeString(home.resolve("board.json"), board(List.of(stories), List.of()));
    }

    private void repositoryBoard(String name, List<String> stories, List<String> blockers) throws Exception {
        var folder = Files.createDirectories(home.resolve("repositories").resolve(name));
        Files.writeString(folder.resolve("board.json"), board(stories, blockers));
    }

    private void jiraEnv(String url) throws Exception {
        Files.writeString(home.resolve("jira.env"), "JIRA_URL=" + url + "\nJIRA_PERSONAL_TOKEN=made-up\n");
    }

    private static List<String> links(RepositoryView r) {
        return r.board().stories().stream().map(BoardStory::url).toList();
    }

    @Test
    void withoutAListTheOnlyRepositoryIsThisCheckouts() throws Exception {
        checkoutBoard(story("JF-7", "review"));
        var s = read();
        assertEquals(List.of("jclaw"), names(s));
        assertNull(s.repositoriesReason());
        var shown = s.repositories().getFirst().board().stories().getFirst();
        assertEquals(List.of("JF-7", "JF-7", "jclaw"), List.of(shown.key(), shown.ticket(), shown.repository()));
    }

    @Test
    void twoRepositoriesIssuesWithOneNumberBothShowEachWithItsRepositoryAndItsLink() throws Exception {
        served(github("tool", "acme/tool"), github("site", "acme/site.io"));
        repositoryBoard("tool", List.of(story("tool-GH-15", "review")), List.of());
        repositoryBoard("site", List.of(story("site-GH-15", "review")), List.of());

        var stories = read().repositories().stream().filter(r -> r.board() != null)
                .flatMap(r -> r.board().stories().stream()).toList();
        assertEquals(List.of("tool-GH-15", "site-GH-15"), stories.stream().map(BoardStory::key).toList());
        assertEquals(List.of("tool", "site"), stories.stream().map(BoardStory::repository).toList());
        assertEquals(List.of("GH-15", "GH-15"), stories.stream().map(BoardStory::ticket).toList());
        assertEquals(List.of("https://github.com/acme/tool/issues/15", "https://github.com/acme/site.io/issues/15"),
                stories.stream().map(BoardStory::url).toList());
    }

    @Test
    void theCheckoutsOwnBoardComesFirstUntilTheListNamesIt() throws Exception {
        checkoutBoard(story("JF-7", "review"));
        repositoryBoard("shop", List.of(story("shop-LF-5", "running")), List.of());
        repositoryBoard("jclaw", List.of(story("jclaw-JF-8", "running")), List.of());

        served(jira("shop", "LF"));
        assertEquals(List.of("jclaw", "shop"), names(read()));
        assertEquals("JF-7", repository("jclaw").board().stories().getFirst().key());

        served(jira("shop", "LF"), jira("jclaw", "JF"));
        assertEquals(List.of("shop", "jclaw"), names(read()));
        var moved = repository("jclaw").board().stories();
        assertEquals(List.of("jclaw-JF-8"), moved.stream().map(BoardStory::key).toList());
        assertEquals("JF-8", moved.getFirst().ticket());
    }

    @Test
    void aRefusedRepositoryHasItsReasonAndNoBoard() throws Exception {
        checkoutBoard();
        repositoryBoard("shop", List.of(story("shop-LF-5", "running")), List.of());
        served(jira("shop", "LF"), "{\"name\": \"tool\", \"refused\": \".software-factory.json on main: check is missing\"}");
        assertEquals(new RepositoryView("tool", ".software-factory.json on main: check is missing", null, null),
                repository("tool"));
        assertNull(repository("shop").refused());
        assertEquals(1, repository("shop").board().stories().size(), "the others are served");
    }

    @Test
    void aRepositoryWithoutAReadableBoardSaysWhyAndTheOthersShow() throws Exception {
        checkoutBoard(story("JF-7", "review"));
        served(jira("shop", "LF"), github("tool", "acme/tool"));
        repositoryBoard("tool", List.of(), List.of());
        Files.writeString(home.resolve("repositories/tool/board.json"), "{not json");

        assertEquals(new RepositoryView("shop", null, null, "The factory has written no board.json yet."), repository("shop"));
        assertEquals(new RepositoryView("tool", null, null, "board.json is not valid JSON."), repository("tool"));
        assertEquals(1, repository("jclaw").board().stories().size());
    }

    @Test
    void aListThatCannotBeReadSaysWhyAndTheCheckoutsBoardStillShows() throws Exception {
        checkoutBoard(story("JF-7", "review"));
        var incomplete = "served.json has a repository without a name, or with neither a board nor a reason.";
        for (var c : List.of(
                List.of("{not json", "served.json is not valid JSON."),
                List.of("", "served.json is empty."),
                List.of("{\"schema\": 2, \"repositories\": []}", "served.json has schema 2; JClaw reads schema 1."),
                List.of("{\"schema\": 1, \"repositories\": [{\"board\": \"b.json\"}]}", incomplete),
                List.of("{\"schema\": 1, \"repositories\": [{\"name\": \"shop\"}]}", incomplete),
                List.of("{\"schema\": 1, \"repositories\": [null]}", incomplete))) {
            Files.writeString(home.resolve("served.json"), c.getFirst());
            var s = read();
            assertEquals(c.getLast(), s.repositoriesReason());
            assertEquals(List.of("jclaw"), names(s), c.getFirst());
            assertEquals(1, s.repositories().getFirst().board().stories().size(), c.getFirst());
        }
        Files.writeString(home.resolve("served.json"), "{\"schema\": 1}");
        assertNull(read().repositoriesReason(), "a list of none");
        assertEquals(List.of("jclaw"), names(read()));
    }

    @Test
    void aFileOfExactlyTheCapIsReadAndOneByteMoreIsNot() throws Exception {
        var cap = 4 * 1024 * 1024;
        var text = board(List.of(), List.of());
        Files.writeString(home.resolve("board.json"), text + " ".repeat(cap - text.length()));
        assertNull(repository("jclaw").boardReason());
        Files.writeString(home.resolve("board.json"), text + " ".repeat(cap - text.length() + 1));
        assertEquals("board.json is larger than 4 MB.", repository("jclaw").boardReason());
    }

    @Test
    void aBlockerNamesItsRepositoryAndOneAnotherBoardHoldsIsNotOutside() throws Exception {
        checkoutBoard(story("JF-7", "review"));
        served(jira("shop", "LF"), jira("tool", "TL"));
        repositoryBoard("shop", List.of(story("shop-LF-5", "waiting")),
                List.of(blocker("JF-7"), blocker("tool-TL-3"), blocker("tool-TL-4"), blocker("OPS-9")));
        repositoryBoard("tool", List.of(story("tool-TL-3", "running")), List.of());

        assertEquals(List.of(
                new FactoryStatus.BoardBlocker("tool-TL-4", "TL-4", "tool", "b", "To Do", "labelled no-afk", List.of()),
                new FactoryStatus.BoardBlocker("OPS-9", "OPS-9", null, "b", "To Do", "labelled no-afk", List.of())),
                repository("shop").board().blockers());
    }

    @Test
    void aJiraStoryLinksToTheTicketOnTheConfiguredJiraWithoutTheAddressesCredentials() throws Exception {
        served(jira("shop", "LF"));
        repositoryBoard("shop", List.of(story("shop-LF-5", "review")), List.of());
        checkoutBoard(story("JF-7", "review"));
        assertEquals(Arrays.asList((String) null), links(repository("shop")), "no jira.env");
        for (var c : List.of(
                List.of("https://jira.example.com", "https://jira.example.com/browse/LF-5"),
                List.of("https://jira.example.com:8443/jira//", "https://jira.example.com:8443/jira/browse/LF-5"),
                List.of("https://bot:hunter2@jira.example.com/", "https://jira.example.com/browse/LF-5"))) {
            jiraEnv(c.getFirst());
            assertEquals(List.of(c.getLast()), links(repository("shop")));
        }
        assertEquals(List.of("https://jira.example.com/browse/JF-7"), links(repository("jclaw")));
        for (var bad : List.of("javascript:alert(1)", "jira.example.com", "")) {
            jiraEnv(bad);
            assertEquals(Arrays.asList((String) null), links(repository("shop")), bad);
        }
        assertTrue(runner.calls.isEmpty(), "git is asked only for an issue: " + runner.calls);
    }

    @Test
    void theCheckoutsOwnIssueLinksToTheRepositoryItsFactoryReads() throws Exception {
        checkoutBoard(story("GH-15", "review"));
        for (var c : List.of(
                List.of("git@github.com:acme/app.git\n", "https://github.com/acme/app/issues/15"),
                List.of("https://bot:hunter2@github.com/acme/app.io\n", "https://github.com/acme/app.io/issues/15"))) {
            runner.replies.put(GIT_REMOTE, new FactoryProcess.ExecResult(0, c.getFirst(), false));
            assertEquals(List.of(c.getLast()), links(repository("jclaw")));
        }
        for (var none : List.of(new FactoryProcess.ExecResult(2, "error: No such remote 'github'\n", false),
                new FactoryProcess.ExecResult(0, "git@git.example.com:acme/app.git\n", false),
                new FactoryProcess.ExecResult(0, "https://github.com/acme/a\"b\n", false))) {
            runner.replies.put(GIT_REMOTE, none);
            assertEquals(Arrays.asList((String) null), links(repository("jclaw")), none.output());
        }
        runner.calls.clear();
        Files.writeString(home.resolve("github.env"), "GITHUB_TOKEN=made-up\nGITHUB_REPO=acme/other\n");
        assertEquals(List.of("https://github.com/acme/other/issues/15"), links(repository("jclaw")));
        assertTrue(runner.calls.isEmpty(), runner.calls::toString);
    }

    @Test
    void aStorysLogComesFromItsOwnRepositorysFolder() throws Exception {
        checkoutBoard(story("GH-15", "review"));
        served(github("tool", "acme/tool"), github("site", "acme/site"));
        for (var name : List.of("tool", "site")) {
            repositoryBoard(name, List.of(story(name + "-GH-15", "review")), List.of());
            Files.createDirectories(home.resolve("repositories/" + name + "/logs"));
        }
        Files.createDirectories(home.resolve("logs"));
        Files.writeString(home.resolve("logs/GH-15-implement.log"), "checkout");
        Files.writeString(home.resolve("repositories/tool/logs/tool-GH-15-implement.log"), "tool");
        Files.writeString(home.resolve("repositories/site/logs/site-GH-15-implement.log"), "site");
        // A name another repository's board lists, lying in this one's folder.
        Files.writeString(home.resolve("logs/site-GH-15-implement.log"), "wrong folder");

        assertEquals("checkout", FactoryStatus.log("GH-15", "GH-15-implement.log").text());
        assertEquals("tool", FactoryStatus.log("tool-GH-15", "tool-GH-15-implement.log").text());
        assertEquals("site", FactoryStatus.log("site-GH-15", "site-GH-15-implement.log").text());
        assertNull(FactoryStatus.log("tool-GH-15", "site-GH-15-implement.log"), "another story's log");
        assertNull(FactoryStatus.log("shop-GH-15", "tool-GH-15-implement.log"), "a story no board holds");

        served("{\"name\": \"tool\", \"refused\": \"check is missing\"}", github("site", "acme/site"));
        assertNull(FactoryStatus.log("tool-GH-15", "tool-GH-15-implement.log"), "a refused repository has no board");
        assertEquals("site", FactoryStatus.log("site-GH-15", "site-GH-15-implement.log").text());
    }
}
