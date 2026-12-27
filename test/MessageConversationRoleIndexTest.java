import agents.TurnRouting;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import memory.MemoryAutoCapture;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConversationService;
import services.ConversationTurnStream;
import services.InboundRecoverySweep;
import services.Tx;
import utils.AppClock;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The queries that pick a conversation's rows by role read {@code idx_message_conversation_role_created}, not every
 * row of the conversation through the foreign key's index (JF-903), and the counts that read every row of a listed
 * conversation read them through an index on {@code conversation_id}, not a scan. The boot's lookup of the previous
 * run's last write reads one row of each role through {@code idx_message_role_created} (JF-1549). Each test runs the real code path with
 * H2's query statistics on, takes the SQL it sent to the {@code message} table, and reads H2's plan for it.
 *
 * <p>The plan depends on the column statistics, so each test analyzes a table shaped like a used install, a few
 * conversations of many rows each. Under the defaults a table H2 never analyzed keeps, H2 reads the newest user message
 * through {@code idx_message_conversation} even with the new index.
 */
class MessageConversationRoleIndexTest extends FunctionalTest {

    private static final String ROLE_INDEX = "IDX_MESSAGE_CONVERSATION_ROLE_CREATED";
    // The grouped counts read all of a conversation's rows, so any of these serves them. On H2 2.6.260 the planner
    // picks the narrowest, which measured no slower than the role index, cold or warm.
    private static final Set<String> CONVERSATION_INDEXES =
            Set.of("IDX_MESSAGE_CONVERSATION", "IDX_MESSAGE_CONVERSATION_CREATED", ROLE_INDEX);
    private static final int EXCHANGES_PER_CONVERSATION = 10;
    private static final int ROWS_PER_EXCHANGE = 4;
    private static final Pattern FROM_MESSAGE = Pattern.compile("(?i)\\bfrom message\\b");
    private static final Pattern PLAN_INDEX = Pattern.compile("/\\*\\s*PUBLIC\\.([A-Za-z0-9_.]+)");

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    @Test
    void theSidebarCountsReadTheListedConversationsThroughAConversationIndex() throws SQLException {
        var ids = seedUsedConversations();
        login();

        var plans = messagePlansOf(() -> {
            var row = listRow(ids.getFirst());
            assertEquals(EXCHANGES_PER_CONVERSATION, row.get("userPromptCount").getAsInt());
            assertEquals(ROWS_PER_EXCHANGE * EXCHANGES_PER_CONVERSATION, row.get("messageRowCount").getAsInt());
        });

        var plan = planOf(plans, sql -> sql.contains("sum("));
        assertTrue(CONVERSATION_INDEXES.contains(plan), () -> plan + " is no index on conversation_id: " + plans);
    }

    @Test
    void aSingleConversationsPromptCountReadsItThroughAConversationIndex() throws SQLException {
        var ids = seedUsedConversations();
        login();

        var plans = messagePlansOf(() -> {
            var body = JsonParser.parseString(getContent(GET("/api/conversations/" + ids.getFirst()))).getAsJsonObject();
            assertEquals(EXCHANGES_PER_CONVERSATION, body.get("userPromptCount").getAsInt());
        });

        // The details page builds its row as the list does, so its prompt count is the list's grouped count.
        var plan = planOf(plans, sql -> sql.contains("sum("));
        assertTrue(CONVERSATION_INDEXES.contains(plan), () -> plan + " is no index on conversation_id: " + plans);
    }

    @Test
    void theTurnsNewestUserMessageReadsTheConversationRoleIndex() throws SQLException {
        var ids = seedUsedConversations();

        var plans = messagePlansOf(() -> assertEquals(ids.get(2),
                Tx.run(() -> MemoryAutoCapture.latestUserMessageId(ids.getFirst()))));

        assertEquals(ROLE_INDEX, planOf(plans, sql -> sql.contains("role=? and (m1_0.message_kind is null")),
                plans.toString());
    }

    @Test
    void theStopPathsNewestRequestReadsTheConversationRoleIndex() throws SQLException {
        var ids = seedUsedConversations();

        var plans = messagePlansOf(() -> assertFalse(ConversationService.appendStopMarkerIfUnanswered(
                ids.getFirst(), ConversationTurnStream.Unsaved.NONE), "the conversation's newest request is answered"));

        assertEquals(ROLE_INDEX, planOf(plans, sql -> sql.contains("subagent_run_id is null order by")),
                plans.toString());
    }

