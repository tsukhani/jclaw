import agents.TaskRunSink;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Conversation;
import models.ScrapeJob;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.BackgroundWork;
import services.ConversationService;
import services.NotificationBus;
import services.Tx;
import services.scrape.ScrapeJobService;
import tools.WebScrapeTool;
import tools.scrape.CrawlListener;
import tools.scrape.ScrapeJobRequest;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * {@code GET /api/conversations/{id}/background-work} (JF-207) beside the routes that stop each kind of work: a chat
 * running a subagent run, a scrape job and a task run lists all three with their status, a Stop ends only the one it
 * names, and the work that ended leaves the running list showing how it ended.
 *
 * <p>No {@code Fixtures.deleteDatabase()}: every row here belongs to an agent this class creates. The scrape job runs
 * through {@link ScrapeJobService#submitForTest} with a crawler that fetches nothing.
 */
class ApiConversationBackgroundWorkTest extends FunctionalTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    private final List<Agent> agents = new ArrayList<>();
    private final List<Long> liveJobs = new ArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void login() {
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    @AfterEach
    void cleanUp() {
        release.countDown();
        for (var id : liveJobs) {
            await(() -> Tx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).state.terminal()), "job " + id + " ends");
        }
        for (var agent : agents) {
            Tx.run(() -> {
                Agent row = Agent.findById(agent.id);
                if (row != null) AgentService.delete(row);
                return null;
            });
        }
    }

    @Test
    void stopEndsOnlyTheWorkItNamesAndEndedWorkLeavesTheRunningListShowingHowItEnded() throws Exception {
        var agent = agent("bwapi");
        var helper = agent("bwapi-helper");
        var chat = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", null).id);
        var subagent = Tx.run(() -> {
            var run = new SubagentRun();
            run.parentAgent = Agent.findById(agent.id);
            run.childAgent = Agent.findById(helper.id);
            run.parentConversation = Conversation.findById(chat);
            run.childConversation = ConversationService.create(Agent.findById(helper.id), "subagent", null);
            run.label = "research";
            run.startedAt = AppClock.now().minusSeconds(30);
            run.save();
            return run.id;
        });
        var crawl = new HeldCrawl(release);
        var scrape = Tx.run(() -> ScrapeJobService.submitForTest(agent, chat, ScrapeJobRequest.forOperator(
                JsonParser.parseString("{\"url\":\"https://held.test/\"}").getAsJsonObject()), false, crawl,
                (a, c, n, o) -> {}).id);
        liveJobs.add(scrape);
        assertTrue(crawl.started.await(WAIT.toSeconds(), TimeUnit.SECONDS));
        var taskRun = Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agent.id);
            task.name = "nightly-digest";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.RUNNING;
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.status = TaskRun.Status.RUNNING;
            run.ranFromConversationId = chat;
            run.startedAt = AppClock.now();
            run.save();
            return run.id;
        });

        var all = work(chat);
        assertEquals(List.of(
                "SUBAGENT#" + subagent + " research (" + helper.name + ") RUNNING/RUNNING outcome=null stopping=false",
                "SCRAPE#" + scrape + " https://held.test/ (" + agent.name + ") RUNNING/RUNNING outcome=null stopping=false",
                "TASK#" + taskRun + " nightly-digest (" + agent.name + ") RUNNING/RUNNING outcome=null stopping=false"),
                rows(all.getAsJsonArray("running")));
        assertEquals(List.of(), rows(all.getAsJsonArray("ended")));

        assertIsOk(POST("/api/scrape-jobs/" + scrape + "/cancel", "application/json", "{}"));
        var stopping = work(chat);
        assertEquals(List.of(
                "SUBAGENT#" + subagent + " research (" + helper.name + ") RUNNING/RUNNING outcome=null stopping=false",
                "SCRAPE#" + scrape + " https://held.test/ (" + agent.name + ") RUNNING/RUNNING outcome=null stopping=true",
                "TASK#" + taskRun + " nightly-digest (" + agent.name + ") RUNNING/RUNNING outcome=null stopping=false"),
                rows(stopping.getAsJsonArray("running")), "the job finishes the fetches in flight before it ends");

        release.countDown();
        await(() -> Tx.run(() -> ((ScrapeJob) ScrapeJob.findById(scrape)).state.terminal()), "the job ends");
        var afterScrape = work(chat);
        assertEquals(List.of(
                "SUBAGENT#" + subagent + " research (" + helper.name + ") RUNNING/RUNNING outcome=null stopping=false",
                "TASK#" + taskRun + " nightly-digest (" + agent.name + ") RUNNING/RUNNING outcome=null stopping=false"),
                rows(afterScrape.getAsJsonArray("running")));
        assertEquals(List.of("SCRAPE#" + scrape + " https://held.test/ (" + agent.name + ") STOPPED/CANCELLED outcome=stopped on request stopping=false"),
                rows(afterScrape.getAsJsonArray("ended")));

        assertIsOk(POST("/api/subagent-runs/" + subagent + "/kill", "application/json",
                "{\"reason\":\"Stopped from the chat\"}"));
        var afterKill = work(chat);
        assertEquals(List.of("TASK#" + taskRun + " nightly-digest (" + agent.name + ") RUNNING/RUNNING outcome=null stopping=false"),
                rows(afterKill.getAsJsonArray("running")));
        assertEquals(List.of(
                "SUBAGENT#" + subagent + " research (" + helper.name + ") STOPPED/KILLED outcome=Stopped from the chat stopping=false",
                "SCRAPE#" + scrape + " https://held.test/ (" + agent.name + ") STOPPED/CANCELLED outcome=stopped on request stopping=false"),
                rows(afterKill.getAsJsonArray("ended")));

        assertIsOk(POST("/api/task-runs/" + taskRun + "/cancel", "application/json", "{}"));
        var afterCancel = work(chat);
        assertEquals(List.of(), rows(afterCancel.getAsJsonArray("running")));
        assertEquals(List.of(
                "TASK#" + taskRun + " nightly-digest (" + agent.name + ") STOPPED/CANCELLED outcome=Canceled by operator stopping=false",
                "SUBAGENT#" + subagent + " research (" + helper.name + ") STOPPED/KILLED outcome=Stopped from the chat stopping=false",
                "SCRAPE#" + scrape + " https://held.test/ (" + agent.name + ") STOPPED/CANCELLED outcome=stopped on request stopping=false"),
                rows(afterCancel.getAsJsonArray("ended")));
    }

    @Test
    void theOperatorsCancelOfATaskRunIsAnnouncedToItsChatOnceAsStoppedAndARefusedOneIsNot() {
        var agent = agent("bwapi-cancel");
        var chat = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", null).id);
        var run = Tx.run(() -> runningTaskRun(task(agent, "nightly-digest"), chat, AppClock.now()).id);
        var heard = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_BACKGROUND_WORK.equals(type) && chat.equals(data.get("conversationId"))) {
                heard.add(data.get("kind") + " " + data.get("id") + " " + data.get("status"));
            }
        });
        try {
            assertIsOk(POST("/api/task-runs/" + run + "/cancel", "application/json", "{}"));
            await(() -> !heard.isEmpty(), "the cancel is announced");
            // Play's bare badRequest() for a run that is no longer running, which the panel reads as having ended.
            assertEquals(400, POST("/api/task-runs/" + run + "/cancel", "application/json", "{}").status.intValue());
            // The fire loop then bails on the cancel and closes the run itself, finding the cancel's stamp already there.
            new TaskRunSink(Tx.run(() -> (TaskRun) TaskRun.findById(run))).onCancelled("Canceled by operator", false);
            NotificationBus.awaitDetachedForTest();

            assertEquals(List.of("TASK " + run + " STOPPED"), List.copyOf(heard));
        } finally {
            unsubscribe.run();
        }
    }

    @Test
    void anAgentSeesItsOwnWorkEvenWhenTheCapIsFullOfWorkItCannotReach() {
        var agent = agent("bwapi-own");
        var operatorsAgent = agent("bwapi-other");
        var chat = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", null).id);
        var started = AppClock.now().minusSeconds(600);
        // The operator pointed another agent's task at this chat; each of its runs started before the agent's own.
        var foreign = Tx.run(() -> {
            var task = task(operatorsAgent, "operators-digest");
            task.setDelivery("web:" + chat, true);
            task.save();
            var ids = new ArrayList<Long>();
            for (int i = 0; i < BackgroundWork.MAX_PER_KIND; i++) {
                ids.add(runningTaskRun(task, null, started.plusSeconds(i)).id);
            }
            return ids;
        });
        var own = Tx.run(() -> runningTaskRun(task(agent, "own-digest"), chat, started.plusSeconds(300)).id);

        var asOperator = work(chat);
        assertEquals(foreign, ids(asOperator.getAsJsonArray("running")),
                "the operator reaches every item, so the oldest " + BackgroundWork.MAX_PER_KIND + " task runs fill the cap");

        clearCookies();
        var asAgent = asAgent(agent.id, "/api/conversations/" + chat + "/background-work");
        assertIsOk(asAgent);
        assertEquals(List.of(own),
                ids(JsonParser.parseString(getContent(asAgent)).getAsJsonObject().getAsJsonArray("running")));
    }

    @Test
    void anAgentIsRefusedAnotherAgentsChat() {
        var agent = agent("bwapi-caller");
        var other = agent("bwapi-owner");
        var othersChat = Tx.run(() -> ConversationService.create(Agent.findById(other.id), "web", null).id);
        clearCookies();

        var response = asAgent(agent.id, "/api/conversations/" + othersChat + "/background-work");

        assertEquals(403, response.status.intValue());
        assertEquals("Conversation " + othersChat + " belongs to another agent.",
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString());
    }

    @Test
    void aChatThatDoesNotExistIs404AndAnAnonymousRequestIs401() {
        assertEquals(404, GET("/api/conversations/999999999/background-work").status.intValue());
        clearCookies();
        assertEquals(401, GET("/api/conversations/1/background-work").status.intValue());
    }

    private static Task task(Agent agent, String name) {
        var task = new Task();
        task.agent = Agent.findById(agent.id);
        task.name = name;
        task.type = Task.Type.IMMEDIATE;
        task.status = Task.Status.RUNNING;
        task.save();
        return task;
    }

    private static TaskRun runningTaskRun(Task task, Long ranFrom, Instant startedAt) {
        var run = new TaskRun();
        run.task = task;
        run.status = TaskRun.Status.RUNNING;
        run.ranFromConversationId = ranFrom;
        run.startedAt = startedAt;
        run.save();
        return run;
    }

    /**
     * A GET as {@code agentId}, stamped as {@code JClawApiTool} stamps it. The cookie jar is a JVM-global folded into
     * every later request, so the agent's cookie this call earns is cleared before the next one.
     */
    private Http.Response asAgent(Long agentId, String url) {
        try {
            var request = newRequest();
            request.headers.put("authorization",
                    new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
            request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                    new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
            return GET(request, url);
        } finally {
            clearCookies();
        }
    }

    private static List<Long> ids(JsonArray items) {
        var ids = new ArrayList<Long>();
        for (var element : items) ids.add(element.getAsJsonObject().get("id").getAsLong());
        return ids;
    }

    private Agent agent(String prefix) {
        var name = prefix + "-" + (System.nanoTime() % 1_000_000_000L);
        var agent = Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        agents.add(agent);
        return agent;
    }

    private JsonObject work(Long chat) {
        var response = GET("/api/conversations/" + chat + "/background-work");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static List<String> rows(JsonArray items) {
        var rows = new ArrayList<String>();
        for (var element : items) {
            var item = element.getAsJsonObject();
            var outcome = item.get("outcome");
            rows.add(item.get("kind").getAsString() + "#" + item.get("id").getAsLong() + " " + item.get("name").getAsString()
                    + " (" + item.get("agentName").getAsString() + ")"
                    + " " + item.get("status").getAsString() + "/" + item.get("recordedStatus").getAsString()
                    + " outcome=" + (outcome == null || outcome.isJsonNull() ? "null" : outcome.getAsString())
                    + " stopping=" + item.get("stopping").getAsBoolean());
        }
        return rows;
    }

    /** Holds its job RUNNING, whatever stop is asked, until the test releases it. */
    private static final class HeldCrawl implements ScrapeJobService.Crawler {
        final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release;

        HeldCrawl(CountDownLatch release) {
            this.release = release;
        }

        @Override
        public WebScrapeTool.JobCrawl crawl(ScrapeJobRequest request, CrawlListener listener, CrawlListener.Resume resume) {
            started.countDown();
            try {
                if (!release.await(WAIT.toSeconds(), TimeUnit.SECONDS)) fail("the test never released the crawl");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return new WebScrapeTool.JobCrawl("Scraped 0 pages\n", null, null);
        }
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting until " + what);
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
