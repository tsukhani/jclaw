import com.google.gson.JsonNull;
import com.google.gson.JsonParser;
import controllers.ApiConversationsController;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.SessionCompaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.NoTransaction;
import play.mvc.Http.Cookie;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.AtomicDirSwap;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.EventLogger;
import services.EventLogger.Captured;
import services.Tx;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Functional HTTP tests for ApiConversationsController CRUD and query endpoints.
 * Uses real H2 DB, no mocks.
 */
class ApiConversationsControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    // The registry caches for 60 s past deleteDatabase, so a provider seeded here would answer the turns of later tests.
    @AfterEach
    void unregisterOpenRouterProvider() {
        ConfigService.delete("provider.openrouter.baseUrl");
        ConfigService.delete("provider.openrouter.apiKey");
        ConfigService.delete("provider.openrouter.models");
        ProviderRegistry.refresh();
    }

    // --- Auth helper ---

    private void login() {
        var body = """
                {"username": "admin", "password": "changeme"}
                """;
        var response = POST("/api/auth/login", "application/json", body);
        assertIsOk(response);
    }

    // --- Helpers ---

    private String createAgent(String name) {
        var body = """
                {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """.formatted(name);
        var resp = POST("/api/agents", "application/json", body);
        assertIsOk(resp);
        return extractId(getContent(resp));
    }

    private String extractId(String json) {
        var matcher = Pattern.compile("\"id\":(\\d+)").matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** One conversation the test's own HTTP request can read back. */
    private static Long seededConversationId() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "queue-status-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var convo = new Conversation();
            convo.agent = agent;
            convo.channelType = "web";
            convo.peerId = "queue-status";
            convo.save();
            return convo.id;
        });
    }

    /** Seed one attachment row on {@code m} (all NOT NULL columns populated). */
    private static void seedAttachment(Message m, String uuid, String filename,
                                       String mime, String kind) {
        var att = new MessageAttachment();
        att.message = m;
        att.uuid = uuid;
        att.originalFilename = filename;
        att.storagePath = "attach-bulk-test/attachments/" + m.conversation.id + "/" + uuid;
        att.mimeType = mime;
        att.sizeBytes = 3;
        att.kind = kind;
        att.save();
    }

    // --- Tests ---

    @Test
    void unauthenticatedRequestReturns401() {
        var response = GET("/api/conversations");
        assertEquals(401, response.status.intValue());
    }

    /**
     * The JSON-array list endpoints — the bare conversations list, the
     * limit/offset-paginated list, and the channels list — all return 200
     * with an application/json array body.
     */
    @ParameterizedTest(name = "listReturnsJsonArray[{0}]")
    @ValueSource(strings = {
            "/api/conversations",
            "/api/conversations?limit=5&offset=0",
            "/api/conversations/channels"
    })
    void listEndpointReturnsJsonArray(String url) {
        login();
        var response = GET(url);
        assertIsOk(response);
        assertContentType("application/json", response);
        assertTrue(getContent(response).startsWith("["));
    }

    @Test
    void listConversationsReturnsEmptyAfterDbWipe() {
        login();
        var response = GET("/api/conversations");
        assertIsOk(response);
        assertEquals("[]", getContent(response));
    }

    @Test
    void deleteConversationSucceeds() {
        login();
        var agentId = createAgent("delete-test-agent");

        // Create a conversation by sending a chat message via the correct endpoint.
        // The send may fail (no LLM provider configured) but should still create a conversation.
        var chatBody = """
                {"agentId": %s, "message": "Hello"}
                """.formatted(agentId);
        POST("/api/chat/send", "application/json", chatBody);

        // List conversations and delete the first one found
        var listResp = GET("/api/conversations");
        var content = getContent(listResp);
        var idMatcher = Pattern.compile("\"id\":(\\d+)").matcher(content);
        if (idMatcher.find()) {
            var convoId = idMatcher.group(1);
            var deleteResp = DELETE("/api/conversations/" + convoId);
            assertIsOk(deleteResp);
            assertTrue(getContent(deleteResp).contains("\"status\":\"deleted\""));
        }
    }

    @Test
    void deleteByIdsPurgesSessionCompactionRows() {
        // Regression for a FK violation seen in prod: session_compaction.conversation_id
        // references conversation(id) without ON DELETE CASCADE, so deleteByIds must
        // hand-delete compaction rows before the parent Conversation delete.
        Long convoId = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "compaction-delete-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var convo = new Conversation();
            convo.agent = agent;
            convo.channelType = "web";
            convo.peerId = "unit-test";
            convo.save();

            var sc = new SessionCompaction();
            sc.conversation = convo;
            sc.turnCount = 3;
            sc.summaryTokens = 100;
            sc.model = "openrouter/gpt-4.1";
            sc.summary = "test summary";
            sc.compactedAt = Instant.now();
            sc.save();

            return convo.id;
        });

        int deleted = Tx.run(() ->
                ConversationService.deleteByIds(List.of(convoId)));
        assertEquals(1, deleted,
                "deleteByIds must return 1 when the conversation is purged");

        // Confirm both parent and child are gone — no FK violation, no orphans.
        // Count queries bypass the persistence context L1 cache, which JPQL bulk
        // DELETEs don't sync; findById would otherwise return the stale managed
        // entity left over from the pre-delete insert.
        Tx.run(() -> {
            long convoCount = Conversation.count("id = ?1", convoId);
            assertEquals(0L, convoCount, "conversation row must be deleted");
            long compactionCount = SessionCompaction.count(
                    "conversation.id = ?1", convoId);
            assertEquals(0L, compactionCount,
                    "session_compaction rows must be purged alongside the conversation");
        });
    }

    @Test
    void deleteNonExistentConversationReturns404() {
        login();
        var response = DELETE("/api/conversations/999999");
        assertEquals(404, response.status.intValue());
    }

    @Test
    void getMessagesForNonExistentConversationReturns404() {
        login();
        var response = GET("/api/conversations/999999/messages");
        assertEquals(404, response.status.intValue());
    }

    @Test
    void paginationHeadersAreSet() {
        login();
        var response = GET("/api/conversations");
        assertIsOk(response);
        assertNotNull(response.getHeader("X-Total-Count"),
                "X-Total-Count header should be present");
        assertEquals("0", response.getHeader("X-Total-Count"));
    }

    @Test
    void listConversationsExcludesSubagentChildren() {
        // Regression: /api/conversations is the data source for both the
        // /conversations admin page AND the chat sidebar's recent feed.
        // Subagent child conversations (parentConversation != null) belong
        // on the dedicated /subagents page, not in either of those views.
        // Pre-fix the page rendered every Conversation row including
        // children, with a "SUBAGENT" pill, which was redundant with
        // /subagents and made the bulk-delete dangerous.
        var ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "subagent-filter-test";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();

            var parent = new Conversation();
            parent.agent = agent;
            parent.channelType = "web";
            parent.peerId = "list-filter-test";
            parent.preview = "parent visible row";
            parent.save();

            var child = new Conversation();
            child.agent = agent;
            child.channelType = "subagent";
            child.parentConversation = parent;
            child.preview = "subagent invisible child";
            child.save();

            return new long[] { parent.id, child.id };
        });

        login();
        var response = GET("/api/conversations?peer=list-filter-test");
        assertIsOk(response);
        var body = getContent(response);
        assertTrue(body.contains("\"id\":" + ids[0]),
                "parent conversation must be in the list response: " + body);
        assertFalse(body.contains("\"id\":" + ids[1]),
                "subagent child conversation must NOT appear in /api/conversations: " + body);
    }

    @Test
    void sortsByChannelTypeServerSide() {
        login();
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = "sort-conv-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            ConversationService.create(agent, "zeta-chan", "u1");
            ConversationService.create(agent, "alpha-chan", "u2");
            return null;
        });

        var asc = getContent(GET("/api/conversations?sort=channelType&dir=asc"));
        assertTrue(asc.indexOf("alpha-chan") < asc.indexOf("zeta-chan"),
                "channelType asc: alpha-chan before zeta-chan, got: " + asc);

        var desc = getContent(GET("/api/conversations?sort=channelType&dir=desc"));
        assertTrue(desc.indexOf("zeta-chan") < desc.indexOf("alpha-chan"),
                "channelType desc: zeta-chan before alpha-chan, got: " + desc);
    }

    @Test
    void unknownSortColumnFallsBackToDefaultOrderNot400() {
        login();
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = "sort-fallback-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            ConversationService.create(agent, "only-chan", "u1");
            return null;
        });
        // Bogus sort column must not 400 — it falls back to updatedAt DESC.
        var resp = GET("/api/conversations?sort=bogus&dir=sideways");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("only-chan"), "row still returned under fallback order");
    }

    @Test
    void deleteByFilterSkipsSubagentChildren() {
        // Companion to the list test above: bulk-delete-by-filter must
        // mirror the listing exclusion. Otherwise a /conversations "Delete
        // all" would silently nuke subagent transcripts the operator
        // couldn't even see. Tests ConversationService.deleteByFilter
        // directly because Play 1.x's FunctionalTest.DELETE doesn't
        // expose a body-bearing overload, and the controller is a thin
        // pass-through to this service method.
        var ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "subagent-deletefilter-test";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();

            var parent = new Conversation();
            parent.agent = agent;
            parent.channelType = "web";
            parent.peerId = "delete-filter-test";
            parent.preview = "parent should be deleted";
            parent.save();

            var child = new Conversation();
            child.agent = agent;
            child.channelType = "subagent";
            child.parentConversation = parent;
            child.peerId = "delete-filter-test";
            child.preview = "subagent should survive";
            child.save();

            return new long[] { parent.id, child.id };
        });

        // Filter picks up only the parent (peer matches both, but the
        // listing/filter exclusion drops the child). Returned count is
        // the number of top-level rows the filter resolved to — 1.
        Integer deletedCount = Tx.run(() ->
                ConversationService.deleteByFilter(null, null, null, "delete-filter-test", null, null, null, null));
        assertEquals(1, deletedCount,
                "expected deletedCount=1 (parent only — child not directly matched by filter)");

        // The parent IS deleted, and the cascade walks down to the child
        // so no FK-violating orphan remains. Both rows are gone end-state.
        Boolean parentDeleted = Tx.run(() -> Conversation.findById(ids[0]) == null);
        assertTrue(parentDeleted, "parent conversation should have been deleted by the filter");
        Boolean childCascaded = Tx.run(() -> Conversation.findById(ids[1]) == null);
        assertTrue(childCascaded,
                "subagent child must be cascaded when its parent is deleted (FK integrity)");
    }

    // listConversationsWithLimitAndOffset and listConversationChannels merged
    // into listEndpointReturnsJsonArray above.

    /**
     * JCLAW-170: tool-call rows persist as one assistant row per call (the
     * {@code toolCalls} column holds a single ToolCall JSON object, not an
     * array) followed by a TOOL-role row keyed by the same id. The
     * /messages endpoint must normalize the single-object shape to an array
     * and stamp the current registry's {@link agents.ToolRegistry#iconFor}
     * hint onto each entry — otherwise the chat UI's hydration fold treats
     * the row as empty and the tool-calls block vanishes on reload.
     */
    @Test
    void getMessagesNormalizesPersistedToolCallsToArrayWithIcons() {
        login();
        var cid = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "tool-call-test";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var conv = ConversationService.create(agent, "web", "tester");
            // User turn.
            ConversationService.appendUserMessage(conv, "do a search please");
            // Intermediate assistant row — the production code persists ONE
            // ToolCall per row via gson.toJson(tc), not an array.
            var asst = new Message();
            asst.conversation = conv;
            asst.role = MessageRole.ASSISTANT.value;
            asst.content = null;
            asst.toolCalls = "{\"id\":\"call_a\",\"type\":\"function\","
                    + "\"function\":{\"name\":\"web_search\","
                    + "\"arguments\":\"{\\\"query\\\":\\\"jclaw\\\"}\"}}";
            asst.save();
            // Matching tool-row result with a structured payload.
            ConversationService.appendToolResult(conv, "call_a", "Found 1 result...",
                    "{\"provider\":\"Exa\",\"results\":[{\"title\":\"JClaw\","
                    + "\"url\":\"https://example.com\",\"snippet\":\"hi\","
                    + "\"faviconUrl\":\"https://icons.duckduckgo.com/ip3/example.com.ico\"}]}");
            // Final assistant-with-content row.
            ConversationService.appendAssistantMessage(conv, "Here is what I found.", null);
            return conv.id;
        });

        var response = GET("/api/conversations/" + cid + "/messages");
        assertIsOk(response);
        var body = getContent(response);

        // The persisted single-object shape must be promoted to an array.
        // Every entry carries an icon sibling — value depends on whether
        // WebSearchTool is published to the registry in the test harness
        // ("search" if yes, "wrench" fallback if no). The critical
        // invariant for the UI hydrator is that the field exists on every
        // call so historical rows never surface without an icon.
        assertTrue(body.contains("\"toolCalls\":[{"),
                "toolCalls must serialize as an array, got: " + body);
        assertTrue(body.contains("\"name\":\"web_search\"") && body.contains("\"icon\":\""),
                "every tool call must carry an icon field, got: " + body);
        // Structured payload rides as a real JSON object (not a nested string).
        assertTrue(body.contains("\"toolResultStructured\":{\"provider\":\"Exa\""),
                "structured payload must land as object, got: " + body);
        assertTrue(body.contains("\"faviconUrl\":\"https://icons.duckduckgo.com"),
                "favicon URL must roundtrip, got: " + body);
    }

    /**
     * JCLAW-806: /messages bulk-fetches attachments in one IN-clause query and
     * groups them by message id (replacing the per-row lazy m.attachments init
     * that was N+1 on history load). Seed two messages each carrying a distinct
     * attachment plus one message without any, then assert every attachment
     * surfaces under its own message on reload — proving the bulk fetch + group
     * preserves the same wire shape as the prior lazy path.
     */
    @Test
    void getMessagesBulkFetchesAttachmentsPerMessage() {
        login();
        var cid = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "attach-bulk-test";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var conv = ConversationService.create(agent, "web", "tester");

            var m1 = new Message();
            m1.conversation = conv;
            m1.role = "user";
            m1.content = "first with file";
            m1.save();
            seedAttachment(m1, "uuid-aaa", "alpha.png", "image/png", MessageAttachment.KIND_IMAGE);

            var m2 = new Message();
            m2.conversation = conv;
            m2.role = "user";
            m2.content = "second with file";
            m2.save();
            seedAttachment(m2, "uuid-bbb", "beta.pdf", "application/pdf", MessageAttachment.KIND_FILE);

            // Third message with NO attachment — must not gain a spurious one.
            ConversationService.appendUserMessage(conv, "third no file");
            return conv.id;
        });

        var response = GET("/api/conversations/" + cid + "/messages");
        assertIsOk(response);
        var body = getContent(response);
        assertTrue(body.contains("\"uuid\":\"uuid-aaa\"")
                        && body.contains("\"originalFilename\":\"alpha.png\""),
                "first message's attachment must surface: " + body);
        assertTrue(body.contains("\"uuid\":\"uuid-bbb\"")
                        && body.contains("\"originalFilename\":\"beta.pdf\""),
                "second message's attachment must surface: " + body);
    }

    /**
     * JCLAW-171: GET /api/conversations/{id} must return the conversation
     * with the requested id, not whichever conversation is at the top of
     * the most-recently-updated list. Seeds two conversations (A older,
     * B newer) and asserts the response for A's id contains A's id —
     * the bug returned B every time because the previous detail-page
     * code used the list endpoint with an ignored ?id= filter.
     */
    @Test
    void getConversationReturnsRequestedIdEvenWhenAnotherIsNewer() {
        login();
        var ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "convo-detail-test";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            // Older conversation (A).
            var convA = ConversationService.create(agent, "web", "alice");
            ConversationService.appendUserMessage(convA, "first thread");
            // Newer conversation (B) — created after A, so B sits at the top
            // of the most-recently-updated list and would have been returned
            // by the broken `?id=` list-endpoint pattern.
            var convB = ConversationService.create(agent, "web", "bob");
            ConversationService.appendUserMessage(convB, "second thread");
            return new long[]{convA.id, convB.id};
        });

        var response = GET("/api/conversations/" + ids[0]);
        assertIsOk(response);
        var body = getContent(response);
        assertTrue(body.contains("\"id\":" + ids[0]),
                "response must carry conversation A's id, got: " + body);
        assertTrue(body.contains("\"peerId\":\"alice\""),
                "response must carry conversation A's peer, got: " + body);
        assertFalse(body.contains("\"peerId\":\"bob\""),
                "response must not carry conversation B's peer, got: " + body);
    }

    @Test
    void getConversationReturns404ForUnknownId() {
        login();
        var response = GET("/api/conversations/999999");
        assertEquals(404, response.status.intValue());
    }

    /**
     * JCLAW-198: DELETE /api/conversations with a {@code filter} body deletes
     * every row matching the filter. Filter shape mirrors the listing endpoint
     * (channel, agentId, name, peer); each field optional. Seeds two agents'
     * conversations and verifies the agentId filter scopes the wipe.
     */
    @Test
    void deleteByFilterScopedToAgentDeletesOnlyMatchingRows() {
        login();
        long[] ids = Tx.run(() -> {
            var keep = new Agent();
            keep.name = "keep-agent";
            keep.modelProvider = "openrouter";
            keep.modelId = "gpt-4.1";
            keep.save();
            var purge = new Agent();
            purge.name = "purge-agent";
            purge.modelProvider = "openrouter";
            purge.modelId = "gpt-4.1";
            purge.save();
            // Two purge-agent conversations, one keep-agent conversation.
            var p1 = ConversationService.create(purge, "web", "user1");
            ConversationService.appendUserMessage(p1, "purge me 1");
            var p2 = ConversationService.create(purge, "web", "user2");
            ConversationService.appendUserMessage(p2, "purge me 2");
            var k1 = ConversationService.create(keep, "web", "user3");
            ConversationService.appendUserMessage(k1, "keep me");
            return new long[]{purge.id, keep.id, p1.id, p2.id, k1.id};
        });
        long purgeAgentId = ids[0];
        long keepAgentId = ids[1];

        var resp = deleteWithJsonBody("/api/conversations",
                "{\"filter\":{\"agentId\":" + purgeAgentId + "}}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"deleted\":2"),
                "filter delete must report two purge-agent rows removed, got: " + getContent(resp));

        // Keep-agent's conversation must still be in the table; purge-agent's must be gone.
        Tx.run(() -> {
            assertEquals(0L, Conversation.count("agent.id = ?1", purgeAgentId),
                    "purge-agent rows must be deleted");
            assertEquals(1L, Conversation.count("agent.id = ?1", keepAgentId),
                    "keep-agent row must survive");
            return null;
        });
    }

    /** "Delete all N matching" with a tag filter: the count the page quotes is the tagged rows, so only they go. */
    @Test
    void deleteByFilterWithATagDeletesOnlyTheConversationsCarryingIt() {
        login();
        long[] ids = Tx.run(() -> {
            var agent = AgentService.create("tag-delete-agent", "openrouter", "gpt-4.1");
            return new long[]{ConversationService.create(agent, "web", "tag-delete-a").id,
                    ConversationService.create(agent, "web", "tag-delete-b").id,
                    ConversationService.create(agent, "web", "tag-delete-c").id};
        });
        assertIsOk(PUT("/api/conversations/" + ids[0] + "/tags", "application/json", "{\"tags\":[\"q3 launch\"]}"));
        assertIsOk(PUT("/api/conversations/" + ids[1] + "/tags", "application/json", "{\"tags\":[\"retro\"]}"));

        var resp = deleteWithJsonBody("/api/conversations",
                "{\"filter\":{\"peer\":\"tag-delete-\",\"tag\":\"  Q3   Launch \"}}");

        assertIsOk(resp);
        assertEquals("{\"deleted\":1}", getContent(resp));
        assertEquals(List.of(false, true, true), Tx.run(() -> List.of(Conversation.findById(ids[0]) != null,
                Conversation.findById(ids[1]) != null, Conversation.findById(ids[2]) != null)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "starred | 1",
            "starred | {}",
            "side    | 1",
            "side    | \"yes\"",
    })
    void bulkDeleteRefusesANonBooleanStarredOrSideFilterAndDeletesNothing(String key, String value) {
        login();
        seedStarredPlainSidePinnedAndSubagentConversations();

        var refused = deleteWithJsonBody("/api/conversations", "{\"filter\":{\"" + key + "\":" + value + "}}");

        assertEquals(List.of("child", "pinned", "plain", "side", "starred"), remainingPeers());
        assertEquals(400, refused.status.intValue());
        var error = JsonParser.parseString(getContent(refused)).getAsJsonObject();
        assertEquals("invalid_request", error.get("code").getAsString());
        assertEquals(key + " must be true or false", error.get("message").getAsString());
    }

    @Test
    void bulkDeleteByStarredTrueDeletesOnlyTheUnpinnedStarredTopLevelRows() {
        login();
        seedStarredPlainSidePinnedAndSubagentConversations();

        var resp = deleteWithJsonBody("/api/conversations", "{\"filter\":{\"starred\":true}}");

        assertIsOk(resp);
        assertEquals("{\"deleted\":1}", getContent(resp));
        assertEquals(List.of("child", "pinned", "plain", "side"), remainingPeers());
    }

    @Test
    void bulkDeleteTakesANullStarredOrSideAsNoConstraint() {
        login();
        seedStarredPlainSidePinnedAndSubagentConversations();

        var resp = deleteWithJsonBody("/api/conversations", "{\"filter\":{\"starred\":null,\"side\":null}}");

        assertIsOk(resp);
        assertEquals("{\"deleted\":3}", getContent(resp));
        assertEquals(List.of("child", "pinned"), remainingPeers());
    }

    /** One conversation of each kind the starred and side filters tell apart, its peer naming it; all but plain and side are starred. */
    private static void seedStarredPlainSidePinnedAndSubagentConversations() {
        Tx.run(() -> {
            var agent = AgentService.create("bulk-flags-agent", "openrouter", "gpt-4.1");
            var starred = ConversationService.create(agent, "web", "starred");
            starred.starred = true;
            starred.save();
            ConversationService.create(agent, "web", "plain");
            var pinned = ConversationService.create(agent, "web", "pinned");
            pinned.starred = true;
            pinned.pinned = true;
            pinned.save();
            var side = ConversationService.create(agent, "web", "side");
            side.sideOfId = pinned.id;
            side.save();
            var child = ConversationService.create(agent, "subagent", "child");
            child.starred = true;
            child.parentConversation = pinned;
            child.save();
        });
    }

    private static List<String> remainingPeers() {
        return Tx.run(() -> Conversation.<Conversation>findAll().stream().map(c -> c.peerId).sorted().toList());
    }

    /**
     * Empty filter object means "match everything", consistent with the
     * no-filter semantic of GET /api/conversations.
     */
    @Test
    void deleteByEmptyFilterDeletesAllConversations() {
        login();
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = "wipe-test";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            ConversationService.create(agent, "web", "u1");
            ConversationService.create(agent, "telegram", "u2");
            ConversationService.create(agent, "slack", "u3");
            return null;
        });

        var resp = deleteWithJsonBody("/api/conversations", "{\"filter\":{}}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"deleted\":3"),
                "empty-filter delete must report all three rows removed, got: " + getContent(resp));

        Tx.run(() -> {
            assertEquals(0L, Conversation.count(), "table must be empty after wipe");
            return null;
        });
    }

    /**
     * Guard against an accidental DELETE wiping the table when neither
     * shape is present — the controller must reject with 400 rather than
     * fall through to either delete branch.
     */
    @Test
    void deleteWithNeitherIdsNorFilterReturns400() {
        login();
        var resp = deleteWithJsonBody("/api/conversations", "{}");
        assertEquals(400, resp.status.intValue());
    }

    /**
     * Play 1.x's {@link play.test.FunctionalTest#DELETE(play.mvc.Http.Request, Object) DELETE}
     * helper unconditionally overwrites {@code request.body} with an empty stream,
     * so DELETE-with-body has to drive the request through {@code makeRequest}
     * directly. JCLAW-198's filter-body shape is the only DELETE that needs a
     * payload, so this helper lives here rather than in a shared base class.
     */
    private static Response deleteWithJsonBody(String url, String json) {
        var req = newRequest();
        req.method = "DELETE";
        req.contentType = "application/json";
        var qIdx = url.indexOf('?');
        req.url = url;
        req.path = qIdx >= 0 ? url.substring(0, qIdx) : url;
        req.querystring = qIdx >= 0 ? url.substring(qIdx + 1) : "";
        req.body = new ByteArrayInputStream(
                json.getBytes(StandardCharsets.UTF_8));
        // The framework helpers attach savedCookies after a login() call;
        // newRequest() doesn't, so we reach for them via reflection — the
        // field is package-private static on FunctionalTest and there's no
        // public accessor. Without this, every test login is silently
        // discarded and the controller returns 401.
        try {
            var f = FunctionalTest.class.getDeclaredField("savedCookies");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            var cookies = (Map<String, Cookie>) f.get(null);
            if (cookies != null) req.cookies = cookies;
        } catch (Exception _) {
            // savedCookies field may shift across play versions; an
            // unauthenticated DELETE will surface as 401, which is what
            // the affected tests already assert against.
        }
        return makeRequest(req);
    }

    @Test
    void getQueueStatusForNonExistentConversation() {
        login();
        // Answered 200 off the in-memory queue until JCLAW-1270, because it never loaded the
        // conversation. That is also what let an agent size another agent's backlog, so the
        // route now loads the row to judge ownership and a missing one is a 404 like every
        // other /api/conversations/{id} route.
        var response = GET("/api/conversations/999999/queue");
        assertStatus(404, response);
    }

    @Test
    void getQueueStatusForAnExistingConversation() {
        login();
        var response = GET("/api/conversations/" + seededConversationId() + "/queue");
        assertIsOk(response);
        // With no zone set in Settings, times show in the server's.
        assertEquals(JsonParser.parseString(("{\"busy\":false,\"queueSize\":0,\"stoppable\":false,"
                        + "\"stopDropsQueue\":false,\"pending\":[],\"clears\":0,\"running\":null,\"limit\":20,\"channel\":\"web\","
                        + "\"bot\":null,\"timezone\":\"%s\",\"alwaysInterrupt\":false,\"answered\":[],"
                        + "\"answeredClearsInMs\":null,\"interrupted\":[]}").formatted(ZoneId.systemDefault().getId())),
                JsonParser.parseString(getContent(response)));
    }

    // --- getQueueStatus: the pending list and stoppable (JF-202) ---

    private static final String IDLE_WEB = "{\"busy\":false,\"queueSize\":0,\"stoppable\":false,"
            + "\"stopDropsQueue\":false,\"pending\":[],\"clears\":0}";
    private static final String BUSY_WEB = "{\"busy\":true,\"queueSize\":0,\"stoppable\":true,"
            + "\"stopDropsQueue\":false,\"pending\":[],\"clears\":0}";

    /**
     * The queue read, less what these tests leave to ApiConversationQueueControllerTest (JF-228, JF-690): each
     * request's id, queued time, batch and whether it came from Chat, an unpaused request's pause, the running request,
     * the zone, the limit and the channel, the last two checked here; less what they leave to
     * ApiConversationQueueInterruptTest (JF-689): Always interrupt and the answered and interrupted requests; and less
     * what they leave to ApiConversationQueueSteerTest (JF-205): each request's steer and its refusal; and each
     * request's sender name and the bot, null on every conversation here, which no binding names (JF-889).
     */
    private static void assertQueue(String expected, Long convId) {
        var response = GET("/api/conversations/" + convId + "/queue");
        assertIsOk(response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(20, body.remove("limit").getAsInt());
        assertEquals(Tx.run(() -> ((Conversation) Conversation.findById(convId)).channelType),
                body.remove("channel").getAsString());
        body.remove("running");
        body.remove("timezone");
        assertEquals(JsonNull.INSTANCE, body.remove("bot"));
        List.of("alwaysInterrupt", "answered", "answeredClearsInMs", "interrupted").forEach(body::remove);
        for (var item : body.getAsJsonArray("pending")) {
            var request = item.getAsJsonObject();
            request.remove("id");
            request.remove("batch");
            request.remove("fromChat");
            request.remove("steer");
            request.remove("steerRefusal");
            assertEquals(JsonNull.INSTANCE, request.remove("senderName"));
            assertEquals(List.of(JsonNull.INSTANCE, JsonNull.INSTANCE),
                    List.of(request.remove("messageKind"), request.remove("metadata")), "a plain request has no kind");
            Instant.parse(request.remove("queuedAt").getAsString());
            if (!request.get("paused").getAsBoolean()) request.remove("paused");
        }
        assertEquals(JsonParser.parseString(expected), body);
    }

    private static QueuedMessage queued(Conversation convo, String text) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent);
    }

    /** A yield resume's announce: already a saved row, queued to run without being appended again. */
    private static QueuedMessage announce(Conversation convo) {
        return new QueuedMessage("[subagent result]", convo.channelType, convo.peerId, convo.agent, true);
    }

    @Test
    void queueStatusListsThePendingMessagesInOrderWithTheirAttachmentNamesAndPlaces() {
        login();
        var convo = seedConversation("jf202-queue-pending", "web");
        var report = new AttachmentService.Input("att-1", "report.pdf", "application/pdf", 10, "file");
        var photo = new AttachmentService.Input("att-2", null, "image/png", 20, "image");
        ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            ConversationQueue.tryAcquire(convo.id, queued(convo, "first follow-up"));
            // A yield resume's announce is already a saved row the page shows; it still holds its place in line.
            ConversationQueue.tryAcquire(convo.id, announce(convo));
            ConversationQueue.tryAcquire(convo.id, new QueuedMessage(
                    "second follow-up", "web", convo.peerId, convo.agent, List.of(report, photo)));

            assertQueue("""
                    {"busy":true,"queueSize":3,"stoppable":true,"stopDropsQueue":false,"pending":[
                      {"text":"first follow-up","attachmentNames":[],"position":1},
                      {"text":"second follow-up","attachmentNames":["report.pdf","image"],"position":3}],"clears":0}
                    """, convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void queueStatusCountsAWaitingAnnounceItListsNoRowFor() {
        login();
        var convo = seedConversation("jf202-queue-announce", "web");
        ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            ConversationQueue.tryAcquire(convo.id, announce(convo));

            assertQueue("{\"busy\":true,\"queueSize\":1,\"stoppable\":true,\"stopDropsQueue\":false,"
                    + "\"pending\":[],\"clears\":0}", convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void queueStatusCountsTheClearsThatDroppedAQueuedMessage() {
        login();
        var convo = seedConversation("jf227-queue-clears", "web");
        ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            ConversationQueue.tryAcquire(convo.id, queued(convo, "first"));
            ConversationQueue.tryAcquire(convo.id, queued(convo, "second"));
            assertEquals(2, ConversationQueue.clearWaiting(convo.id, null, null));

            assertQueue("{\"busy\":true,\"queueSize\":0,\"stoppable\":true,\"stopDropsQueue\":false,"
                    + "\"pending\":[],\"clears\":1}", convo.id);

            ConversationQueue.tryAcquire(convo.id, queued(convo, "third"));
            assertQueue("""
                    {"busy":true,"queueSize":1,"stoppable":true,"stopDropsQueue":false,"pending":[
                      {"text":"third","attachmentNames":[],"position":1}],"clears":1}
                    """, convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void queueStatusReportsAStartedWebTurnStoppable() {
        login();
        var convo = seedConversation("jf202-stoppable-web", "web");
        ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            assertQueue(BUSY_WEB, convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void aDrainedTurnIsStoppableAndItsStopKeepsTheTwoQueuedBehindItWhichRunInOrder() {
        login();
        var convo = seedConversation("jf197-stoppable-drained", "web", "jf227-no-provider-" + UUID.randomUUID());
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            ConversationQueue.tryAcquire(convo.id, queued(convo, "queued behind it"));
            assertEquals(1, ConversationQueue.drain(convo.id, generation).size());
            ConversationQueue.tryAcquire(convo.id, queued(convo, "first behind the drained one"));
            ConversationQueue.tryAcquire(convo.id, queued(convo, "second behind the drained one"));

            assertQueue("""
                    {"busy":true,"queueSize":2,"stoppable":true,"stopDropsQueue":false,"pending":[
                      {"text":"first behind the drained one","attachmentNames":[],"position":1},
                      {"text":"second behind the drained one","attachmentNames":[],"position":2}],"clears":0}
                    """, convo.id);
            var expected = "Stopped the turn in conversation %d, kept 2 pending message(s)".formatted(convo.id);

            var seen = EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()), _ -> {
                var response = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
                assertIsOk(response);
                assertEquals(JsonParser.parseString("{\"stopped\":true}"),
                        JsonParser.parseString(getContent(response)));
            });

            assertEquals(List.of(expected), seen.stream().filter(e -> "queue".equals(e.category()))
                    .map(Captured::message).filter(m -> m.startsWith("Stopped")).toList());
            AwaitFixture.awaitIdle(convo.id);
            assertEquals(List.of("first behind the drained one", "second behind the drained one"), userRows(convo.id),
                    "the two queued behind the stopped turn ran, in the order they were sent");
            assertQueue(IDLE_WEB, convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void queueStatusReportsARestoredTurnStoppable() {
        login();
        var convo = seedConversation("jf197-stoppable-restored", "web");
        QueueSnapshots.restore(convo.id, "web", List.of(queued(convo, "kept across a restart")));
        try {
            assertQueue(BUSY_WEB, convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void queueStatusReportsADrainedChannelTurnStoppableWithAStopThatKeepsItsQueue() {
        login();
        var convo = seedConversation("jf197-stoppable-drained-telegram", "telegram");
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            ConversationQueue.tryAcquire(convo.id, queued(convo, "queued behind it"));
            assertEquals(1, ConversationQueue.drain(convo.id, generation).size());
            ConversationQueue.tryAcquire(convo.id, queued(convo, "behind the drained one"));

            assertQueue("""
                    {"busy":true,"queueSize":1,"stoppable":true,"stopDropsQueue":false,"pending":[
                      {"text":"behind the drained one","attachmentNames":[],"position":1}],"clears":0}
                    """, convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void queueStatusReportsTheTurnOfEachChannelConversationStoppableWithAStopThatKeepsItsQueue() {
        login();
        for (var channel : List.of("telegram", "slack", "whatsapp")) {
            var convo = seedConversation("jf197b-stoppable-" + channel, channel);
            ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
            try {
                assertQueue("{\"busy\":true,\"queueSize\":0,\"stoppable\":true,\"stopDropsQueue\":false,"
                        + "\"pending\":[],\"clears\":0}", convo.id);
            } finally {
                ConversationQueue.forgetForTest(convo.id);
            }
        }
    }

    @Test
    void queueStatusReportsAVoiceTurnStoppableWithAStopThatDropsTheUtteranceQueuedBehindIt() {
        login();
        var convo = seedConversation("jf197b-stoppable-voice", "voice");
        ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            ConversationQueue.tryAcquire(convo.id, queued(convo, "said while it answered"));

            assertQueue("""
                    {"busy":true,"queueSize":1,"stoppable":true,"stopDropsQueue":true,"pending":[
                      {"text":"said while it answered","attachmentNames":[],"position":1}],"clears":0}
                    """, convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void queueStatusReportsAnAppConversationsTurnUnstoppable() {
        login();
        var convo = seedConversation("jf197b-stoppable-app", "app");
        ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            assertQueue("{\"busy\":true,\"queueSize\":0,\"stoppable\":false,\"stopDropsQueue\":false,"
                    + "\"pending\":[],\"clears\":0}", convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void queueStatusAfterAVoiceStopIsIdleWithNothingQueued() {
        login();
        var convo = seedConversation("jf202-queue-after-stop", "voice");
        ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), new AtomicBoolean(false));
        try {
            ConversationQueue.tryAcquire(convo.id, queued(convo, "first follow-up"));
            ConversationQueue.tryAcquire(convo.id, announce(convo));
            assertIsOk(POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}"));

            assertQueue("{\"busy\":false,\"queueSize\":0,\"stoppable\":false,\"stopDropsQueue\":true,"
                    + "\"pending\":[],\"clears\":0}", convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    // --- stopTurn tests (POST /api/conversations/{id}/stop, GH-12) ---

    private static Conversation seedConversation(String agentName, String channelType) {
        return seedConversation(agentName, channelType, "openrouter");
    }

    /** {@code modelProvider} names no configured provider for a turn the test must not send to a model. */
    private static Conversation seedConversation(String agentName, String channelType, String modelProvider) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = modelProvider;
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var convo = new Conversation();
            convo.agent = agent;
            convo.channelType = channelType;
            convo.peerId = "gh12";
            convo.save();
            return convo;
        });
    }

    @Test
    void stopTurnReleasesABusyWebConversation() {
        login();
        var convo = seedConversation("gh12-stop-busy", "web");
        var msg = new QueuedMessage("running", "web", "gh12", convo.agent);
        var ownerFlag = new AtomicBoolean(false);
        ConversationQueue.tryAcquireOwnership(convo.id, msg, ownerFlag);
        try {
            var response = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
            assertIsOk(response);
            assertTrue(getContent(response).contains("\"stopped\":true"));
            assertFalse(ConversationQueue.isBusy(convo.id));
            assertTrue(ownerFlag.get());
        } finally {
            ConversationQueue.releaseOwnership(convo.id);
        }
    }

    @Test
    void stopTurnOnAnIdleConversationReportsNothingStopped() {
        login();
        var convo = seedConversation("gh12-stop-idle", "web");
        var response = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"stopped\":false"));
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    @Test
    void stopTurnOnATelegramConversationWhoseTurnAlreadyEndedReportsNothingStopped() {
        login();
        var convo = seedConversation("jf197b-stop-idle-telegram", "telegram");
        var response = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        assertIsOk(response);
        assertEquals(JsonParser.parseString("{\"stopped\":false}"), JsonParser.parseString(getContent(response)));
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    /** The conversation's USER rows' text, oldest first. */
    private static List<String> userRows(Long convId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id", convId,
                    MessageRole.USER.value).fetch();
            return rows.stream().map(m -> m.content).toList();
        });
    }

    private static long stopMarkers(Long convId) {
        return Tx.run(() -> Message.count("conversation.id = ?1 AND messageKind = ?2",
                convId, ConversationService.MESSAGE_KIND_STOP_MARKER));
    }

    @Test
    void stopTurnLeavesOneStopMarkerUnderTheRunningRequest() {
        login();
        var convo = seedConversation("jclaw1388-stop-marker", "web");
        Tx.run(() -> ConversationService.appendUserMessage(
                Conversation.findById(convo.id), "run the long command"));
        var msg = new QueuedMessage("running", "web", "gh12", convo.agent);
        ConversationQueue.tryAcquireOwnership(convo.id, msg, new AtomicBoolean(false));
        try {
            var response = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
            assertIsOk(response);
            assertTrue(getContent(response).contains("\"stopped\":true"));
            assertEquals(1L, stopMarkers(convo.id));
        } finally {
            ConversationQueue.releaseOwnership(convo.id);
        }
    }

    @Test
    void stopTurnThatStopsNothingLeavesNoMarker() {
        login();
        var convo = seedConversation("jclaw1388-stop-idle", "web");
        Tx.run(() -> ConversationService.appendUserMessage(
                Conversation.findById(convo.id), "an unanswered request"));
        var response = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"stopped\":false"));
        assertEquals(0L, stopMarkers(convo.id));
    }

    @Test
    void stopTurnOptsOutOfThePerRequestTransaction() throws NoSuchMethodException {
        var stopTurn = ApiConversationsController.class.getDeclaredMethod("stopTurn", Long.class);
        assertNotNull(stopTurn.getAnnotation(NoTransaction.class),
                "inside a request transaction the stop marker would commit only after the conversation is released");
    }

    @Test
    void stopTurnForAnUnknownConversationIs404() {
        login();
        assertStatus(404, POST("/api/conversations/999999/stop", "application/json", "{}"));
    }

    @Test
    void stopTurnRefusesAnAppConversation() {
        login();
        var convo = seedConversation("gh12-stop-app", "app");
        var msg = new QueuedMessage("running", "app", "gh12", convo.agent);
        assertTrue(ConversationQueue.tryAcquire(convo.id, msg));
        try {
            assertStatus(400, POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}"));
            assertTrue(ConversationQueue.isBusy(convo.id), "a refused stop changes nothing");
        } finally {
            ConversationQueue.releaseOwnership(convo.id);
        }
    }

    @Test
    void stopTurnStopsATelegramTurnAndKeepsTheMessageQueuedBehindIt() {
        login();
        var convo = seedConversation("jf197b-stop-telegram", "telegram", "jf197b-no-provider-" + UUID.randomUUID());
        var ownerFlag = new AtomicBoolean(false);
        ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "running"), ownerFlag);
        try {
            assertFalse(ConversationQueue.tryAcquire(convo.id, queued(convo, "queued behind it")));
            var expected = "Stopped the turn in conversation %d, kept 1 pending message(s)".formatted(convo.id);

            var seen = EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()), _ -> {
                var response = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
                assertIsOk(response);
                assertEquals(JsonParser.parseString("{\"stopped\":true}"), JsonParser.parseString(getContent(response)));
            });

            assertTrue(ownerFlag.get(), "the channel turn was told to stop");
            assertEquals(ConversationQueue.ChannelStop.NOTICE, ConversationQueue.channelStop(ownerFlag));
            assertEquals(List.of(expected), seen.stream().filter(e -> "queue".equals(e.category()))
                    .map(Captured::message).filter(m -> m.startsWith("Stopped")).toList());
            // The queued message ran on its own thread; its writes must end before the next test clears the tables.
            AwaitFixture.awaitIdle(convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    // --- a Stop names the turn the page shows (JF-226) ---

    @Test
    void stopTurnNamingAWebTurnThatEndedStopsNothingAndKeepsTheQueueBehindTheTurnNowRunning() {
        login();
        var convo = seedConversation("jf226-stop-late-web", "web");
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "A"), new AtomicBoolean(false));
        try {
            var ended = ConversationQueue.ownerTurn(convo.id, generation);
            ConversationQueue.tryAcquire(convo.id, queued(convo, "B"));
            ConversationQueue.tryAcquire(convo.id, queued(convo, "C"));
            assertEquals("B", ConversationQueue.drain(convo.id, generation).getFirst().text(),
                    "test precondition: B takes the conversation from A");
            Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(convo.id), "B"));
            var running = ConversationQueue.ownerCancel(convo.id, generation);

            var response = POST("/api/conversations/" + convo.id + "/stop", "application/json",
                    "{\"turn\":" + ended + "}");

            assertIsOk(response);
            assertEquals(JsonParser.parseString("{\"stopped\":false}"), JsonParser.parseString(getContent(response)));
            assertFalse(running.get(), "B runs on");
            assertQueue("""
                    {"busy":true,"queueSize":1,"stoppable":true,"stopDropsQueue":false,"pending":[
                      {"text":"C","attachmentNames":[],"position":1}],"clears":0}
                    """, convo.id);
            assertEquals(0L, stopMarkers(convo.id), "no marker under B's unanswered message");
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void stopTurnNamingATelegramTurnThatEndedStopsNothingAndOwesThePersonNoNotice() {
        login();
        var convo = seedConversation("jf226-stop-late-telegram", "telegram");
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "A"), new AtomicBoolean(false));
        try {
            var ended = ConversationQueue.ownerTurn(convo.id, generation);
            ConversationQueue.tryAcquire(convo.id, queued(convo, "B"));
            assertEquals("B", ConversationQueue.drain(convo.id, generation).getFirst().text(),
                    "test precondition: B takes the conversation from A");
            var running = ConversationQueue.ownerCancel(convo.id, generation);

            var response = POST("/api/conversations/" + convo.id + "/stop", "application/json",
                    "{\"turn\":" + ended + "}");

            assertIsOk(response);
            assertEquals(JsonParser.parseString("{\"stopped\":false}"), JsonParser.parseString(getContent(response)));
            assertFalse(running.get(), "B runs on");
            assertNull(ConversationQueue.channelStop(running), "the person who sent B is told nothing");
            assertTrue(ConversationQueue.isBusy(convo.id));
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void stopTurnNamingTheTurnThatRunsStopsItAndTheQueueBehindItRunsInOrder() {
        login();
        var convo = seedConversation("jf226-stop-current-web", "web", "jf227-no-provider-" + UUID.randomUUID());
        var flag = new AtomicBoolean(false);
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "A"), flag);
        try {
            ConversationQueue.tryAcquire(convo.id, queued(convo, "B"));
            ConversationQueue.tryAcquire(convo.id, queued(convo, "C"));
            Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(convo.id), "A"));

            var response = POST("/api/conversations/" + convo.id + "/stop", "application/json",
                    "{\"turn\":" + ConversationQueue.ownerTurn(convo.id, generation) + "}");

            assertIsOk(response);
            assertEquals(JsonParser.parseString("{\"stopped\":true}"), JsonParser.parseString(getContent(response)));
            assertTrue(flag.get(), "A was told to stop");
            AwaitFixture.awaitIdle(convo.id);
            assertEquals(List.of("A", "B", "C"), userRows(convo.id), "B, then C, ran after the stop");
            assertQueue(IDLE_WEB, convo.id);
            assertEquals(1L, stopMarkers(convo.id));
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    @Test
    void stopTurnWithNoBodyStopsTheTurnThatRunsAsAnOlderPagesStopDoes() {
        login();
        var convo = seedConversation("jf226-stop-no-body", "web");
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, "A"), new AtomicBoolean(false));
        try {
            ConversationQueue.tryAcquire(convo.id, queued(convo, "B"));
            assertEquals(1, ConversationQueue.drain(convo.id, generation).size(), "test precondition: B takes over");
            var running = ConversationQueue.ownerCancel(convo.id, generation);

            var response = POST("/api/conversations/" + convo.id + "/stop", "application/json", "");

            assertIsOk(response);
            assertEquals(JsonParser.parseString("{\"stopped\":true}"), JsonParser.parseString(getContent(response)));
            assertTrue(running.get(), "the turn that runs now was told to stop");
            assertQueue(IDLE_WEB, convo.id);
        } finally {
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    // --- deleteMessage tests (DELETE /api/conversations/{id}/messages/{mid}) ---

    @Test
    void deleteMessageReturns404ForUnknownConversation() {
        login();
        var resp = DELETE("/api/conversations/999999/messages/1");
        assertEquals(404, resp.status.intValue());
    }

    @Test
    void deleteMessageReturns404ForUnknownMessage() {
        login();
        Long convoId = createConversationForOverride("delete-msg-404");
        var resp = DELETE("/api/conversations/" + convoId + "/messages/999999");
        assertEquals(404, resp.status.intValue());
    }

    @Test
    void deleteMessageReturns400WhenMessageBelongsToDifferentConversation() {
        login();
        Long[] ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "delete-msg-mismatch";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var c1 = ConversationService.create(agent, "web", "u1");
            var c2 = ConversationService.create(agent, "web", "u2");
            var msg = new Message();
            msg.conversation = c1;
            msg.role = "user";
            msg.content = "hi";
            msg.createdAt = Instant.now();
            msg.save();
            return new Long[] { c2.id, msg.id };
        });
        var resp = DELETE("/api/conversations/" + ids[0] + "/messages/" + ids[1]);
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void deleteMessageSucceedsForMatchingConversation() {
        login();
        Long[] ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "delete-msg-ok";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var c = ConversationService.create(agent, "web", "u1");
            var msg = new Message();
            msg.conversation = c;
            msg.role = "user";
            msg.content = "delete me";
            msg.createdAt = Instant.now();
            msg.save();
            return new Long[] { c.id, msg.id };
        });
        var resp = DELETE("/api/conversations/" + ids[0] + "/messages/" + ids[1]);
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"deleted\""));
        Boolean gone = Tx.run(() -> Message.findById(ids[1]) == null);
        assertTrue(gone, "message must be deleted from DB");
    }

    @Test
    void deletingAMessageDeletesItsVideosFileTranscodeAndFramesAndNoOtherMessagesFile() throws Exception {
        login();
        var seeded = seedVideoMessages("delete-msg-video");
        try {
            var resp = DELETE("/api/conversations/" + seeded.conversationId() + "/messages/" + seeded.messageId());

            assertIsOk(resp);
            assertEquals(List.of(false, false, false, true), seeded.present());
        } finally {
            AtomicDirSwap.deleteRecursive(AgentService.workspacePath("delete-msg-video"));
        }
    }

    @Test
    void aMessageDeleteWhoseVideosNameIsALinkToAnotherWorkspaceFileRemovesTheLinkAndLeavesThatFile() throws Exception {
        login();
        var seeded = seedVideoMessages("delete-msg-link");
        try {
            var video = seeded.files().getFirst();
            var other = seeded.files().getLast();
            Files.delete(video);
            Files.createSymbolicLink(video, other);

            assertIsOk(DELETE("/api/conversations/" + seeded.conversationId() + "/messages/" + seeded.messageId()));

            assertEquals(List.of(false, false, false, true), seeded.present());
            assertEquals("notes", Files.readString(other));
        } finally {
            AtomicDirSwap.deleteRecursive(AgentService.workspacePath("delete-msg-link"));
        }
    }

    @Test
    void filesHandedToDeleteFilesAfterCommitStayWhenTheTransactionRollsBack() throws Exception {
        var seeded = seedVideoMessages("delete-msg-rollback");
        try {
            var rolledBack = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
                Message message = Message.findById(seeded.messageId());
                AttachmentService.deleteFilesAfterCommit(message.attachments);
                message.delete();
                throw new IllegalStateException("rolled back");
            }));

            assertEquals("rolled back", rolledBack.getMessage());
            assertEquals(List.of(true, true, true, true), seeded.present());
            assertTrue(Tx.run(() -> Message.findById(seeded.messageId()) != null), "the row stays too");
        } finally {
            AtomicDirSwap.deleteRecursive(AgentService.workspacePath("delete-msg-rollback"));
        }
    }

    /**
     * The ids of a message carrying a video, and the video's file, transcode and sampled frames beside the file of
     * another message's upload.
     */
    private record VideoMessages(long conversationId, long messageId, List<Path> files) {
        /** Whether each of the video's three files, then the other upload's file, is on disk. */
        List<Boolean> present() {
            return files.stream().map(Files::exists).toList();
        }
    }

    private static VideoMessages seedVideoMessages(String agentName) throws Exception {
        var videoUuid = UUID.randomUUID().toString();
        var otherUuid = UUID.randomUUID().toString();
        var ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var c = ConversationService.create(agent, "web", "u1");
            var kept = new Message();
            kept.conversation = c;
            kept.role = "user";
            kept.content = "keep me";
            kept.createdAt = Instant.now();
            kept.save();
            var message = new Message();
            message.conversation = c;
            message.role = "user";
            message.content = "what happens in this clip?";
            message.createdAt = Instant.now();
            message.save();
            seedFile(kept, otherUuid, "notes.txt", "text/plain", MessageAttachment.KIND_FILE);
            seedFile(message, videoUuid, "clip.mp4", "video/mp4", MessageAttachment.KIND_VIDEO);
            return new long[] {c.id, message.id};
        });
        var folder = AgentService.acquireWorkspacePath(agentName, "attachments/" + ids[0]);
        Files.createDirectories(folder.resolve(videoUuid + ".mp4.frames/2"));
        var video = folder.resolve(videoUuid + ".mp4");
        var transcode = folder.resolve(videoUuid + ".mp4.llm.mp3");
        var frames = folder.resolve(videoUuid + ".mp4.frames");
        var other = folder.resolve(otherUuid + ".txt");
        Files.write(video, new byte[] {0, 0, 0, 24});
        Files.write(transcode, new byte[] {1});
        Files.writeString(frames.resolve("duration"), "4.0");
        Files.write(frames.resolve("2/0.jpg"), new byte[] {(byte) 0xFF, (byte) 0xD8});
        Files.writeString(other, "notes");
        return new VideoMessages(ids[0], ids[1], List.of(video, transcode, frames, other));
    }

    /** An attachment row of {@code message} whose file is {@code uuid} with the extension of {@code filename}. */
    private static void seedFile(Message message, String uuid, String filename, String mime, String kind) {
        var att = new MessageAttachment();
        att.message = message;
        att.uuid = uuid;
        att.originalFilename = filename;
        att.storagePath = message.conversation.agent.name + "/attachments/" + message.conversation.id + "/" + uuid
                + filename.substring(filename.lastIndexOf('.'));
        att.mimeType = mime;
        att.sizeBytes = 4;
        att.kind = kind;
        att.save();
    }

    // --- setModelOverride tests (PUT /api/conversations/{id}/model-override) ---

    @Test
    void setModelOverrideReturns404ForUnknownConversation() {
        login();
        var resp = PUT("/api/conversations/999999/model-override", "application/json",
                "{\"modelProvider\":\"openrouter\",\"modelId\":\"gpt-4.1\"}");
        assertEquals(404, resp.status.intValue());
    }

    /**
     * Three model-override validation rejections that share the seed +
     * PUT + 400 skeleton: missing both fields, blank provider, blank modelId.
     */
    @ParameterizedTest(name = "setModelOverrideReturns400For[{0}]")
    @CsvSource(delimiter = '|', value = {
            "MissingFields  | override-400-missing         | {}",
            "BlankProvider  | override-400-blank-provider  | {\"modelProvider\":\"\",\"modelId\":\"gpt-4.1\"}",
            "BlankModelId   | override-400-blank-model     | {\"modelProvider\":\"openrouter\",\"modelId\":\"\"}"
    })
    void setModelOverrideReturns400ForInvalidBody(String label, String convoTag, String body) {
        login();
        Long convoId = createConversationForOverride(convoTag);
        var resp = PUT("/api/conversations/" + convoId + "/model-override",
                "application/json", body);
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void setModelOverrideReturns400ForUnknownProvider() {
        login();
        Long convoId = createConversationForOverride("override-400-unknown-provider");
        var resp = PUT("/api/conversations/" + convoId + "/model-override",
                "application/json",
                "{\"modelProvider\":\"definitely-not-a-real-provider\",\"modelId\":\"gpt-4.1\"}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("is not configured"));
    }

    @Test
    void setModelOverrideReturns400ForUnknownModel() {
        login();
        seedOpenRouterProvider(
                "[{\"id\":\"some-other-model\",\"name\":\"X\",\"contextWindow\":1000,\"maxTokens\":100}]");
        Long convoId = createConversationForOverride("override-400-unknown-model");
        var resp = PUT("/api/conversations/" + convoId + "/model-override",
                "application/json",
                "{\"modelProvider\":\"openrouter\",\"modelId\":\"definitely-not-a-real-model\"}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("has no model with id"));
    }

    @Test
    void setModelOverrideSucceedsAndPersistsValues() {
        login();
        seedOpenRouterProvider(
                "[{\"id\":\"gpt-4.1\",\"name\":\"GPT-4.1\",\"contextWindow\":1000,\"maxTokens\":100}]");
        Long convoId = createConversationForOverride("override-ok");
        var resp = PUT("/api/conversations/" + convoId + "/model-override",
                "application/json",
                "{\"modelProvider\":\"openrouter\",\"modelId\":\"gpt-4.1\"}");
        assertIsOk(resp);
        var content = getContent(resp);
        assertTrue(content.contains("openrouter"));
        assertTrue(content.contains("gpt-4.1"));
        Boolean persisted = Tx.run(() -> {
            Conversation c = Conversation.findById(convoId);
            return "openrouter".equals(c.modelProviderOverride)
                    && "gpt-4.1".equals(c.modelIdOverride);
        });
        assertTrue(persisted, "override fields must persist on conversation row");
    }

    // --- JCLAW-1196: PUT/DELETE /api/conversations/{id}/thinking-override ---

    private static final String THINKING_MODEL_JSON =
            "[{\"id\":\"gpt-4.1\",\"name\":\"GPT-4.1\",\"contextWindow\":1000,\"maxTokens\":100,"
                    + "\"supportsThinking\":true,\"thinkingLevels\":[\"low\",\"high\"]}]";

    @Test
    void setThinkingOverrideReturns404ForUnknownConversation() {
        login();
        var resp = PUT("/api/conversations/999999/thinking-override", "application/json",
                "{\"thinkingMode\":\"low\"}");
        assertEquals(404, resp.status.intValue());
    }

    @Test
    void setThinkingOverrideReturns400ForMissingMode() {
        login();
        Long convoId = createConversationForOverride("think-400-missing");
        var resp = PUT("/api/conversations/" + convoId + "/thinking-override", "application/json", "{}");
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void setThinkingOverrideRejectsALevelTheModelDoesNotAdvertise() {
        login();
        seedOpenRouterProvider(THINKING_MODEL_JSON);
        Long convoId = createConversationForOverride("think-400-level");
        var resp = PUT("/api/conversations/" + convoId + "/thinking-override", "application/json",
                "{\"thinkingMode\":\"medium\"}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("advertises thinking levels"), getContent(resp));
    }

    @Test
    void thinkingOverridePersistsALevelThenOffThenClears() {
        login();
        seedOpenRouterProvider(THINKING_MODEL_JSON);
        Long convoId = createConversationForOverride("think-ok");

        assertIsOk(PUT("/api/conversations/" + convoId + "/thinking-override", "application/json",
                "{\"thinkingMode\":\"high\"}"));
        assertEquals("high", Tx.run(() -> ((Conversation) Conversation.findById(convoId)).thinkingModeOverride));

        assertIsOk(PUT("/api/conversations/" + convoId + "/thinking-override", "application/json",
                "{\"thinkingMode\":\"off\"}"));
        assertEquals("off", Tx.run(() -> ((Conversation) Conversation.findById(convoId)).thinkingModeOverride));

        assertIsOk(DELETE("/api/conversations/" + convoId + "/thinking-override"));
        assertNull(Tx.run(() -> ((Conversation) Conversation.findById(convoId)).thinkingModeOverride));
    }

    private void seedOpenRouterProvider(String modelsJson) {
        Tx.run(() -> {
            // Port 1 refuses, so a turn that reaches this provider fails at once instead of calling openrouter.ai.
            ConfigService.set("provider.openrouter.baseUrl", "http://127.0.0.1:1/v1");
            ConfigService.set("provider.openrouter.apiKey", "sk-test");
            ConfigService.set("provider.openrouter.models", modelsJson);
            return null;
        });
        ProviderRegistry.refresh();
    }

    // --- clearModelOverride tests (DELETE /api/conversations/{id}/model-override) ---

    @Test
    void clearModelOverrideReturns404ForUnknownConversation() {
        login();
        var resp = DELETE("/api/conversations/999999/model-override");
        assertEquals(404, resp.status.intValue());
    }

    // --- message-id cursors and usage ---

    /** A conversation's id followed by the ids of its {@code count} messages, oldest first; every third has usage. */
    private static List<Long> seedMessages(String agentName, int count) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var conv = ConversationService.create(agent, "web", "u");
            var ids = new ArrayList<Long>();
            ids.add(conv.id);
            IntStream.range(0, count).forEach(i -> {
                var m = new Message();
                m.conversation = conv;
                m.role = MessageRole.ASSISTANT.value;
                m.content = "m" + i;
                if (i % 3 == 0) m.usageJson = "{\"prompt\":" + i + "}";
                m.save();
                ids.add(m.id);
            });
            return ids;
        });
    }

    private List<Long> idsAt(String url) {
        var resp = GET(url);
        assertIsOk(resp);
        var ids = new ArrayList<Long>();
        for (var row : JsonParser.parseString(getContent(resp)).getAsJsonArray()) {
            ids.add(row.getAsJsonObject().get("id").getAsLong());
        }
        return ids;
    }

    @Test
    void getMessagesPagesBackwardAndForwardByMessageIdOldestFirst() {
        login();
        var seeded = seedMessages("cursor-paging", 7);
        var url = "/api/conversations/" + seeded.getFirst() + "/messages";
        var m = seeded.subList(1, seeded.size());

        assertEquals(m.subList(4, 7), idsAt(url + "?latest=true&limit=3"));
        assertEquals(m.subList(1, 4), idsAt(url + "?before=" + m.get(4) + "&limit=3"));
        assertEquals(m.subList(0, 1), idsAt(url + "?before=" + m.get(1) + "&limit=3"));
        assertEquals(m.subList(3, 7), idsAt(url + "?after=" + m.get(2)));
        assertEquals(List.of(), idsAt(url + "?after=" + m.get(6)));
        assertEquals(400, GET(url + "?before=" + m.get(4) + "&after=" + m.get(1)).status.intValue());
    }

    @Test
    void getUsageListsTheUsageOfRowsThatHaveOneBeforeTheCursor() {
        login();
        var seeded = seedMessages("usage-listing", 7);
        var url = "/api/conversations/" + seeded.getFirst() + "/usage";
        var m = seeded.subList(1, seeded.size());

        assertEquals(List.of(m.getFirst(), m.get(3), m.get(6)), idsAt(url));
        assertEquals(List.of(m.getFirst(), m.get(3)), idsAt(url + "?before=" + m.get(6)));
        var body = JsonParser.parseString(getContent(GET(url + "?before=" + m.get(6)))).getAsJsonArray();
        assertEquals(3, body.get(1).getAsJsonObject().getAsJsonObject("usage").get("prompt").getAsInt());
    }

    // --- enrichToolCallsWithIcons additional branches ---

    @Test
    void getMessagesAcceptsToolCallsPersistedAsJsonArray() {
        // Existing test covers the single-object → array wrap path; this
        // covers the alternate isJsonArray branch (some legacy rows persist
        // as ["..."]) plus the "function is not an object" continue arm.
        login();
        var cid = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "tool-call-array-shape";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var conv = ConversationService.create(agent, "web", "u");
            var asst = new Message();
            asst.conversation = conv;
            asst.role = MessageRole.ASSISTANT.value;
            // Two entries: one well-formed function object, one shape the
            // enricher must skip (function is a string, not object). Both
            // must round-trip without crashing.
            asst.toolCalls = "[{\"id\":\"a\",\"function\":{\"name\":\"web_search\"}},"
                    + "{\"id\":\"b\",\"function\":\"malformed-string\"}]";
            asst.save();
            return conv.id;
        });
        var resp = GET("/api/conversations/" + cid + "/messages");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"toolCalls\":[{"),
                "array shape should pass through, got: " + body);
        assertTrue(body.contains("\"name\":\"web_search\""),
                "first entry's name resolves, got: " + body);
    }

    @Test
    void getMessagesHandlesMalformedToolCallsJson() {
        // The Exception catch returns null — the row should still serialize
        // without breaking the endpoint.
        login();
        var cid = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "tool-call-malformed";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var conv = ConversationService.create(agent, "web", "u");
            var asst = new Message();
            asst.conversation = conv;
            asst.role = MessageRole.ASSISTANT.value;
            asst.toolCalls = "{not valid json";
            asst.save();
            return conv.id;
        });
        var resp = GET("/api/conversations/" + cid + "/messages");
        assertIsOk(resp);
        // Malformed → null → toolCalls field absent OR explicitly null.
        var body = getContent(resp);
        assertTrue(body.contains("\"toolCalls\":null") || !body.contains("\"toolCalls\":["),
                "malformed JSON must not crash the endpoint: " + body);
    }

    @Test
    void getMessagesHandlesPrimitiveToolCallsValue() {
        // enrichToolCallsWithIcons's "neither array nor object" branch:
        // persisted value is a JSON primitive (number/bool/string).
        login();
        var cid = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "tool-call-primitive";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var conv = ConversationService.create(agent, "web", "u");
            var asst = new Message();
            asst.conversation = conv;
            asst.role = MessageRole.ASSISTANT.value;
            asst.toolCalls = "42";  // JSON primitive — neither array nor object
            asst.save();
            return conv.id;
        });
        var resp = GET("/api/conversations/" + cid + "/messages");
        assertIsOk(resp);
    }

    // --- deleteConversations branch coverage ---

    @Test
    void deleteByEmptyIdsArrayReturnsZero() {
        // Edge case: {"ids":[]} should short-circuit to deleted=0 before any
        // DB call, rather than fall through to badRequest.
        login();
        var resp = deleteWithJsonBody("/api/conversations", "{\"ids\":[]}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"deleted\":0"),
                "empty ids array must return deleted=0: " + getContent(resp));
    }

    @Test
    void deleteByFilterWithBlankFieldsTreatedAsAbsent() {
        // stringField returns null for blank strings; deleteByFilter then
        // treats those fields as not-specified. With ALL filter fields blank,
        // it's effectively an empty-filter delete (wipe everything).
        login();
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = "blank-fields-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            ConversationService.create(agent, "web", "u1");
            ConversationService.create(agent, "telegram", "u2");
            return null;
        });

        var resp = deleteWithJsonBody("/api/conversations",
                "{\"filter\":{\"channel\":\"   \",\"name\":\"\",\"peer\":null}}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"deleted\":2"),
                "blank filter fields must collapse to wipe-all: " + getContent(resp));
    }

    @Test
    void deleteByFilterWithBlankAgentIdHonoredAsNull() {
        // Specifically the longField path: missing/null agentId → null →
        // service-level "any agent". Combined with a channel filter to scope
        // the wipe.
        login();
        Long convoId = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "long-field-null";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var c1 = ConversationService.create(agent, "slack", "uX");
            ConversationService.create(agent, "web", "uY");
            return c1.id;
        });
        // agentId omitted entirely; only channel set.
        var resp = deleteWithJsonBody("/api/conversations",
                "{\"filter\":{\"channel\":\"slack\"}}");
        assertIsOk(resp);
        Boolean slackGone = Tx.run(() -> Conversation.findById(convoId) == null);
        assertTrue(slackGone, "slack conversation should have been deleted");
    }

    @Test
    void clearModelOverrideRemovesPersistedValues() {
        login();
        Long convoId = createConversationForOverride("clear-override");
        PUT("/api/conversations/" + convoId + "/model-override",
                "application/json",
                "{\"modelProvider\":\"openrouter\",\"modelId\":\"gpt-4.1\"}");
        var resp = DELETE("/api/conversations/" + convoId + "/model-override");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"cleared\""));
        Boolean cleared = Tx.run(() -> {
            Conversation c = Conversation.findById(convoId);
            return c.modelProviderOverride == null && c.modelIdOverride == null;
        });
        assertTrue(cleared, "override fields must be null after clear");
    }

    private Long createConversationForOverride(String agentName) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            return ConversationService.create(agent, "web", "u1").id;
        });
    }
}
