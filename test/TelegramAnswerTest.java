import models.Agent;
import models.Conversation;
import models.TelegramAnswer;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.ConversationService;

import java.util.List;

/**
 * JF-723: a Telegram bot's reply in a conversation is recorded under its whole key, and the record goes with the
 * conversation, so a reply quoting it never reaches a conversation that did not send it.
 */
class TelegramAnswerTest extends TransactionalUnitTest {

    private static final long BINDING = 723_001L;
    private static final long BOT = 555L;

    @Test
    void aRecordedReplyMatchesOnlyItsOwnConversationBindingBotChatAndId() {
        var conversation = conversation("key");
        var other = conversation("key-other");
        TelegramAnswer.record(conversation.id, BINDING, BOT, "42", List.of(7001, 7002));
        flushAndClear();

        assertTrue(TelegramAnswer.isAnswerIn(conversation.id, BINDING, BOT, "42", 7001));
        assertTrue(TelegramAnswer.isAnswerIn(conversation.id, BINDING, BOT, "42", 7002));
        assertFalse(TelegramAnswer.isAnswerIn(other.id, BINDING, BOT, "42", 7001), "another conversation");
        assertFalse(TelegramAnswer.isAnswerIn(conversation.id, BINDING + 1, BOT, "42", 7001), "another binding");
        assertFalse(TelegramAnswer.isAnswerIn(conversation.id, BINDING, BOT + 1, "42", 7001), "another bot");
        assertFalse(TelegramAnswer.isAnswerIn(conversation.id, BINDING, BOT, "43", 7001), "another chat");
        assertFalse(TelegramAnswer.isAnswerIn(conversation.id, BINDING, BOT, "42", 7003), "another message");
    }

    @Test
    void deletingAConversationTakesItsRepliesWithItAndLeavesAnothersAlone() {
        var deleted = conversation("deleted");
        var kept = conversation("kept");
        TelegramAnswer.record(deleted.id, BINDING, BOT, "42", List.of(7001, 7002));
        TelegramAnswer.record(kept.id, BINDING, BOT, "42", List.of(7003));
        JPA.em().flush();

        var deletedId = deleted.id;
        deleted.delete();
        flushAndClear();

        assertEquals(0, TelegramAnswer.count("conversation.id = ?1", deletedId));
        assertEquals(1, TelegramAnswer.count("conversation.id = ?1", kept.id));
    }

    @Test
    void deletingAnAgentTakesItsConversationsRepliesWithIt() {
        var conversation = conversation("agent-deleted");
        TelegramAnswer.record(conversation.id, BINDING, BOT, "42", List.of(7001));
        JPA.em().flush();

        var conversationId = conversation.id;
        conversation.agent.delete();
        flushAndClear();

        assertEquals(0, TelegramAnswer.count("conversation.id = ?1", conversationId));
    }

    private static Conversation conversation(String name) {
        var agent = new Agent();
        agent.name = "jf723-" + name + "-" + System.nanoTime();
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.enabled = true;
        agent.save();
        return ConversationService.create(agent, "telegram", "42");
    }

    private static void flushAndClear() {
        JPA.em().flush();
        JPA.em().clear();
    }
}
