import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Message;
import models.MessageRole;
import models.SideAnswerUsage;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * JF-1204: Chat Cost's reset moves the point the cost endpoint counts from and deletes no usage record, since the
 * replies' records also drive compaction, routing and each reply's badge.
 */
class ChatCostResetTest extends FunctionalTest {

    private static final String RESET_KEY = "cost.metrics.resetAt";

    private Instant before;
    private Instant after;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        // The config cache outlives the table: a reset point another test stored would still be served.
        ConfigService.delete(RESET_KEY);
        AuthFixture.seedAdminPassword("changeme");
        var now = Instant.now();
        before = now.minus(1, ChronoUnit.HOURS);
        after = now.plus(1, ChronoUnit.MINUTES);
    }

    @AfterEach
    void forgetTheResetPoint() {
        ConfigService.delete(RESET_KEY);
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    private static Agent seedAgent() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf1204-cost";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            return agent;
        });
    }

    /** A chat reply, a /btw answer and a task reply, each stamped {@code at} and tagged {@code <kind>-<label>}. */
    private static void seedUsage(Agent agent, Instant at, String label) {
        AppClock.runWith(Clock.fixed(at, ZoneOffset.UTC), () -> Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(agent.id), "web", "jf1204-" + label);
            ConversationService.appendAssistantMessage(conversation, "a costed reply", null, tag("chat-" + label));
            var sideAnswer = new SideAnswerUsage();
            sideAnswer.conversation = conversation;
            sideAnswer.usageJson = tag("btw-" + label);
            sideAnswer.save();

            var task = new Task();
            task.agent = Agent.findById(agent.id);
            task.name = "jf1204-task-" + label;
            task.description = "a costed task";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.initialStatusFor(Task.Type.IMMEDIATE);
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = at;
            run.status = TaskRun.Status.COMPLETED;
            run.completedAt = at;
            run.durationMs = 100L;
            run.save();
            var runReply = new TaskRunMessage();
            runReply.taskRun = run;
            runReply.role = MessageRole.ASSISTANT;
            runReply.content = "a costed task reply";
            runReply.usageJson = tag("task-" + label);
            runReply.createdAt = at;
            runReply.save();
            return null;
        }));
    }

    private static String tag(String tag) {
        return "{\"prompt\":10,\"completion\":5,\"tag\":\"" + tag + "\"}";
    }

    private JsonObject cost(String query) {
        var response = GET("/api/metrics/cost" + query);
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    /** The tags of the rows a cost read returned, in the endpoint's order (by time, then chat, /btw, task). */
    private static List<String> tags(JsonObject cost) {
        var tags = new ArrayList<String>();
        for (var row : cost.getAsJsonArray("rows")) {
            var usage = JsonParser.parseString(row.getAsJsonObject().get("usageJson").getAsString()).getAsJsonObject();
            tags.add(usage.get("tag").getAsString());
        }
        return tags.stream().sorted().toList();
    }

    /** The response's reset point, or null when it holds none (absent or JSON null alike). */
    private static String resetAt(JsonObject cost) {
        var value = cost.get("resetAt");
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static Instant storedResetPoint() {
        return Instant.parse(ConfigService.get(RESET_KEY));
    }

    @Test
    void withoutAResetEveryWindowCountsAllItsUsage() {
        login();
        var agent = seedAgent();
        seedUsage(agent, before, "before");

        var cost = cost("");
        assertEquals(List.of("btw-before", "chat-before", "task-before"), tags(cost));
        assertNull(resetAt(cost), cost.toString());
    }

    @Test
    void aResetCountsOnlyUsageRecordedAfterItInEveryWindow() {
        login();
        var agent = seedAgent();
        seedUsage(agent, before, "before");

        var reset = DELETE("/api/metrics/cost");
        assertIsOk(reset);
        assertEquals("{\"status\":\"reset\"}", getContent(reset));
        seedUsage(agent, after, "after");
        var resetAt = storedResetPoint();

        for (var query : List.of("", "?since=" + Instant.EPOCH, "?since=" + before.minus(7, ChronoUnit.DAYS))) {
            var cost = cost(query);
            assertEquals(List.of("btw-after", "chat-after", "task-after"), tags(cost), query);
            assertEquals(resetAt.toString(), resetAt(cost), query);
            assertEquals(resetAt.toString(), cost.get("since").getAsString(), "the window starts at the reset: " + query);
        }
        var taskOnly = cost("?channelType=task&since=" + Instant.EPOCH);
        assertEquals(List.of("task-after"), tags(taskOnly));
    }

    @Test
    void aWindowThatStartsAfterTheResetKeepsItsOwnStart() {
        login();
        var agent = seedAgent();
        seedUsage(agent, before, "before");
        assertIsOk(DELETE("/api/metrics/cost"));
        seedUsage(agent, after, "after");

        var later = storedResetPoint().plus(1, ChronoUnit.SECONDS);
        var cost = cost("?since=" + later);
        assertEquals(List.of("btw-after", "chat-after", "task-after"), tags(cost));
        assertEquals(later.toString(), cost.get("since").getAsString());

        var pastTheRows = cost("?since=" + after.plus(1, ChronoUnit.SECONDS));
        assertEquals(List.of(), tags(pastTheRows));
    }

    @Test
    void aResetKeepsEveryUsageRecordItStopsCounting() {
        login();
        var agent = seedAgent();
        seedUsage(agent, before, "before");

        assertIsOk(DELETE("/api/metrics/cost"));

        var kept = Tx.run(() -> {
            var stored = new ArrayList<String>();
            stored.addAll(Message.<Message>findAll().stream().map(m -> m.usageJson).filter(Objects::nonNull).toList());
            stored.addAll(SideAnswerUsage.<SideAnswerUsage>findAll().stream().map(u -> u.usageJson).toList());
            stored.addAll(TaskRunMessage.<TaskRunMessage>findAll().stream().map(m -> m.usageJson).toList());
            return stored.stream().sorted().toList();
        });
        assertEquals(List.of(tag("btw-before"), tag("chat-before"), tag("task-before")), kept);
    }

    @Test
    void aResetPointThatDoesNotParseCountsAsNone() {
        login();
        var agent = seedAgent();
        seedUsage(agent, before, "before");
        ConfigService.set(RESET_KEY, "not-an-instant");

        var cost = cost("");
        assertEquals(List.of("btw-before", "chat-before", "task-before"), tags(cost));
        assertNull(resetAt(cost), cost.toString());
    }

    @Test
    void onlyASignedInOperatorCanReset() {
        Http.Response refused = DELETE("/api/metrics/cost");
        assertEquals(401, refused.status.intValue());
        assertNull(ConfigService.get(RESET_KEY));
    }
}
