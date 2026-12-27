import agents.BackgroundCompletion;
import agents.DangerousActionGate;
import agents.SystemPromptAssembler;
import memory.MemoryAutoCapture;
import memory.MemoryProvenance;
import memory.MemoryStore.MemoryEntry;
import memory.MemoryStoreFactory;
import models.Agent;
import models.Memory;
import models.MemoryAuthorType;
import models.MemoryDerivation;
import models.MemoryScope;
import models.MemoryVerification;
import models.Message.Kind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.EventLogger.Captured;
import services.TaskRunReports;
import utils.CircuitBreaker;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** JCLAW-1318: what the store records about where a memory came from. */
class MemoryProvenanceTest extends TransactionalUnitTest {

    private Agent agent;

    @BeforeEach
    void setup() {
        LuceneTestIndex.closedForTest();
        Fixtures.deleteDatabase();
        MemoryStoreFactory.reset();
        agent = newAgent("provenance-agent");
    }

    @AfterEach
    void release() {
        LuceneTestIndex.release();
    }

    private static Agent newAgent(String name) {
        var a = new Agent();
        a.name = name;
        a.modelProvider = "openrouter";
        a.modelId = "gpt-4.1";
        a.save();
        return a;
    }

    private String aid() {
        return String.valueOf(agent.id);
    }

    private String storeWith(String text, MemoryProvenance provenance) {
        return MemoryStoreFactory.get().storeDeferred(aid(), text, "fact", 0.5, null, provenance);
    }

    private static MemoryProvenance derivedFrom(Long... inputs) {
        return new MemoryProvenance(null, null, MemoryProvenance.process("consolidation"),
                MemoryAuthorType.CONSOLIDATION_DERIVED, List.of(inputs));
    }

    private static Memory row(String id) {
        return Memory.findById(Long.parseLong(id));
    }

    @Test
    void theDerivedFlagAndTheAuthorTypeMustAgree() {
        var derivedFrom = List.of(1L);
        assertThrows(IllegalArgumentException.class, () -> new MemoryProvenance(null, null,
                MemoryProvenance.OPERATOR_ACTOR, MemoryAuthorType.HUMAN_TURN, derivedFrom));
        var process = MemoryProvenance.process("x");
        assertThrows(IllegalArgumentException.class, () -> new MemoryProvenance(null, null,
                process, MemoryAuthorType.CONSOLIDATION_DERIVED, List.of()));
        assertEquals("extractor/m1", MemoryProvenance.extractor("m1").actor());
        assertEquals("process:nightly", MemoryProvenance.process("nightly"));
    }

    @Test
    void aCapturedWriteRecordsItsTurnAndActor() {
        var id = storeWith("The user lives in Porto", MemoryProvenance.extractor("m1").withSource(5L, 50L));

        var m = row(id);
        assertEquals(5L, m.sourceConversationId);
        assertEquals(50L, m.sourceMessageId);
        assertEquals("extractor/m1", m.actor);
        assertEquals(MemoryAuthorType.HUMAN_TURN, m.authorType);
        assertFalse(m.derived);
        assertEquals(0, m.corroborationCount);
    }

    @Test
    void aDerivedWriteLinksEachInputWithItsSourceTurn() {
        var a = storeWith("Input A", MemoryProvenance.extractor("m1").withSource(1L, 10L));
        var b = storeWith("Input B", MemoryProvenance.extractor("m1").withSource(2L, 20L));

        var d = storeWith("Derived", derivedFrom(Long.parseLong(a), Long.parseLong(b)));

        var m = row(d);
        assertTrue(m.derived);
        assertEquals(MemoryAuthorType.CONSOLIDATION_DERIVED, m.authorType);
        List<MemoryDerivation> links = MemoryDerivation.find("derivedMemory.id = ?1 ORDER BY id", m.id).fetch();
        assertEquals(2, links.size());
        assertEquals(Long.parseLong(a), links.getFirst().inputMemoryId);
        assertEquals(1L, links.getFirst().inputConversationId);
        assertEquals(10L, links.getFirst().inputMessageId);
        assertEquals(Long.parseLong(b), links.get(1).inputMemoryId);
        assertEquals(2L, links.get(1).inputConversationId);
        assertEquals(20L, links.get(1).inputMessageId);
    }

