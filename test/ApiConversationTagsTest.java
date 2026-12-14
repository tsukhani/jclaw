import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Conversation;
import models.ConversationTag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationService;
import services.ConversationTags;
import services.Tx;

import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Conversation tags over the real HTTP stack (JF-1028): the replace route and its rules, the add and remove routes the
 * page edits through (JF-1034), the list's {@code tag} filter and row {@code tags}, the tags in use, the caller's reach,
 * and that tags go with their conversation on every delete.
 */
class ApiConversationTagsTest extends FunctionalTest {

    private static final String JSON = "application/json";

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

    // ── replace and normalize ─────────────────────────────────────────

    @Test
    void putReplacesTheSetNormalizedDeduplicatedAndSorted() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-norm"), "Hi"));

        var resp = putTags(id, "[\"  Q3   Launch \", \"launch\", \"LAUNCH\", \"Beta\"]");

        assertIsOk(resp);
        assertEquals("{\"tags\":[\"beta\",\"launch\",\"q3 launch\"]}", getContent(resp));
        assertEquals(List.of("beta", "launch", "q3 launch"), storedTags(id));
    }

    @Test
    void putDropsTheTagsTheNewSetLeavesOutAndKeepsTheRest() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-replace"), "Hi"));
        assertIsOk(putTags(id, "[\"a\", \"b\"]"));

        assertEquals("{\"tags\":[\"b\",\"c\"]}", getContent(putTags(id, "[\"b\", \"c\"]")));
        assertEquals(List.of("b", "c"), storedTags(id));
    }

    @Test
    void anEmptyArrayClearsEveryTag() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-clear"), "Hi"));
        assertIsOk(putTags(id, "[\"a\"]"));

        assertEquals("{\"tags\":[]}", getContent(putTags(id, "[]")));
        assertEquals(List.of(), storedTags(id));
    }

    @Test
    void theDetailAndListRowsCarryTheTagsSortedAndAnUntaggedRowAnEmptyList() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("tags-rows");
            return new long[]{newConv(agent, "tagged"), newConv(agent, "plain")};
        });
        assertIsOk(putTags(ids[0], "[\"zeta\", \"alpha\"]"));

        var detail = JsonParser.parseString(getContent(GET("/api/conversations/" + ids[0]))).getAsJsonObject();
        assertEquals("[\"alpha\",\"zeta\"]", detail.get("tags").toString());

        var rows = JsonParser.parseString(getContent(GET("/api/conversations"))).getAsJsonArray();
        var tagsById = new HashMap<Long, String>();
        rows.forEach(r -> tagsById.put(r.getAsJsonObject().get("id").getAsLong(),
                r.getAsJsonObject().get("tags").toString()));
        assertEquals("[\"alpha\",\"zeta\"]", tagsById.get(ids[0]));
        assertEquals("[]", tagsById.get(ids[1]));
    }

    // ── rules, each on both sides of its limit ────────────────────────

    @Test
    void aTagOfFortyCharactersLandsAndOneOfFortyOneIsRefusedStoringNothing() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-len"), "Hi"));
        var forty = "x".repeat(40);
        assertIsOk(putTags(id, "[\"" + forty + "\"]"));

        var fortyOne = "y".repeat(41);
        var resp = putTags(id, "[\"keep\", \"" + fortyOne + "\"]");

        assertEquals(400, resp.status.intValue());
        assertEquals("A tag is at most 40 characters: \"" + fortyOne + "\" has 41.", errorMessage(resp));
        assertEquals(List.of(forty), storedTags(id));
    }

    @Test
    void whitespaceThatCollapsesBringsALongTagUnderTheLimit() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-collapse"), "Hi"));
        var padded = "a" + " ".repeat(30) + "b".repeat(38);

        assertEquals("{\"tags\":[\"a " + "b".repeat(38) + "\"]}", getContent(putTags(id, "[\"" + padded + "\"]")));
    }

    @Test
    void twentyTagsLandAndTwentyOneAreRefusedStoringNothing() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-count"), "Hi"));
        assertIsOk(putTags(id, jsonArray(IntStream.rangeClosed(1, 20).mapToObj(i -> "t" + i).toList())));
        assertEquals(20, storedTags(id).size());

        var resp = putTags(id, jsonArray(IntStream.rangeClosed(1, 21).mapToObj(i -> "u" + i).toList()));

        assertEquals(400, resp.status.intValue());
        assertEquals("A conversation holds at most 20 tags; this would give it 21.", errorMessage(resp));
        assertEquals("t1", storedTags(id).getFirst());
        assertEquals(20, storedTags(id).size());
    }

    @Test
    void duplicatesCountOnceTowardTheCap() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-dupes"), "Hi"));
        var twentyAndRepeats = new ArrayList<>(IntStream.rangeClosed(1, 20).mapToObj(i -> "t" + i).toList());
        twentyAndRepeats.add("T1");
        twentyAndRepeats.add(" t2 ");

        assertIsOk(putTags(id, jsonArray(twentyAndRepeats)));
        assertEquals(20, storedTags(id).size());
    }

    @Test
    void aTagWithACommaIsRefused() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-comma"), "Hi"));

        var resp = putTags(id, "[\"red, green\"]");

        assertEquals(400, resp.status.intValue());
        assertEquals("A tag cannot contain a comma: \"red, green\".", errorMessage(resp));
        assertEquals(List.of(), storedTags(id));
    }

    @Test
    void aTagThatIsOnlyWhitespaceIsRefused() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-blank"), "Hi"));

        var resp = putTags(id, "[\"ok\", \"   \"]");

        assertEquals(400, resp.status.intValue());
        assertEquals("A tag cannot be empty.", errorMessage(resp));
        assertEquals(List.of(), storedTags(id));
    }

    @ParameterizedTest(name = "malformedBody[{0}]")
    @ValueSource(strings = {"{}", "{\"tags\": \"launch\"}", "{\"tags\": [\"a\", 3]}", "{\"tags\": null}"})
    void aBodyWithoutAnArrayOfStringsIsRefused(String body) {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-bad-" + body.length()), "Hi"));

        var resp = PUT("/api/conversations/" + id + "/tags", JSON, body);

        assertEquals(400, resp.status.intValue());
        assertEquals("A 'tags' array of strings is required.", errorMessage(resp));
    }

    @Test
    void aSubagentsConversationTakesNoTags() {
        login();
        long childId = Tx.run(() -> {
            var agent = newAgent("tags-child");
            Conversation parent = Conversation.findById(newConv(agent, "parent"));
            var child = ConversationService.create(agent, "web", "child");
            child.parentConversation = parent;
            child.save();
            return child.id;
        });

        var resp = putTags(childId, "[\"launch\"]");

        assertEquals(400, resp.status.intValue());
        assertEquals("Only the conversations the Conversations page lists take tags, not a subagent's.",
                errorMessage(resp));
        assertEquals(List.of(), storedTags(childId));
    }

    @Test
    void anUnknownConversationIs404() {
        login();
        assertEquals(404, putTags(999_999L, "[\"a\"]").status.intValue());
    }

    @Test
    void taggingLeavesLastActivityAlone() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-activity"), "Hi"));
        var before = Tx.run(() -> updatedAt(id));

        assertIsOk(putTags(id, "[\"a\", \"b\"]"));
        assertIsOk(putTags(id, "[\"c\"]"));

        assertEquals(before, Tx.run(() -> updatedAt(id)));
    }

    // ── add and remove, leaving the tags not named ────────────────────

    @Test
    void anAddKeepsTheTagsAlreadyThereAndOneAlreadyCarriedIsANoOp() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-add"), "Hi"));
        assertIsOk(putTags(id, "[\"a\", \"b\"]"));

        var resp = postTags(id, "[\"  C \", \"A\"]");

        assertIsOk(resp);
        assertEquals("{\"tags\":[\"a\",\"b\",\"c\"]}", getContent(resp));
        assertEquals(List.of("a", "b", "c"), storedTags(id));
    }

    @Test
    void aRemoveKeepsTheOtherTagsAndOneNotCarriedIsANoOp() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-remove"), "Hi"));
        assertIsOk(putTags(id, "[\"a\", \"b\", \"c\"]"));

        var resp = deleteTags(id, "[\" B \", \"zzz\"]");

        assertIsOk(resp);
        assertEquals("{\"tags\":[\"a\",\"c\"]}", getContent(resp));
        assertEquals(List.of("a", "c"), storedTags(id));
    }

    @Test
    void aTagAnAgentAddedSurvivesTheOperatorsAddAndRemove() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-concurrent"), "Hi"));
        assertIsOk(putTags(id, "[\"launch\", \"q3\"]"));
        // What conversation_tag does while the operator's page still shows only launch and q3.
        Tx.run(() -> ConversationTags.add(Conversation.findById(id), List.of("agent note")));

        assertEquals("{\"tags\":[\"agent note\",\"beta\",\"launch\",\"q3\"]}", getContent(postTags(id, "[\"beta\"]")));
        assertEquals("{\"tags\":[\"agent note\",\"beta\",\"launch\"]}", getContent(deleteTags(id, "[\"q3\"]")));
        assertEquals(List.of("agent note", "beta", "launch"), storedTags(id));
    }

    @Test
    void anAddReachingTwentyTagsLandsAndOnePastItIsRefusedStoringNothing() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-add-cap"), "Hi"));
        assertIsOk(putTags(id, jsonArray(IntStream.rangeClosed(1, 19).mapToObj(i -> "t" + i).toList())));

        assertIsOk(postTags(id, "[\"t20\"]"));
        assertEquals(20, storedTags(id).size());
        assertIsOk(postTags(id, "[\"t1\"]"));

        var resp = postTags(id, "[\"t21\"]");

        assertEquals(400, resp.status.intValue());
        assertEquals("A conversation holds at most 20 tags; this would give it 21.", errorMessage(resp));
        assertEquals(20, storedTags(id).size());
        assertFalse(storedTags(id).contains("t21"));
    }

    @Test
    void anAddBreakingATagRuleIsRefusedAndKeepsTheTagsThere() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-add-rule"), "Hi"));
        assertIsOk(putTags(id, "[\"keep\"]"));

        var resp = postTags(id, "[\"fine\", \"red, green\"]");

        assertEquals(400, resp.status.intValue());
        assertEquals("A tag cannot contain a comma: \"red, green\".", errorMessage(resp));
        assertEquals(List.of("keep"), storedTags(id));
    }

    @Test
    void removingATagNoRuleWouldStoreIsANoOp() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-remove-rule"), "Hi"));
        assertIsOk(putTags(id, "[\"keep\"]"));

        var resp = deleteTags(id, "[\"red, green\", \"" + "z".repeat(41) + "\"]");

        assertEquals("{\"tags\":[\"keep\"]}", getContent(resp));
        assertEquals(List.of("keep"), storedTags(id));
    }

    @ParameterizedTest(name = "malformedBody[{0}]")
    @ValueSource(strings = {"POST {}", "POST {\"tags\": \"launch\"}", "DELETE {}", "DELETE {\"tags\": [\"a\", 3]}"})
    void anAddOrRemoveWithoutAnArrayOfStringsIsRefusedChangingNothing(String methodAndBody) {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-delta-bad-" + methodAndBody.length()), "Hi"));
        assertIsOk(putTags(id, "[\"keep\"]"));
        var method = methodAndBody.substring(0, methodAndBody.indexOf(' '));
        var body = methodAndBody.substring(method.length() + 1);
        var url = "/api/conversations/" + id + "/tags";

        var resp = method.equals("POST") ? POST(url, JSON, body) : sendDelete(withSavedCookies(newRequest()), url, body);

        assertEquals(400, resp.status.intValue());
        assertEquals("A 'tags' array of strings is required.", errorMessage(resp));
        assertEquals(List.of("keep"), storedTags(id));
    }

    @Test
    void aSubagentsConversationTakesNoAddedTagAndHasNoneToRemove() {
        login();
        long childId = Tx.run(() -> {
            var agent = newAgent("tags-delta-child");
            Conversation parent = Conversation.findById(newConv(agent, "parent"));
            var child = ConversationService.create(agent, "web", "child");
            child.parentConversation = parent;
            child.save();
            return child.id;
        });

        var add = postTags(childId, "[\"launch\"]");
        assertEquals(400, add.status.intValue());
        assertEquals("Only the conversations the Conversations page lists take tags, not a subagent's.",
                errorMessage(add));

        assertEquals("{\"tags\":[]}", getContent(deleteTags(childId, "[\"launch\"]")));
        assertEquals(List.of(), storedTags(childId));
    }

    @Test
    void anAddOrRemoveOnAnUnknownConversationIs404() {
        login();
        assertEquals(404, postTags(999_999L, "[\"a\"]").status.intValue());
        assertEquals(404, deleteTags(999_999L, "[\"a\"]").status.intValue());
    }

    @Test
    void anAgentAddsAndRemovesOnlyOnItsOwnConversations() {
        login();
        long[] seeded = Tx.run(() -> {
            var caller = newAgent("tags-delta-caller");
            var alien = newAgent("tags-delta-alien");
            return new long[]{caller.id, newConv(caller, "own"), newConv(alien, "alien")};
        });
        long callerId = seeded[0];
        long ownId = seeded[1];
        long alienId = seeded[2];
        assertIsOk(putTags(ownId, "[\"mine\"]"));
        assertIsOk(putTags(alienId, "[\"theirs\"]"));
        clearCookies();
        var ownUrl = "/api/conversations/" + ownId + "/tags";
        var alienUrl = "/api/conversations/" + alienId + "/tags";

        var added = asAgent(() -> POST(agentRequest(callerId), ownUrl, JSON, "{\"tags\": [\"more\"]}"));
        assertEquals("{\"tags\":[\"mine\",\"more\"]}", getContent(added));
        var removed = asAgent(() -> sendDelete(agentRequest(callerId), ownUrl, "{\"tags\": [\"mine\"]}"));
        assertEquals("{\"tags\":[\"more\"]}", getContent(removed));

        var alienAdd = asAgent(() -> POST(agentRequest(callerId), alienUrl, JSON, "{\"tags\": [\"hijacked\"]}"));
        var alienRemove = asAgent(() -> sendDelete(agentRequest(callerId), alienUrl, "{\"tags\": [\"theirs\"]}"));
        assertEquals(List.of(403, 403), List.of(alienAdd.status.intValue(), alienRemove.status.intValue()));
        assertEquals("Conversation " + alienId + " belongs to another agent.", errorMessage(alienRemove));
        assertEquals(List.of("theirs"), storedTags(alienId));
    }

    // ── the list filter ───────────────────────────────────────────────

    @Test
    void theTagFilterMatchesTheNormalizedTagAndCombinesWithTheOtherFilters() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("tags-filter");
            return new long[]{newConv(agent, "launch plan"), newConv(agent, "launch retro"), newConv(agent, "other")};
        });
        assertIsOk(putTags(ids[0], "[\"q3 launch\"]"));
        assertIsOk(putTags(ids[1], "[\"q3 launch\", \"retro\"]"));
        assertIsOk(putTags(ids[2], "[\"retro\"]"));

        assertEquals(List.of(ids[0], ids[1]), listIds("tag=" + encode("  Q3   LAUNCH ")));
        assertEquals(List.of(ids[1]), listIds("tag=" + encode("q3 launch") + "&name=retro"));
        assertEquals(List.of(), listIds("tag=nothing"));
    }

    @Test
    void severalTagsListOnlyTheConversationsCarryingAllOfThemInEitherOrder() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("tags-multi");
            return new long[]{newConv(agent, "tagmulti both"), newConv(agent, "tagmulti first"),
                    newConv(agent, "tagmulti second"), newConv(agent, "tagmulti all three")};
        });
        assertIsOk(putTags(ids[0], "[\"alpha\", \"beta\"]"));
        assertIsOk(putTags(ids[1], "[\"alpha\"]"));
        assertIsOk(putTags(ids[2], "[\"beta\"]"));
        assertIsOk(putTags(ids[3], "[\"alpha\", \"beta\", \"gamma\"]"));

        assertEquals(List.of(ids[3], ids[0]), listIds("tag=alpha&tag=beta&name=tagmulti"));
        assertEquals(List.of(ids[3], ids[0]), listIds("tag=beta&tag=alpha&name=tagmulti"));
        assertEquals(List.of(ids[3]), listIds("tag=alpha&tag=BETA&tag=gamma&name=tagmulti"));
        assertEquals(List.of(ids[3], ids[0], ids[1]), listIds("tag=alpha&tag=ALPHA&name=tagmulti"));
        assertEquals(List.of(), listIds("tag=alpha&tag=nothing&name=tagmulti"));
    }

    @Test
    void twentyTagsInAFilterCanMatchAndTwentyOneMatchNothing() {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-filter-cap"), "tagcap full"));
        var twenty = IntStream.rangeClosed(1, 20).mapToObj(i -> "cap-" + i).toList();
        assertIsOk(putTags(id, jsonArray(twenty)));
        String query = twenty.stream().map(t -> "tag=" + t).collect(Collectors.joining("&")) + "&name=tagcap";

        assertEquals(List.of(id), listIds(query));
        assertEquals(List.of(id), listIds(query + "&tag=CAP-1"));
        assertEquals(List.of(), listIds(query + "&tag=cap-21"));
    }

    @Test
    void theGroupsTakeSeveralTagsAndKeepAGroupOneOfWhoseMembersCarriesThemAll() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("tags-groups");
            return new long[]{newConv(agent, "taggroup a"), newConv(agent, "taggroup b"),
                    newConv(agent, "taggroup c"), newConv(agent, "taggroup d")};
        });
        assertIsOk(PUT("/api/conversations/" + ids[0] + "/links/" + ids[1], JSON, ""));
        assertIsOk(PUT("/api/conversations/" + ids[2] + "/links/" + ids[3], JSON, ""));
        assertIsOk(putTags(ids[0], "[\"alpha\", \"beta\"]"));
        assertIsOk(putTags(ids[1], "[\"alpha\"]"));
        assertIsOk(putTags(ids[2], "[\"alpha\"]"));
        assertIsOk(putTags(ids[3], "[\"beta\"]"));

        assertEquals(List.of(List.of(ids[0], ids[1])), groupMembers("tag=alpha&tag=beta&name=taggroup"));
        assertEquals(List.of(List.of(ids[0], ids[1]), List.of(ids[2], ids[3])),
                groupMembers("tag=alpha&name=taggroup"));
    }

    @Test
    void deleteAllMatchingTakesSeveralTagsAsAnArrayOrOneAsAString() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = newAgent("tags-del-filter");
            return new long[]{newConv(agent, "tagdel both"), newConv(agent, "tagdel one"), newConv(agent, "tagdel other")};
        });
        assertIsOk(putTags(ids[0], "[\"alpha\", \"beta\"]"));
        assertIsOk(putTags(ids[1], "[\"alpha\"]"));
        assertIsOk(putTags(ids[2], "[\"beta\"]"));

        var both = deleteMatching("{\"name\": \"tagdel\", \"tag\": [\"Alpha\", \"beta\"]}");
        assertEquals("{\"deleted\":1}", getContent(both));
        assertEquals(List.of(ids[1], ids[2]), listIds("name=tagdel"));

        var one = deleteMatching("{\"name\": \"tagdel\", \"tag\": \"alpha\"}");
        assertEquals("{\"deleted\":1}", getContent(one));
        assertEquals(List.of(ids[2]), listIds("name=tagdel"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[1]", "[\"beta\", null]", "{}", "7"})
    void deleteAllMatchingRefusesATagFilterItCannotReadAndDeletesNothing(String tagJson) {
        login();
        long id = Tx.run(() -> newConv(newAgent("tags-del-bad"), "tagbad kept"));
        assertIsOk(putTags(id, "[\"beta\"]"));

        var refused = deleteMatching("{\"name\": \"tagbad\", \"tag\": " + tagJson + "}");
        assertEquals(400, refused.status.intValue());
        assertEquals("filter.tag is a tag or an array of tags.", errorMessage(refused));
        assertEquals(List.of(id), listIds("name=tagbad"));
    }

    // ── tags in use, and the caller's reach ───────────────────────────

    @Test
    void tagsInUseCountConversationsMostUsedFirstThenByName() {
        login();
        long[] ids = Tx.run(() -> {
            var one = newAgent("tags-use-a");
            var two = newAgent("tags-use-b");
            return new long[]{newConv(one, "1"), newConv(one, "2"), newConv(two, "3")};
        });
        assertIsOk(putTags(ids[0], "[\"launch\", \"beta\"]"));
        assertIsOk(putTags(ids[1], "[\"launch\", \"alpha\"]"));
        assertIsOk(putTags(ids[2], "[\"launch\"]"));

        assertEquals("[{\"tag\":\"launch\",\"count\":3},{\"tag\":\"alpha\",\"count\":1},{\"tag\":\"beta\",\"count\":1}]",
                getContent(GET("/api/conversations/tags")));
    }

    @Test
    void anAgentSeesOnlyItsOwnTagsInUse() {
        login();
        long[] seeded = Tx.run(() -> {
            var caller = newAgent("tags-scope-caller");
            var alien = newAgent("tags-scope-alien");
            return new long[]{caller.id, newConv(caller, "own"), newConv(alien, "alien")};
        });
        long callerId = seeded[0];
        assertIsOk(putTags(seeded[1], "[\"mine\"]"));
        assertIsOk(putTags(seeded[2], "[\"theirs\"]"));
        clearCookies();

        var inUse = asAgent(() -> GET(agentRequest(callerId), "/api/conversations/tags"));
        assertEquals("[{\"tag\":\"mine\",\"count\":1}]", getContent(inUse));
    }

    @Test
    void anAgentCannotReplaceATagListSoTheOperatorsTagsStayAndItAddsInstead() {
        login();
        long[] seeded = Tx.run(() -> {
            var caller = newAgent("tags-replace-caller");
            return new long[]{caller.id, newConv(caller, "own")};
        });
        long callerId = seeded[0];
        long ownId = seeded[1];
        String url = "/api/conversations/" + ownId + "/tags";
        assertIsOk(putTags(ownId, "[\"operator note\"]"));
        clearCookies();

        var replace = asAgent(() -> PUT(agentRequest(callerId), url, JSON, "{\"tags\": [\"agent note\"]}"));
        assertEquals(403, replace.status.intValue());
        assertEquals("This endpoint is operator-only; an agent principal cannot call it.", errorMessage(replace));
        assertEquals(List.of("operator note"), storedTags(ownId));

        var added = asAgent(() -> POST(agentRequest(callerId), url, JSON, "{\"tags\": [\"agent note\"]}"));
        assertEquals("{\"tags\":[\"agent note\",\"operator note\"]}", getContent(added));
    }

    // ── deletes ───────────────────────────────────────────────────────

    @Test
    void tagsGoWithTheirConversationOnASingleABulkAndAnAgentDelete() {
        login();
        long[] seeded = Tx.run(() -> {
            var kept = newAgent("tags-del-kept");
            var doomed = newAgent("tags-del-agent");
            return new long[]{newConv(kept, "single"), newConv(kept, "bulk-1"), newConv(kept, "bulk-2"),
                    newConv(kept, "survivor"), newConv(doomed, "with-agent"), doomed.id};
        });
        for (int i = 0; i < 5; i++) assertIsOk(putTags(seeded[i], "[\"shared\", \"only-" + i + "\"]"));

        assertIsOk(DELETE("/api/conversations/" + seeded[0]));
        // The bulk route and the voice sweep both delete through this one JPQL delete.
        Tx.run(() -> ConversationService.deleteByIds(List.of(seeded[1], seeded[2])));
        Tx.run(() -> {
            Agent doomed = Agent.findById(seeded[5]);
            AgentService.delete(doomed);
        });

        assertEquals(List.of(List.of(), List.of(), List.of(), List.of("only-3", "shared"), List.of()),
                List.of(storedTags(seeded[0]), storedTags(seeded[1]), storedTags(seeded[2]), storedTags(seeded[3]),
                        storedTags(seeded[4])));
        assertEquals(2L, (long) Tx.run(() -> ConversationTag.count()));
        assertEquals("[{\"tag\":\"only-3\",\"count\":1},{\"tag\":\"shared\",\"count\":1}]",
                getContent(GET("/api/conversations/tags")));
    }

    // ── helpers ───────────────────────────────────────────────────────

    private Http.Response putTags(long id, String tagsArray) {
        return PUT("/api/conversations/" + id + "/tags", JSON, "{\"tags\": " + tagsArray + "}");
    }

    private Http.Response postTags(long id, String tagsArray) {
        return POST("/api/conversations/" + id + "/tags", JSON, "{\"tags\": " + tagsArray + "}");
    }

    private Http.Response deleteTags(long id, String tagsArray) {
        return sendDelete(withSavedCookies(newRequest()), "/api/conversations/" + id + "/tags",
                "{\"tags\": " + tagsArray + "}");
    }

    /** FunctionalTest's DELETE always sends an empty body; the remove route reads the tags from one. */
    private static Http.Response sendDelete(Http.Request request, String url, String json) {
        request.method = "DELETE";
        request.contentType = JSON;
        request.url = url;
        request.path = url;
        request.querystring = "";
        request.body = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        return makeRequest(request);
    }

    /** The login cookie lives in FunctionalTest's private {@code savedCookies}, which only its own helpers attach. */
    @SuppressWarnings("unchecked")
    private static Http.Request withSavedCookies(Http.Request request) {
        try {
            var field = FunctionalTest.class.getDeclaredField("savedCookies");
            field.setAccessible(true);
            var cookies = (Map<String, Http.Cookie>) field.get(null);
            if (cookies != null) request.cookies = cookies;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("FunctionalTest.savedCookies moved; the remove tests cannot log in", e);
        }
        return request;
    }

    private static List<String> storedTags(long id) {
        return Tx.run(() -> JPA.em()
                .createQuery("SELECT t.tag FROM ConversationTag t WHERE t.conversation.id = :id ORDER BY t.tag",
                        String.class)
                .setParameter("id", id)
                .getResultList());
    }

    private List<Long> listIds(String query) {
        var rows = JsonParser.parseString(getContent(GET("/api/conversations?sort=preview&dir=asc&" + query)))
                .getAsJsonArray();
        var out = new ArrayList<Long>();
        rows.forEach(r -> out.add(r.getAsJsonObject().get("id").getAsLong()));
        return out;
    }

    /** Each group's member ids in ascending order, the groups ordered by their first member. */
    private List<List<Long>> groupMembers(String query) {
        var groups = JsonParser.parseString(getContent(GET("/api/conversations/groups?" + query))).getAsJsonArray();
        var out = new ArrayList<List<Long>>();
        groups.forEach(g -> {
            var ids = new ArrayList<Long>();
            g.getAsJsonObject().getAsJsonArray("conversations")
                    .forEach(c -> ids.add(c.getAsJsonObject().get("id").getAsLong()));
            ids.sort(null);
            out.add(ids);
        });
        out.sort(Comparator.comparing(ids -> ids.getFirst()));
        return out;
    }

    private Http.Response deleteMatching(String filterJson) {
        return sendDelete(withSavedCookies(newRequest()), "/api/conversations", "{\"filter\": " + filterJson + "}");
    }

    private static String errorMessage(Http.Response resp) {
        return JsonParser.parseString(getContent(resp)).getAsJsonObject().get("message").getAsString();
    }

    private static String jsonArray(List<String> values) {
        return values.stream().map(v -> "\"" + v + "\"").collect(Collectors.joining(",", "[", "]"));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static Instant updatedAt(long id) {
        Conversation c = Conversation.findById(id);
        return c.updatedAt;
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

    private static long newConv(Agent agent, String preview) {
        var c = ConversationService.create(agent, "web", "peer-" + preview);
        c.preview = preview;
        c.save();
        return c.id;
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
