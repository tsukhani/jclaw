import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Conversation;
import models.ConversationLink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConversationService;
import services.Tx;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Conversation links and the groups they form, over the real HTTP stack (JF-1029): link and unlink from either side,
 * their rules, side conversations joined to the conversation they started from, groups and their order, the list's
 * {@code linked} filter and {@code linkCount}, the caller's reach, and links going with a deleted conversation.
 */
class ApiConversationLinksTest extends FunctionalTest {

    private static final String JSON = "application/json";
    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    @AfterEach
    void dropCookieJar() {
        clearCookies();
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", JSON, "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    // ── link and unlink ───────────────────────────────────────────────

    @Test
    void aLinkMadeFromOneSideShowsOnBothAndIsRemovedFromTheOther() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-two-way");
            return new long[]{conv(agent, "alpha", 1, 5), conv(agent, "beta", 2, 6)};
        });

        var linked = PUT("/api/conversations/" + ids[0] + "/links/" + ids[1], JSON, "");
        assertIsOk(linked);
        assertEquals("{\"links\":[{\"id\":" + ids[1] + ",\"name\":\"beta\",\"agentName\":\"links-two-way\","
                + "\"channel\":\"web\",\"lastActivity\":\"" + at(6) + "\",\"implicit\":false}]}", getContent(linked));
        assertEquals(List.of(ids[0] + ":alpha:false"), links(ids[1]));
        assertEquals(1L, linkRows());

        var unlinked = DELETE("/api/conversations/" + ids[1] + "/links/" + ids[0]);
        assertIsOk(unlinked);
        assertEquals("{\"links\":[]}", getContent(unlinked));
        assertEquals(List.of(), links(ids[0]));
        assertEquals(0L, linkRows());
    }

    @Test
    void linkingALinkedPairAndUnlinkingAnUnlinkedOneChangeNothing() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-noop");
            return new long[]{conv(agent, "a", 1, 1), conv(agent, "b", 2, 2), conv(agent, "c", 3, 3)};
        });
        assertIsOk(PUT("/api/conversations/" + ids[0] + "/links/" + ids[1], JSON, ""));

        assertIsOk(PUT("/api/conversations/" + ids[1] + "/links/" + ids[0], JSON, ""));
        assertEquals(1L, linkRows());

        var unlinked = DELETE("/api/conversations/" + ids[0] + "/links/" + ids[2]);
        assertIsOk(unlinked);
        assertEquals(List.of(ids[1] + ":b:false"), links(ids[0]));
        assertEquals(1L, linkRows());
    }

    @Test
    void aConversationCannotLinkToItself() {
        login();
        long id = Tx.run(() -> conv(newAgent("links-self"), "a", 1, 1));

        var resp = PUT("/api/conversations/" + id + "/links/" + id, JSON, "");

        assertEquals(400, resp.status.intValue());
        assertEquals("A conversation cannot link to itself.", errorMessage(resp));
        assertEquals(0L, linkRows());
    }

    @Test
    void aSubagentsConversationDoesNotLink() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-child");
            long parentId = conv(agent, "parent", 1, 1);
            var child = ConversationService.create(agent, "web", "child");
            child.parentConversation = Conversation.findById(parentId);
            child.save();
            return new long[]{parentId, child.id};
        });

        var resp = PUT("/api/conversations/" + ids[0] + "/links/" + ids[1], JSON, "");

        assertEquals(400, resp.status.intValue());
        assertEquals("Only the conversations the Conversations page lists link, not a subagent's.", errorMessage(resp));
        assertEquals(0L, linkRows());
    }

    @Test
    void aMissingConversationOnEitherSideIs404() {
        login();
        long id = Tx.run(() -> conv(newAgent("links-missing"), "a", 1, 1));

        assertEquals(404, PUT("/api/conversations/" + id + "/links/999999", JSON, "").status.intValue());
        assertEquals(404, PUT("/api/conversations/999999/links/" + id, JSON, "").status.intValue());
        assertEquals(404, DELETE("/api/conversations/" + id + "/links/999999").status.intValue());
        assertEquals(0L, linkRows());
    }

    @Test
    void linkingLeavesLastActivityAlone() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-activity");
            return new long[]{conv(agent, "a", 1, 4), conv(agent, "b", 2, 7)};
        });

        assertIsOk(PUT("/api/conversations/" + ids[0] + "/links/" + ids[1], JSON, ""));
        assertIsOk(DELETE("/api/conversations/" + ids[0] + "/links/" + ids[1]));

        assertEquals(List.of(at(4), at(7)), Tx.run(() -> List.of(updatedAt(ids[0]), updatedAt(ids[1]))));
    }

    // ── groups ────────────────────────────────────────────────────────

    @Test
    void aBToCAndAToBMakeOneGroupLabelledByItsOldestMemberWithMembersNewestFirst() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-chain");
            return new long[]{conv(agent, "a", 3, 4), conv(agent, "b", 1, 9), conv(agent, "c", 2, 6),
                    conv(agent, "loner", 4, 10)};
        });
        link(ids[0], ids[1]);
        link(ids[1], ids[2]);

        assertEquals(List.of("b (3) @" + at(9) + ": b, c, a"), groups(""));
    }

    @Test
    void groupsOrderByTheirNewestMemberActivity() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-order");
            return new long[]{conv(agent, "old-1", 1, 2), conv(agent, "old-2", 2, 3),
                    conv(agent, "new-1", 3, 8), conv(agent, "new-2", 4, 5)};
        });
        link(ids[0], ids[1]);
        link(ids[2], ids[3]);

        assertEquals(List.of("new-1 (2) @" + at(8) + ": new-1, new-2", "old-1 (2) @" + at(3) + ": old-2, old-1"),
                groups(""));
    }

    @Test
    void aSideConversationJoinsTheGroupOfTheOneItStartedFromWithoutALinkRow() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-side");
            long origin = conv(agent, "origin", 1, 3);
            long other = conv(agent, "other", 2, 4);
            long side = conv(agent, "side", 3, 5);
            setSideOf(side, origin);
            return new long[]{origin, other, side};
        });
        link(ids[0], ids[1]);

        assertEquals(List.of("origin (3) @" + at(5) + ": side, other, origin"), groups(""));
        assertEquals(1L, linkRows());
        assertEquals(List.of(ids[0] + ":origin:true"), links(ids[2]));
        assertEquals(List.of(ids[2] + ":side:true", ids[1] + ":other:false"), links(ids[0]));
    }

    @Test
    void aSideConversationsImplicitLinkCannotBeRemovedAndLinkingItAgainStoresNothing() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-side-fixed");
            long origin = conv(agent, "origin", 1, 1);
            long side = conv(agent, "side", 2, 2);
            setSideOf(side, origin);
            return new long[]{origin, side};
        });

        assertIsOk(PUT("/api/conversations/" + ids[1] + "/links/" + ids[0], JSON, ""));
        assertEquals(0L, linkRows());

        var resp = DELETE("/api/conversations/" + ids[0] + "/links/" + ids[1]);
        assertEquals(400, resp.status.intValue());
        assertEquals("A side conversation stays linked to the conversation it started from; that link cannot be removed.",
                errorMessage(resp));
        assertEquals(List.of(ids[0] + ":origin:true"), links(ids[1]));
    }

    @Test
    void aSideWhoseOriginWasDeletedCountsAsNotLinked() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-orphan");
            long origin = conv(agent, "origin", 1, 1);
            long side = conv(agent, "side", 2, 2);
            setSideOf(side, origin);
            return new long[]{origin, side};
        });
        assertEquals(1, groups("").size());

        assertIsOk(DELETE("/api/conversations/" + ids[0]));

        assertEquals(List.of(), groups(""));
        assertEquals(List.of(ids[1]), listIds("linked=false"));
        assertEquals(List.of(), links(ids[1]));
    }

    @Test
    void aFilterReturnsEveryGroupWithAMatchingMemberWhole() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-filter");
            return new long[]{conv(agent, "alpha plan", 1, 2), conv(agent, "beta notes", 2, 3),
                    conv(agent, "gamma", 3, 4), conv(agent, "delta", 4, 5)};
        });
        link(ids[0], ids[1]);
        link(ids[2], ids[3]);

        assertEquals(List.of("alpha plan (2) @" + at(3) + ": beta notes, alpha plan"), groups("?name=ALPHA"));
        assertEquals(List.of(), groups("?name=nothing-matches"));
    }

    @Test
    void theLinkedFilterSplitsTheListAndRowsCountTheirLinks() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-list");
            return new long[]{conv(agent, "a", 1, 1), conv(agent, "b", 2, 2), conv(agent, "c", 3, 3),
                    conv(agent, "solo", 4, 4)};
        });
        link(ids[0], ids[1]);
        link(ids[1], ids[2]);

        assertEquals(List.of(ids[3]), listIds("linked=false"));
        assertEquals(List.of(ids[0], ids[1], ids[2]), listIds("linked=true"));
        assertEquals(List.of(ids[0], ids[1], ids[2], ids[3]), listIds(""));
        assertEquals(List.of("a=1", "b=2", "c=1", "solo=0"), linkCounts(""));
    }

    // ── the caller's reach ────────────────────────────────────────────

    @Test
    void anAgentNeverSeesAGroupJoinedThroughAnotherAgentsConversation() {
        login();
        long[] seeded = Tx.run(() -> {
            var caller = newAgent("links-scope-caller");
            var alien = newAgent("links-scope-alien");
            return new long[]{caller.id, conv(caller, "mine-1", 1, 1), conv(alien, "bridge", 2, 2),
                    conv(caller, "mine-2", 3, 3)};
        });
        long callerId = seeded[0];
        link(seeded[1], seeded[2]);
        link(seeded[2], seeded[3]);
        assertEquals(List.of("mine-1 (3) @" + at(3) + ": mine-2, bridge, mine-1"), groups(""));
        clearCookies();

        assertEquals("[]", getContent(asAgent(() -> GET(agentRequest(callerId), "/api/conversations/groups"))));
        var notLinked = JsonParser.parseString(getContent(asAgent(() ->
                GET(agentRequest(callerId), "/api/conversations?sort=preview&dir=asc&linked=false")))).getAsJsonArray();
        assertEquals(List.of("mine-1=0", "mine-2=0"), countsOf(notLinked));
        var detail = JsonParser.parseString(getContent(asAgent(() ->
                GET(agentRequest(callerId), "/api/conversations/" + seeded[1])))).getAsJsonObject();
        assertEquals("[]", detail.get("links").toString());
    }

    @Test
    void anAgentCannotLinkToAnotherAgentsConversation() {
        login();
        long[] seeded = Tx.run(() -> {
            var caller = newAgent("links-refuse-caller");
            var alien = newAgent("links-refuse-alien");
            return new long[]{caller.id, conv(caller, "mine", 1, 1), conv(caller, "mine-too", 2, 2),
                    conv(alien, "theirs", 3, 3)};
        });
        clearCookies();

        var own = asAgent(() -> PUT(agentRequest(seeded[0]),
                "/api/conversations/" + seeded[1] + "/links/" + seeded[2], JSON, ""));
        assertIsOk(own);
        var alien = asAgent(() -> PUT(agentRequest(seeded[0]),
                "/api/conversations/" + seeded[1] + "/links/" + seeded[3], JSON, ""));

        assertEquals(403, alien.status.intValue());
        assertEquals("Conversation " + seeded[3] + " belongs to another agent.", errorMessage(alien));
        assertEquals(1L, linkRows());
    }

    // ── deletes ───────────────────────────────────────────────────────

    @Test
    void deletingTheMiddleOfAChainSplitsTheGroupAndLeavesNoLinkRow() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("links-delete");
            return new long[]{conv(agent, "a", 1, 1), conv(agent, "b", 2, 2), conv(agent, "c", 3, 3)};
        });
        link(ids[0], ids[1]);
        link(ids[1], ids[2]);
        assertEquals(1, groups("").size());

        assertIsOk(DELETE("/api/conversations/" + ids[1]));

        assertEquals(List.of(), groups(""));
        assertEquals(0L, linkRows());
        assertEquals(List.of(ids[0], ids[2]), listIds("linked=false"));
    }

    // ── helpers ───────────────────────────────────────────────────────

    private void link(long a, long b) {
        assertIsOk(PUT("/api/conversations/" + a + "/links/" + b, JSON, ""));
    }

    /** Each link of {@code id} as the operator sees it: {@code id:name:implicit}, in the order answered. */
    private List<String> links(long id) {
        var detail = JsonParser.parseString(getContent(GET("/api/conversations/" + id))).getAsJsonObject();
        var out = new ArrayList<String>();
        for (var l : detail.getAsJsonArray("links")) {
            var o = l.getAsJsonObject();
            out.add(o.get("id").getAsLong() + ":" + o.get("name").getAsString() + ":" + o.get("implicit").getAsBoolean());
        }
        return out;
    }

    /** Each group as {@code label (size) @lastActivity: member names in order}. */
    private List<String> groups(String query) {
        var body = JsonParser.parseString(getContent(GET("/api/conversations/groups" + query))).getAsJsonArray();
        var out = new ArrayList<String>();
        for (var g : body) {
            var o = g.getAsJsonObject();
            var names = new ArrayList<String>();
            o.getAsJsonArray("conversations").forEach(c -> names.add(c.getAsJsonObject().get("preview").getAsString()));
            out.add(o.get("label").getAsString() + " (" + o.get("size").getAsInt() + ") @"
                    + o.get("lastActivity").getAsString() + ": " + String.join(", ", names));
        }
        return out;
    }

    private List<Long> listIds(String query) {
        var rows = JsonParser.parseString(getContent(GET("/api/conversations?sort=preview&dir=asc&" + query)))
                .getAsJsonArray();
        var out = new ArrayList<Long>();
        rows.forEach(r -> out.add(r.getAsJsonObject().get("id").getAsLong()));
        return out;
    }

    private List<String> linkCounts(String query) {
        return countsOf(JsonParser.parseString(getContent(GET("/api/conversations?sort=preview&dir=asc&" + query)))
                .getAsJsonArray());
    }

    private static List<String> countsOf(JsonArray rows) {
        var out = new ArrayList<String>();
        for (JsonElement r : rows) {
            JsonObject o = r.getAsJsonObject();
            out.add(o.get("preview").getAsString() + "=" + o.get("linkCount").getAsLong());
        }
        return out;
    }

    private static long linkRows() {
        return Tx.run(() -> ConversationLink.count());
    }

    private static String errorMessage(Http.Response resp) {
        return JsonParser.parseString(getContent(resp)).getAsJsonObject().get("message").getAsString();
    }

    private static String at(int hour) {
        return T0.plusSeconds(hour * 3600L).toString();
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

    /** A web conversation named {@code preview}, created at hour {@code created} and last active at {@code updated}. */
    private static long conv(Agent agent, String preview, int created, int updated) {
        var c = ConversationService.create(agent, "web", "peer-" + preview);
        c.preview = preview;
        c.save();
        JPA.em().createQuery("UPDATE Conversation c SET c.createdAt = :created, c.updatedAt = :updated WHERE c.id = :id")
                .setParameter("created", T0.plusSeconds(created * 3600L))
                .setParameter("updated", T0.plusSeconds(updated * 3600L))
                .setParameter("id", c.id)
                .executeUpdate();
        return c.id;
    }

    private static void setSideOf(long side, long origin) {
        JPA.em().createQuery("UPDATE Conversation c SET c.sideOfId = :origin WHERE c.id = :id")
                .setParameter("origin", origin)
                .setParameter("id", side)
                .executeUpdate();
    }

    private static String updatedAt(long id) {
        Conversation c = Conversation.findById(id);
        return c.updatedAt.toString();
    }

    private static Http.Request agentRequest(Long agentId) {
        var request = newRequest();
        var token = AuthFixture.seedBearerToken();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + token));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));
        return request;
    }

    /** A bearer call answers with a Set-Cookie carrying the agent principal, and FunctionalTest's saved cookies are
     *  JVM-global, so one left behind would 403 a sibling class. */
    private Http.Response asAgent(Supplier<Http.Response> call) {
        try {
            return call.get();
        } finally {
            clearCookies();
        }
    }
}
