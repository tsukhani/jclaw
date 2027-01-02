import agents.ConversationSink;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationDeletedException;
import services.ConversationService;
import services.ConversationTurnStream;
import services.DeliveryDispatcher;
import services.Tx;
import slash.Commands;
import tools.HarnessEvent;
import tools.JclawEditRecords;

import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * JF-1831: H2 takes a message under a conversation whose delete is not committed yet, and would keep it with no
 * conversation. Whatever saves one as its conversation is being deleted leaves none, and ends as it does for a
 * conversation already deleted.
 */
class MessageOfADeletedConversationTest extends UnitTest {

    /** What saves a message in a chat; each counts it on the conversation's row, which a delete holds. */
    private enum Writer {
        REQUEST(t -> t.sink().commit(() -> t.sink().appendUserMessage("Hi", null))),
        REPLY(t -> t.sink().commitReply(() -> t.sink().appendAssistantMessage("Hello.", null, null, null, false))),
        TOOL_CALL(t -> t.sink().commit(() -> t.sink().appendAssistantMessage(null, TOOL_CALLS, List.of(), null))),
        TOOL_RESULT(t -> t.sink().commit(() -> t.sink().appendToolResult("call_1", "3 tables", null))),
        STOP_MARKER(t -> assertNull(
                ConversationService.appendStopMarker(t.conversationId, ConversationTurnStream.Unsaved.NONE, null))),
        SLASH_REPLY(t -> {
            var current = Tx.run(() -> ConversationService.findById(t.conversationId));
            assertFalse(Commands.execute(Commands.Command.HELP, t.agent, "web", "admin", current).saved());
        }),
        WEB_DELIVERY(t -> assertFalse(Tx.run(() -> DeliveryDispatcher.dispatch(Agent.findById(t.agent.id), "web",
                String.valueOf(t.conversationId), "Your report.")).ok())),
        ANNOUNCE(t -> assertThrows(ConversationDeletedException.class, () -> Tx.run(() -> announce(t.conversationId)))),
        RUN_STEP(t -> step(t.runId, "Reading the lexer."));

        private final Consumer<MessageOfADeletedConversationTest> save;

        Writer(Consumer<MessageOfADeletedConversationTest> save) {
            this.save = save;
        }
    }

    private static final String TOOL_CALLS =
            "[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"noop\",\"arguments\":\"{}\"}}]";

    private Agent agent;
    private Long conversationId;
    private Long parentId;
    private Long runId;
    private Long inlineRunId;

    @BeforeEach
    void seedAConversationWithAnUnansweredRequest() {
        Tx.run(() -> {
            agent = AgentService.create("jf1831-" + UUID.randomUUID().toString().substring(0, 8), "test", "test");
            conversationId = ConversationService.create(agent, "web", "admin").id;
            parentId = ConversationService.create(agent, "web", "parent").id;
            ConversationService.appendUserMessage(ConversationService.findById(conversationId), "List the tables.");
            runId = codingRun(parentId, conversationId);
            inlineRunId = codingRun(conversationId, conversationId);
        });
    }

    @AfterEach
    void deleteTheAgent() {
        Tx.run(() -> {
            // First: an orphan has no conversation for the agent's own delete to take it with.
            Message.delete("conversation.id IN (?1)", List.of(conversationId, parentId));
            Agent left = Agent.findById(agent.id);
            if (left != null) AgentService.delete(left);
        });
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void aMessageSavedAsItsConversationIsBeingDeletedIsNotKept(Writer writer) {
        RaceFixture.whileSaving(this::deleteTheConversation, () -> {
            writer.save.accept(this);
            return true;
        });

        assertNothingIsLeft();
    }

    @Test
    void aMessageBeingSavedAsItsConversationIsDeletedGoesWithIt() {
        RaceFixture.whileSaving(() -> sink().appendAssistantMessage("Hello.", null, null, null, false), () -> {
            Tx.run(this::deleteTheConversation);
            return true;
        });

        assertNothingIsLeft();
    }

    /** What saves a row in a chat without waiting for the chat's row, which the turn that started it can hold. */
    private enum UnwaitingWriter {
        INLINE_RUN_STEP(t -> step(t.inlineRunId, "Reading the lexer.")),
        EDIT_RECORD(t -> assertNotNull(JclawEditRecords.insert(t.conversationId,
                new HashMap<>(Map.of("state", "pending", "task", "t")))));

        private final Consumer<MessageOfADeletedConversationTest> save;

        UnwaitingWriter(Consumer<MessageOfADeletedConversationTest> save) {
            this.save = save;
        }
    }

    @ParameterizedTest
    @EnumSource(UnwaitingWriter.class)
    void aRowSavedWithoutWaitingAsItsConversationIsBeingDeletedIsDeletedWithIt(UnwaitingWriter writer) {
        RaceFixture.whileHolding(this::deleteTheConversation, () -> {
            writer.save.accept(this);
            return true;
        });

        assertNothingIsLeft();
    }

    @ParameterizedTest
    @EnumSource(UnwaitingWriter.class)
    void aRowSavedWithoutWaitingAsItsAgentIsBeingDeletedIsDeletedWithIt(UnwaitingWriter writer) {
        RaceFixture.whileHolding(() -> AgentService.delete(Agent.findById(agent.id)), () -> {
            writer.save.accept(this);
            return true;
        });

        assertNothingIsLeft();
    }

    private ConversationSink sink() {
        return new ConversationSink(Tx.run(() -> ConversationService.findById(conversationId)));
    }

    private void deleteTheConversation() {
        assertEquals(1, ConversationService.deleteByIds(List.of(conversationId)));
    }

    private void assertNothingIsLeft() {
        assertEquals(List.of(0L, 0L), Tx.run(() -> List.of(Conversation.count("id = ?1", conversationId),
                Message.count("conversation.id = ?1", conversationId))));
    }

    private Long codingRun(Long parent, Long child) {
        var run = new SubagentRun();
        run.parentAgent = run.childAgent = Agent.findById(agent.id);
        run.parentConversation = Conversation.findById(parent);
        run.childConversation = Conversation.findById(child);
        run.runtime = "acp";
        run.save();
        return run.id;
    }

    private static void step(Long runId, String text) {
        try {
            var persist = Class.forName("tools.SubagentAcpRunner").getDeclaredMethod("persistHarnessStep", Long.class,
                    int.class, HarnessEvent.class);
            persist.setAccessible(true);
            persist.invoke(null, runId, 1, new HarnessEvent(HarnessEvent.Kind.STEP, text, null));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A subagent's announce of its finished run, as one that wakes no turn posts it. */
    private static void announce(Long conversationId) {
        try {
            var body = Class.forName("tools.SubagentResponses$AnnounceBody");
            var route = Class.forName("tools.SubagentResponses$AnnounceRoute");
            var newBody = body.getDeclaredConstructor(SubagentRun.Status.class, String.class, boolean.class, boolean.class);
            newBody.setAccessible(true);
            var post = Class.forName("tools.SubagentResponses").getDeclaredMethod("postAnnounceMessage", Long.class,
                    Long.class, String.class, body, Long.class, boolean.class, route);
            post.setAccessible(true);
            var card = Arrays.stream(route.getEnumConstants()).filter(r -> r.toString().equals("CARD")).findFirst().orElseThrow();
            post.invoke(null, conversationId, 1L, "hook check",
                    newBody.newInstance(SubagentRun.Status.COMPLETED, "The deploy hook.", false, false), null, false, card);
        } catch (InvocationTargetException e) {
            throw assertInstanceOf(RuntimeException.class, e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
