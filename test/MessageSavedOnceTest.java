import agents.BackgroundCompletion;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.ConversationTurnStream;
import services.DeliveryDispatcher;
import services.SubagentRegistry;
import services.TaskRunReports;
import services.Tx;
import tools.ConversationSendTool;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** A row saved a second time is written whole again and indexed for search again. */
class MessageSavedOnceTest extends UnitTest {

    private Long conversationId;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        conversationId = Tx.run(() -> ConversationService.create(
                AgentService.create("saved-once", "openrouter", "gpt-4.1"), "web", "admin").id);
    }

    @Test
    void aTruncatedReply() {
        var row = savedOnce(c -> ConversationService.appendAssistantMessage(c, "half", null, null, null, true));

        assertTrue(row.truncated);
        assertEquals("half", row.content);
    }

    @Test
    void aToolCallWithTheTextOfItsRound() {
        assertEquals("Looking it up.", savedOnce(
                c -> ConversationService.appendToolCallRow(c, null, "[]", "Looking it up.")).roundText);
    }

    @Test
    void aToolResultWithAStructuredPayload() {
        var row = savedOnce(c -> ConversationService.appendToolResult(c, "call-1", "text", "{\"results\":[]}"));

        assertEquals("{\"results\":[]}", row.toolResultStructured);
        assertEquals("call-1", row.toolResults);
    }

    @Test
    void theMarkerOfAStoppedTurn() {
        Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(conversationId), "question"));

        assertEquals(ConversationService.MESSAGE_KIND_STOP_MARKER, savedOnce(
                c -> ConversationService.appendStopMarker(c.id, ConversationTurnStream.Unsaved.NONE, null)).messageKind);
    }

    @Test
    void aMessageDeliveredToTheWebChat() {
        var row = savedOnce(c -> DeliveryDispatcher.dispatch(c.agent, "web", "ignored", "done"));

        assertEquals(List.of("subagent_send", "done"), List.of(row.messageKind, row.content));
        assertTrue(row.metadata.contains("\"agentName\":\"saved-once\""), row.metadata);
        assertEquals("done", Tx.run(() -> ((Conversation) Conversation.findById(conversationId)).preview));
    }

    @Test
    void theNoticeOfAFinishedTask() {
        var row = savedOnce(c -> BackgroundCompletion.post(c, "finished", TaskRunReports.MESSAGE_KIND_RESULT, "{}"));

        assertEquals(List.of(TaskRunReports.MESSAGE_KIND_RESULT, "finished", "{}"),
                List.of(row.messageKind, row.content, row.metadata));
    }

    @Test
    void aMessageASubagentSendsItsParent() {
        var sending = Tx.run(() -> {
            Conversation parent = Conversation.findById(conversationId);
            var run = new SubagentRun();
            run.parentAgent = parent.agent;
            run.childAgent = AgentService.create("saved-once-child", "openrouter", "gpt-4.1", null, null, false, parent.agent);
            run.parentConversation = parent;
            run.childConversation = ConversationService.create(run.childAgent, "subagent", null);
            run.save();
            return run;
        });
        SubagentRegistry.register(sending.id, new CompletableFuture<Void>());
        try {
            var row = savedOnce(_ -> SubagentRegistry.callAsRun(sending.id, () -> OwnerTagFixture.onTurn(true, null,
                    () -> new ConversationSendTool().execute("{\"message\":\"scanning\"}", sending.childAgent))));

            assertEquals(List.of(ConversationSendTool.MESSAGE_KIND, "scanning"), List.of(row.messageKind, row.content));
            assertTrue(row.metadata.contains("\"source\":\"child\""), row.metadata);
        } finally {
            SubagentRegistry.unregister(sending.id);
        }
    }

    private Message savedOnce(Consumer<Conversation> write) {
        var stats = Tx.run(() -> JPA.em().getEntityManagerFactory()).unwrap(SessionFactory.class).getStatistics();
        assertTrue(stats.isStatisticsEnabled(), "precondition: hibernate.generate_statistics counts each write");
        var rows = stats.getEntityStatistics(Message.class.getName());
        long inserts = rows.getInsertCount();
        long updates = rows.getUpdateCount();

        Tx.run(() -> write.accept(Conversation.findById(conversationId)));

        assertEquals(List.of(1L, 0L), List.of(rows.getInsertCount() - inserts, rows.getUpdateCount() - updates),
                "one insert and no update");
        return Tx.run(() -> Message.find("conversation.id = ?1 ORDER BY id DESC", conversationId).first());
    }
}
