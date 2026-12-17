import jobs.DefaultConfigJob;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.SessionCompaction;
import org.hibernate.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Service-layer tests for {@link ConversationService}: CRUD, message-append
 * mechanics, the recent-message loader (with {@code contextSince} +
 * {@code compactionSince} watermark interaction), bulk delete cascade, and
 * the conversation-scoped model-override setters.
 */
class ConversationServiceTest extends TransactionalUnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    /** The agents {@link #conversationAt} created, whose workspace folders a test deletes after it. */
    private final List<String> created = new ArrayList<>();

    @AfterEach
    void deleteCreatedWorkspaces() throws IOException {
        for (var name : created) {
            var root = AgentService.workspacePath(name);
            if (!Files.exists(root)) continue;
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private Agent newAgent(String name) {
        return AgentService.create(name, "openrouter", "gpt-4.1");
    }

    // =====================
    // read outside content (JF-136)
    // =====================

    @Test
    void aNotedReadOfOutsideTextCountsAtOnceAndIsWrittenOnlyWhenPersisted() {
        var agent = newAgent("outside-note");
        var noted = ConversationService.create(agent, "web", "u-noted");
        var untouched = ConversationService.create(agent, "web", "u-untouched");

        ConversationService.noteReadOutsideContent(noted.id);

        assertTrue(ConversationService.hasReadOutsideContent(noted.id));
        assertFalse(storedReadOutsideContent(noted.id), "a note alone writes nothing");
        ConversationService.persistReadOutsideContent(noted.id);
        ConversationService.persistReadOutsideContent(untouched.id);
        assertTrue(storedReadOutsideContent(noted.id));
        assertFalse(storedReadOutsideContent(untouched.id), "nothing was noted for it");
        assertFalse(ConversationService.hasReadOutsideContent(untouched.id));
    }

    @Test
    void aLaterSaveOfTheLoadedConversationKeepsTheMark() {
        // The sync chat route marks the conversation, then saves the copy it loaded earlier when it stores a message.
        var conversation = ConversationService.create(newAgent("outside-save"), "web", "u-save");

        ConversationService.markReadOutsideContent(conversation.id);
        ConversationService.appendUserMessage(conversation, "And the next step?");
        JPA.em().flush();

        assertTrue(storedReadOutsideContent(conversation.id));
    }

    private static boolean storedReadOutsideContent(Long conversationId) {
        return JPA.em().createQuery("SELECT c.readOutsideContent FROM Conversation c WHERE c.id = :id", Boolean.class)
                .setParameter("id", conversationId).getSingleResult();
    }

    // =====================
    // findOrCreate / create
    // =====================

    @Test
    void findOrCreateReturnsExistingForRepeatTuple() {
        var agent = newAgent("conv-find-or-create-1");
        var first = ConversationService.findOrCreate(agent, "web", "user-42");
        var second = ConversationService.findOrCreate(agent, "web", "user-42");
        assertEquals(first.id, second.id,
                "findOrCreate must return the same row for an identical tuple");
    }

    @Test
    void findOrCreateKeysGroupMembersOntoOneSharedConversation() {
        // JCLAW-370: a group's composite peer key is the chat id (sender-
        // independent), so two members posting in the same chat resolve to ONE
        // shared conversation owned by the binding's JClaw peer — not one per
        // member. The runner passes the chat id straight through as peerId.
        var agent = newAgent("conv-group-shared");
        var groupKey = "-100"; // telegramConversationPeerId(owner, "group", "-100", null)
        var fromMemberA = ConversationService.findOrCreate(agent, "telegram", groupKey);
        var fromMemberB = ConversationService.findOrCreate(agent, "telegram", groupKey);
        assertEquals(fromMemberA.id, fromMemberB.id,
                "two members in the same group must share one chat-id-keyed conversation");
    }

    @Test
    void findOrCreateKeysForumTopicsOntoSeparateConversations() {
        // JCLAW-370: the ":topic:<threadId>" suffix scopes each forum topic to
        // its own conversation within the same chat, and a member in one topic
        // shares that topic's conversation with another member in the same topic.
        var agent = newAgent("conv-group-topics");
        var topicOne = "-100:topic:1";
        var topicTwo = "-100:topic:2";
        var inTopicOne = ConversationService.findOrCreate(agent, "telegram", topicOne);
        var inTopicTwo = ConversationService.findOrCreate(agent, "telegram", topicTwo);
        assertNotEquals(inTopicOne.id, inTopicTwo.id,
                "distinct forum topics in the same chat must be separate conversations");

        var alsoTopicOne = ConversationService.findOrCreate(agent, "telegram", topicOne);
        assertEquals(inTopicOne.id, alsoTopicOne.id,
                "a second member in the same topic must share that topic's conversation");
    }

    @Test
    void findOrCreateKeysDmOntoBindingOwner() {
        // JCLAW-370: a DM's composite peer key stays the binding owner id, so DM
        // conversations are byte-for-byte unchanged from the pre-JCLAW-370 path.
        var agent = newAgent("conv-dm-owner");
        var ownerKey = "42"; // telegramConversationPeerId("42", "private", "42", null)
        var first = ConversationService.findOrCreate(agent, "telegram", ownerKey);
        var second = ConversationService.findOrCreate(agent, "telegram", ownerKey);
        assertEquals(first.id, second.id,
                "a DM must remain a single owner-keyed conversation");
    }

    @Test
    void findOrCreateCreatesNewRowWhenTupleAbsent() {
        var agent = newAgent("conv-find-or-create-2");
        var conv = ConversationService.findOrCreate(agent, "web", "first-user");
        assertNotNull(conv.id);
        assertEquals("web", conv.channelType);
        assertEquals("first-user", conv.peerId);
        assertEquals(0, conv.messageCount, "new conversation starts with messageCount=0");
        assertNull(conv.preview, "new conversation has no preview");
    }

    @Test
    void createPersistsChannelAndPeer() {
        var agent = newAgent("conv-create-direct");
        var conv = ConversationService.create(agent, "telegram", "tg-42");
        assertNotNull(conv.id);
        assertEquals("telegram", conv.channelType);
        assertEquals("tg-42", conv.peerId);
        assertEquals(agent.id, conv.agent.id);
    }

    @Test
    void createWithChatTypePersistsIt() {
        // JCLAW-387 B4 follow-up: the 4-arg create stamps chat.type on the row.
        var agent = newAgent("conv-create-chattype");
        var conv = ConversationService.create(agent, "telegram", "tg-99", "supergroup");
        assertEquals("supergroup", conv.chatType);
        Conversation refreshed = Conversation.findById(conv.id);
        assertEquals("supergroup", refreshed.chatType,
                "chat_type must be persisted on the row");
    }

    @Test
    void createWithoutChatTypeLeavesItNull() {
        // The 3-arg create (every non-Telegram caller) leaves chat_type null.
        var agent = newAgent("conv-create-no-chattype");
        var conv = ConversationService.create(agent, "web", "u-1");
        assertNull(conv.chatType, "non-Telegram create must leave chat_type null");
        Conversation refreshed = Conversation.findById(conv.id);
        assertNull(refreshed.chatType);
    }

    @Test
    void createWithNullChatTypeLeavesItNull() {
        // Passing an explicit null chatType must not write anything.
        var agent = newAgent("conv-create-explicit-null");
        var conv = ConversationService.create(agent, "telegram", "tg-7", null);
        assertNull(conv.chatType);
    }

    @Test
    void findOrCreateStampsChatTypeOnlyOnCreation() {
        // First call creates + stamps; a later call returns the existing row and
        // never re-stamps (even with a different chatType).
        var agent = newAgent("conv-foc-chattype");
        var first = ConversationService.findOrCreate(agent, "telegram", "tg-555", "group");
        assertEquals("group", first.chatType);
        var second = ConversationService.findOrCreate(agent, "telegram", "tg-555", "private");
        assertEquals(first.id, second.id, "same tuple must resolve to one row");
        assertEquals("group", second.chatType,
                "chat type is stamped once at creation, never overwritten");
    }

    @Test
    void findByIdReturnsConversationOrNull() {
        var agent = newAgent("conv-find-by-id");
        var conv = ConversationService.create(agent, "web", "p-1");
        assertNotNull(ConversationService.findById(conv.id));
        assertNull(ConversationService.findById(99_999_999L));
    }

    // =====================
    // appendMessage helpers
    // =====================

    @Test
    void appendUserMessageIncrementsCountAndSeedsPreview() {
        var agent = newAgent("conv-append-user");
        var conv = ConversationService.create(agent, "web", "u");
        var msg = ConversationService.appendUserMessage(conv, "Hello, world.");
        assertNotNull(msg.id);
        assertEquals(MessageRole.USER.value, msg.role);
        assertEquals("Hello, world.", msg.content);
        assertEquals(1, conv.messageCount, "user append must bump messageCount to 1");
        assertEquals("Hello, world.", conv.preview,
                "first user message must populate preview");
    }

    @Test
    void appendUserMessagePreviewTruncatesAt100Characters() {
        var agent = newAgent("conv-append-truncate");
        var conv = ConversationService.create(agent, "web", "u");
        var longText = "x".repeat(250);
        ConversationService.appendUserMessage(conv, longText);
        assertEquals(100, conv.preview.length(),
                "preview must be capped at 100 chars");
    }

    @Test
    void aRequestSteeredInAsAnAskBeforeAnyPreviewSeedsItWithTheOperatorsWordsNotItsFraming() {
        var agent = newAgent("conv-append-steered");
        var conv = ConversationService.create(agent, "web", "u");

        var row = ConversationService.appendSteeredMessage(conv, new ConversationQueue.Steered(
                "Only the staging config.", ConversationQueue.SteerForm.ASK, Instant.now(), null));

        assertEquals(ConversationQueue.SteerForm.ASK.content("Only the staging config."), row.content,
                "test precondition: the row holds the Ask's framing");
        assertEquals("Only the staging config.", conv.preview);
    }

    @Test
    void anIncludedSideAnswerSeedsThePreviewWithItsLineAndAnswerWhetherQueuedOrSteeredIn() {
        var agent = newAgent("conv-append-included");
        var line = "From side conversation \u201cFerries\u201d:\n\nThe ferries stop in October.";
        var included = new Message.Kind("side_answer",
                "{\"sideId\":77,\"title\":\"Ferries\",\"text\":\"The ferries stop in October.\"}");
        var queued = ConversationService.create(agent, "web", "u1");
        var redirected = ConversationService.create(agent, "web", "u2");
        var asked = ConversationService.create(agent, "web", "u3");

        ConversationService.appendUserMessage(queued, line, null, null, included);
        ConversationService.appendSteeredMessage(redirected, new ConversationQueue.Steered(
                line, ConversationQueue.SteerForm.REDIRECT, Instant.now(), null, included));
        ConversationService.appendSteeredMessage(asked, new ConversationQueue.Steered(
                line, ConversationQueue.SteerForm.ASK, Instant.now(), null, included));

        assertEquals(line, queued.preview);
        assertEquals(line, redirected.preview);
        assertEquals(line, asked.preview, "an Ask's framing stays out of it, as for a request the operator wrote");
    }

    // ── what search indexes for a row (JF-919) ──────────────────────────

    private static final String FERRIES_METADATA =
            "{\"sideId\":77,\"title\":\"Ferries\",\"text\":\"The ferries stop in October.\"}";
    private static final String FERRIES_REQUEST = "From side conversation \u201cFerries\u201d:\n\nThe ferries stop in October.";

    @Test
    void searchTextOfARowNoOneSteeredIsItsContent() {
        assertEquals("Plain words.", ConversationService.searchText("Plain words.", null, null));
        assertNull(ConversationService.searchText(null, null, null));
        assertEquals(FERRIES_REQUEST, ConversationService.searchText(FERRIES_REQUEST, "side_answer", FERRIES_METADATA));
    }

    @Test
    void searchTextOfAnAskIsTheOperatorsWordsNotItsFraming() {
        var words = "Which runner does it use?";
        assertEquals(words, ConversationService.searchText(ConversationQueue.SteerForm.ASK.content(words), "steer_ask",
                "{\"text\":\"Which runner does it use?\"}"));
    }

    @Test
    void searchTextOfAnAskWhoseMetadataLostTheWordsIsItsContent() {
        var framed = ConversationQueue.SteerForm.ASK.content("Which runner does it use?");
        assertEquals(framed, ConversationService.searchText(framed, "steer_ask", "{}"));
        assertEquals(framed, ConversationService.searchText(framed, "steer_ask", null));
    }

    @Test
    void searchTextOfARedirectIsItsContentAsWritten() {
        assertEquals("Only staging.", ConversationService.searchText("Only staging.", "steer_redirect",
                "{\"text\":\"Only staging.\"}"));
        assertEquals(FERRIES_REQUEST,
                ConversationService.searchText(FERRIES_REQUEST, "steer_redirect", FERRIES_METADATA));
    }

    @Test
    void searchTextOfASideAnswerSteeredInAsAnAskIsTheRequestARedirectOfItSaves() {
        var framed = ConversationQueue.SteerForm.ASK.content(FERRIES_REQUEST);
        assertEquals(FERRIES_REQUEST, ConversationService.searchText(framed, "steer_ask", FERRIES_METADATA));
        assertEquals(framed, ConversationService.searchText(framed, "steer_ask",
                "{\"sideId\":77,\"title\":\"Ferries\"}"), "an answer its metadata lost leaves the content");
    }

    @Test
    void appendUserMessageSecondTimeDoesNotOverwritePreview() {
        var agent = newAgent("conv-append-no-overwrite");
        var conv = ConversationService.create(agent, "web", "u");
        ConversationService.appendUserMessage(conv, "first");
        ConversationService.appendUserMessage(conv, "second");
        assertEquals("first", conv.preview,
                "preview is only set when the prior preview is null");
    }

    @Test
    void appendAssistantMessageStoresRoleAndContent() {
        var agent = newAgent("conv-append-assistant");
        var conv = ConversationService.create(agent, "web", "u");
        var msg = ConversationService.appendAssistantMessage(conv, "Hi back!", null);
        assertEquals(MessageRole.ASSISTANT.value, msg.role);
        assertEquals("Hi back!", msg.content);
        assertNull(msg.usageJson, "no usageJson when not provided");
        assertNull(msg.reasoning, "no reasoning when not provided");
    }

    @Test
    void appendAssistantMessageThreadsUsageAndReasoning() {
        var agent = newAgent("conv-append-assistant-extras");
        var conv = ConversationService.create(agent, "web", "u");
        var msg = ConversationService.appendAssistantMessage(
                conv, "considered.", "[]", "{\"tokens\":42}", "thinking out loud");
        assertEquals("{\"tokens\":42}", msg.usageJson);
        assertEquals("thinking out loud", msg.reasoning);
    }

    @Test
    void appendToolResultStoresToolCallIdInToolResults() {
        var agent = newAgent("conv-append-tool");
        var conv = ConversationService.create(agent, "web", "u");
        var msg = ConversationService.appendToolResult(conv, "call-7", "result body");
        assertEquals(MessageRole.TOOL.value, msg.role);
        assertEquals("result body", msg.content);
        assertEquals("call-7", msg.toolResults,
                "appendToolResult routes the call id to the toolResults column");
    }

    // =====================
    // one conversation UPDATE per saved request or reply (JF-1098)
    // =====================

    private static final Instant T0 = Instant.parse("2026-12-16T09:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-16T09:05:00Z");
    private static final Instant T2 = Instant.parse("2026-12-16T09:06:00Z");
    private static final String TOOL_CALL =
            "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"noop\",\"arguments\":\"{}\"}}";

    @Test
    void aRequestMovesTheCountAndTheLastActivityInOneUpdate() {
        long id = conversationAt(T0, "Is the hook fixed?", "Fix it.");

        var appended = appendAt(id, T1, c -> ConversationService.appendUserMessage(c, "And the tests?"));

        assertEquals(new Updates(1, 0), appended.updates());
        assertEquals(new Row(3, T1, "Is the hook fixed?"), stored(id));
        assertEquals(stored(id), appended.copy());
    }

    @Test
    void aRequestWhoseTransactionRollsBackLeavesTheCountTheLastActivityAndThePreviewAsTheyWere() {
        long id = conversationAt(T0);
        var during = new AtomicLong(-1);

        whileCountingStatements(() -> assertThrows(IllegalStateException.class, () -> SeparateTx.run(
                () -> AppClock.runWith(fixed(T1), () -> {
                    var conversation = ConversationService.findById(id);
                    var before = conversationUpdatesSoFar();
                    ConversationService.appendUserMessage(conversation, "Plan the release.");
                    during.set(conversationUpdatesSoFar() - before);
                    throw new IllegalStateException("the turn failed");
                }))));

        assertEquals(1, during.get());
        assertEquals(new Row(0, T0, null), stored(id));
    }

    @Test
    void aReplyMovesTheCountAndTheLastActivityInOneUpdateAndLeavesThePreview() {
        long id = conversationAt(T0);

        var appended = appendAt(id, T1, c -> ConversationService.appendAssistantMessage(c, "Done.", null));

        assertEquals(new Updates(1, 0), appended.updates());
        assertEquals(new Row(1, T1, null), stored(id));
        assertEquals(stored(id), appended.copy());
    }

    @Test
    void aToolRoundMovesOnlyTheCountWithOneUpdateARow() {
        long id = conversationAt(T0, "List the tables.");

        var appended = appendAt(id, T1, c -> {
            ConversationService.appendAssistantMessage(c, null, TOOL_CALL);
            ConversationService.appendToolResult(c, "call_1", "3 tables");
        });

        assertEquals(new Updates(2, 0), appended.updates());
        assertEquals(new Row(3, T0, "List the tables."), stored(id));
    }

    @Test
    void rowsLeftToCountLaterRideOnTheNextRequestsOneUpdate() {
        long id = conversationAt(T0, "Edit your own files.");
        countLater(id, 2);

        var appended = appendAt(id, T1, c -> ConversationService.appendUserMessage(c, "Approve them."));

        assertEquals(new Updates(1, 0), appended.updates());
        assertEquals(new Row(4, T1, "Edit your own files."), stored(id));
        assertEquals(4L, rowsIn(id));
    }

    @Test
    void rowsLeftToCountLaterThatARolledBackRequestTookAreCountedByTheNextRequest() {
        long id = conversationAt(T0, "Edit your own files.");
        countLater(id, 2);

        assertThrows(IllegalStateException.class, () -> SeparateTx.run(() -> {
            ConversationService.appendUserMessage(ConversationService.findById(id), "Approve them.");
            throw new IllegalStateException("the turn failed");
        }));
        assertEquals(new Row(1, T0, "Edit your own files."), stored(id));

        var appended = appendAt(id, T1, c -> ConversationService.appendUserMessage(c, "Approve them."));

        assertEquals(new Updates(1, 0), appended.updates());
        assertEquals(new Row(4, T1, "Edit your own files."), stored(id));
        assertEquals(4L, rowsIn(id));
    }

    @Test
    void theFirstRequestSetsThePreviewInTheSameUpdate() {
        long id = conversationAt(T0);

        var appended = appendAt(id, T1, c -> ConversationService.appendUserMessage(c, "Plan the release."));

        assertEquals(new Updates(1, 0), appended.updates());
        assertEquals(new Row(1, T1, "Plan the release."), stored(id));
        assertEquals(stored(id), appended.copy());
    }

    @Test
    void aSteeredAskBeforeAnyPreviewSetsItToTheOperatorsWordsInTheSameUpdate() {
        long id = conversationAt(T0);

        var appended = appendAt(id, T1, c -> ConversationService.appendSteeredMessage(c, new ConversationQueue.Steered(
                "Only the staging config.", ConversationQueue.SteerForm.ASK, T0, null)));

        assertEquals(new Updates(1, 0), appended.updates());
        assertEquals(new Row(1, T1, "Only the staging config."), stored(id));
        assertEquals(stored(id), appended.copy());
    }

    @Test
    void aRequestAfterThePreviewIsSetLeavesThePreviewUnwritten() {
        long id = conversationAt(T0, "first");
        var s = new long[3];

        // The rename lands after this copy was loaded, so a preview written from the copy would put "first" back.
        whileCountingStatements(() -> {
            SeparateTx.run(() -> AppClock.runWith(fixed(T1), () -> {
                var copy = ConversationService.findById(id);
                SeparateTx.run(() -> ConversationService.rename(ConversationService.findById(id), "Ferry times"));
                s[0] = conversationUpdatesSoFar();
                ConversationService.appendUserMessage(copy, "second");
                s[1] = conversationUpdatesSoFar();
            }));
            s[2] = conversationUpdatesSoFar();
        });

        assertEquals(new Updates(1, 0), new Updates(s[1] - s[0], s[2] - s[1]));
        assertEquals(new Row(2, T1, "Ferry times"), stored(id));
    }

    @Test
    void underAFrozenClockTheRowAndTheCopyHoldItsTimeAndALaterSaveOfTheCopyWritesNothing() {
        long id = conversationAt(T0);
        var s = new long[4];
        var copy = new AtomicReference<Row>();

        whileCountingStatements(() -> {
            SeparateTx.run(() -> AppClock.runWith(fixed(T1), () -> {
                var conversation = ConversationService.findById(id);
                s[0] = conversationUpdatesSoFar();
                ConversationService.appendUserMessage(conversation, "Plan the release.");
                s[1] = conversationUpdatesSoFar();
                conversation.save();
                s[2] = conversationUpdatesSoFar();
                copy.set(Row.of(conversation));
            }));
            s[3] = conversationUpdatesSoFar();
        });

        assertEquals(List.of(1L, 0L, 0L), List.of(s[1] - s[0], s[2] - s[1], s[3] - s[2]),
                "the append, a later save of the copy, the commit");
        assertEquals(new Row(1, T1, "Plan the release."), stored(id));
        assertEquals(stored(id), copy.get());
    }

    @Test
    void aRequestThenAReplyEachSendOneConversationUpdateAndNoneAtCommit() {
        long id = conversationAt(T0);

        var request = appendAt(id, T1, c -> ConversationService.appendUserMessage(c, "Is the hook fixed?"));
        var reply = appendAt(id, T2, c -> ConversationService.appendAssistantMessage(c, "Not yet.", null));

        assertEquals(List.of(new Updates(1, 0), new Updates(1, 0)), List.of(request.updates(), reply.updates()));
        assertEquals(new Row(2, T2, "Is the hook fixed?"), stored(id));
    }

    @Test
    void fieldsSetOnTheCopyBeforeAnAppendAreStillWrittenByTheCallersOwnSave() {
        // A side's start sets its fields and title, appends the exchange it continues, and saves the side after.
        long id = conversationAt(T0);
        var s = new long[3];

        whileCountingStatements(() -> SeparateTx.run(() -> AppClock.runWith(fixed(T1), () -> {
            var conversation = ConversationService.findById(id);
            conversation.sideOfTitle = "Ferries";
            conversation.preview = "When do the ferries stop?";
            s[0] = conversationUpdatesSoFar();
            ConversationService.appendUserMessage(conversation, "When do they stop?");
            s[1] = conversationUpdatesSoFar();
            conversation.save();
            s[2] = conversationUpdatesSoFar();
        })));

        assertEquals(List.of(1L, 1L), List.of(s[1] - s[0], s[2] - s[1]), "the append, the caller's save");
        assertEquals(new Row(1, T1, "When do the ferries stop?"), stored(id));
        assertEquals("Ferries", SeparateTx.run(() -> ConversationService.findById(id).sideOfTitle));
    }

    /** UPDATE statements run on the conversation table: while a block ran, and at its commit. */
    private record Updates(long during, long atCommit) {}

    /** A conversation's count, last activity and preview, as its row or a managed copy holds them. */
    private record Row(int messageCount, Instant updatedAt, String preview) {
        static Row of(Conversation c) {
            return new Row(c.messageCount, c.updatedAt, c.preview);
        }
    }

    /** What {@link #appendAt} saw: its statements, and the copy it appended with as the append left it. */
    private record Appended(Updates updates, Row copy) {}

    /** A conversation of a new agent, its requests saved at {@code at}, committed. */
    private long conversationAt(Instant at, String... requests) {
        var name = "one-update-" + UUID.randomUUID().toString().substring(0, 8);
        created.add(name);
        return SeparateTx.run(() -> AppClock.callWith(fixed(at), () -> {
            var agent = AgentService.create(name, "openrouter", "gpt-4.1");
            var conversation = ConversationService.create(agent, "web", "u");
            for (var request : requests) ConversationService.appendUserMessage(conversation, request);
            return conversation.id;
        }));
    }

    /** Runs {@code append} on conversation {@code id}'s managed copy at {@code at}, in a transaction it commits. */
    private static Appended appendAt(long id, Instant at, Consumer<Conversation> append) {
        var s = new long[3];
        var copy = new AtomicReference<Row>();
        whileCountingStatements(() -> {
            copy.set(SeparateTx.run(() -> AppClock.callWith(fixed(at), () -> {
                var conversation = ConversationService.findById(id);
                s[0] = conversationUpdatesSoFar();
                append.accept(conversation);
                s[1] = conversationUpdatesSoFar();
                return Row.of(conversation);
            })));
            s[2] = conversationUpdatesSoFar();
        });
        return new Appended(new Updates(s[1] - s[0], s[2] - s[1]), copy.get());
    }

    /** Saves {@code rows} system rows into {@code id} as a writer off the turn's row lock does, each committed. */
    private static void countLater(long id, int rows) {
        for (int i = 0; i < rows; i++) {
            SeparateTx.run(() -> {
                var row = new Message();
                row.conversation = ConversationService.findById(id);
                row.role = MessageRole.SYSTEM.value;
                row.content = "An edit waits for approval.";
                row.save();
                ConversationService.countLater(id);
            });
        }
    }

    private static Row stored(long id) {
        return SeparateTx.run(() -> Row.of(ConversationService.findById(id)));
    }

    private static long rowsIn(long id) {
        return SeparateTx.run(() -> Message.count("conversation.id = ?1", id));
    }

    /**
     * Runs {@code block} while the database keeps its query statistics, which {@link #conversationUpdatesSoFar} reads.
     * Hibernate's statistics count the entity update a flush writes, but a bulk JPQL UPDATE never reaches them: only
     * its select executor records a query's executions. A database setting, so it is put back after.
     */
    private static void whileCountingStatements(Runnable block) {
        SeparateTx.run(() -> queryStatistics(true));
        try {
            block.run();
        } finally {
            SeparateTx.run(() -> queryStatistics(false));
        }
    }

    private static void queryStatistics(boolean on) {
        JPA.em().unwrap(Session.class).doWork(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET QUERY_STATISTICS " + (on ? "TRUE" : "FALSE"));
            }
        });
    }

    /** UPDATE statements the database has run on the conversation table since it began keeping query statistics. */
    private static long conversationUpdatesSoFar() {
        return JPA.em().unwrap(Session.class).doReturningWork(connection -> {
            try (var statement = connection.createStatement();
                 var counted = statement.executeQuery("SELECT COALESCE(SUM(EXECUTION_COUNT), 0)"
                         + " FROM INFORMATION_SCHEMA.QUERY_STATISTICS"
                         + " WHERE LOWER(SQL_STATEMENT) LIKE 'update conversation %'")) {
                counted.next();
                return counted.getLong(1);
            }
        });
    }

    private static Clock fixed(Instant at) {
        return Clock.fixed(at, ZoneOffset.UTC);
    }

    // =====================
    // loadRecentMessages — watermarks + ordering
    // =====================

    @Test
    void loadRecentMessagesReturnsAscendingOrder() throws Exception {
        var agent = newAgent("conv-load-asc");
        var conv = ConversationService.create(agent, "web", "u");
        ConversationService.appendUserMessage(conv, "first");
        Thread.sleep(2);
        ConversationService.appendAssistantMessage(conv, "second", null);
        Thread.sleep(2);
        ConversationService.appendUserMessage(conv, "third");

        var loaded = ConversationService.loadRecentMessages(conv);
        assertEquals(3, loaded.size());
        assertEquals("first", loaded.get(0).content);
        assertEquals("second", loaded.get(1).content);
        assertEquals("third", loaded.get(2).content);
    }

    @Test
    void loadRecentMessagesHonorsContextSinceWatermark() throws Exception {
        var agent = newAgent("conv-load-context-since");
        var conv = ConversationService.create(agent, "web", "u");
        ConversationService.appendUserMessage(conv, "pre-reset");
        Thread.sleep(5);
        var watermark = Instant.now();
        Thread.sleep(5);
        ConversationService.appendUserMessage(conv, "post-reset");

        conv.contextSince = watermark;
        conv.save();

        var loaded = ConversationService.loadRecentMessages(conv);
        assertEquals(1, loaded.size(),
                "only post-watermark messages must be returned");
        assertEquals("post-reset", loaded.getFirst().content);
    }

    @Test
    void loadRecentMessagesUsesMaxOfContextSinceAndCompactionSince() throws Exception {
        // The tighter watermark wins: when compactionSince is later than
        // contextSince, only post-compaction messages are returned.
        var agent = newAgent("conv-load-max-watermark");
        var conv = ConversationService.create(agent, "web", "u");
        ConversationService.appendUserMessage(conv, "ancient");
        Thread.sleep(5);
        var earlier = Instant.now();
        Thread.sleep(5);
        ConversationService.appendUserMessage(conv, "middle");
        Thread.sleep(5);
        var later = Instant.now();
        Thread.sleep(5);
        ConversationService.appendUserMessage(conv, "recent");

        conv.contextSince = earlier;
        conv.compactionSince = later;
        conv.save();

        var loaded = ConversationService.loadRecentMessages(conv);
        assertEquals(1, loaded.size(),
                "compactionSince (later) must beat contextSince (earlier)");
        assertEquals("recent", loaded.getFirst().content);
    }

    @Test
    void loadRecentMessagesReturnsEmptyWhenNoMessages() {
        var agent = newAgent("conv-load-empty");
        var conv = ConversationService.create(agent, "web", "u");
        var loaded = ConversationService.loadRecentMessages(conv);
        assertTrue(loaded.isEmpty());
    }

    // =====================
    // effectiveHistoryLimit — per-chat-type history caps (JCLAW-387 B4)
    // =====================

    @Test
    void effectiveHistoryLimitDefaultsToOneThousandWhenNothingSet() {
        var agent = newAgent("conv-hist-default");
        var conv = ConversationService.create(agent, "web", "u");
        assertEquals(1000, ConversationService.effectiveHistoryLimit(conv),
                "with no keys set, the global default (1000) applies");
    }

    @Test
    void thePerTypeHistoryLimitsFollowTheGlobalDefaultWhenNothingIsSet() {
        var agent = newAgent("conv-hist-per-type-default");
        var dm = ConversationService.create(agent, "telegram", "42", "private");
        var group = ConversationService.create(agent, "telegram", "-100", "group");
        var supergroup = ConversationService.create(agent, "telegram", "-200", "supergroup");
        var topic = ConversationService.create(agent, "telegram", "-300:topic:1");
        assertEquals(1000, ConversationService.effectiveHistoryLimit(dm), "dmHistoryLimit unset");
        assertEquals(1000, ConversationService.effectiveHistoryLimit(group), "groupChat.historyLimit unset");
        assertEquals(1000, ConversationService.effectiveHistoryLimit(supergroup), "groupChat.historyLimit unset");
        assertEquals(1000, ConversationService.effectiveHistoryLimit(topic), "groupChat.historyLimit unset");
    }

    @Test
    void aFreshInstallSeedsAThousandAndAnInstallThatHasTheKeyKeepsIt() throws Exception {
        var seed = DefaultConfigJob.class.getDeclaredMethod("seedHistoryLimit");
        seed.setAccessible(true);

        seed.invoke(new DefaultConfigJob());
        assertEquals("1000", ConfigService.get("chat.maxContextMessages"));

        ConfigService.set("chat.maxContextMessages", "50");
        seed.invoke(new DefaultConfigJob());
        assertEquals("50", ConfigService.get("chat.maxContextMessages"));
    }

    // The keys an upgrade raises to a floor of 1,000 (JF-159), once per install.
    private static final List<String> HISTORY_LIMIT_KEYS =
            List.of("chat.maxContextMessages", "dmHistoryLimit", "groupChat.historyLimit");

    private static void runHistoryLimitFloor() throws Exception {
        var floor = DefaultConfigJob.class.getDeclaredMethod("raiseHistoryLimitsOnce");
        floor.setAccessible(true);
        floor.invoke(new DefaultConfigJob());
    }

    private static List<String> historyLimits() {
        return HISTORY_LIMIT_KEYS.stream().map(ConfigService::get).toList();
    }

    @Test
    void theUpgradeRaisesEverySavedHistoryLimitBelowAThousandToAThousandAndWritesItsMarker() throws Exception {
        CompactionDefaults.reset();
        try {
            for (var low : List.of("50", "999")) {
                ConfigService.delete(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY);
                for (var key : HISTORY_LIMIT_KEYS) ConfigService.set(key, low);

                runHistoryLimitFloor();

                assertEquals(List.of("1000", "1000", "1000"), historyLimits(), () -> "saved " + low);
                assertEquals("1000", ConfigService.get(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY));
            }
        } finally {
            ConfigService.delete(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY);
            CompactionDefaults.reset();
        }
    }

    @Test
    void theUpgradeLeavesALimitOfAThousandOrMoreOrNotANumberAsItIs() throws Exception {
        CompactionDefaults.reset();
        try {
            for (var kept : List.of("1000", "2000", "lots")) {
                ConfigService.delete(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY);
                for (var key : HISTORY_LIMIT_KEYS) ConfigService.set(key, kept);

                runHistoryLimitFloor();

                assertEquals(List.of(kept, kept, kept), historyLimits());
            }
        } finally {
            ConfigService.delete(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY);
            CompactionDefaults.reset();
        }
    }

    @Test
    void aLimitLoweredAfterTheUpgradeStaysAcrossLaterStarts() throws Exception {
        CompactionDefaults.reset();
        try {
            runHistoryLimitFloor();
            for (var key : HISTORY_LIMIT_KEYS) ConfigService.set(key, "200");

            runHistoryLimitFloor();
            runHistoryLimitFloor();

            assertEquals(List.of("200", "200", "200"), historyLimits());
        } finally {
            ConfigService.delete(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY);
            CompactionDefaults.reset();
        }
    }

    @Test
    void aFreshConfigGetsTheMarkerAndNoHistoryLimitRows() throws Exception {
        CompactionDefaults.reset();
        try {
            ConfigService.delete(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY);

            runHistoryLimitFloor();

            assertEquals(java.util.Arrays.asList(null, null, null), historyLimits());
            assertEquals("1000", ConfigService.get(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY));
        } finally {
            ConfigService.delete(DefaultConfigJob.HISTORY_LIMIT_FLOOR_KEY);
            CompactionDefaults.reset();
        }
    }

    @Test
    void effectiveHistoryLimitWebUsesGlobalMax() {
        var agent = newAgent("conv-hist-web-global");
        var conv = ConversationService.create(agent, "web", "u");
        ConfigService.set("chat.maxContextMessages", "30");
        assertEquals(30, ConversationService.effectiveHistoryLimit(conv),
                "non-Telegram channels follow the global cap");
    }

    @Test
    void effectiveHistoryLimitWebIgnoresPerTypeKeys() {
        // Per-type keys must never leak onto a non-Telegram channel.
        var agent = newAgent("conv-hist-web-ignores");
        var conv = ConversationService.create(agent, "web", "u");
        ConfigService.set("chat.maxContextMessages", "40");
        ConfigService.set("groupChat.historyLimit", "5");
        ConfigService.set("dmHistoryLimit", "7");
        assertEquals(40, ConversationService.effectiveHistoryLimit(conv),
                "web conversations stay on the global cap regardless of per-type keys");
    }

    @Test
    void effectiveHistoryLimitTelegramPrivateUsesDmLimit() {
        // A stored chatType="private" resolves to the DM per-type key.
        var agent = newAgent("conv-hist-dm");
        var conv = ConversationService.create(agent, "telegram", "42", "private");
        ConfigService.set("chat.maxContextMessages", "50");
        ConfigService.set("dmHistoryLimit", "8");
        assertEquals(8, ConversationService.effectiveHistoryLimit(conv),
                "a private (DM) conversation must respect dmHistoryLimit");
    }

    @Test
    void effectiveHistoryLimitTelegramPrivateFallsBackToGlobal() {
        // dmHistoryLimit unset → DM falls back to the global value.
        var agent = newAgent("conv-hist-dm-fallback");
        var conv = ConversationService.create(agent, "telegram", "42", "private");
        ConfigService.set("chat.maxContextMessages", "27");
        assertEquals(27, ConversationService.effectiveHistoryLimit(conv),
                "DM falls back to chat.maxContextMessages when dmHistoryLimit is unset");
    }

    @Test
    void effectiveHistoryLimitTelegramStoredGroupUsesGroupLimit() {
        // A stored chatType="group" resolves to the group per-type key even
        // without a forum-topic suffix on the peerId.
        var agent = newAgent("conv-hist-stored-group");
        var conv = ConversationService.create(agent, "telegram", "-100", "group");
        ConfigService.set("chat.maxContextMessages", "50");
        ConfigService.set("groupChat.historyLimit", "6");
        ConfigService.set("dmHistoryLimit", "9");
        assertEquals(6, ConversationService.effectiveHistoryLimit(conv),
                "a stored-group conversation must respect groupChat.historyLimit");
    }

    @Test
    void effectiveHistoryLimitTelegramStoredSupergroupUsesGroupLimit() {
        var agent = newAgent("conv-hist-stored-supergroup");
        var conv = ConversationService.create(agent, "telegram", "-100", "supergroup");
        ConfigService.set("chat.maxContextMessages", "50");
        ConfigService.set("groupChat.historyLimit", "4");
        assertEquals(4, ConversationService.effectiveHistoryLimit(conv),
                "a stored-supergroup conversation must respect groupChat.historyLimit");
    }

    @Test
    void effectiveHistoryLimitStoredChatTypeBeatsPlainPeerFallthrough() {
        // The whole point of the column: a plain (no :topic:) peerId that WOULD
        // fall through to global now resolves correctly when chatType is stored.
        var agentDm = newAgent("conv-hist-stored-dm-vs-plain");
        var dm = ConversationService.create(agentDm, "telegram", "777", "private");
        var agentGrp = newAgent("conv-hist-stored-grp-vs-plain");
        var grp = ConversationService.create(agentGrp, "telegram", "-777", "group");
        ConfigService.set("chat.maxContextMessages", "50");
        ConfigService.set("dmHistoryLimit", "11");
        ConfigService.set("groupChat.historyLimit", "3");
        assertEquals(11, ConversationService.effectiveHistoryLimit(dm),
                "stored private chatType must resolve DM limit despite a plain peerId");
        assertEquals(3, ConversationService.effectiveHistoryLimit(grp),
                "stored group chatType must resolve group limit despite a plain peerId");
    }

    @Test
    void effectiveHistoryLimitTelegramGroupTopicUsesGroupLimit() {
        // A forum-topic peerId carries the ":topic:" suffix — an unambiguous
        // group marker — so groupChat.historyLimit applies.
        var agent = newAgent("conv-hist-group-topic");
        var conv = ConversationService.create(agent, "telegram", "-100:topic:1");
        ConfigService.set("chat.maxContextMessages", "50");
        ConfigService.set("groupChat.historyLimit", "10");
        assertEquals(10, ConversationService.effectiveHistoryLimit(conv),
                "a forum-topic conversation must respect groupChat.historyLimit");
    }

    @Test
    void effectiveHistoryLimitTelegramGroupTopicFallsBackToGlobal() {
        // groupChat.historyLimit unset → falls back to the global value.
        var agent = newAgent("conv-hist-group-fallback");
        var conv = ConversationService.create(agent, "telegram", "-100:topic:1");
        ConfigService.set("chat.maxContextMessages", "25");
        assertEquals(25, ConversationService.effectiveHistoryLimit(conv),
                "group falls back to chat.maxContextMessages when groupChat.historyLimit is unset");
    }

    @Test
    void effectiveHistoryLimitTelegramPlainPeerUsesGlobal() {
        // A plain Telegram peerId (DM or group, indistinguishable on the row)
        // resolves to the global cap rather than guessing chat type.
        var agent = newAgent("conv-hist-plain-tg");
        var conv = ConversationService.create(agent, "telegram", "42");
        ConfigService.set("chat.maxContextMessages", "33");
        ConfigService.set("groupChat.historyLimit", "5");
        ConfigService.set("dmHistoryLimit", "7");
        assertEquals(33, ConversationService.effectiveHistoryLimit(conv),
                "a plain Telegram peerId falls through to the global cap (chat type not derivable)");
    }

    @Test
    void loadRecentMessagesAppliesGroupHistoryLimit() throws Exception {
        // End-to-end through loadRecentMessages: a tight group limit caps the
        // number of returned rows on a forum-topic conversation.
        var agent = newAgent("conv-load-group-cap");
        var conv = ConversationService.create(agent, "telegram", "-100:topic:9");
        ConfigService.set("chat.maxContextMessages", "50");
        ConfigService.set("groupChat.historyLimit", "2");
        ConversationService.appendUserMessage(conv, "one");
        Thread.sleep(2);
        ConversationService.appendUserMessage(conv, "two");
        Thread.sleep(2);
        ConversationService.appendUserMessage(conv, "three");

        var loaded = ConversationService.loadRecentMessages(conv);
        assertEquals(2, loaded.size(),
                "group history limit (2) must cap loadRecentMessages to the 2 most recent");
        assertEquals("two", loaded.get(0).content);
        assertEquals("three", loaded.get(1).content);
    }

    @Test
    void aFreshConfigurationLoadsTheNewestThousandRowsOfALongConversation() {
        var conv = ConversationService.create(newAgent("conv-load-1200"), "web", "u");
        appendRows(conv, 1200);

        var loaded = ConversationService.loadRecentMessages(conv);

        assertEquals(1000, loaded.size());
        assertEquals("row 201", loaded.getFirst().content, "row 200 is the 1,001st newest and stays out");
        assertEquals("row 1200", loaded.getLast().content);
    }

    @Test
    void aConversationOfExactlyTheDefaultLoadsEveryRowWithItsAttachments() {
        var conv = ConversationService.create(newAgent("conv-load-1000"), "web", "u");
        appendRows(conv, 1000);
        attach(conv, "row 1", "first.png");
        attach(conv, "row 1000", "last.png");
        JPA.em().flush();
        JPA.em().clear();

        var loaded = ConversationService.loadRecentMessages(ConversationService.findById(conv.id));

        assertEquals(1000, loaded.size());
        assertEquals("row 1", loaded.getFirst().content);
        assertEquals("row 1000", loaded.getLast().content);
        // One batch spans the whole window, so every bag in it must still load.
        assertEquals(List.of("first.png"), filenames(loaded.getFirst()));
        assertEquals(List.of("last.png"), filenames(loaded.getLast()));
        assertEquals(List.of(), filenames(loaded.get(1)));
    }

    @Test
    void anExplicitLowerHistoryLimitStillCaps() {
        var conv = ConversationService.create(newAgent("conv-load-explicit"), "web", "u");
        appendRows(conv, 100);
        ConfigService.set("chat.maxContextMessages", "40");

        var loaded = ConversationService.loadRecentMessages(conv);

        assertEquals(40, loaded.size());
        assertEquals("row 61", loaded.getFirst().content);
        assertEquals("row 100", loaded.getLast().content);
    }

    /** Persists tool rows {@code "row 1"} to {@code "row <count>"}, one millisecond apart. */
    private static void appendRows(Conversation conv, int count) {
        AppClock.runWith(new TickingClock(Instant.parse("2026-01-01T00:00:00Z")), () -> {
            for (int i = 1; i <= count; i++) {
                var msg = new Message();
                msg.conversation = conv;
                msg.role = MessageRole.TOOL.value;
                msg.content = "row " + i;
                JPA.em().persist(msg);
            }
            JPA.em().flush();
        });
    }

    private static void attach(Conversation conv, String content, String filename) {
        var att = new MessageAttachment();
        att.message = Message.find("conversation.id = ?1 AND content = ?2", conv.id, content).first();
        att.uuid = UUID.randomUUID().toString();
        att.originalFilename = filename;
        att.storagePath = "test-agent/attachments/" + conv.id + "/" + filename;
        att.mimeType = "image/png";
        att.sizeBytes = 1024;
        att.kind = MessageAttachment.KIND_IMAGE;
        att.save();
    }

    private static List<String> filenames(Message msg) {
        return msg.attachments.stream().map(a -> a.originalFilename).toList();
    }

    /** Advances one millisecond on every read, so each persisted row gets its own createdAt. */
    private static final class TickingClock extends Clock {
        private Instant next;

        TickingClock(Instant start) {
            next = start;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            var now = next;
            next = next.plusMillis(1);
            return now;
        }
    }

    // =====================
    // setModelOverride / clearModelOverride
    // =====================

    @Test
    void setModelOverrideWritesBothColumnsAtomically() {
        var agent = newAgent("conv-override-set");
        var conv = ConversationService.create(agent, "web", "u");

        ConversationService.setModelOverride(conv, "ollama", "llama3.1");

        Conversation refreshed = Conversation.findById(conv.id);
        assertEquals("ollama", refreshed.modelProviderOverride);
        assertEquals("llama3.1", refreshed.modelIdOverride);
    }

    @Test
    void clearModelOverrideNullsBothColumns() {
        var agent = newAgent("conv-override-clear");
        var conv = ConversationService.create(agent, "web", "u");
        ConversationService.setModelOverride(conv, "ollama", "llama3.1");

        ConversationService.clearModelOverride(conv);

        Conversation refreshed = Conversation.findById(conv.id);
        assertNull(refreshed.modelProviderOverride);
        assertNull(refreshed.modelIdOverride);
    }

    /**
     * Switching a conversation's model is an operator annotation, not activity:
     * the list renders {@code updatedAt} as "Last Activity" and sorts by it, so
     * an override write must not float the row to the top of the page.
     */
    @Test
    void modelOverrideWritesDoNotCountAsActivity() {
        var agent = newAgent("conv-override-activity");
        var conv = ConversationService.create(agent, "web", "u");
        // Re-read first so the baseline carries the column's stored precision
        // rather than the in-memory Instant's, which can be finer.
        JPA.em().refresh(conv);
        var before = conv.updatedAt;

        ConversationService.setModelOverride(conv, "ollama", "llama3.1");
        assertEquals(before, conv.updatedAt, "setting an override must leave Last Activity alone");
        assertEquals("ollama", conv.modelProviderOverride,
                "and the caller still sees the new value without re-reading");

        ConversationService.clearModelOverride(conv);
        assertEquals(before, conv.updatedAt, "clearing an override must leave Last Activity alone");
        assertNull(conv.modelIdOverride);
    }

    // =====================
    // deleteByIds — bulk cascade
    // =====================

    @Test
    void deleteByIdsReturnsZeroForEmptyList() {
        assertEquals(0, ConversationService.deleteByIds(List.of()));
    }

    @Test
    void deleteByIdsReturnsZeroForNullList() {
        assertEquals(0, ConversationService.deleteByIds(null));
    }

    @Test
    void deleteByIdsRemovesMessagesAndCompactionsAndConversations() {
        var agent = newAgent("conv-delete-cascade");
        var conv = ConversationService.create(agent, "web", "p");
        ConversationService.appendUserMessage(conv, "msg-1");
        ConversationService.appendAssistantMessage(conv, "msg-2", null);

        // Add a session-compaction row directly (no public service helper exists).
        var sc = new SessionCompaction();
        sc.conversation = conv;
        sc.turnCount = 2;
        sc.summaryTokens = 10;
        sc.model = "openrouter/gpt-4.1";
        sc.summary = "test compaction";
        sc.compactedAt = Instant.now();
        sc.save();

        // Pre-conditions
        assertEquals(2L, Message.count("conversation.id = ?1", conv.id));
        assertEquals(1L, SessionCompaction.count("conversation.id = ?1", conv.id));

        var deleted = ConversationService.deleteByIds(List.of(conv.id));
        assertEquals(1, deleted, "must report 1 conversation deleted");

        assertEquals(0L, Message.count("conversation.id = ?1", conv.id),
                "messages must be swept");
        assertEquals(0L, SessionCompaction.count("conversation.id = ?1", conv.id),
                "session_compaction rows must be swept");
        assertEquals(0L, Conversation.count("id = ?1", conv.id),
                "conversation row itself must be deleted");
    }

    @Test
    void deleteByIdsSweepsAttachmentsBeforeMessages() {
        // Regression: FK2HSKR8CN6X9CEMKJWMA86XIIE from chat_message_attachment.message_id
        // to message.id was violating when a bulk DELETE FROM Message ran while
        // any attachment still pointed at one of the messages being deleted.
        // deleteByIds must sweep attachments first so the FK holds.
        var agent = newAgent("conv-delete-with-attachment");
        var conv = ConversationService.create(agent, "web", "p");
        ConversationService.appendUserMessage(conv, "msg-with-file");

        var msg = Message.find("conversation.id = ?1", conv.id).<Message>first();
        var att = new MessageAttachment();
        att.message = msg;
        att.uuid = "test-uuid-" + conv.id;
        att.originalFilename = "photo.png";
        att.storagePath = "test-agent/attachments/" + conv.id + "/photo.png";
        att.mimeType = "image/png";
        att.sizeBytes = 1024;
        att.kind = MessageAttachment.KIND_IMAGE;
        att.save();

        assertEquals(1L, MessageAttachment.count("message.conversation.id = ?1", conv.id),
                "precondition: attachment must exist before delete");

        var deleted = ConversationService.deleteByIds(List.of(conv.id));
        assertEquals(1, deleted, "must report 1 conversation deleted");

        assertEquals(0L, MessageAttachment.count("message.conversation.id = ?1", conv.id),
                "attachment rows must be swept");
        assertEquals(0L, Message.count("conversation.id = ?1", conv.id),
                "message rows must be swept");
        assertEquals(0L, Conversation.count("id = ?1", conv.id),
                "conversation row must be deleted");
    }

    @Test
    void deleteByIdsRemovesAttachmentFilesFromDisk() throws Exception {
        // JCLAW-209: deleting a conversation must free its on-disk attachment bytes,
        // not just the DB rows — otherwise generated images and uploads are orphaned
        // in the workspace forever.
        var agent = newAgent("conv-delete-files");
        try {
            var conv = ConversationService.create(agent, "web", "p");
            ConversationService.appendUserMessage(conv, "draw me something");
            var msg = Message.find("conversation.id = ?1", conv.id).<Message>first();

            var bytes = new byte[]{(byte) 0x89, 'P', 'N', 'G', 5, 6, 7};
            var att = AttachmentService.persistGeneratedImage(
                    agent, msg, bytes, "image/png", "{\"prompt\":\"x\"}");

            // The conversation's attachment directory exists with the bytes in it.
            var dir = AgentService.acquireWorkspacePath(agent.name, "attachments/" + conv.id);
            assertTrue(java.nio.file.Files.isDirectory(dir), "precondition: attachment dir must exist");
            assertArrayEquals(bytes, AttachmentService.readBytes(att), "precondition: bytes on disk");
            var file = AgentService.workspaceRoot().resolve(att.storagePath);
            var frames = file.resolveSibling(file.getFileName() + ".frames");
            java.nio.file.Files.createDirectories(frames.resolve("2"));
            java.nio.file.Files.write(frames.resolve("2/0.jpg"), new byte[]{(byte) 0xFF, (byte) 0xD8});

            ConversationService.deleteByIds(List.of(conv.id));

            // Both the on-disk directory and the rows are gone.
            assertFalse(java.nio.file.Files.exists(frames), "frames sampled from an attachment go with it");
            assertFalse(java.nio.file.Files.exists(dir), "attachment directory must be swept from disk");
            assertEquals(0L, MessageAttachment.count("uuid = ?1", att.uuid), "attachment row must be swept");
            assertEquals(0L, Conversation.count("id = ?1", conv.id), "conversation row must be deleted");
        } finally {
            // Best-effort: remove anything this test planted in the test workspace.
            try {
                var root = AgentService.workspacePath(agent.name);
                if (java.nio.file.Files.exists(root)) {
                    try (var s = java.nio.file.Files.walk(root)) {
                        s.sorted(java.util.Comparator.reverseOrder())
                                .forEach(p -> { try { java.nio.file.Files.deleteIfExists(p); } catch (Exception _) {} });
                    }
                }
            } catch (Exception _) { /* best-effort */ }
        }
    }

    @Test
    void deleteByIdsHandlesMultipleConversations() {
        var agent = newAgent("conv-delete-multi");
        var c1 = ConversationService.create(agent, "web", "p1");
        var c2 = ConversationService.create(agent, "web", "p2");
        var c3 = ConversationService.create(agent, "web", "p3");
        ConversationService.appendUserMessage(c1, "in c1");
        ConversationService.appendUserMessage(c2, "in c2");
        // c3 has no messages

        var deleted = ConversationService.deleteByIds(List.of(c1.id, c2.id, c3.id));
        assertEquals(3, deleted, "all three conversations must be reported deleted");
        assertEquals(0L, Conversation.count("id IN (?1, ?2, ?3)", c1.id, c2.id, c3.id));
    }

}
