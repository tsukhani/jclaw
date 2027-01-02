import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import jobs.SearchIndexRebuildJob;
import models.Conversation;
import models.Memory;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationService;
import services.NotificationBus;
import services.Tx;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;
import services.search.MessageSearch;
import services.search.MessageSearchRepository;
import services.search.MessageSearchTestHooks;
import services.search.SearchIndexRebuild;
import services.search.SearchIndexState;
import utils.AppClock;
import utils.GsonHolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.ObjIntConsumer;
import java.util.stream.IntStream;

/**
 * JF-900 over HTTP: the state route, what a search says beside its results while the index is short, and the deletes by
 * text search that wait for it.
 */
class SearchIndexRebuildApiTest extends FunctionalTest {

    private static final String REBUILDING = "The search index is still being rebuilt, so matches can be missing here. "
            + "Search again later before you say that something does not exist.";
    private static final String INCOMPLETE = "The search index is incomplete, so matches can be missing here. Do not take "
            + "an empty result as proof that something does not exist.";
    private static final String REFUSED = "The search index is still being rebuilt, so this delete could take more than the "
            + "list shows. Try again when it ends.";

    private Runnable unsubscribe = () -> { };
    private Map<String, Http.Cookie> session;

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        var login = POST("/api/auth/login", "application/json", """
                {"username":"admin","password":"changeme"}""");
        assertIsOk(login);
        session = login.cookies;
    }

    @AfterEach
    void teardown() {
        unsubscribe.run();
        MessageSearchTestHooks.setRepository(null);
        LuceneTestIndex.release();
        clearCookies();
    }

    // ─── the state route ───

    @Test
    void theStateRouteAnswersWhileTheRebuildIsHeldAndSaysHowFarItHasGot() throws Exception {
        seedConversation("statetoken", 3);
        LuceneIndexer.wipeForTest();
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        start(2, (_, rows) -> {
            if (rows == 1) {
                reached.countDown();
                awaitOpened(release);
            }
        });
        new SearchIndexRebuildJob().startIn(List.of());
        assertTrue(reached.await(30, TimeUnit.SECONDS), "the rebuild never came to its second page");

        var held = stateJson();
        release.countDown();

        assertEquals("REBUILDING", held.get("phase").getAsString());
        assertEquals("""
                [{"scope":"CONVERSATION_MESSAGE","rows":3,"indexed":2,"done":false}]""", held.get("scopes").toString());
        assertEquals(held.get("startedAt").getAsString(),
                Instant.parse(held.get("startedAt").getAsString()).toString());
        for (var absent : List.of("finishedAt", "tookSeconds", "secondsLeft", "error", "memoryError")) {
            assertTrue(held.get(absent).isJsonNull(), absent + " in " + held);
        }
        AwaitFixture.await().untilAsserted(() -> assertEquals("FINISHED", stateJson().get("phase").getAsString()));
    }

    @Test
    void theEventCarriesWhatTheRouteAnswers() throws Exception {
        seedConversation("eventroutetoken", 2);
        LuceneIndexer.wipeForTest();
        var events = new ArrayList<Map<String, Object>>();
        unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (type.equals("search.index")) events.add(data);
        });

        start(10, (_, _) -> { });
        SearchIndexRebuild.rebuildHereForTest();

        assertEquals(stateJson(), JsonParser.parseString(GsonHolder.GSON.toJson(events.getLast())));
    }

    @Test
    void anAgentCannotReadTheStateRoute() {
        long agentId = Tx.run(() -> AgentService.create("search-state-agent", "openrouter", "gpt-4.1").id);

        var resp = asAgent(agentId, "/api/search/index");

        assertEquals(403, resp.status.intValue(), getContent(resp));
    }

    @Test
    void theStateRouteNeedsASignIn() {
        clearCookies();

        assertEquals(401, GET("/api/search/index").status.intValue());
    }

    // ─── what a search says beside its results ───

    @Test
    void everySearchOfAPartStillFillingSaysMatchesCanBeMissing() throws Exception {
        seedEveryPart("notetoken");
        LuceneIndexer.wipeForTest();
        start(10, (_, _) -> { });

        for (var search : SEARCHES) {
            assertEquals(REBUILDING, noteOn(search + "?q=notetoken"), search);
        }

        SearchIndexRebuild.rebuildHereForTest();
        for (var search : SEARCHES) {
            assertNull(noteOn(search + "?q=notetoken"), search);
        }
    }

    @Test
    void aListWithNoTextSearchSaysNothingAboutTheIndex() throws Exception {
        seedEveryPart("listtoken");
        LuceneIndexer.wipeForTest();
        start(10, (_, _) -> { });

        for (var list : List.of("/api/conversations", "/api/conversations/groups", "/api/subagent-runs", "/api/tasks")) {
            assertNull(noteOn(list), list);
            assertNull(noteOn(list + "?q="), list + " with an empty q");
        }
    }

    /** Tasks go before the messages, so their searches are whole while the messages still fill. */
    @Test
    void aSearchOfAPartAlreadyWholeSaysNothing() throws Exception {
        seedEveryPart("wholetoken");
        LuceneIndexer.wipeForTest();
        var during = new ArrayList<String>();
        start(10, (scope, _) -> {
            if (scope == Scope.CONVERSATION_MESSAGE) {
                during.add(Objects.toString(noteOn("/api/tasks?q=wholetoken")));
                during.add(Objects.toString(noteOn("/api/conversations?q=wholetoken")));
            }
        });

        SearchIndexRebuild.rebuildHereForTest();

        assertEquals(List.of("null", REBUILDING), during);
    }

    @Test
    void afterAFailedRebuildASearchOfThePartLeftShortSaysTheIndexIsIncomplete() throws Exception {
        seedEveryPart("failednotetoken");
        failTheMessagesRebuild();

        assertEquals(INCOMPLETE, noteOn("/api/conversations?q=failednotetoken"));
        assertEquals(INCOMPLETE, noteOn("/api/subagent-runs?q=failednotetoken"));
        assertNull(noteOn("/api/tasks?q=failednotetoken"));
    }

    // ─── deletes by text search ───

    @Test
    void aDeleteOfConversationsByTextIsRefusedWhileTheirPartFills() throws Exception {
        long conversation = seedConversation("deletetoken", 2);
        LuceneIndexer.wipeForTest();
        start(10, (_, _) -> { });
        var delete = """
                {"filter":{"q":"deletetoken"}}""";

        assertRefused(delete("/api/conversations", delete));
        assertTrue(Tx.run(() -> Conversation.findById(conversation) != null));

        SearchIndexRebuild.rebuildHereForTest();
        assertDeleted(1, delete("/api/conversations", delete));
        assertTrue(Tx.run(() -> Conversation.findById(conversation) == null));
    }

    @Test
    void aDeleteOfConversationsWithNoTextSearchGoesThroughDuringTheRebuild() throws Exception {
        long byId = seedConversation("byidtoken", 1);
        seedConversation("byfiltertoken", 1);
        LuceneIndexer.wipeForTest();
        start(10, (_, _) -> { });

        assertDeleted(1, delete("/api/conversations", "{\"ids\":[" + byId + "]}"));
        assertDeleted(1, delete("/api/conversations", """
                {"filter":{"channel":"web"}}"""));
    }

    @Test
    void aDeleteOfSubagentRunsByTextIsRefusedWhileEitherPartItSearchesFills() throws Exception {
        long run = seedSubagentRun("runtoken");
        LuceneIndexer.wipeForTest();
        var whileOnlyMessagesFill = new ArrayList<Http.Response>();
        var delete = """
                {"filter":{"q":"runtoken"}}""";
        start(10, (scope, _) -> {
            if (scope == Scope.CONVERSATION_MESSAGE) whileOnlyMessagesFill.add(delete("/api/subagent-runs", delete));
        });

        assertRefused(delete("/api/subagent-runs", delete));
        SearchIndexRebuild.rebuildHereForTest();
        assertEquals(1, whileOnlyMessagesFill.size());
        assertRefused(whileOnlyMessagesFill.getFirst());
        assertTrue(Tx.run(() -> SubagentRun.findById(run) != null));

        assertDeleted(1, delete("/api/subagent-runs", delete));
        assertTrue(Tx.run(() -> SubagentRun.findById(run) == null));
    }

    @Test
    void aDeleteOfSubagentRunsWithNoTextSearchGoesThroughDuringTheRebuild() throws Exception {
        seedSubagentRun("runfiltertoken");
        LuceneIndexer.wipeForTest();
        start(10, (_, _) -> { });

        assertDeleted(1, delete("/api/subagent-runs", """
                {"filter":{"status":"COMPLETED"}}"""));
    }

    /** Nothing fills any more, so the list and the delete see the same rows, and waiting would never end. */
    @Test
    void aDeleteByTextGoesThroughAfterAFailedRebuild() throws Exception {
        seedEveryPart("failedtoken");
        failTheMessagesRebuild();

        assertDeleted(0, delete("/api/conversations", """
                {"filter":{"q":"failedtoken"}}"""));
    }

    /** The index still answers, with the text rows had when the write failed. */
    @Test
    void aDeleteByTextIsRefusedOnAnIndexThatMissedChangesUntilItIsRepaired() throws Exception {
        long conversation = seedConversation("oldtexttoken", 1);
        long run = seedSubagentRun("oldtexttoken");
        start(10, (_, _) -> { });
        SearchIndexRebuild.rebuildHereForTest();
        LuceneFaults.failAWrite(Scope.CONVERSATION_MESSAGE, () -> Tx.run(() -> {
            Message m = Message.find("conversation.id = ?1", conversation).first();
            m.content = "newtext";
            m.save();
        }));
        var delete = """
                {"filter":{"q":"oldtexttoken"}}""";

        assertMissedChanges(delete("/api/conversations", delete));
        assertMissedChanges(delete("/api/subagent-runs", delete));

        repair((_, _) -> {
            throw new IllegalStateException("no space left");
        });
        awaitPhase(SearchIndexState.Phase.FAILED);
        assertMissedChanges(delete("/api/conversations", delete));
        assertTrue(Tx.run(() -> Conversation.findById(conversation) != null));

        AppClock.runWith(Clock.offset(Clock.systemUTC(), Duration.ofSeconds(70)), () -> repair((_, _) -> { }));
        awaitPhase(SearchIndexState.Phase.FINISHED);
        assertDeleted(0, delete("/api/conversations", delete));
        assertDeleted(1, delete("/api/subagent-runs", delete));
        assertTrue(Tx.run(() -> Conversation.findById(conversation) != null && SubagentRun.findById(run) == null));
    }

    /** The list answers a search that fails with every run, and a delete that did so would take them all. */
    @Test
    void aDeleteOfSubagentRunsWhoseSearchFailsDeletesNothing() {
        long run = seedSubagentRun("unsearchabletoken");
        MessageSearchTestHooks.setRepository(new MessageSearchRepository() {
            @Override
            public void init() {
                // Nothing to open.
            }

            @Override
            public List<TaskRunMessage> search(String query, int limit) throws IOException {
                throw new IOException("unreadable");
            }

            @Override
            public List<Long> searchIds(Scope scope, String query, int limit) throws IOException {
                throw new IOException("unreadable");
            }

            @Override
            public String dialectName() {
                return "lucene";
            }
        });

        var refused = delete("/api/subagent-runs", """
                {"filter":{"q":"anothertoken"}}""");

        assertEquals(503, refused.status.intValue(), getContent(refused));
        assertTrue(getContent(refused).contains("the scope of this delete cannot be resolved"), getContent(refused));
        assertTrue(Tx.run(() -> SubagentRun.findById(run) != null));
    }

    /** The search a delete makes can be the first to have the waiting rows written. */
    @Test
    void aDeleteWhoseOwnSearchMeetsTheFailedWriteIsRefused() throws Exception {
        long conversation = seedConversation("ownsearchtoken", 1);
        long run = seedSubagentRun("ownsearchtoken");
        start(10, (_, _) -> { });
        SearchIndexRebuild.rebuildHereForTest();
        GET("/api/conversations?q=ownsearchtoken");
        var delete = """
                {"filter":{"q":"ownsearchtoken"}}""";

        seedConversation("waitingrowtoken", 1);
        LuceneFaults.outOfReach(Scope.CONVERSATION_MESSAGE, () -> assertMissedChanges(delete("/api/conversations", delete)));
        LuceneIndexer.reopenIfFailed(Scope.CONVERSATION_MESSAGE);
        seedConversation("waitingrowtoken", 1);
        LuceneFaults.outOfReach(Scope.CONVERSATION_MESSAGE, () -> assertMissedChanges(delete("/api/subagent-runs", delete)));

        assertTrue(Tx.run(() -> Conversation.findById(conversation) != null && SubagentRun.findById(run) != null));
    }

    @Test
    void aDeleteOfMemoriesByTextIsRefusedOnAnIndexThatMissedChangesAndWhileItIsRepaired() throws Exception {
        Tx.run(() -> {
            var memory = new Memory();
            memory.agent = AgentService.create("rebuild-m-" + System.nanoTime(), "openrouter", "gpt-4.1");
            memory.text = "memorytoken";
            memory.category = "fact";
            memory.importance = 0.5;
            memory.save();
        });
        start(10, (_, _) -> { });
        SearchIndexRebuild.rebuildHereForTest();
        LuceneFaults.failAWrite(Scope.MEMORY, () -> { });
        var byText = """
                {"filter":{"q":"memorytoken"}}""";
        assertMissedChanges(delete("/api/memories", byText));
        var reading = new CountDownLatch(1);
        var go = new CountDownLatch(1);

        repair((_, _) -> {
            reading.countDown();
            awaitOpened(go);
        });
        awaitOpened(reading);
        assertRefused(delete("/api/memories", byText));
        go.countDown();
        awaitPhase(SearchIndexState.Phase.FINISHED);

        assertDeleted(1, delete("/api/memories", byText));
    }

    // ─── fixtures ───

    /** One run of the commit timer, which starts a repair on a thread of its own. */
    private static void repair(ObjIntConsumer<Scope> onPage) {
        SearchIndexRebuild.callWithBackfillPagesForTest(10, onPage, () -> {
            LuceneFaults.tick();
            return null;
        });
    }

    private static void awaitPhase(SearchIndexState.Phase phase) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(phase, SearchIndexRebuild.state().phase()));
    }

    private static void assertMissedChanges(Http.Response resp) {
        assertEquals(503, resp.status.intValue(), getContent(resp));
        var error = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        assertEquals("search_failed", error.get("code").getAsString());
        assertEquals("The search index missed changes, so this delete could take rows that no longer match. JClaw rebuilds the "
                + "index by itself; until then, select the rows to delete.", error.get("message").getAsString());
    }

    private static final List<String> SEARCHES = List.of("/api/conversations", "/api/conversations/groups",
            "/api/subagent-runs", "/api/tasks", "/api/task-runs/search");

    /** A start of the search index, which leaves its rebuild for later. */
    private static void start(int pageSize, ObjIntConsumer<Scope> onPage) throws IOException {
        SearchIndexRebuild.callWithBackfillPagesForTest(pageSize, onPage, () -> {
            MessageSearch.init();
            return null;
        });
    }

    private static void failTheMessagesRebuild() throws IOException {
        LuceneIndexer.wipeForTest();
        start(10, (scope, _) -> {
            if (scope == Scope.CONVERSATION_MESSAGE) throw new IllegalStateException("no space left");
        });
        SearchIndexRebuild.rebuildHereForTest();
    }

    private static void awaitOpened(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "never released");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonObject stateJson() {
        var resp = GET("/api/search/index");
        assertIsOk(resp);
        return JsonParser.parseString(getContent(resp)).getAsJsonObject();
    }

    private static String noteOn(String url) {
        var resp = GET(url);
        assertIsOk(resp);
        return resp.getHeader(RequestPrincipal.AGENT_NOTE_HEADER);
    }

    private static void assertRefused(Http.Response resp) {
        assertEquals(503, resp.status.intValue(), getContent(resp));
        var error = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        assertEquals("search_index_rebuilding", error.get("code").getAsString());
        assertEquals(REFUSED, error.get("message").getAsString());
    }

    private static void assertDeleted(int expected, Http.Response resp) {
        assertIsOk(resp);
        assertEquals("{\"deleted\":" + expected + "}", getContent(resp));
    }

    /** {@code FunctionalTest}'s DELETE sends no body, and signs in with cookies it keeps to itself. */
    private Http.Response delete(String url, String json) {
        var request = newRequest();
        request.method = "DELETE";
        request.contentType = "application/json";
        request.url = url;
        request.path = url;
        request.querystring = "";
        request.body = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        request.cookies = session;
        return makeRequest(request);
    }

    private Http.Response asAgent(long agentId, String url) {
        clearCookies();
        var request = newRequest();
        request.headers.put("authorization",
                new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
        return GET(request, url);
    }

    private static long seedConversation(String token, int messages) {
        return Tx.run(() -> {
            var agent = AgentService.create("rebuild-api-" + System.nanoTime(), "openrouter", "gpt-4.1");
            var conv = ConversationService.create(agent, "web", "u-" + System.nanoTime());
            IntStream.range(0, messages).forEach(_ -> appendMessage(conv, token));
            return conv.id;
        });
    }

    private static void appendMessage(Conversation conv, String token) {
        var m = new Message();
        m.conversation = conv;
        m.role = MessageRole.USER.value;
        m.content = token;
        m.save();
    }

    private static long seedSubagentRun(String token) {
        return Tx.run(() -> {
            var parent = AgentService.create("rebuild-p-" + System.nanoTime(), "openrouter", "gpt-4.1");
            var child = AgentService.create("rebuild-c-" + System.nanoTime(), "openrouter", "gpt-4.1");
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = ConversationService.create(parent, "web", "u-" + System.nanoTime());
            run.childConversation = ConversationService.create(child, "subagent", null);
            appendMessage(run.childConversation, "a transcript of its own");
            run.label = token;
            run.outcome = "done";
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.save();
            return run.id;
        });
    }

    /** A row in every part of the index a search route reads, each holding {@code token}. */
    private static void seedEveryPart(String token) {
        seedConversation(token, 1);
        seedSubagentRun(token);
        Tx.run(() -> {
            var task = new Task();
            task.agent = AgentService.create("rebuild-t-" + System.nanoTime(), "openrouter", "gpt-4.1");
            task.name = token;
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.scheduledAt = Instant.now();
            task.nextRunAt = Instant.now();
            task.save();
            var taskRun = new TaskRun();
            taskRun.task = task;
            taskRun.startedAt = Instant.now();
            taskRun.status = TaskRun.Status.COMPLETED;
            taskRun.save();
            var line = new TaskRunMessage();
            line.taskRun = taskRun;
            line.turnIndex = 0;
            line.role = MessageRole.ASSISTANT;
            line.content = token;
            line.save();
        });
    }
}