    @Test
    void anInputFromAnotherAgentWritesNoRow() {
        var other = newAgent("provenance-other");
        var foreign = MemoryStoreFactory.get().storeDeferred(String.valueOf(other.id), "Not yours", "fact",
                0.5, null, MemoryProvenance.extractor("m1"));

        var fromForeign = derivedFrom(Long.parseLong(foreign));
        assertThrows(IllegalArgumentException.class, () -> storeWith("Derived", fromForeign));
        assertTrue(Memory.findByAgent(aid()).isEmpty(), "a refused derived write leaves no row");
    }

    @Test
    void aMissingInputWritesNoRow() {
        var fromMissing = derivedFrom(999_999L);
        assertThrows(IllegalArgumentException.class, () -> storeWith("Derived", fromMissing));
        assertTrue(Memory.findByAgent(aid()).isEmpty());
    }

    @Test
    void captureStampsTheExtractorAndTheSourceTurnOnEveryStoredRow() {
        var conv = ConversationService.create(agent, "web", "u-provenance");
        var user = ConversationService.appendUserMessage(conv, "I moved to Porto last month.");
        ConversationService.appendAssistantMessage(conv, "Noted.", null);
        assertEquals(user.id, MemoryAutoCapture.latestUserMessageId(conv.id));

        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"The user lives in Porto.\",\"category\":\"fact\",\"importance\":0.7}]}";
        var result = MemoryAutoCapture.capture(aid(), agent.name,
                "Here is something durable worth remembering about my setup: I live in Porto.", "Noted.", extractor, null,
                new CircuitBreaker(20, 0.5, 5, 30_000L),
                MemoryProvenance.extractor("m1").withSource(conv.id, user.id));

        assertEquals(1, result.captured());
        var m = Memory.findByAgent(aid()).getFirst();
        assertEquals(conv.id, m.sourceConversationId);
        assertEquals(user.id, m.sourceMessageId);
        assertEquals("extractor/m1", m.actor);
        assertEquals(MemoryAuthorType.HUMAN_TURN, m.authorType);
        assertFalse(m.derived);
        assertEquals(0, m.corroborationCount);
    }

    @Test
    void theChatPathNamesTheConversationItsLatestUserMessageAndTheModel() {
        var conv = ConversationService.create(agent, "web", "u-provenance-chat");
        ConversationService.appendUserMessage(conv, "First question");
        ConversationService.appendAssistantMessage(conv, "First answer", null);
        var latest = ConversationService.appendUserMessage(conv, "Second question");

        var p = MemoryAutoCapture.chatTurnSource(conv.id, null).apply("m1");

        assertEquals(conv.id, p.sourceConversationId());
        assertEquals(latest.id, p.sourceMessageId());
        assertEquals("extractor/m1", p.actor());
        assertEquals(MemoryAuthorType.HUMAN_TURN, p.authorType());
    }

    @Test
    void theChatPathNamesTheRowItsTurnSavedThoughANewerRequestFollowsIt() {
        var conv = ConversationService.create(agent, "web", "u-provenance-saved");
        var request = ConversationService.appendUserMessage(conv, "I moved to Porto last month.");
        ConversationService.appendAssistantMessage(conv, "Noted.", null);
        var queued = ConversationService.appendUserMessage(conv, "What is the weather there?");

        assertEquals(List.of(request.id, queued.id), Arrays.asList(
                MemoryAutoCapture.chatTurnSource(conv.id, request.id).apply("m1").sourceMessageId(),
                MemoryAutoCapture.chatTurnSource(conv.id, null).apply("m1").sourceMessageId()));
    }

