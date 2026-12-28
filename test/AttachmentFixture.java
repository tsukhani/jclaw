import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;

/** An attachment row of no database, for a reader that needs only where the file is. */
final class AttachmentFixture {

    private AttachmentFixture() {}

    /** One stored as {@code agentName}'s, its file at {@code relativePath} in that agent's workspace. */
    static MessageAttachment unsaved(String agentName, String relativePath) {
        var agent = new Agent();
        agent.name = agentName;
        var conversation = new Conversation();
        conversation.agent = agent;
        var message = new Message();
        message.conversation = conversation;
        var attachment = new MessageAttachment();
        attachment.message = message;
        attachment.storagePath = agentName + "/" + relativePath;
        return attachment;
    }
}
