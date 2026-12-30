import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SessionCompaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConversationLinks;
import services.ConversationService;
import services.ConversationTags;
import services.Tx;
import utils.InListChunks;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The list's and the groups' rows read their counts, tags, links and side origins {@link InListChunks#SIZE}
 * conversations at a time, and the {@code linked} filter asks the database which conversations are in a group rather
 * than binding every member's id (JF-1056): each counted field stays the conversation's own on both sides of a chunk
 * boundary, and {@code linked} splits the list exactly along the groups' membership.
 */
class ApiConversationRowsInChunksTest extends FunctionalTest {

    private static final String JSON = "application/json";
    private static final int SIZE = InListChunks.SIZE;
    private static final Pattern IN_LIST = Pattern.compile("(?i)\\bin\\s*\\(([?,\\s]+)\\)");

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    @AfterEach
    void dropCookieJar() {
        clearCookies();
    }

    // ── counted fields across a chunk boundary ────────────────────────

    @Test
    void aFullChunksRowsEachCountTheirOwnMessagesCompactionsTagsLinksAndOrigin() {
        rowsCountTheirOwn(SIZE);
    }

    @Test
    void oneConversationPastAChunkCountsItsOwnAsTheChunkBeforeItDoes() {
        rowsCountTheirOwn(SIZE + 1);
    }

    private void rowsCountTheirOwn(int n) {
        login();
        var seeded = seedRows(n);
        var expected = expectedRows(n, seeded);

        var list = JsonParser.parseString(getContent(GET("/api/conversations?sort=preview&dir=asc&limit=100")))
                .getAsJsonArray();
        assertEquals(List.copyOf(expected.values()), describe(list));

        var groupMembers = new JsonArray();
        for (var g : JsonParser.parseString(getContent(GET("/api/conversations/groups"))).getAsJsonArray()) {
            g.getAsJsonObject().getAsJsonArray("conversations").forEach(groupMembers::add);
        }
        var byName = describe(groupMembers).stream().collect(Collectors.toMap(row -> row.substring(0, row.indexOf(' ')),
                Function.identity(), (_, last) -> last, TreeMap::new));
        assertEquals(expected, byName);
    }

    /**
     * {@code n} conversations {@code row-00}…: row {@code i} holds {@code i + 1} messages, {@code (i + 2) / 2} of them
     * the user's, and {@code i % 3} compactions; each odd row links to the next, which crosses the boundary between
     * rows {@code SIZE - 1} and {@code SIZE}; and the last row is a side of row 0, so every row is in a group.
     */
    private static long[] seedRows(int n) {
        long[] ids = Tx.run(() -> {
            var agent = newAgent("rows-in-chunks");
            var out = new long[n];
            IntStream.range(0, n).forEach(i -> {
                var c = ConversationService.create(agent, "web", "peer-" + i);
                c.preview = name(i);
                c.save();
                out[i] = c.id;
                int user = (i + 2) / 2;
                IntStream.rangeClosed(0, i)
                        .forEach(m -> message(c, m < user ? MessageRole.USER : MessageRole.ASSISTANT));
                IntStream.range(0, i % 3).forEach(_ -> compaction(c));
                ConversationTags.replace(c, List.of("all", "tag-" + i));
            });
            return out;
        });
        Tx.run(() -> {
            for (int i = 1; i + 1 < n; i += 2) {
                ConversationLinks.link(Conversation.findById(ids[i]), Conversation.findById(ids[i + 1]));
            }
            JPA.em().createQuery("UPDATE Conversation c SET c.sideOfId = :origin WHERE c.id = :id")
                    .setParameter("origin", ids[0])
                    .setParameter("id", ids[n - 1])
                    .executeUpdate();
        });
        return ids;
    }

    private static Map<String, String> expectedRows(int n, long[] ids) {
        var out = new TreeMap<String, String>();
        IntStream.range(0, n).forEach(i -> {
            boolean linkedOnward = i % 2 == 1 && i + 1 < n;
            boolean linkedBack = i % 2 == 0 && i > 0;
            out.put(name(i), name(i) + " rows=" + (i + 1) + " prompts=" + (i + 2) / 2 + " compactions=" + i % 3
                    + " tags=[all, tag-" + i + "] links=" + (linkedOnward || linkedBack ? 1 : 0)
                    + " sideOf=" + (i == n - 1 ? ids[0] + ":" + name(0) + ":false" : "-"));
        });
        return out;
    }

    // ── statements stay a chunk wide ──────────────────────────────────

    @Test
    void noStatementTheGroupsOrTheLinkedListsSendBindsMoreThanAChunkOfIds() throws SQLException {
        login();
        seedRows(SIZE + 1);

        var sent = statementsOf(() -> {
            assertIsOk(GET("/api/conversations/groups"));
            assertIsOk(GET("/api/conversations?limit=100&linked=true"));
            assertIsOk(GET("/api/conversations?limit=20&linked=false"));
        });

        var widest = sent.stream().mapToInt(ApiConversationRowsInChunksTest::widestInList).max().orElseThrow();
        assertEquals(SIZE, widest, String.join("\n", sent));
    }

    // ── the linked filter ─────────────────────────────────────────────

    @Test
    void theLinkedFilterSplitsTheListExactlyAlongTheGroupsMembers() {
        login();
        long mineId = seedLinkedShapes();

        assertEquals(List.of("a", "b", "m", "m2", "p", "s", "t", "t2"), groupMembers(GET("/api/conversations/groups")));
        assertEquals(List.of("a", "b", "m", "m2", "p", "s", "t", "t2"), previews(GET(listUrl("linked=true"))));
        assertEquals(List.of("k-holder", "o", "p2", "u"), previews(GET(listUrl("linked=false"))));
        assertEquals(List.of("a", "b", "k-holder", "m", "m2", "o", "p", "p2", "s", "t", "t2", "u"),
                previews(GET(listUrl(""))));

        clearCookies();
        assertEquals(List.of("a", "b", "p", "s"),
                groupMembers(asAgent(() -> GET(agentRequest(mineId), "/api/conversations/groups"))));
        assertEquals(List.of("a", "b", "p", "s"),
                previews(asAgent(() -> GET(agentRequest(mineId), listUrl("linked=true")))));
        assertEquals(List.of("k-holder", "m", "m2", "o", "p2", "u"),
                previews(asAgent(() -> GET(agentRequest(mineId), listUrl("linked=false")))));
    }

    /**
     * Agent {@code mine}'s {@code a}–{@code b} stored link; {@code s}, a side of {@code p}; {@code p2}, whose only side
     * {@code k} is a subagent's conversation under {@code k-holder} and so no edge; {@code o}, a side whose origin is
     * gone; {@code u}, alone; and {@code m}, a side of, and {@code m2}, linked to, agent {@code theirs}'s {@code t} and
     * {@code t2}, which only a caller reaching both agents sees as edges. Returns {@code mine}'s id.
     */
    private static long seedLinkedShapes() {
        return Tx.run(() -> {
            var mine = newAgent("linked-mine");
            var theirs = newAgent("linked-theirs");
            var a = conv(mine, "a");
            var b = conv(mine, "b");
            var p = conv(mine, "p");
            var s = conv(mine, "s");
            var p2 = conv(mine, "p2");
            var holder = conv(mine, "k-holder");
            var k = conv(mine, "k");
            var o = conv(mine, "o");
            conv(mine, "u");
            var m = conv(mine, "m");
            var m2 = conv(mine, "m2");
            var t = conv(theirs, "t");
            var t2 = conv(theirs, "t2");
            ConversationLinks.link(a, b);
            ConversationLinks.link(m2, t2);
            k.parentConversation = holder;
            k.save();
            setSideOf(s, p.id);
            setSideOf(k, p2.id);
            setSideOf(o, Long.MAX_VALUE);
            setSideOf(m, t.id);
            return mine.id;
        });
    }

    // ── helpers ───────────────────────────────────────────────────────

    private void login() {
        assertIsOk(POST("/api/auth/login", JSON, "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    private static String listUrl(String query) {
        return "/api/conversations?sort=preview&dir=asc&limit=100&" + query;
    }

    private static List<String> describe(JsonArray rows) {
        var out = new ArrayList<String>();
        for (var r : rows) {
            JsonObject o = r.getAsJsonObject();
            var tags = new ArrayList<String>();
            o.getAsJsonArray("tags").forEach(t -> tags.add(t.getAsString()));
            var sideOf = o.has("sideOf") ? o.getAsJsonObject("sideOf") : null;
            out.add(o.get("preview").getAsString() + " rows=" + o.get("messageRowCount").getAsLong()
                    + " prompts=" + o.get("userPromptCount").getAsLong()
                    + " compactions=" + o.get("compactionCount").getAsLong() + " tags=" + tags
                    + " links=" + o.get("linkCount").getAsLong()
                    + " sideOf=" + (sideOf == null ? "-" : sideOf.get("id").getAsLong() + ":"
                    + sideOf.get("title").getAsString() + ":" + sideOf.get("deleted").getAsBoolean()));
        }
        return out;
    }

    private static List<String> previews(Http.Response resp) {
        assertIsOk(resp);
        var out = new ArrayList<String>();
        JsonParser.parseString(getContent(resp)).getAsJsonArray()
                .forEach(r -> out.add(r.getAsJsonObject().get("preview").getAsString()));
        return out;
    }

    private static List<String> groupMembers(Http.Response resp) {
        assertIsOk(resp);
        var out = new ArrayList<String>();
        for (var g : JsonParser.parseString(getContent(resp)).getAsJsonArray()) {
            g.getAsJsonObject().getAsJsonArray("conversations")
                    .forEach(c -> out.add(c.getAsJsonObject().get("preview").getAsString()));
        }
        return out.stream().sorted().toList();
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

    private static int widestInList(String sql) {
        int widest = 0;
        var in = IN_LIST.matcher(sql);
        while (in.find()) widest = Math.max(widest, (int) in.group(1).chars().filter(ch -> ch == '?').count());
        return widest;
    }

    private static String name(int i) {
        return "row-%02d".formatted(i);
    }

    private static Agent newAgent(String name) {
        var a = new Agent();
        a.name = name;
        a.modelProvider = "openrouter";
        a.modelId = "gpt-4.1";
        a.enabled = true;
        a.save();
        return a;
    }

    private static Conversation conv(Agent agent, String preview) {
        var c = ConversationService.create(agent, "web", "peer-" + preview);
        c.preview = preview;
        c.save();
        return c;
    }

    private static void message(Conversation c, MessageRole role) {
        var m = new Message();
        m.conversation = c;
        m.role = role.value;
        m.content = role.value;
        m.save();
    }

    private static void compaction(Conversation c) {
        var sc = new SessionCompaction();
        sc.conversation = c;
        sc.turnCount = 1;
        sc.summaryTokens = 1;
        sc.model = "openrouter/gpt-4.1";
        sc.summary = "summary";
        sc.save();
    }

    private static void setSideOf(Conversation side, long origin) {
        JPA.em().createQuery("UPDATE Conversation c SET c.sideOfId = :origin WHERE c.id = :id")
                .setParameter("origin", origin)
                .setParameter("id", side.id)
                .executeUpdate();
    }

    private static Http.Request agentRequest(Long agentId) {
        var request = newRequest();
        var token = AuthFixture.seedBearerToken();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + token));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
        return request;
    }

    /** FunctionalTest's saved cookies are JVM-global, and a bearer call's Set-Cookie carries the agent principal. */
    private Http.Response asAgent(Supplier<Http.Response> call) {
        try {
            return call.get();
        } finally {
            clearCookies();
        }
    }
}
