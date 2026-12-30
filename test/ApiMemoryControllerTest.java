import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import memory.MemoryCategory;
import memory.MemoryProvenance;
import memory.MemoryStoreFactory;
import memory.MemoryVectorSettings;
import models.Agent;
import models.Memory;
import models.MemoryAuthorType;
import models.MemoryEmbeddingGap;
import models.MemoryVerification;
import models.MemoryVerification.Kind;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http.Cookie;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import services.evals.MemoryEvalPaths;
import services.search.LuceneIndexer.Scope;
import services.search.MessageSearchRepository;
import services.search.MessageSearchTestHooks;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class ApiMemoryControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        // Seeding memories triggers Memory @PostPersist Lucene indexing; close the
        // index so the q LIKE-fallback path is deterministic.
        LuceneTestIndex.closedForTest();
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        MemoryStoreFactory.reset();
    }

    @AfterEach
    void release() {
        LuceneTestIndex.release();
    }

    private void login() {
        var resp = POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}");
        assertIsOk(resp);
    }

    // Memory is partitioned on the immutable agent id (JCLAW-531), and the
    // controller resolves that id back to the agent's name for display + filtering,
    // so a real Agent must exist. Create it once per name (reused across seeds).
    private String seedMemory(String agentName, String text, String category, double importance) {
        return Tx.run(() -> {
            Agent agent = Agent.find("name = ?1", agentName).first();
            if (agent == null) {
                agent = AgentService.create(agentName, "openrouter", "gpt-4.1");
            }
            return MemoryStoreFactory.get().store(String.valueOf(agent.id), text, category, importance);
        });
    }

    private long agentIdFor(String name) {
        return Tx.run(() -> {
            Agent a = Agent.find("name = ?1", name).first();
            return a.id;
        });
    }

    private String recall(long agentId, String query) {
        return getContent(POST("/api/memories/recall", "application/json",
                "{\"agentId\":\"%d\",\"query\":\"%s\"}".formatted(agentId, query)));
    }

    // ─── Recall introspection (JCLAW-937) ────────────────────────────────────

    @Test
    void recallRequiresAuth() {
        assertEquals(401, POST("/api/memories/recall", "application/json",
                "{\"agentId\":\"1\",\"query\":\"anything\"}").status.intValue());
    }

    @Test
    void recallRejectsAMissingQueryOrAgent() {
        login();
        assertEquals(400, POST("/api/memories/recall", "application/json",
                "{\"agentId\":\"1\"}").status.intValue());
        assertEquals(400, POST("/api/memories/recall", "application/json",
                "{\"query\":\"x\"}").status.intValue());
    }

    @Test
    void recallReturns404ForAnUnknownAgent() {
        login();
        assertEquals(404, POST("/api/memories/recall", "application/json",
                "{\"agentId\":\"999999\",\"query\":\"x\"}").status.intValue());
    }

    @Test
    void recallReportsCandidatesTheirScoresAndWhatWasSelected() {
        seedMemory("recall-agent", "The user prefers dark mode in every editor", "preference", 0.7);
        var agent = agentIdFor("recall-agent");
        login();

        var body = recall(agent, "dark mode");

        assertTrue(body.contains("dark mode in every editor"), body);
        assertTrue(body.contains("\"selected\":true"), "the match must be marked selected: " + body);
        // The settings that shaped the result travel with it, so a run is attributable.
        assertTrue(body.contains("\"relevanceWeight\""), body);
        assertTrue(body.contains("\"vectorBackend\""), body);
        assertTrue(body.contains("\"score\""), body);
    }

    @Test
    void recallDoesNotStampLastAccessedAt() {
        // The point of the endpoint is measurement. Stamping the decay anchor would let
        // an eval move the very signal it is measuring, and make a repeated run score
        // differently from the first.
        var id = seedMemory("recall-notouch", "The user prefers dark mode in every editor", "preference", 0.7);
        var agent = agentIdFor("recall-notouch");
        login();
        assertNull(Tx.run(() ->
                ((Memory) Memory.findById(Long.parseLong(id))).lastAccessedAt),
                "precondition: never recalled yet");

        recall(agent, "dark mode");

        assertNull(Tx.run(() ->
                ((Memory) Memory.findById(Long.parseLong(id))).lastAccessedAt),
                "inspecting recall must not count as an access");
    }

    // ─── Auth gate ───────────────────────────────────────────────────────────

    @Test
    void listRequiresAuth() {
        assertEquals(401, GET("/api/memories").status.intValue());
    }

    @Test
    void updateRequiresAuth() {
        var resp = PUT("/api/memories/1", "application/json", "{\"importance\":0.9}");
        assertEquals(401, resp.status.intValue());
    }

    @Test
    void deleteRequiresAuth() {
        assertEquals(401, DELETE("/api/memories/1").status.intValue());
    }

    // ─── List + filters ──────────────────────────────────────────────────────

    @Test
    void listsMemoriesAcrossAgentsWithAgentName() {
        seedMemory("alice", "The user prefers dark mode", "preference", 0.7);
        seedMemory("bob", "Operator is the sole admin", "core", 0.9);
        login();

        var body = getContent(GET("/api/memories"));
        assertTrue(body.contains("dark mode"), "alice's memory text present");
        assertTrue(body.contains("Operator is the sole admin"), "bob's memory text present");
        assertTrue(body.contains("alice"), "agent name alice present");
        assertTrue(body.contains("bob"), "agent name bob present");
    }

    @Test
    void filtersByAgent() {
        seedMemory("alice", "alice only fact", "fact", 0.5);
        seedMemory("bob", "bob only fact", "fact", 0.5);
        login();

        var body = getContent(GET("/api/memories?agent=alice"));
        assertTrue(body.contains("alice only fact"), "alice's memory present");
        assertFalse(body.contains("bob only fact"), "bob's memory excluded");
    }

    @Test
    void filtersByCategory() {
        seedMemory("alice", "a core memory", "core", 0.9);
        seedMemory("alice", "a plain fact memory", "fact", 0.5);
        login();

        var body = getContent(GET("/api/memories?category=core"));
        assertTrue(body.contains("a core memory"), "core memory present");
        assertFalse(body.contains("a plain fact memory"), "fact excluded");
    }

    // NB: free-text `q` search is intentionally not asserted here. It routes
    // through MessageSearch.searchIds(MEMORY, ...) (Lucene), whose behavior
    // depends on JVM-global search-backend state the dedicated *SearchTest
    // classes set up and this closed-index class does not — making a deterministic q
    // assertion in this (closed-index) controller test infeasible. The Lucene
    // scope itself is covered by the search-infra tests; q is verified live in
    // the Chrome UAT. The agent / category / importance filters below use plain
    // JPQL and are fully deterministic.

    @Test
    void filtersByImportanceThreshold() {
        seedMemory("alice", "high importance memory", "core", 0.9);
        seedMemory("alice", "boundary importance memory", "fact", 0.8);
        seedMemory("alice", "low importance memory", "fact", 0.4);
        login();

        // ">0.8" is strict: the 0.9 row stays; the 0.8 boundary and 0.4 row drop.
        var q = URLEncoder.encode(">0.8", StandardCharsets.UTF_8);
        var body = getContent(GET("/api/memories?importance=" + q));
        assertTrue(body.contains("high importance memory"), "above-threshold present");
        assertFalse(body.contains("boundary importance memory"), "strict > excludes the boundary value");
        assertFalse(body.contains("low importance memory"), "below-threshold excluded");
    }

    @Test
    void statusFilterSplitsActiveAndSupersededViews() {
        // JCLAW-557: the default view matches recall (active only); the
        // JCLAW-525 supersession trail is opt-in via status=superseded / all.
        var oldId = seedMemory("alice", "The user lives in Berlin", "fact", 0.7);
        var newId = seedMemory("alice", "The user lives in Porto", "fact", 0.7);
        Tx.run(() -> {
            Memory.<Memory>findById(Long.valueOf(oldId)).supersede(Long.valueOf(newId));
            return null;
        });
        login();

        var active = getContent(GET("/api/memories"));
        assertTrue(active.contains("Porto"), "active memory in the default view");
        assertFalse(active.contains("Berlin"), "superseded row hidden by default (matches recall)");

        var superseded = getContent(GET("/api/memories?status=superseded"));
        assertTrue(superseded.contains("Berlin"), "superseded view surfaces the trail");
        assertFalse(superseded.contains("Porto"), "active row excluded from the superseded view");
        assertTrue(superseded.contains("\"supersededAt\""), "DTO carries the supersession timestamp");
        assertTrue(superseded.contains("\"supersededById\":\"" + newId + "\""),
                "DTO carries the superseding memory id");

        var all = getContent(GET("/api/memories?status=all"));
        assertTrue(all.contains("Berlin") && all.contains("Porto"), "status=all shows both");
    }

    // ─── Agent type switch ───────────────────────────────────────────────────

    @Test
    void switchingAnAgentsTypeEitherWayKeepsItsMemories() {
        seedMemory("typed", "Ada takes her tea without milk", "preference", 0.7);
        seedMemory("typed", "The launch is planned for March", "fact", 0.6);
        long id = agentIdFor("typed");
        login();
        assertIsOk(GET("/api/agents/" + id + "/workspace/USER.md"));

        for (boolean serviceAgent : new boolean[] {true, false}) {
            assertIsOk(PUT("/api/agents/" + id, "application/json", "{\"serviceAgent\": " + serviceAgent + "}"));
            // USER.md follows the type, which is what shows the switch took effect rather than being refused.
            assertEquals(serviceAgent ? 404 : 200,
                    GET("/api/agents/" + id + "/workspace/USER.md").status.intValue());

            var listed = getContent(GET("/api/memories?agent=typed"));
            assertTrue(listed.contains("tea without milk"), "serviceAgent=" + serviceAgent + ": " + listed);
            assertTrue(listed.contains("planned for March"), "serviceAgent=" + serviceAgent + ": " + listed);
        }
    }

    // ─── Pagination (X-Total-Count) ──────────────────────────────────────────

    @Test
    void listSetsTotalCountHeaderReflectingFullMatchNotThePage() {
        seedMemory("alice", "mem one", "fact", 0.5);
        seedMemory("alice", "mem two", "fact", 0.5);
        seedMemory("bob", "mem three", "core", 0.9);
        login();

        // limit=2 caps the body to a page, but the header must report all 3.
        var resp = GET("/api/memories?limit=2");
        assertIsOk(resp);
        assertEquals("3", resp.getHeader("X-Total-Count"),
                "X-Total-Count reports the full match count, not the page size");
        assertEquals(2, countOccurrences(getContent(resp), "\"agentName\""),
                "body is capped to the requested page size");
    }

    @Test
    void listTotalCountHonorsTheFilter() {
        seedMemory("alice", "alice one", "fact", 0.5);
        seedMemory("alice", "alice two", "fact", 0.5);
        seedMemory("bob", "bob one", "core", 0.9);
        login();

        var resp = GET("/api/memories?agent=alice");
        assertIsOk(resp);
        assertEquals("2", resp.getHeader("X-Total-Count"),
                "count reflects the agent filter, not the whole table");
    }

    @Test
    void listTotalCountIsZeroForUnknownAgent() {
        seedMemory("alice", "alice one", "fact", 0.5);
        login();

        // Unknown agent → the resolve short-circuits to empty; count must be 0
        // (not a bare COUNT that would return the whole table).
        var resp = GET("/api/memories?agent=ghost");
        assertIsOk(resp);
        assertEquals("0", resp.getHeader("X-Total-Count"), "no rows for an unknown agent");
        assertFalse(getContent(resp).contains("alice one"), "no rows leaked");
    }

    // ─── Server-side sort ────────────────────────────────────────────────────

    @Test
    void sortsByImportanceServerSide() {
        seedMemory("alice", "lowimp", "fact", 0.2);
        seedMemory("alice", "highimp", "fact", 0.9);
        seedMemory("alice", "midimp", "fact", 0.5);
        login();

        var asc = getContent(GET("/api/memories?sort=importance&dir=asc"));
        assertTrue(asc.indexOf("lowimp") < asc.indexOf("midimp") && asc.indexOf("midimp") < asc.indexOf("highimp"),
                "ascending by importance is low<mid<high, got: " + asc);

        var desc = getContent(GET("/api/memories?sort=importance&dir=desc"));
        assertTrue(desc.indexOf("highimp") < desc.indexOf("midimp") && desc.indexOf("midimp") < desc.indexOf("lowimp"),
                "descending by importance is high<mid<low, got: " + desc);
    }

    @Test
    void sortsByAgentNameServerSide() {
        seedMemory("zeta", "z-mem", "fact", 0.5);
        seedMemory("alpha", "a-mem", "fact", 0.5);
        login();

        var asc = getContent(GET("/api/memories?sort=agent&dir=asc"));
        assertTrue(asc.indexOf("alpha") < asc.indexOf("zeta"),
                "ascending by agent name puts alpha before zeta, got: " + asc);
    }

    @Test
    void unknownSortColumnFallsBackToDefaultOrderNot400() {
        seedMemory("alice", "only-one", "fact", 0.5);
        login();
        // A bogus sort column must not error — it falls back to the recency default.
        var resp = GET("/api/memories?sort=bogus&dir=sideways");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("only-one"), "row still returned under fallback order");
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    // ─── Update / Delete (by memory id) ──────────────────────────────────────

    @Test
    void updatesImportance() {
        var memId = seedMemory("alice", "Tweak me", "fact", 0.4);
        login();

        var resp = PUT("/api/memories/" + memId, "application/json", "{\"importance\":0.95}");
        assertIsOk(resp);

        var stored = Tx.run(() ->
                Memory.<Memory>findById(Long.parseLong(memId)).importance);
        assertEquals(0.95, stored, 1e-9);
    }

    @Test
    void rejectsNonFiniteImportance() {
        // JCLAW-970: the body parser is lenient, so a bare NaN token arrives as a number and
        // passes both range comparisons. The @PreUpdate backstop would silently reset it —
        // the operator has to be told their value was refused, not have it quietly changed.
        var memId = seedMemory("alice", "x", "fact", 0.4);
        login();
        var resp = PUT("/api/memories/" + memId, "application/json", "{\"importance\":NaN}");
        assertEquals(400, resp.status.intValue());
        // Assert the message, not just the status: a bare badRequest() from a FAILED parse is
        // also 400, and would let this test pass without ever reaching the guard under test.
        assertTrue(getContent(resp).contains("importance must be between"),
                "must be rejected by the range guard, not by the body parser: " + getContent(resp));

        var stored = Tx.run(() ->
                Memory.<Memory>findById(Long.parseLong(memId)).importance);
        assertEquals(0.4, stored, 1e-9, "a refused edit must leave the stored value untouched");
    }

    @Test
    void rejectsOutOfRangeImportance() {
        var memId = seedMemory("alice", "x", "fact", 0.4);
        login();
        var resp = PUT("/api/memories/" + memId, "application/json", "{\"importance\":1.5}");
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void rejectsACategoryOutsideTheTaxonomy() {
        // JCLAW-927: capture coerces an invented label because the alternative is losing
        // the memory, but an operator typing a category deliberately must be told, not
        // silently given something else behind a 200.
        var memId = seedMemory("alice", "Tweak me", "fact", 0.4);
        login();

        var resp = PUT("/api/memories/" + memId, "application/json", "{\"category\":\"opinion\"}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("category"), "the error should name the field: " + getContent(resp));

        var stored = Tx.run(() ->
                Memory.<Memory>findById(Long.parseLong(memId)).category);
        assertEquals("fact", stored, "a rejected update must not have been applied");
    }

    @Test
    void acceptsEveryCanonicalCategory() {
        // Guards against the validation being over-tight — a rule that rejects the six it
        // is meant to allow would make the category field unusable.
        var memId = seedMemory("alice", "Tweak me", "fact", 0.4);
        login();
        for (var label : MemoryCategory.labels()) {
            var resp = PUT("/api/memories/" + memId, "application/json",
                    "{\"category\":\"" + label + "\"}");
            assertIsOk(resp);
        }
    }

    @Test
    void unknownMemoryUpdateIs404() {
        login();
        var resp = PUT("/api/memories/999999", "application/json", "{\"importance\":0.9}");
        assertEquals(404, resp.status.intValue());
    }

    // ─── Provenance (JCLAW-1318) ─────────────────────────────────────────────

    private static JsonObject provenanceOf(String listBody, String memId) {
        for (var e : JsonParser.parseString(listBody).getAsJsonArray()) {
            var o = e.getAsJsonObject();
            if (memId.equals(o.get("id").getAsString())) return o.getAsJsonObject("provenance");
        }
        throw new AssertionError("memory " + memId + " not listed: " + listBody);
    }

    private long verificationCount(String memId, Kind kind) {
        return Tx.run(() -> MemoryVerification.count(
                "memory.id = ?1 AND kind = ?2", Long.parseLong(memId), kind));
    }

    @Test
    void verifyRecordsAnOperatorConfirmationAndReturnsTheReviewedDto() {
        var memId = seedMemory("alice", "Confirm me", "fact", 0.5);
        login();

        var resp = POST("/api/memories/" + memId + "/verify", "application/json", "{}");
        assertIsOk(resp);
        var prov = JsonParser.parseString(getContent(resp))
                .getAsJsonObject().getAsJsonObject("provenance");
        assertEquals("HUMAN_REVIEWED", prov.get("trustTier").getAsString(), prov.toString());
        assertEquals("FIRM", prov.get("graphTier").getAsString(), prov.toString());
        var v = prov.getAsJsonArray("verifications").get(0).getAsJsonObject();
        assertEquals("human:operator", v.get("actor").getAsString());
        assertEquals("CONFIRMED", v.get("kind").getAsString());
        assertEquals(1, verificationCount(memId, Kind.CONFIRMED));
    }

    @Test
    void deletingAVerifiedMemoryTakesItsVerificationsWithIt() {
        var memId = seedMemory("alice", "Confirm then delete me", "fact", 0.5);
        login();
        assertIsOk(POST("/api/memories/" + memId + "/verify", "application/json", "{}"));

        assertIsOk(DELETE("/api/memories/" + memId));
        assertEquals(0, verificationCount(memId, Kind.CONFIRMED));
    }

    @Test
    void verifyOfAnUnknownMemoryIs404() {
        login();
        assertEquals(404, POST("/api/memories/999999/verify", "application/json", "{}").status.intValue());
    }

    @Test
    void aValidEditRecordsAnEditedEventAndAnInvalidOneRecordsNone() {
        var memId = seedMemory("alice", "Tweak me", "fact", 0.4);
        login();

        assertEquals(400, PUT("/api/memories/" + memId, "application/json", "{\"importance\":1.5}")
                .status.intValue());
        assertEquals(0, verificationCount(memId, Kind.EDITED));

        assertIsOk(PUT("/api/memories/" + memId, "application/json", "{\"importance\":0.9}"));
        assertEquals(1, verificationCount(memId, Kind.EDITED));
    }

    @Test
    void aSaveThatChangesNothingRecordsNoEditAndLeavesTheTiers() {
        var memId = seedMemory("alice", "Leave me be", "fact", 0.4);
        login();

        for (var body : List.of("{}", "{\"importance\":0.4}", "{\"category\":\"fact\"}",
                "{\"importance\":0.4,\"category\":\"fact\"}", "{\"importance\":null}",
                "{\"category\":\" Fact \"}", "{\"category\":\"\"}")) {
            var resp = PUT("/api/memories/" + memId, "application/json", body);
            assertIsOk(resp);
            var dto = JsonParser.parseString(getContent(resp)).getAsJsonObject();
            assertEquals(memId, dto.get("id").getAsString(), body);
            assertEquals(0.4, dto.get("importance").getAsDouble(), 1e-9, body);
            var prov = dto.getAsJsonObject("provenance");
            assertEquals("UNVERIFIED", prov.get("trustTier").getAsString(), body);
            assertEquals("TENTATIVE", prov.get("graphTier").getAsString(), body);
        }
        assertEquals(0, verificationCount(memId, Kind.EDITED));
    }

    @Test
    void eachRealChangeRecordsExactlyOneEdit() {
        var memId = seedMemory("alice", "Change me", "fact", 0.4);
        login();

        assertIsOk(PUT("/api/memories/" + memId, "application/json", "{\"category\":\"preference\"}"));
        assertEquals(1, verificationCount(memId, Kind.EDITED));

        assertIsOk(PUT("/api/memories/" + memId, "application/json", "{\"importance\":0.41}"));
        assertEquals(2, verificationCount(memId, Kind.EDITED));

        // One field the same and one changed is still one edit.
        assertIsOk(PUT("/api/memories/" + memId, "application/json",
                "{\"importance\":0.41,\"category\":\"fact\"}"));
        assertEquals(3, verificationCount(memId, Kind.EDITED));
    }

    @Test
    void aLegacyRowListsAsUnattributedUnverifiedAndTentative() {
        var memId = seedMemory("alice", "Written before provenance", "fact", 0.5);
        login();

        var prov = provenanceOf(getContent(GET("/api/memories")), memId);
        assertEquals("UNATTRIBUTED", prov.get("authorType").getAsString(), prov.toString());
        assertTrue(prov.get("actor") == null || prov.get("actor").isJsonNull(), prov.toString());
        assertTrue(prov.get("sourceConversationId") == null || prov.get("sourceConversationId").isJsonNull(),
                prov.toString());
        assertEquals("UNVERIFIED", prov.get("trustTier").getAsString());
        assertEquals("TENTATIVE", prov.get("graphTier").getAsString());
        assertEquals(0, prov.get("corroborationCount").getAsInt());
    }

    @Test
    void aDerivedMemoryListsItsInputsTurnRefs() {
        var ids = Tx.run(() -> {
            var agent = AgentService.create("deriver", "openrouter", "gpt-4.1");
            var aid = String.valueOf(agent.id);
            var store = MemoryStoreFactory.get();
            var a = store.storeDeferred(aid, "Input A", "fact", 0.5, null,
                    MemoryProvenance.extractor("m1").withSource(11L, 111L));
            var b = store.storeDeferred(aid, "Input B", "fact", 0.5, null,
                    MemoryProvenance.extractor("m1").withSource(22L, 222L));
            var d = store.storeDeferred(aid, "Derived from A and B", "fact", 0.5, null,
                    new MemoryProvenance(null, null, MemoryProvenance.process("consolidation"),
                            MemoryAuthorType.CONSOLIDATION_DERIVED,
                            List.of(Long.parseLong(a), Long.parseLong(b))));
            return List.of(a, b, d);
        });
        login();

        var prov = provenanceOf(getContent(GET("/api/memories")), ids.get(2));
        assertTrue(prov.get("derived").getAsBoolean(), prov.toString());
        assertEquals("CONSOLIDATION_DERIVED", prov.get("authorType").getAsString());
        assertEquals("process:consolidation", prov.get("actor").getAsString());
        var links = prov.getAsJsonArray("derivations");
        assertEquals(2, links.size(), prov.toString());
        var turns = new HashSet<String>();
        for (var l : links) {
            var o = l.getAsJsonObject();
            turns.add(o.get("inputConversationId").getAsLong() + "/" + o.get("inputMessageId").getAsLong());
        }
        assertEquals(Set.of("11/111", "22/222"), turns);

        var source = provenanceOf(getContent(GET("/api/memories")), ids.getFirst());
        assertEquals(11L, source.get("sourceConversationId").getAsLong());
        assertEquals(111L, source.get("sourceMessageId").getAsLong());
        assertEquals("extractor/m1", source.get("actor").getAsString());
        assertEquals("HUMAN_TURN", source.get("authorType").getAsString());
    }

    @Test
    void recallCandidatesCarryTheSameProvenanceAsTheList() {
        var memId = seedMemory("recall-prov", "The user prefers dark mode in every editor", "preference", 0.7);
        var agent = agentIdFor("recall-prov");
        login();
        assertIsOk(POST("/api/memories/" + memId + "/verify", "application/json", "{}"));

        var listed = provenanceOf(getContent(GET("/api/memories")), memId);
        var recalled = JsonParser.parseString(recall(agent, "dark mode")).getAsJsonObject();
        JsonObject candidate = null;
        for (var c : recalled.getAsJsonArray("candidates")) {
            if (c.getAsJsonObject().get("id").getAsLong() == Long.parseLong(memId)) candidate = c.getAsJsonObject();
        }
        assertNotNull(candidate, recalled.toString());
        assertEquals(listed, candidate.getAsJsonObject("provenance"));
    }

    @Test
    void aGuestRowListsAsGuestTurnUnverifiedAndTentativeButOperatorRecallLeavesItOut() {
        var memId = Tx.run(() -> {
            var agent = AgentService.create("guest-prov", "openrouter", "gpt-4.1");
            var chat = ConversationService.create(agent, "telegram", "-100777");
            return MemoryStoreFactory.get().storeDeferred(String.valueOf(agent.id),
                    "The user's guest keeps a kayak by the lake", "fact", 0.6, null,
                    new MemoryProvenance(chat.id, null, MemoryProvenance.guest("telegram"),
                            MemoryAuthorType.GUEST_TURN, List.of()));
        });
        MemoryStoreFactory.get().embedStored(memId);
        var agent = agentIdFor("guest-prov");
        login();

        var listed = provenanceOf(getContent(GET("/api/memories")), memId);
        assertEquals("GUEST_TURN", listed.get("authorType").getAsString(), listed.toString());
        assertEquals("guest:telegram", listed.get("actor").getAsString());
        assertEquals("UNVERIFIED", listed.get("trustTier").getAsString());
        assertEquals("TENTATIVE", listed.get("graphTier").getAsString());

        // JF-147: introspection is a read with no chat behind it, so it sees what an operator's turn sees.
        var recalled = JsonParser.parseString(recall(agent, "kayak")).getAsJsonObject();
        assertEquals(0, recalled.getAsJsonArray("candidates").size(), recalled.toString());
        assertEquals(0, recalled.getAsJsonArray("selectedIds").size(), recalled.toString());
    }

    @Test
    void deletesMemory() {
        var memId = seedMemory("alice", "Delete me", "fact", 0.5);
        login();

        var resp = DELETE("/api/memories/" + memId);
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"ok\""), "canonical ack: " + getContent(resp));
        var remaining = Tx.run(() -> Memory.findById(Long.parseLong(memId)));
        assertNull(remaining);
    }

    // ─── Bulk delete (Memories-page Delete / Delete all) ─────────────────────

    @Test
    void bulkDeletesByIds() {
        var keep = seedMemory("alice", "keep me", "fact", 0.5);
        var goOne = seedMemory("alice", "bulk one", "fact", 0.5);
        var goTwo = seedMemory("bob", "bulk two", "core", 0.9);
        login();

        var resp = deleteWithJsonBody("/api/memories",
                "{\"ids\": [" + goOne + ", " + goTwo + "]}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"deleted\":2"));
        assertNull(Tx.run(() -> Memory.findById(Long.parseLong(goOne))));
        assertNull(Tx.run(() -> Memory.findById(Long.parseLong(goTwo))));
        assertNotNull(Tx.run(() -> Memory.findById(Long.parseLong(keep))));
    }

    @Test
    void bulkDeletesByFilterRespectingPredicates() {
        seedMemory("alice", "alice fact", "fact", 0.5);
        seedMemory("bob", "bob core", "core", 0.9);
        login();

        var resp = deleteWithJsonBody("/api/memories",
                "{\"filter\": {\"agent\": \"alice\"}}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"deleted\":1"));
        // A lambda: Memory::count would bind GenericModel's count, which throws.
        var left = Tx.run(() -> Memory.count());
        assertEquals(1L, left.longValue());
    }

    /**
     * Mirrors the live store shape (JCLAW-1013): both agents carry a supersession
     * trail, so an agent-filtered delete has to leave the other agent's active
     * *and* superseded rows alone.
     */
    @Test
    void bulkDeleteByAgentLeavesOtherAgentsIntact() {
        var keepOld = seedMemory("main", "main old", "fact", 0.5);
        var keepNew = seedMemory("main", "main new", "fact", 0.5);
        Tx.run(() -> {
            Memory.<Memory>findById(Long.valueOf(keepOld)).supersede(Long.valueOf(keepNew));
            return null;
        });
        var goOld = seedMemory("__loadtest__", "loadtest old", "fact", 0.5);
        var goNew = seedMemory("__loadtest__", "loadtest new", "fact", 0.5);
        Tx.run(() -> {
            Memory.<Memory>findById(Long.valueOf(goOld)).supersede(Long.valueOf(goNew));
            return null;
        });
        login();

        var resp = deleteWithJsonBody("/api/memories",
                "{\"filter\": {\"agent\": \"__loadtest__\"}}");
        assertIsOk(resp);

        assertNotNull(Tx.run(() -> Memory.findById(Long.parseLong(keepOld))),
                "other agent's superseded row must survive an agent-filtered delete");
        assertNotNull(Tx.run(() -> Memory.findById(Long.parseLong(keepNew))),
                "other agent's active row must survive an agent-filtered delete");
        assertNull(Tx.run(() -> Memory.findById(Long.parseLong(goNew))),
                "the filtered agent's active row is deleted");
    }

    @Test
    void bulkDeleteEmptyBodyIs400() {
        login();
        var resp = deleteWithJsonBody("/api/memories", "{}");
        assertEquals(400, resp.status.intValue());
    }

    /**
     * A failing free-text search must narrow to nothing, never to everything.
     *
     * <p>{@code resolveFtsIds} encodes "no id constraint" as {@code Optional.empty()} and
     * "ran, matched nothing" as present-but-empty. Returning the former on {@code IOException}
     * dropped the caller's {@code q} from the WHERE clause entirely, so this bulk delete
     * paged over the whole corpus and removed every row the other predicates allowed.
     */
    @Test
    void aFailedFreeTextSearchDeletesNothingRatherThanEverything() {
        seedMemory("alice", "alice fact", "fact", 0.5);
        seedMemory("bob", "bob core", "core", 0.9);
        seedMemory("carol", "carol lesson", "lesson", 0.6);
        login();

        MessageSearchTestHooks.setRepository(new FailingSearchRepository());
        try {
            var resp = deleteWithJsonBody("/api/memories", "{\"filter\": {\"q\": \"anything\"}}");
            assertIsOk(resp);
            assertTrue(getContent(resp).contains("\"deleted\":0"), getContent(resp));
            // A lambda: Memory::count would bind GenericModel's count, which throws.
            assertEquals(3L, Tx.run(() -> Memory.count()).longValue(),
                    "a search failure must not be read as an empty filter");

            var listed = GET("/api/memories?q=anything");
            assertIsOk(listed);
            assertFalse(getContent(listed).contains("alice fact"),
                    "the list path must not render the whole corpus as search results");
        } finally {
            MessageSearchTestHooks.setRepository(null);
        }
    }

    // ─── Eval generation / scoring (JCLAW-529) ───────────────────────────────

    @Test
    void evalEndpointsRequireAuth() {
        assertEquals(401, POST("/api/memories/evals/generate", "application/json", "{}").status.intValue());
        assertEquals(401, POST("/api/memories/evals/run", "application/json", "{}").status.intValue());
        assertEquals(401, GET("/api/memories/reembed").status.intValue());
        assertEquals(401, POST("/api/memories/reembed", "application/json", "{}").status.intValue());
    }

    @Test
    void evalGenerateWithoutAnAgentIdIsRejected() {
        login();
        var resp = POST("/api/memories/evals/generate", "application/json", "{}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("agentId"), getContent(resp));
    }

    @Test
    void evalGenerateForAnUnknownAgentIs404() {
        login();
        var resp = POST("/api/memories/evals/generate", "application/json", "{\"agentId\":\"99999\"}");
        assertEquals(404, resp.status.intValue());
    }

    @Test
    void aDryRunReportsClusterSizesWithoutGeneratingAnyQuestion() {
        // The threshold is the one number in coverage generation that has to be measured
        // rather than picked, and sweeping it through the full generator would spend a model
        // call per surviving cluster per sweep point. dryRun is that sweep, so it must not
        // need a provider at all.
        seedMemory("alice", "Shared subject sailing concerns the mainsail rigging", "fact", 0.5);
        seedMemory("alice", "Shared subject sailing concerns the keel ballast", "fact", 0.5);
        login();
        var agentId = Tx.run(() -> Agent.find("name = ?1", "alice").<Agent>first().id);

        var resp = POST("/api/memories/evals/generate", "application/json",
                "{\"agentId\":\"" + agentId + "\",\"dryRun\":true,\"clusterBy\":\"lexical\",\"clusterThreshold\":0.3}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("lexical"), body);
        assertTrue(body.contains("0.3"), body);
    }

    @Test
    void evalGenerateIs409WhenTheAgentHasNoUsableProvider() {
        // A refusal rather than a later call failure: without a provider there is nothing
        // to write the questions with, and a half-written suite is worse than none.
        seedMemory("alice", "Some fact about kayaking rivers", "fact", 0.5);
        login();
        var agentId = Tx.run(() -> {
            var a = Agent.find("name = ?1", "alice").<Agent>first();
            a.modelProvider = "no-such-provider";
            a.save();
            return a.id;
        });

        var resp = POST("/api/memories/evals/generate", "application/json",
                "{\"agentId\":\"" + agentId + "\"}");
        assertEquals(409, resp.status.intValue());
        assertTrue(getContent(resp).contains("provider"), getContent(resp));
    }

    @Test
    void aGeneratedSuiteIsWrittenToTheMemoryFolderAndTheAnswerNamesIt() throws Exception {
        var provider = "jf1691-" + UUID.randomUUID().toString().substring(0, 8);
        var memId = seedMemory("alice", "The user keeps the NAS in the basement", "fact", 0.7);
        var agentId = Tx.run(() -> {
            var a = Agent.find("name = ?1", "alice").<Agent>first();
            a.modelProvider = provider;
            a.modelId = "m";
            a.save();
            return a.id;
        });
        var model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", exchange -> LlmReplyFixture.send(exchange, """
                {"id":"r","model":"m","choices":[{"index":0,"message":{"role":"assistant",
                "content":"Where is my storage box?"},"finish_reason":"stop"}]}"""));
        model.start();
        try {
            ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + model.getAddress().getPort());
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models", "[{\"id\":\"m\",\"name\":\"m\",\"contextWindow\":100000}]");
            ProviderRegistry.refresh();
            login();

            var resp = POST("/api/memories/evals/generate", "application/json",
                    "{\"agentId\":\"" + agentId + "\",\"suiteId\":\"jf1691\"}");

            assertIsOk(resp);
            var answer = JsonParser.parseString(getContent(resp)).getAsJsonObject();
            assertEquals("evals/local/memory/jf1691.json", answer.get("path").getAsString());
            assertEquals(1, answer.get("cases").getAsInt());
            var written = MemoryEvalPaths.memoryDir().resolve("jf1691.json");
            var only = JsonParser.parseString(Files.readString(written)).getAsJsonObject()
                    .getAsJsonArray("cases").get(0).getAsJsonObject();
            assertEquals("Where is my storage box?", only.get("query").getAsString());
            assertEquals("[[" + memId + "]]", only.get("goldGroups").toString());
        } finally {
            model.stop(0);
            for (var key : List.of("baseUrl", "apiKey", "models")) ConfigService.delete("provider." + provider + "." + key);
            ProviderRegistry.refresh();
        }
    }

    @Test
    void evalRunForAMissingSuiteSaysGenerateOneFirst() {
        seedMemory("alice", "Some fact about welding steel", "fact", 0.5);
        login();
        var agentId = Tx.run(() -> Agent.find("name = ?1", "alice").<Agent>first().id);

        var resp = POST("/api/memories/evals/run", "application/json",
                "{\"agentId\":\"" + agentId + "\",\"suiteId\":\"no-such-suite\"}");
        assertEquals(404, resp.status.intValue());
        assertTrue(getContent(resp).contains("generate"), getContent(resp));
    }

    @Test
    void evalRunScoresAGeneratedSuiteAgainstLiveRecall() throws Exception {
        // The point of the harness: the score has to come from the same recall pipeline the
        // system prompt uses, not a reimplementation, or it measures the harness instead.
        var memId = seedMemory("alice", "The user keeps the NAS in the basement", "fact", 0.7);
        login();
        var agentId = Tx.run(() -> Agent.find("name = ?1", "alice").<Agent>first().id);

        MemoryEvalPaths.ensureMemoryDir();
        var suiteJson = ("{\"id\":\"uatsuite\",\"description\":\"d\",\"corpusFingerprint\":\"1:0\","
                // The query must be a SUBSTRING of the memory: this class runs with the index
                // closed, so recall degrades to Memory.likeFallback, which matches the whole
                // query as one substring. "basement NAS" retrieved nothing and the original
                // assertion (contains("mrr")) passed anyway.
                + "\"cases\":[{\"id\":\"c1\",\"query\":\"NAS\",\"goldGroups\":[[" + memId + "]]}]}");
        Files.writeString(MemoryEvalPaths.suiteFile("uatsuite"), suiteJson);

        var resp = POST("/api/memories/evals/run", "application/json",
                "{\"agentId\":\"" + agentId + "\",\"suiteId\":\"uatsuite\",\"scope\":\"candidates\"}");
        assertIsOk(resp);
        var body = getContent(resp);
        // Assert the SCORE, not the field names. "mrr" and "c1" are both structural — the
        // Report record always emits mrr, and c1 appears in missed[] on a total failure — so
        // a stubbed-out recall returning List.of() would satisfy a contains() on either.
        assertTrue(body.contains("\"mrr\":1.0"), "the seeded memory must be retrieved at rank 1: " + body);
        assertTrue(body.contains("\"missed\":[]"), "nothing should be missed: " + body);
    }

    // ─── Re-embed (JCLAW-933) ────────────────────────────────────────────────

    @Test
    void reembedStatusIsSafeToPollBeforeAnyRebuildHasRun() {
        login();
        var resp = GET("/api/memories/reembed");
        assertIsOk(resp);
        assertTrue(getContent(resp).trim().startsWith("{"), getContent(resp));
    }

    @Test
    void reembedStatusCountsTheMemoriesTheModelRefused() {
        var refused = Long.valueOf(seedMemory("reembed-refused", "The user keeps a very long diary", "fact", 0.5));
        seedMemory("reembed-embedded", "The user drinks tea", "fact", 0.5);
        Tx.run(() -> Memory.setEmbeddingGap(refused, MemoryEmbeddingGap.REFUSED));
        login();

        var status = JsonParser.parseString(getContent(GET("/api/memories/reembed"))).getAsJsonObject();

        assertEquals(1, status.get("refused").getAsInt());
        assertTrue(status.get("upToDate").getAsBoolean());
    }

    @Test
    void reembedRefusesToStartWhenItCouldNotFinish() {
        // The rebuild wipes the index before writing, so starting it with no usable vector
        // backend would leave nothing behind — a 409 refusal, not a warning.
        login();
        var resp = POST("/api/memories/reembed", "application/json", "{}");
        assertEquals(409, resp.status.intValue());
        assertEquals("Vector memory is disabled — there is nothing to embed.", refusal(resp));
    }

    @Test
    void reembedRefusesWhileNoEmbeddingModelIsPicked() {
        login();
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "true");
        try {
            var resp = POST("/api/memories/reembed", "application/json", "{}");
            assertEquals(409, resp.status.intValue());
            assertEquals("No embedding model is selected, so there is nothing to embed.", refusal(resp));
        } finally {
            ConfigService.delete(MemoryVectorSettings.KEY_ENABLED);
        }
    }

    private static String refusal(Response resp) {
        return JsonParser.parseString(getContent(resp)).getAsJsonObject().get("message").getAsString();
    }

    /** Stands in for a Lucene backend that is present but erroring — the only way to reach
     *  the IOException arm, since a closed index reports dialect "none" and takes the LIKE
     *  path instead. */
    private static final class FailingSearchRepository implements MessageSearchRepository {
        @Override
        public List<Long> searchIds(Scope scope, String query, int limit)
                throws IOException {
            throw new IOException("index unavailable");
        }

        @Override
        public List<TaskRunMessage> search(String query, int limit) throws IOException {
            throw new IOException("index unavailable");
        }

        @Override
        public void init() {
            // Already "initialized" — this stub exists only to fail searches.
        }

        @Override
        public String dialectName() {
            return "h2";
        }
    }

    /** DELETE-with-body helper — same makeRequest workaround as
     *  ApiConversationsControllerTest (Play's DELETE helper drops the body). */
    private static Response deleteWithJsonBody(String url, String json) {
        var req = newRequest();
        req.method = "DELETE";
        req.contentType = "application/json";
        req.url = url;
        req.path = url;
        req.querystring = "";
        req.body = new ByteArrayInputStream(
                json.getBytes(StandardCharsets.UTF_8));
        try {
            var f = FunctionalTest.class.getDeclaredField("savedCookies");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            var cookies = (Map<String, Cookie>) f.get(null);
            if (cookies != null) req.cookies = cookies;
        } catch (Exception _) {
            // fall through — an unauthenticated DELETE surfaces as 401
        }
        return makeRequest(req);
    }
}