    @Test
    void theChatPathJudgesAnIncludedAnswerOnTheRowItsTurnSavedNotOnANewerOne() {
        var conv = ConversationService.create(agent, "web", "u-provenance-saved-side");
        var request = ConversationService.appendUserMessage(conv, "Is the hook fixed?");
        var included = ConversationService.appendUserMessage(conv,
                "From side conversation \u201cFind the hook\u201d:\n\nThe deploy hook.", null, null,
                new Kind("side_answer",
                        "{\"sideId\":7,\"title\":\"Find the hook\",\"text\":\"The deploy hook.\"}"));

        assertEquals(request.id, MemoryAutoCapture.chatTurnSource(conv.id, request.id).apply("m1").sourceMessageId());
        assertNull(MemoryAutoCapture.chatTurnSource(conv.id, included.id));
        assertEquals(List.of(request.id, "process:side/7"),
                Arrays.asList(MemoryAutoCapture.turnRequest(conv.id, request.id).messageId(),
                        MemoryAutoCapture.turnRequest(conv.id, included.id).sideActor()));
        assertNull(MemoryAutoCapture.turnRequest(conv.id, request.id).sideActor(),
                "a later request's included answer is no part of this turn's");
    }

    @Test
    void theChatPathNamesTheTurnsOwnRequestThoughARequestWasSteeredIntoIt() {
        var conv = ConversationService.create(agent, "web", "u-provenance-steer");
        ConversationService.appendUserMessage(conv, "First question");
        ConversationService.appendAssistantMessage(conv, "First answer", null);
        var request = ConversationService.appendUserMessage(conv, "Check the three nginx configs, then summarise them.");
        ConversationService.appendAssistantMessage(conv, null,
                "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}");
        ConversationService.appendToolResult(conv, "c1", "three files");
        for (var form : ConversationQueue.SteerForm.values()) {
            ConversationService.appendSteeredMessage(conv,
                    new ConversationQueue.Steered("Only staging, skip production.", form, Instant.now(), null));
        }
        ConversationService.appendAssistantMessage(conv, "Staging is fine.", null);

        assertEquals(request.id, MemoryAutoCapture.latestUserMessageId(conv.id));
        assertEquals(request.id, MemoryAutoCapture.chatTurnSource(conv.id, null).apply("m1").sourceMessageId());
    }

    private static final String SIDE_SKIP = "Auto-capture skipped: conversation %d's turn answered a side"
            + " conversation's included answer, whose words are the side's, not the operator's";

    /** The capture events a turn answering a side's included answer logs, for {@code a}'s web chat. */
    private static List<String> skipsOfAnIncludedAnswersTurn(Agent a) {
        var conv = ConversationService.create(a, "web", "u-provenance-side-" + a.id);
        ConversationService.appendUserMessage(conv, "Is the hook fixed?");
        ConversationService.appendAssistantMessage(conv, "Not yet.", null);
        var request = ConversationService.appendUserMessage(conv,
                "From side conversation \u201cFind the hook\u201d:\n\nThe deploy hook.", null, null,
                new Kind("side_answer",
                        "{\"sideId\":7,\"title\":\"Find the hook\",\"text\":\"The deploy hook.\"}"));
        var events = EventLogger.captureForTest(() -> MemoryAutoCapture.captureAsync(a, conv.id, request.id,
                "From side conversation", "So the deploy hook."));
        assertNull(MemoryAutoCapture.chatTurnSource(conv.id, request.id),
                "test precondition: the turn answers the side's words");
        assertFalse(MemoryAutoCapture.captureRequestedForTest(conv.id));
        return events.stream().map(Captured::message)
                .filter(m -> m.startsWith("Auto-capture skipped:")).map(m -> m.replace(String.valueOf(conv.id), "#"))
                .toList();
    }

