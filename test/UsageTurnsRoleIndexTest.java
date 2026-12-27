import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.MessageRole;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Chat Cost's usage reads find the replies through a {@code (role, created_at)} index, so H2 decodes only replies, not
 * every message of the window with its tool results (JF-1512). Each test runs {@link UsageTurns#since} with H2's query
 * statistics on, checks the rows it returned, and reads H2's plan for the SQL it sent to the table.
 *
 * <p>The plan depends on the column statistics, so each test seeds a table shaped like a used install, exchanges of a
 * request, a tool call, its result and a costed reply, then analyzes it, as auto-analyze leaves an install.
 */
class UsageTurnsRoleIndexTest extends UnitTest {

    private static final int EXCHANGES = 10;
    private static final String BIG_TOOL_RESULT = "x".repeat(20_000);
    private static final Instant SINCE = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    @Test
    void chatCostReadsOnlyRepliesThroughTheMessageRoleIndex() throws SQLException {
        var agent = seedAgent();
        Tx.run(() -> {
            seedChat(ConversationService.create(Agent.findById(agent.id), "web", "u-usage-index-1"), "a");
            seedChat(ConversationService.create(Agent.findById(agent.id), "web", "u-usage-index-2"), "b");
            return null;
        });
        analyze("MESSAGE");

        var read = new ArrayList<UsageTurns.Row>();
        var plans = plansOf("MESSAGE", () -> read.addAll(Tx.run(() -> UsageTurns.since(SINCE, null, null))));

        assertEquals(expectedTags("a", "b"), tags(read));
        assertEquals(List.of("IDX_MESSAGE_ROLE_CREATED"), List.copyOf(plans.values()), plans::toString);
    }

    @Test
    void taskCostReadsOnlyRepliesThroughTheTaskRunMessageRoleIndex() throws SQLException {
        var agent = seedAgent();
        Tx.run(() -> {
            seedTaskRun(agent, "a");
            seedTaskRun(agent, "b");
            return null;
        });
        analyze("TASK_RUN_MESSAGE");

        var read = new ArrayList<UsageTurns.Row>();
        var plans = plansOf("TASK_RUN_MESSAGE",
                () -> read.addAll(Tx.run(() -> UsageTurns.since(SINCE, null, UsageTurns.TASK_CHANNEL))));

        assertEquals(expectedTags("a", "b"), tags(read));
        assertEquals(List.of("IDX_TASK_RUN_MESSAGE_ROLE_CREATED"), List.copyOf(plans.values()), plans::toString);
    }

    private static Agent seedAgent() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "usage-index-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            return agent;
        });
    }

    private static void seedChat(Conversation conversation, String label) {
        IntStream.range(0, EXCHANGES).forEach(i -> {
            ConversationService.appendUserMessage(conversation, "request " + i);
            ConversationService.appendAssistantMessage(conversation, null, toolCall(i));
            ConversationService.appendToolResult(conversation, "call_" + i, BIG_TOOL_RESULT);
            ConversationService.appendAssistantMessage(conversation, "reply " + i, null, usage(label, i));
        });
    }

    private static void seedTaskRun(Agent agent, String label) {
        var task = new Task();
        task.agent = Agent.findById(agent.id);
        task.name = "usage-index-task-" + label;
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
        int turn = 0;
        for (int i = 0; i < EXCHANGES; i++) {
            taskMessage(run, turn++, MessageRole.ASSISTANT, null, toolCall(i), null);
            taskMessage(run, turn++, MessageRole.TOOL, BIG_TOOL_RESULT, null, null);
            taskMessage(run, turn++, MessageRole.ASSISTANT, "reply " + i, null, usage(label, i));
        }
    }

    private static void taskMessage(TaskRun run, int turn, MessageRole role, String content, String toolCalls,
                                    String usageJson) {
        var msg = new TaskRunMessage();
        msg.taskRun = run;
        msg.turnIndex = turn;
        msg.role = role;
        msg.content = content;
        msg.toolCalls = toolCalls;
        msg.usageJson = usageJson;
        msg.createdAt = AppClock.now();
        msg.save();
    }

    private static String toolCall(int i) {
        return "[{\"id\":\"call_" + i + "\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}]";
    }

    private static String usage(String label, int i) {
        return "{\"prompt\":10,\"completion\":5,\"tag\":\"" + label + "-" + i + "\"}";
    }

    private static List<String> expectedTags(String... labels) {
        return Arrays.stream(labels).flatMap(label -> IntStream.range(0, EXCHANGES).mapToObj(i -> label + "-" + i))
                .sorted().toList();
    }

    private static List<String> tags(List<UsageTurns.Row> rows) {
        return rows.stream()
                .map(r -> JsonParser.parseString(r.usageJson()).getAsJsonObject().get("tag").getAsString())
                .sorted().toList();
    }

    private static void analyze(String table) throws SQLException {
        try (var conn = DB.getDataSource().getConnection(); var st = conn.createStatement()) {
            st.execute("ANALYZE TABLE " + table);
            conn.commit();
        }
    }

    /** Each usage read {@code action} sent to {@code table}, and the index H2's plan reads that table through. */
    private static Map<String, String> plansOf(String table, Runnable action) throws SQLException {
        var sent = new ArrayList<String>();
        var tableIndex = Pattern.compile("\"PUBLIC\"\\.\"" + table + "\"\\s+\"\\w+\"\\s+/\\*\\s*PUBLIC\\.([A-Za-z0-9_.]+)");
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
            var plans = new LinkedHashMap<String, String>();
            for (var sql : sent) {
                if (!sql.toLowerCase().contains("from " + table.toLowerCase() + " ") || !sql.contains("usage_json")) continue;
                try (var explain = conn.prepareStatement("EXPLAIN " + sql); var plan = explain.executeQuery()) {
                    plan.next();
                    var index = tableIndex.matcher(plan.getString(1));
                    plans.put(sql, index.find() ? index.group(1) : plan.getString(1));
                }
            }
            return plans;
        }
    }
}
