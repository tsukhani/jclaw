import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConversationService;
import services.Tx;
import utils.AppClock;

/**
 * Usage is recorded only on assistant replies, chat and task alike: Chat Cost reads it only from them, through their
 * role index (JF-1512), so usage saved on any other row would drop out of its totals with no error. Saving such a row
 * fails instead, whether it is new or an existing row being changed.
 */
class UsageOnRepliesOnlyTest extends UnitTest {

    private static final String USAGE = "{\"prompt\":10,\"completion\":5}";

    private Long conversationId;
    private Long runId;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        var ids = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "usage-replies-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, "web", "u-usage-replies");
            var task = new Task();
            task.agent = agent;
            task.name = "usage-replies-task";
            task.description = "a task";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.initialStatusFor(Task.Type.IMMEDIATE);
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = AppClock.now();
            run.status = TaskRun.Status.COMPLETED;
            run.completedAt = run.startedAt;
            run.durationMs = 100L;
            run.save();
            return new Long[] {conversation.id, run.id};
        });
        conversationId = ids[0];
        runId = ids[1];
    }

    @Test
    void aChatReplyWithUsageIsSaved() {
        var id = Tx.run(() -> chatMessage(MessageRole.ASSISTANT, USAGE).id);

        assertEquals(USAGE, Tx.run(() -> Message.<Message>findById(id).usageJson));
    }

    @Test
    void usageOnAChatMessageThatIsNoReplyIsRefused() {
        for (var role : new MessageRole[] {MessageRole.USER, MessageRole.TOOL, MessageRole.SYSTEM}) {
            var refused = assertThrows(IllegalStateException.class, () -> Tx.run(() -> chatMessage(role, USAGE)));
            assertEquals("Usage is recorded only on assistant replies, not on a " + role.value + " message",
                    refused.getMessage());
        }
        assertEquals(0L, Tx.run(() -> Message.count("conversation.id = ?1", conversationId)));
    }

    @Test
    void addingUsageToAChatMessageThatIsNoReplyIsRefused() {
        var id = Tx.run(() -> chatMessage(MessageRole.USER, null).id);

        var refused = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            Message message = Message.findById(id);
            message.usageJson = USAGE;
            return message.save();
        }));

        assertEquals("Usage is recorded only on assistant replies, not on a user message", refused.getMessage());
        assertNull(Tx.run(() -> Message.<Message>findById(id).usageJson));
    }

    @Test
    void aTaskReplyWithUsageIsSaved() {
        var id = Tx.run(() -> taskMessage(MessageRole.ASSISTANT, USAGE).id);

        assertEquals(USAGE, Tx.run(() -> TaskRunMessage.<TaskRunMessage>findById(id).usageJson));
    }

    @Test
    void usageOnATaskMessageThatIsNoReplyIsRefused() {
        var refused = assertThrows(IllegalStateException.class, () -> Tx.run(() -> taskMessage(MessageRole.TOOL, USAGE)));

        assertEquals("Usage is recorded only on assistant replies, not on a tool message", refused.getMessage());
        assertEquals(0L, Tx.run(() -> TaskRunMessage.count("taskRun.id = ?1", runId)));
    }

    private Message chatMessage(MessageRole role, String usageJson) {
        var message = new Message();
        message.conversation = Conversation.findById(conversationId);
        message.role = role.value;
        message.content = "a " + role.value + " message";
        message.usageJson = usageJson;
        return message.save();
    }

    private TaskRunMessage taskMessage(MessageRole role, String usageJson) {
        var message = new TaskRunMessage();
        message.taskRun = TaskRun.findById(runId);
        message.turnIndex = 0;
        message.role = role;
        message.content = "a task message";
        message.usageJson = usageJson;
        return message.save();
    }
}
