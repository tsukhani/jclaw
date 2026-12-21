package services;

import agents.SideConversations;
import com.google.gson.reflect.TypeToken;
import models.Conversation;
import models.InterruptedRequest;
import models.Message;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import utils.GsonHolder;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The Queue panel's Interrupted subpanel (JF-689, M1 D1 to D3): the requests of a web conversation whose reply a Run
 * now, a Send now, Always interrupt or a plain Stop stopped. Each is kept until the operator queues it again or dismisses
 * it, the last {@link #MAX} per conversation, in rows a restart keeps and the conversation's delete takes with it.
 */
public final class InterruptedRequests {

    private InterruptedRequests() {}

    private static final String QUEUE = "queue";

    /** How many a conversation keeps (D3); the oldest goes first. */
    public static final int MAX = 20;

    private static final Type ATTACHMENT_LIST = new TypeToken<List<AttachmentService.Input>>() {}.getType();

    /**
     * Entries a Queue again, Dismiss, Clear or the limit is acting on, each claimed first: a second tab's Queue again
     * cannot queue one twice, and its Dismiss cannot delete the row and staged files of one being queued with them.
     */
    private static final Set<Long> CLAIMED = ConcurrentHashMap.newKeySet();

    /**
     * An interrupted request as the Queue panel lists it.
     *
     * @param interruptedFor  the words of the request that took its place; null for a plain Stop, shown as "Stopped"
     * @param markerMessageId the stop marker under its partial reply, which says where it went; null when it has none
     */
    public record View(long id, String text, List<String> attachmentNames, @Nullable String interruptedFor,
                       String interruptedAt, @Nullable Long markerMessageId) {}

    /** What Queue again did. */
    public enum Requeue {
        /** It waits at the end of the line. */
        QUEUED,
        /** Nothing ran, so it started at once. */
        STARTED,
        /** {@link ConversationQueue#MAX_QUEUE_SIZE} requests already wait (D6). Nothing changed. */
        FULL,
        /** It is no longer listed: queued again or dismissed already. Nothing changed. */
        GONE,
        /** A file it was sent with can no longer be found as a file of its own, so none went. Nothing changed. */
        FILE_MISSING,
        /** Copying its files back failed. Nothing changed. */
        FILES_NOT_COPIED,
        /** Deleting it from the list failed, so it was not queued either. Nothing changed. */
        NOT_TAKEN
    }

    /** What Queue again did; for {@link Requeue#FILE_MISSING}, the name of that file. */
    public record Requeued(Requeue result, @Nullable String missingFile) {
        Requeued(Requeue result) {
            this(result, null);
        }
    }

    /** Newest first, as the panel lists them. */
    public static List<View> list(Long conversationId) {
        return Tx.run(() -> {
            List<InterruptedRequest> rows = InterruptedRequest.find(
                    "conversation.id = ?1 ORDER BY interruptedAt DESC, id DESC", conversationId).fetch();
            var views = new ArrayList<View>();
            for (var row : rows) {
                views.add(new View(row.id, row.text, attachmentsOf(row).stream()
                        .map(a -> a.originalFilename() != null ? a.originalFilename() : a.kind()).toList(),
                        row.interruptedFor, row.interruptedAt.toString(), row.markerMessageId));
            }
            return views;
        });
    }

    /**
     * Lists {@code message}, which a stop took from the running turn; {@link #dropOverLimit} then keeps the last
     * {@link #MAX}.
     *
     * @param interruptedFor the request that runs in its place; null for a plain Stop
     * @param markerId       the stop marker written under its request; null when none was
     * @return the new row's id; null when the conversation is gone, its delete having committed while the turn ran
     */
    static @Nullable Long record(Long conversationId, ConversationQueue.QueuedMessage message,
                                 ConversationQueue.@Nullable QueuedMessage interruptedFor, @Nullable Long markerId) {
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            if (conversation == null) return null;
            var row = new InterruptedRequest();
            row.conversation = conversation;
            row.agent = conversation.agent;
            row.channelType = message.channelType();
            row.peerId = message.peerId();
            row.text = message.text();
            row.attachments = message.attachments().isEmpty() ? null : GsonHolder.GSON.toJson(message.attachments());
            if (message.kind() != null) {
                row.messageKind = message.kind().messageKind();
                row.metadata = message.kind().metadata();
            }
            row.interruptedFor = interruptedFor == null ? null : wordsOf(interruptedFor);
            row.markerMessageId = markerId;
            row.save();
            return row.id;
        });
    }

    /**
     * Dismisses the oldest past the last {@link #MAX} of the conversation (D3); returns their kinds, for the stop to
     * hand {@link SideConversations#takenOut} once it has handed the conversation on.
     */
    static List<Message.@Nullable Kind> dropOverLimit(Long conversationId) {
        var claimed = new ArrayList<Long>();
        try {
            List<InterruptedRequest> over = Tx.run(() -> {
                List<InterruptedRequest> rows = InterruptedRequest.find(
                        "conversation.id = ?1 ORDER BY interruptedAt DESC, id DESC", conversationId).fetch();
                return claimAndDelete(rows.subList(Math.min(MAX, rows.size()), rows.size()), claimed);
            });
            over.forEach(InterruptedRequests::discardStaged);
            return kindsOf(over);
        } finally {
            claimed.forEach(CLAIMED::remove);
        }
    }

    /** The stop marker a stop owed {@code id}'s request, written once that request's row committed. */
    static void linkMarker(long id, long markerId) {
        Tx.run(() -> JPA.em().createQuery("UPDATE InterruptedRequest r SET r.markerMessageId = :marker WHERE r.id = :id")
                .setParameter("marker", markerId).setParameter("id", id).executeUpdate());
    }

    /**
     * Dismiss: it is never run, and the files it was sent with that no turn took are deleted.
     *
     * @return false when it is not listed, or another action holds it: a Queue again then takes it off the list
     */
    public static boolean dismiss(Long conversationId, long id) {
        if (!CLAIMED.add(id)) return false;
        try {
            InterruptedRequest row = Tx.run(() -> {
                InterruptedRequest found = InterruptedRequest.find("id = ?1 AND conversation.id = ?2", id, conversationId)
                        .first();
                if (found != null) found.delete();
                return found;
            });
            if (row == null) return false;
            discardStaged(row);
            SideConversations.takenOut(conversationId, kindsOf(List.of(row)));
            return true;
        } finally {
            CLAIMED.remove(id);
        }
    }

    /** Clear: every one no other action holds is dismissed. @return how many */
    public static int clear(Long conversationId) {
        var claimed = new ArrayList<Long>();
        try {
            List<InterruptedRequest> rows = Tx.run(() -> claimAndDelete(
                    InterruptedRequest.find("conversation.id = ?1", conversationId).fetch(), claimed));
            rows.forEach(InterruptedRequests::discardStaged);
            SideConversations.takenOut(conversationId, kindsOf(rows));
            return rows.size();
        } finally {
            claimed.forEach(CLAIMED::remove);
        }
    }

    private static List<Message.@Nullable Kind> kindsOf(List<InterruptedRequest> rows) {
        var kinds = new ArrayList<Message.@Nullable Kind>();
        rows.forEach(row -> kinds.add(row.messageKind == null ? null : new Message.Kind(row.messageKind, row.metadata)));
        return kinds;
    }

    /** In the caller's transaction, deletes each of {@code rows} it can claim, adding its id to {@code claimed}. */
    private static List<InterruptedRequest> claimAndDelete(List<InterruptedRequest> rows, List<Long> claimed) {
        var taken = new ArrayList<InterruptedRequest>();
        for (var row : rows) {
            if (!CLAIMED.add(row.id)) continue;
            claimed.add(row.id);
            row.delete();
            taken.add(row);
        }
        return taken;
    }

    /**
     * Queue again (D1): the request goes to the end of the line, unpaused, and runs at once when nothing runs. Its files
     * go with it, copied back from the conversation's folder where its turn took them. Refused at the limit, and when
     * any of its files cannot go with it, since the agent would answer it without that file; either way it stays listed
     * here.
     */
    public static Requeued requeue(Long conversationId, long id) {
        if (!CLAIMED.add(id)) return new Requeued(Requeue.GONE);
        try {
            InterruptedRequest row = Tx.run(() -> InterruptedRequest.find(
                    "id = ?1 AND conversation.id = ?2", id, conversationId).first());
            if (row == null) return new Requeued(Requeue.GONE);
            AttachmentService.Restaged restaged;
            try {
                restaged = AttachmentService.restage(row.agent.name, conversationId, attachmentsOf(row));
            } catch (IOException | RuntimeException e) {
                EventLogger.warn(QUEUE, row.agent.name, row.channelType,
                        "Could not stage the files of an interrupted request again: " + e.getMessage());
                return new Requeued(Requeue.FILES_NOT_COPIED);
            }
            if (restaged.missing() != null) return new Requeued(Requeue.FILE_MISSING, restaged.missing());
            var files = restaged.files();
            var message = new ConversationQueue.QueuedMessage(row.text, row.channelType, row.peerId, row.agent, false,
                    files, null, false, null, null, null,
                    row.messageKind == null ? null : new Message.Kind(row.messageKind, row.metadata));
            var takeFailure = new AtomicReference<RuntimeException>();
            var result = ConversationQueue.queueAgain(conversationId, message, () -> {
                try {
                    return Tx.run(() -> JPA.em().createQuery("DELETE FROM InterruptedRequest r WHERE r.id = :id")
                            .setParameter("id", id).executeUpdate()) > 0;
                } catch (RuntimeException e) {
                    takeFailure.set(e);
                    return false;
                }
            });
            if (takeFailure.get() != null) {
                EventLogger.warn(QUEUE, row.agent.name, row.channelType,
                        "Could not take an interrupted request off the list to queue it again: "
                                + takeFailure.get().getMessage());
                result = Requeue.NOT_TAKEN;
            }
            if (result != Requeue.QUEUED && result != Requeue.STARTED) discardCopies(row, files);
            return new Requeued(result);
        } finally {
            CLAIMED.remove(id);
        }
    }

    /**
     * In the transaction that deletes these conversations, whose rows go with them: once it commits, the files their
     * interrupted requests were sent with that no turn took are deleted too, on a thread of their own.
     */
    static void discardStagedAfterCommit(Collection<Long> conversationIds) {
        if (conversationIds.isEmpty()) return;
        List<InterruptedRequest> rows = InterruptedRequest.find("conversation.id IN (?1)", conversationIds).fetch();
        var uploads = rows.stream().map(InterruptedRequests::uploadsOf).filter(u -> !u.files().isEmpty()).toList();
        if (uploads.isEmpty()) return;
        // Finding the workspace reads the agent's row, which must not run inside the deleting transaction's completion.
        Tx.afterCommit(() -> Thread.ofVirtual().inheritInheritableThreadLocals(false).name("staged-discard")
                .start(() -> uploads.forEach(InterruptedRequests::discardUploads)));
    }

    /** A request's files with the agent whose workspace holds them, read while its row is loaded. */
    private record Uploads(String agentName, String channelType, List<AttachmentService.Input> files) {}

    private static Uploads uploadsOf(InterruptedRequest row) {
        return new Uploads(row.agent.name, row.channelType, attachmentsOf(row));
    }

    /** What stands for a request in "Interrupted for …": its words, else its first file's name. */
    private static String wordsOf(ConversationQueue.QueuedMessage message) {
        if (!message.text().isBlank() || message.attachments().isEmpty()) return message.text();
        return message.attachmentNames().getFirst();
    }

    private static List<AttachmentService.Input> attachmentsOf(InterruptedRequest row) {
        if (row.attachments == null) return List.of();
        List<AttachmentService.Input> inputs = GsonHolder.GSON.fromJson(row.attachments, ATTACHMENT_LIST);
        return inputs == null ? List.of() : inputs;
    }

    /** Its row is deleted already: a failure here must not cost the rows after it their files, or the caller its kind. */
    private static void discardStaged(InterruptedRequest row) {
        Uploads uploads;
        try {
            uploads = uploadsOf(row);
        } catch (RuntimeException e) {
            warnStagedNotDeleted(row.agent.name, row.channelType, e);
            return;
        }
        discardUploads(uploads);
    }

    private static void discardUploads(Uploads uploads) {
        if (uploads.files().isEmpty()) return;
        try {
            AttachmentService.discardStaged(uploads.agentName(), uploads.files());
        } catch (IOException | RuntimeException e) {
            warnStagedNotDeleted(uploads.agentName(), uploads.channelType(), e);
        }
    }

    private static void warnStagedNotDeleted(String agentName, String channelType, Exception e) {
        EventLogger.warn(QUEUE, agentName, channelType,
                "Could not delete the staged files of a dismissed request: " + e.getMessage());
    }

    /** A refused Queue again leaves no copy behind: only the files {@link AttachmentService#restage} made anew. */
    private static void discardCopies(InterruptedRequest row, List<AttachmentService.Input> files) {
        var original = attachmentsOf(row).stream().map(AttachmentService.Input::attachmentId).toList();
        var copies = files.stream().filter(f -> !original.contains(f.attachmentId())).toList();
        if (copies.isEmpty()) return;
        try {
            AttachmentService.discardStaged(row.agent.name, copies);
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(QUEUE, row.agent.name, row.channelType,
                    "Could not delete the staged copies of a request not queued again: " + e.getMessage());
        }
    }
}
