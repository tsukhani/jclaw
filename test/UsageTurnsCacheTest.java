import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SideAnswerUsage;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConversationService;
import services.Tx;
import services.UsageTurns;
import utils.AppClock;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Chat Cost's reads of one window share a read while no usage table changes: a page's two panels, and their starts a
 * few milliseconds apart, cost one decode of the window's replies (JF-1512). A reply recorded or deleted between reads
 * is in the next one, and each caller gets exactly the rows from its own start.
 */
class UsageTurnsCacheTest extends UnitTest {

    private static final Instant MINUTE = Instant.parse("2026-12-20T10:00:00Z");

    private Long agentId;
    private Long conversationId;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        var ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "usage-cache-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            return new Long[] {agent.id, ConversationService.create(agent, "web", "u-usage-cache").id};
        });
        agentId = ids[0];
        conversationId = ids[1];
    }

    @Test
    void aSecondReadOfTheWindowSendsNoUsageQuery() throws SQLException {
        reply("a", MINUTE.plusSeconds(5));
        assertEquals(List.of("a"), tags(read(MINUTE)));

        var second = new AtomicReference<List<UsageTurns.Row>>();
        var sent = statementsOf(() -> second.set(read(MINUTE)));

        assertEquals(List.of("a"), tags(second.get()));
        assertEquals(List.of(), usageReads(sent), sent::toString);
    }

    @Test
    void twoStartsInOneMinuteShareAReadAndEachGetsItsOwnRows() throws SQLException {
        reply("at-05", MINUTE.plusSeconds(5));
        reply("at-20", MINUTE.plusSeconds(20));
        reply("at-50", MINUTE.plusSeconds(50));
        assertEquals(List.of("at-20", "at-50"), tags(read(MINUTE.plusSeconds(10))));

        var later = new AtomicReference<List<UsageTurns.Row>>();
        var sent = statementsOf(() -> later.set(read(MINUTE.plusSeconds(40))));

        assertEquals(List.of("at-50"), tags(later.get()));
        assertEquals(List.of(), usageReads(sent), sent::toString);
        assertEquals(List.of("at-05", "at-20", "at-50"), tags(read(MINUTE)));
    }

    @Test
    void aReplyRecordedAfterAReadIsInTheNextRead() {
        reply("first", MINUTE.plusSeconds(5));
        assertEquals(List.of("first"), tags(read(MINUTE)));

        reply("second", MINUTE.plusSeconds(6));

        assertEquals(List.of("first", "second"), tags(read(MINUTE)));
    }

    @Test
    void aDeletedReplyIsGoneFromTheNextRead() {
        reply("kept", MINUTE.plusSeconds(5));
        var gone = reply("gone", MINUTE.plusSeconds(6));
        assertEquals(List.of("gone", "kept"), tags(read(MINUTE)));

        Tx.run(() -> Message.<Message>findById(gone).delete());

        assertEquals(List.of("kept"), tags(read(MINUTE)));
    }

    @Test
    void aTaskReplyAndASideAnswerRecordedAfterAReadAreInTheNextRead() {
        reply("chat", MINUTE.plusSeconds(5));
        assertEquals(List.of("chat"), tags(read(MINUTE)));

        AppClock.runWith(Clock.fixed(MINUTE.plusSeconds(7), ZoneOffset.UTC), () -> Tx.run(() -> {
            var sideAnswer = new SideAnswerUsage();
            sideAnswer.conversation = Conversation.findById(conversationId);
            sideAnswer.usageJson = usage("btw");
            sideAnswer.save();
            var task = new Task();
            task.agent = Agent.findById(agentId);
            task.name = "usage-cache-task";
            task.description = "a costed task";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.initialStatusFor(Task.Type.IMMEDIATE);
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = AppClock.now();
            run.status = TaskRun.Status.COMPLETED;
            run.completedAt = run.startedAt;
            run.durationMs = 100L;
            run.save();
            var taskReply = new TaskRunMessage();
            taskReply.taskRun = run;
            taskReply.role = MessageRole.ASSISTANT;
            taskReply.content = "a costed task reply";
            taskReply.usageJson = usage("task");
            taskReply.save();
            return null;
        }));

        assertEquals(List.of("btw", "chat", "task"), tags(read(MINUTE)));
    }

    private Long reply(String tag, Instant at) {
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC), () -> Tx.run(() ->
                ConversationService.appendAssistantMessage(Conversation.findById(conversationId), "reply " + tag, null,
                        usage(tag)).id));
    }

    private static List<UsageTurns.Row> read(Instant since) {
        return Tx.run(() -> UsageTurns.since(since, null, null));
    }

    private static String usage(String tag) {
        return "{\"prompt\":10,\"completion\":5,\"tag\":\"" + tag + "\"}";
    }

    private static List<String> tags(List<UsageTurns.Row> rows) {
        return rows.stream()
                .map(r -> JsonParser.parseString(r.usageJson()).getAsJsonObject().get("tag").getAsString())
                .sorted().toList();
    }

    /** The statements that read a usage column: the table stamp reads none. */
    private static List<String> usageReads(List<String> sent) {
        return sent.stream().filter(sql -> sql.contains("usage_json")).toList();
    }

    /** Every statement the database ran while {@code action} ran, as H2's query statistics record it. */
    private static List<String> statementsOf(Runnable action) throws SQLException {
        var sent = new ArrayList<String>();
        try (var conn = DB.getDataSource().getConnection(); var st = conn.createStatement()) {
            st.execute("SET QUERY_STATISTICS TRUE");
            try {
                action.run();
                try (var rows = st.executeQuery("SELECT SQL_STATEMENT FROM INFORMATION_SCHEMA.QUERY_STATISTICS")) {
                    while (rows.next()) sent.add(rows.getString(1));
                }
            } finally {
                st.execute("SET QUERY_STATISTICS FALSE");
            }
        }
        return sent;
    }
}