    @Test
    void anIncludedAnswersTurnSaysWhyItCapturedNothingOnlyWhereCaptureIsOn() {
        assertEquals(List.of(SIDE_SKIP.replace("%d", "#")), skipsOfAnIncludedAnswersTurn(agent));

        var off = newAgent("provenance-capture-off");
        off.memoryAutocaptureEnabled = false;
        off.save();
        assertEquals(List.of(), skipsOfAnIncludedAnswersTurn(off), "a turn that captures nothing anyway gives no reason");
    }

    @Test
    void theChatPathStampsAGuestTurnAsGuestButKeepsTheExtractorActor() {
        var conv = ConversationService.create(agent, "telegram", "u-provenance-guest");
        var latest = ConversationService.appendUserMessage(conv, "I'm a group member");

        var p = DangerousActionGate.withOwnerInitiated(false, conv,
                () -> MemoryAutoCapture.chatTurnSource(conv.id, latest.id)).apply("m1");

        assertEquals(conv.id, p.sourceConversationId());
        assertEquals(latest.id, p.sourceMessageId());
        assertEquals("extractor/m1", p.actor());
        assertEquals(MemoryAuthorType.GUEST_TURN, p.authorType());
        assertFalse(p.mayCorroborate());
    }

    @Test
    void theChatPathStampsAnOwnersTurnOnAChannelAsHuman() {
        var conv = ConversationService.create(agent, "telegram", "u-provenance-owner");
        ConversationService.appendUserMessage(conv, "I'm the owner");

        var p = DangerousActionGate.withOwnerInitiated(true, conv,
                () -> MemoryAutoCapture.chatTurnSource(conv.id, null)).apply("m1");

        assertEquals(MemoryAuthorType.HUMAN_TURN, p.authorType());
        assertTrue(p.mayCorroborate());
    }

    private MemoryProvenance chatTurnOn(String channel, Boolean ownerInitiated) {
        var conv = ConversationService.create(agent, channel, "u-provenance-" + channel + "-" + ownerInitiated);
        var request = ConversationService.appendUserMessage(conv, "Something worth remembering");
        Supplier<MemoryProvenance> body =
                () -> MemoryAutoCapture.chatTurnSource(conv.id, request.id).apply("m1");
        return ownerInitiated == null ? body.get()
                : DangerousActionGate.withOwnerInitiated(ownerInitiated, conv, body);
    }

    @Test
    void theChatPathStampsEveryChannelAndSenderAsTheMatrixSays() {
        record Row(String channel, Boolean ownerInitiated, MemoryAuthorType expected) {}
        for (var row : List.of(
                new Row("web", null, MemoryAuthorType.HUMAN_TURN),
                new Row("telegram", true, MemoryAuthorType.HUMAN_TURN),
                new Row("slack", true, MemoryAuthorType.HUMAN_TURN),
                new Row("telegram", false, MemoryAuthorType.GUEST_TURN),
                new Row("slack", false, MemoryAuthorType.GUEST_TURN),
                new Row("whatsapp", null, MemoryAuthorType.GUEST_TURN),
                new Row("telegram", null, MemoryAuthorType.GUEST_TURN))) {
            var p = chatTurnOn(row.channel(), row.ownerInitiated());
            assertEquals(row.expected(), p.authorType(), row::toString);
            assertEquals("extractor/m1", p.actor(), row::toString);
            assertEquals(row.expected() == MemoryAuthorType.HUMAN_TURN, p.mayCorroborate(), row::toString);
        }
    }

    @Test
    void aRepeatedInputIsLinkedOnce() {
        var a = storeWith("Input A", MemoryProvenance.extractor("m1"));
        var d = storeWith("Derived", derivedFrom(Long.parseLong(a), Long.parseLong(a)));

        assertEquals(1, MemoryDerivation.count("derivedMemory.id = ?1", Long.parseLong(d)));
    }

    private static long dependents(List<Long> ids) {
        return MemoryVerification.count("memory.id IN (?1)", ids)
                + MemoryDerivation.count("derivedMemory.id IN (?1)", ids);
    }

