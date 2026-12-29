package services;

import models.Conversation;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The messages the operator sent in a conversation, whole, for the chat's message box to bring back (JF-1740). The
 * outline ({@link ConversationOutline}) lists the same rows as previews, with their Markdown taken off.
 */
public final class SentPrompts {

    /** How many are listed, the newest first. */
    public static final int MAX = 100;

    private static final List<String> STEERED =
            Arrays.stream(ConversationQueue.SteerForm.values()).map(form -> form.messageKind).toList();

    private SentPrompts() {}

    /**
     * @param text   the operator's words, without the quote a reply carries ahead of them
     * @param sentAt when it was sent, ISO-8601: for one that waited in the queue, before it ran
     */
    public record SentPrompt(String text, String sentAt) {}

    /**
     * The newest {@value #MAX} messages the operator sent in {@code conversation}, the ones waiting in its queue ahead
     * of those that ran. One with files alone has no words to bring back, and a side conversation's included answer is
     * not the operator's, so neither is listed.
     */
    public static List<SentPrompt> of(Conversation conversation) {
        var out = new ArrayList<SentPrompt>();
        // The queue first: a message that starts between the two reads is then listed twice, never missed.
        for (var waiting : ConversationQueue.snapshot(conversation.id, conversation.channelType).pending().reversed()) {
            if (waiting.fromChat() && waiting.messageKind() == null) add(out, waiting.text(), waiting.queuedAt());
        }
        List<Object[]> rows = JPA.em().createQuery("SELECT m.content, m.messageKind, m.metadata, m.receivedAt, m.createdAt"
                        + " FROM Message m WHERE m.conversation = :c AND m.role = :user AND m.subagentRunId IS NULL"
                        + " AND (m.messageKind IS NULL OR m.messageKind IN :steered) ORDER BY m.id DESC", Object[].class)
                .setParameter("c", conversation)
                .setParameter("user", MessageRole.USER.value)
                .setParameter("steered", STEERED)
                .setMaxResults(MAX)
                .getResultList();
        for (var row : rows) {
            var kind = (String) row[1];
            var metadata = (String) row[2];
            if (!ConversationService.operatorWrote(kind, metadata)) continue;
            var sentAt = Objects.requireNonNullElse((Instant) row[3], (Instant) row[4]);
            add(out, ConversationService.operatorWords((String) row[0], kind, metadata), sentAt.toString());
        }
        return out.size() > MAX ? List.copyOf(out.subList(0, MAX)) : out;
    }

    private static void add(List<SentPrompt> out, @Nullable String content, String sentAt) {
        var words = ConversationOutline.words(content);
        if (!words.isEmpty()) out.add(new SentPrompt(words, sentAt));
    }
}