    @Test
    void theRoutersPriorUserMessageReadsTheConversationRoleIndex() throws SQLException {
        var ids = seedUsedConversations();

        var plans = messagePlansOf(() -> Tx.run(() -> TurnRouting.readPriorTurn(ids.getFirst(), null)));

        assertEquals(ROLE_INDEX, planOf(plans, sql -> sql.contains("created_at<? and (m1_0.message_kind is null")),
                plans.toString());
    }

    @Test
    void theBootsLookupOfThePreviousRunsLastWriteReadsOneRowOfEachRoleInTheIndex() throws SQLException {
        seedUsedConversations();

        var plans = messagePlanTextsOf(() -> assertNotNull(InboundRecoverySweep.previousRunStopped(AppClock.now())));

        assertFalse(plans.isEmpty(), "the lookup sent no statement to the message table");
        plans.forEach((_, plan) -> {
            assertEquals("IDX_MESSAGE_ROLE_CREATED", indexOf(plan), plan);
            // Without it H2 reads every row of the role from the same index, 75,000 of them on a used install.
            assertTrue(plan.contains("/* index sorted */"), plan);
        });
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    private JsonObject listRow(Long conversationId) {
        for (var row : JsonParser.parseString(getContent(GET("/api/conversations"))).getAsJsonArray()) {
            if (row.getAsJsonObject().get("id").getAsLong() == conversationId) return row.getAsJsonObject();
        }
        throw new AssertionError("conversation " + conversationId + " is not in the list");
    }

    /**
     * Two conversations of {@link #EXCHANGES_PER_CONVERSATION} exchanges each (a request, a tool call, its result
     * and the reply), then {@code ANALYZE}, as auto-analyze leaves an install's statistics.
     *
     * @return the first conversation's id, the second's, and the first's newest user message id
     */
    private static List<Long> seedUsedConversations() throws SQLException {
        var ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "role-index-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var first = ConversationService.create(agent, "web", "u-role-index-1");
            var second = ConversationService.create(agent, "web", "u-role-index-2");
            var newestUser = seedExchanges(first);
            seedExchanges(second);
            return List.of(first.id, second.id, newestUser);
        });
        try (var conn = DB.getDataSource().getConnection(); var st = conn.createStatement()) {
            st.execute("ANALYZE TABLE MESSAGE");
            conn.commit();
        }
        return ids;
    }

    private static Long seedExchanges(Conversation conversation) {
        Long newestUser = null;
        for (int i = 0; i < EXCHANGES_PER_CONVERSATION; i++) {
            newestUser = ConversationService.appendUserMessage(conversation, "request " + i).id;
            ConversationService.appendAssistantMessage(conversation, null, "[{\"id\":\"call_" + i
                    + "\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}]");
            ConversationService.appendToolResult(conversation, "call_" + i, "result " + i);
            ConversationService.appendAssistantMessage(conversation, "reply " + i, null, "{}", null);
        }
        return newestUser;
    }

    /** Each statement {@code action} sent that reads the {@code message} table, and the index its plan reads. */
    private static Map<String, String> messagePlansOf(Runnable action) throws SQLException {
        var plans = messagePlanTextsOf(action);
        plans.replaceAll((_, plan) -> indexOf(plan));
        return plans;
    }

    /** The index a plan reads, or the whole plan when it names none. */
    private static String indexOf(String plan) {
        var index = PLAN_INDEX.matcher(plan);
        return index.find() ? index.group(1) : plan;
    }

    /** Each statement {@code action} sent that reads the {@code message} table, and H2's plan for it. */
    private static Map<String, String> messagePlanTextsOf(Runnable action) throws SQLException {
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
            var plans = new LinkedHashMap<String, String>();
            for (var sql : sent) {
                if (!FROM_MESSAGE.matcher(sql).find()) continue;
                try (var explain = conn.prepareStatement("EXPLAIN " + sql); var plan = explain.executeQuery()) {
                    plan.next();
                    plans.put(sql, plan.getString(1));
                }
            }
            return plans;
        }
    }

    private static String planOf(Map<String, String> plans, Predicate<String> statement) {
        var matching = plans.entrySet().stream().filter(e -> statement.test(e.getKey())).map(Map.Entry::getValue)
                .toList();
        assertEquals(1, matching.size(), "exactly one statement of that shape: " + plans);
        return matching.getFirst();
    }
}
