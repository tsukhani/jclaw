import jakarta.persistence.Cache;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationDeletionCascade;
import services.ConversationService;
import services.Tx;

import java.util.List;
import java.util.UUID;

/**
 * What a conversation delete leaves in Hibernate's second-level cache (JF-925): none of the attachments the database's
 * cascade deletes with it, and every other conversation's.
 */
class ConversationDeletionCacheTest extends UnitTest {

    private Agent agent;

    @BeforeEach
    void createTheAgent() {
        agent = Tx.run(() -> AgentService.create("jf925-" + System.nanoTime(), "test-provider", "test-model"));
    }

    @AfterEach
    void deleteTheAgent() {
        Tx.run(() -> AgentService.delete(Agent.findById(agent.id)));
    }

    private static Cache cache() {
        return Tx.run(() -> JPA.em().getEntityManagerFactory().getCache());
    }

    private Long conversation(Long parentId) {
        return Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(agent.id), "web", "admin");
            conversation.parentConversation = parentId == null ? null : Conversation.findById(parentId);
            conversation.save();
            return conversation.id;
        });
    }

    /** An attachment of a new message of the conversation, read once so the cache holds it. */
    private static Long cachedAttachment(Long conversationId) {
        Long id = Tx.run(() -> {
            var message = new Message();
            message.conversation = Conversation.findById(conversationId);
            message.role = MessageRole.USER.value;
            message.content = "See the attached file";
            message.save();
            var attachment = new MessageAttachment();
            attachment.message = message;
            attachment.uuid = UUID.randomUUID().toString();
            attachment.originalFilename = "notes.txt";
            attachment.storagePath = "attachments/" + attachment.uuid;
            attachment.mimeType = "text/plain";
            attachment.sizeBytes = 5;
            attachment.kind = MessageAttachment.KIND_FILE;
            attachment.save();
            return attachment.id;
        });
        assertEquals("notes.txt", filename(id));
        assertTrue(cached(id), "the attachment must be cached first, or this measures nothing");
        return id;
    }

    /** The attachment's file name, looked up by id as a late transcript's or caption's write does; null when it is gone. */
    private static String filename(Long attachmentId) {
        return Tx.run(() -> {
            MessageAttachment attachment = MessageAttachment.findById(attachmentId);
            return attachment == null ? null : attachment.originalFilename;
        });
    }

    private static boolean cached(Long attachmentId) {
        return cache().contains(MessageAttachment.class, attachmentId);
    }

    @Test
    void deletingAConversationTakesItsAttachmentsOutOfTheCache() {
        var doomed = conversation(null);
        var first = cachedAttachment(doomed);
        var second = cachedAttachment(doomed);

        assertEquals(1, Tx.run(() -> ConversationDeletionCascade.deleteByIds(List.of(doomed))));

        assertFalse(cached(first));
        assertFalse(cached(second));
    }

    @Test
    void deletingAConversationTakesTheAttachmentsOfTheSubagentConversationUnderItOutOfTheCache() {
        var parent = conversation(null);
        var underTheChild = cachedAttachment(conversation(parent));

        assertEquals(1, Tx.run(() -> ConversationDeletionCascade.deleteByIds(List.of(parent))));

        assertFalse(cached(underTheChild));
    }

    @Test
    void deletingAConversationLeavesAnotherConversationsAttachmentInTheCache() {
        var doomed = conversation(null);
        cachedAttachment(doomed);
        var kept = cachedAttachment(conversation(null));

        Tx.run(() -> ConversationDeletionCascade.deleteByIds(List.of(doomed)));

        assertTrue(cached(kept));
        assertEquals("notes.txt", filename(kept));
    }

    @Test
    void anAttachmentAnotherTransactionReadsBeforeTheDeleteCommitsIsOutOfTheCacheAfterIt() {
        var doomed = conversation(null);
        var attachment = cachedAttachment(doomed);

        Tx.run(() -> {
            ConversationDeletionCascade.deleteByIds(List.of(doomed));
            cache().evict(MessageAttachment.class, attachment);
            assertEquals("notes.txt", SeparateTx.run(() -> filename(attachment)), "its delete has not committed yet");
            assertTrue(cached(attachment), "that read cached it again, or this measures nothing");
        });

        assertFalse(cached(attachment));
    }

    /**
     * A transaction that never read the message finds no attachment, cached or not: the entry's message is gone, and
     * Hibernate then answers null. One that did is served the cached entry.
     */
    @Test
    void aTransactionThatReadTheMessageFindsItsAttachmentGoneOnceTheDeleteCommits() {
        var doomed = conversation(null);
        var attachment = cachedAttachment(doomed);

        Tx.run(() -> {
            Message held = Message.find("conversation.id = ?1", doomed).first();
            assertEquals("See the attached file", held.content);
            SeparateTx.run(() -> ConversationDeletionCascade.deleteByIds(List.of(doomed)));

            assertNull(filename(attachment));
        });
    }

    @Test
    void aDeleteThatRollsBackKeepsTheAttachmentAndItsCacheEntry() {
        var kept = conversation(null);
        var attachment = cachedAttachment(kept);

        var failure = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            ConversationDeletionCascade.deleteByIds(List.of(kept));
            throw new IllegalStateException("after the delete");
        }));

        assertEquals("after the delete", failure.getMessage());
        assertTrue(cached(attachment));
        assertEquals("notes.txt", filename(attachment));
    }

    /** A second cached type the cascade reaches needs its rows evicted as the attachments' are. */
    @Test
    void attachmentsAreTheOnlyCachedTypeTheConversationCascadeReaches() {
        assertEquals(List.of("MessageAttachment"), CascadeCachedTypes.reachedFrom(Conversation.class));
    }
}