    @Test
    void deletingMemoriesTakesTheirVerificationsAndDerivationLinksWithThem() {
        var a = Long.parseLong(storeWith("Input A", MemoryProvenance.extractor("m1")));
        var d1 = Long.parseLong(storeWith("Derived once", derivedFrom(a)));
        var d2 = Long.parseLong(storeWith("Derived twice", derivedFrom(a)));
        MemoryVerification.record(Memory.findById(a), MemoryProvenance.OPERATOR_ACTOR, MemoryVerification.Kind.CONFIRMED);
        MemoryVerification.record(Memory.findById(d2), MemoryProvenance.OPERATOR_ACTOR, MemoryVerification.Kind.EDITED);

        ((Memory) Memory.findById(d1)).deleteWithLineage();
        assertEquals(0, MemoryDerivation.count("derivedMemory.id = ?1", d1));

        MemoryStoreFactory.get().deleteAll(aid());
        assertEquals(0, dependents(List.of(a, d1, d2)), "no verification or derivation row may outlive its memory");
    }

    // ─── JF-147: the chat a memory came from ─────────────────────────────────

    private static MemoryProvenance guestIn(Long conversationId) {
        return new MemoryProvenance(conversationId, null, MemoryProvenance.guest("whatsapp"),
                MemoryAuthorType.GUEST_TURN, List.of());
    }

    private List<String> recalled(String query, MemoryScope scope) {
        return SystemPromptAssembler.recall(aid(), query, Set.of(), null, 10, scope).selected()
                .stream().map(MemoryEntry::text).toList();
    }

    @Test
    void aWriteFromAChatRecordsItsChannelAndPeerWhoeverWroteIt() {
        var conv = ConversationService.create(agent, "telegram", "-100555");

        var operators = row(storeWith("The user lives in Porto", MemoryProvenance.extractor("m1").withSource(conv.id, null)));
        var guests = row(storeWith("The user rents a kayak", guestIn(conv.id)));
        var unsourced = row(storeWith("The nightly build is green", MemoryProvenance.extractor("m1")));

        assertEquals(List.of("telegram", "-100555"), List.of(operators.sourceChannel, operators.sourcePeer));
        assertEquals(List.of("telegram", "-100555"), List.of(guests.sourceChannel, guests.sourcePeer));
        assertNull(unsourced.sourceChannel);
        assertNull(unsourced.sourcePeer);
    }

    /** A guest row as a store written before JF-147 holds it: its chat named, its channel and peer not. */
    private Long preScopeGuestRow(String text, Long conversationId) {
        var id = Long.parseLong(storeWith(text, guestIn(conversationId)));
        JPA.em().createQuery("UPDATE Memory m SET m.sourceChannel = NULL, m.sourcePeer = NULL WHERE m.id = :id")
                .setParameter("id", id).executeUpdate();
        JPA.em().clear();
        return id;
    }

    @Test
    void anOldGuestRowIsBackfilledThenRecalledForItsPeerOnly() {
        var a = ConversationService.create(agent, "whatsapp", "60111");
        var b = ConversationService.create(agent, "whatsapp", "60222");
        var id = preScopeGuestRow("The guest keeps a kayak by the lake", a.id);
        assertEquals(List.of(), recalled("kayak", MemoryScope.of(a)), "precondition: visible nowhere unfilled");

        assertEquals(1, Memory.backfillGuestScope());

        Memory filled = Memory.findById(id);
        assertEquals(List.of("whatsapp", "60111"), List.of(filled.sourceChannel, filled.sourcePeer));
        assertEquals(List.of("The guest keeps a kayak by the lake"), recalled("kayak", MemoryScope.of(a)));
        assertEquals(List.of(), recalled("kayak", MemoryScope.of(b)));
        assertEquals(List.of(), recalled("kayak", MemoryScope.NONE));
    }

    @Test
    void aSecondBackfillChangesNothing() {
        var a = ConversationService.create(agent, "whatsapp", "60111");
        var id = preScopeGuestRow("The guest keeps a kayak by the lake", a.id);
        assertEquals(1, Memory.backfillGuestScope());
        Memory once = Memory.findById(id);
        var after = List.of(once.sourceChannel, once.sourcePeer, String.valueOf(once.updatedAt));

        assertEquals(0, Memory.backfillGuestScope());

        Memory twice = Memory.findById(id);
        assertEquals(after, List.of(twice.sourceChannel, twice.sourcePeer, String.valueOf(twice.updatedAt)));
    }

    @Test
    void anOrphanGuestRowIsRecalledNowhereAndNeverLoadedAsCore() {
        var gone = ConversationService.create(agent, "whatsapp", "60111");
        var orphaned = preScopeGuestRow("The guest keeps a kayak by the lake", gone.id);
        var unsourced = Long.parseLong(MemoryStoreFactory.get().storeDeferred(aid(), "The guest rents a kayak shed",
                "core", 0.95, null, guestIn(null)));
        var em = JPA.em();
        em.createQuery("UPDATE Memory m SET m.category = 'core', m.importance = 0.95 WHERE m.id = :id")
                .setParameter("id", orphaned).executeUpdate();
        em.createQuery("DELETE FROM Conversation c WHERE c.id = :id").setParameter("id", gone.id).executeUpdate();
        em.clear();

        assertEquals(0, Memory.backfillGuestScope(), "a row whose chat is gone has nothing to be filled from");

        // The same peer's next chat, a chat with no peer, and no chat at all.
        for (var scope : List.of(MemoryScope.of(gone), new MemoryScope("whatsapp", null),
                MemoryScope.NONE)) {
            assertEquals(List.of(), recalled("kayak", scope), scope::toString);
        }
        assertEquals(List.of(), Memory.findCore(aid(), 0.0, 10));
        assertEquals(Set.of(orphaned, unsourced),
                Memory.findByAgent(aid()).stream().map(m -> m.id).collect(Collectors.toUnmodifiableSet()),
                "both rows are still stored and listed");
    }

    @Test
    void theSourceMessageIsNeverABackgroundNoticeNoTurnHasReadYet() {
        var conv = ConversationService.create(agent, "web", "u-provenance-held");
        var request = ConversationService.appendUserMessage(conv, "I moved to Porto last month.");
        var notice = BackgroundCompletion.post(conv, "Task 'digest' (run 4) completed.",
                TaskRunReports.MESSAGE_KIND_RESULT, "{}");
        Long whileHeld;
        try {
            whileHeld = MemoryAutoCapture.latestUserMessageId(conv.id);
        } finally {
            BackgroundCompletion.release(conv.id, notice.id);
        }

        assertEquals(request.id, whileHeld, "the turn's own request");
        assertEquals(notice.id, MemoryAutoCapture.latestUserMessageId(conv.id), "released, the notice is the newest");
    }

    @Test
    void theSourceMessageOfATurnThatReadANoticeLaterIsThatNoticeThoughALaterRequestHasTheHigherId() {
        var conv = ConversationService.create(agent, "web", "u-provenance-taken");
        var notice = BackgroundCompletion.post(conv, "Task 'digest' (run 4) completed.",
                TaskRunReports.MESSAGE_KIND_RESULT, "{}");
        var queuedFirst = ConversationService.appendUserMessage(conv, "I moved to Porto last month.");
        BackgroundCompletion.release(conv.id, notice.id);
        // What the woken turn's take does to its notice: it moves after every row saved so far.
        JPA.em().createQuery("UPDATE Message m SET m.createdAt = :later WHERE m.id = :id")
                .setParameter("later", queuedFirst.createdAt.plusSeconds(1))
                .setParameter("id", notice.id)
                .executeUpdate();

        assertEquals(notice.id, MemoryAutoCapture.latestUserMessageId(conv.id));
    }

    @Test
    void aConversationWithNoUserMessageHasNoSourceMessage() {
        var conv = ConversationService.create(agent, "web", "u-provenance-empty");
        assertNull(MemoryAutoCapture.latestUserMessageId(conv.id));
    }
}
