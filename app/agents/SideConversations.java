package agents;

import com.google.gson.annotations.SerializedName;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SessionCompaction;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.AttachmentService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;
import utils.AppClock;
import utils.ChannelErrorTemplates;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Side conversations (JF-233): {@code /side} with a prompt starts one from a web conversation, a new conversation of
 * the same agent whose first turn answers the prompt beside the parent's, with the same tools. It starts from a copy
 * of the parent's compacted view at the fork (M1 D20), so it keeps working once the parent is deleted or compacts
 * again: the live summary segments, then the rows the parent's next turn would load, up to the turn running there,
 * each with its uploads. Nothing it does is written into the parent. Each runs at once, with its own queue (D19).
 */
public final class SideConversations {

    private SideConversations() {}

    public static final String WEB_ONLY = "Side conversations are available in web chat.";
    public static final String USAGE = "Put a prompt after the command, for example `/side which bindings use tokens "
            + "older than 90 days?`. It starts a side conversation that works on it beside this one, with the same "
            + "tools, and nothing it does is written here.";
    public static final String NO_CONVERSATION = "Send a message first: `/side` starts from a conversation, and this "
            + "one has none yet.";
    public static final String NOT_CHATS_OWN = "A side conversation starts from one of Chat's own conversations, and "
            + "this one is a %s conversation.";
    public static final String GONE = "This conversation was deleted, so no side conversation started.";
    public static final String STARTED = "Started a side conversation. It runs beside this one, and the Side list in "
            + "the Queue panel opens it.";
    public static final String NOT_STARTED = "The side conversation was saved, but its first turn could not start. "
            + "Open it from the Side list to send the prompt again.";

    /** A side's failure reason when nothing more is known: its last turn saved no reply. */
    public static final String NO_REPLY = "It ended without a reply.";
    public static final String STOPPED = "It was stopped before it finished.";
    private static final String COULD_NOT_START = "Its first turn could not start.";

    /** The states a side shows in its parent's Side list (D25); Included is JF-692's. */
    public enum State {
        @SerializedName("running") RUNNING,
        @SerializedName("answered") ANSWERED,
        @SerializedName("failed") FAILED
    }

    /**
     * One side as its parent's Side list shows it.
     *
     * @param at     when it started running, was answered, or failed, ISO-8601
     * @param reason why it failed, the failed-turn template's first line; null in the other states
     */
    public record Side(long id, String title, State state, String at, @Nullable String reason) {}

    /** The side a {@code /side} started, and whether its first turn did; one that did not is listed as failed. */
    public record Started(long id, String title, boolean running) {}

    /** A side's parent, as its banner and the Conversations list name it; a deleted one by its title at the fork. */
    public record Parent(long id, String title, boolean deleted) {}

    private record Failure(Instant at, String reason) {}

    // A web turn's failure writes no row, so only this says why one failed; a restart leaves "ended without a reply".
    private static final Map<Long, Failure> FAILURES = new ConcurrentHashMap<>();

    /**
     * Starts a side of {@code parent} answering {@code prompt}, and returns it once its first turn has started; null
     * when {@code parent} was deleted first. The caller holds no transaction: the turn's thread reads the side.
     */
    public static @Nullable Started start(Agent agent, Conversation parent, String prompt, String peerId) {
        var side = fork(agent, parent.id, prompt, peerId);
        if (side == null) return null;
        if (ConversationService.hasReadOutsideContent(parent.id)) ConversationService.markReadOutsideContent(side.id());
        var start = AgentRunner.startStreaming(agent, side.id(), peerId, prompt, callbacks(agent, parent.id, side.id()),
                null, null).join();
        boolean running = start.outcome() == AgentRunner.TurnStart.Outcome.STARTED
                || start.outcome() == AgentRunner.TurnStart.Outcome.QUEUED;
        if (!running) FAILURES.put(side.id(), new Failure(AppClock.now(), COULD_NOT_START));
        EventLogger.info("slash", agent.name, ChannelType.WEB.value, "/side for conversation %d started conversation %d%s"
                .formatted(parent.id, side.id(), running ? "" : ", whose turn could not start: " + start.outcome()));
        publish(parent.id);
        return new Started(side.id(), side.title(), running);
    }

    /** {@code parentId}'s sides, newest first, each in its state now. */
    public static List<Side> list(long parentId) {
        return Tx.run(() -> {
            List<Conversation> sides = Conversation.find("sideOfId = ?1 ORDER BY id DESC", parentId).fetch();
            var out = new ArrayList<Side>(sides.size());
            for (Conversation side : sides) out.add(stateOf(side));
            return out;
        });
    }

    /** Each side among {@code conversations} by id, with its parent; the caller's transaction reads the parents. */
    public static Map<Long, Parent> parentsOf(Collection<Conversation> conversations) {
        var parentIds = conversations.stream().map(c -> c.sideOfId).filter(Objects::nonNull).distinct().toList();
        if (parentIds.isEmpty()) return Map.of();
        var titles = new HashMap<Long, @Nullable String>();
        for (var row : JPA.em().createQuery("SELECT c.id, c.preview FROM Conversation c WHERE c.id IN :ids",
                Object[].class).setParameter("ids", parentIds).getResultList()) {
            titles.put((Long) row[0], (String) row[1]);
        }
        var out = new HashMap<Long, Parent>();
        for (var c : conversations) {
            if (c.sideOfId == null) continue;
            boolean deleted = !titles.containsKey(c.sideOfId);
            var title = deleted ? c.sideOfTitle : titles.get(c.sideOfId);
            out.put(c.id, new Parent(c.sideOfId, title != null ? title : "", deleted));
        }
        return out;
    }

    /** Tells a chat page open on {@code parentId} that its Side list changed. */
    public static void publish(long parentId) {
        NotificationBus.publishDetached(NotificationBus.BUS_CONVERSATION_SIDES, Map.of("conversationId", parentId));
    }

    /** Drops what is held of the deleted conversations {@code ids}. */
    public static void forget(Collection<Long> ids) {
        ids.forEach(FAILURES::remove);
    }

    private static @Nullable Started fork(Agent agent, long parentId, String prompt, String peerId) {
        var forkAt = ConversationQueue.runningSince(parentId);
        var made = new Long[1];
        try {
            return Tx.run(() -> {
                var parent = ConversationService.findById(parentId);
                if (parent == null) return null;
                var side = ConversationService.create(agent, ChannelType.WEB.value, peerId);
                made[0] = side.id;
                side.sideOfId = parent.id;
                side.sideOfTitle = parent.preview;
                side.preview = ConversationService.previewOf(prompt);
                side.modelProviderOverride = parent.modelProviderOverride;
                side.modelIdOverride = parent.modelIdOverride;
                side.thinkingModeOverride = parent.thinkingModeOverride;
                // A parent held to a task's tool list holds its sides to it as well.
                side.enabledToolNames = parent.enabledToolNames;
                for (var segment : SessionCompaction.findLive(parent)) copySegment(segment, side);
                Long last = null;
                for (var row : ConversationService.loadRecentMessages(parent)) {
                    // The running turn's request and what it has saved so far are its, not yet the conversation's.
                    if (forkAt != null && !row.createdAt.isBefore(forkAt)) break;
                    last = copyRow(row, side).id;
                    side.messageCount++;
                }
                side.sideInheritedThrough = last;
                side.save();
                return new Started(side.id, side.preview, false);
            });
        } catch (RuntimeException e) {
            if (made[0] != null) AttachmentService.deleteConversationAttachments(agent.name, made[0]);
            throw e;
        }
    }

    private static void copySegment(SessionCompaction from, Conversation into) {
        var copy = new SessionCompaction();
        copy.conversation = into;
        copy.turnCount = from.turnCount;
        copy.summaryTokens = from.summaryTokens;
        copy.model = from.model;
        copy.summary = from.summary;
        copy.compactedAt = from.compactedAt;
        copy.coversFrom = from.coversFrom;
        copy.coversTo = from.coversTo;
        copy.save();
    }

    private static Message copyRow(Message from, Conversation into) {
        var row = new Message();
        row.conversation = into;
        row.subagentRunId = from.subagentRunId;
        row.role = from.role;
        row.content = from.content;
        row.toolCalls = from.toolCalls;
        row.toolResults = from.toolResults;
        row.toolResultStructured = from.toolResultStructured;
        row.reasoning = from.reasoning;
        row.roundText = from.roundText;
        row.messageKind = from.messageKind;
        row.metadata = from.metadata;
        // The parent's replies were paid for there: a copy of their usage would count each twice in the costs.
        row.usageJson = null;
        row.truncated = from.truncated;
        row.receivedAt = from.receivedAt;
        row.save();
        if (from.attachments == null) return row;
        try {
            for (var attachment : from.attachments) AttachmentService.copyInto(attachment, row).save();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return row;
    }

    private static AgentRunner.StreamingCallbacks callbacks(Agent agent, long parentId, long sideId) {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                _ -> publish(parentId),
                error -> {
                    FAILURES.put(sideId, new Failure(AppClock.now(),
                            ChannelErrorTemplates.forTurnFailure(error).whatBroke()));
                    EventLogger.error("channel", agent.name, ChannelType.WEB.value,
                            "Side conversation %d turn error: %s".formatted(sideId, error.getMessage()));
                    publish(parentId);
                },
                () -> publish(parentId));
    }

    private static Side stateOf(Conversation side) {
        var title = side.preview != null ? side.preview : "";
        var since = ConversationQueue.runningSince(side.id);
        if (since != null) return new Side(side.id, title, State.RUNNING, since.toString(), null);
        var floor = side.sideInheritedThrough != null ? side.sideInheritedThrough : 0L;
        List<Message> newest = Message.find("conversation = ?1 AND id > ?2 AND role IN (?3, ?4, ?5)"
                        + " ORDER BY createdAt DESC, id DESC", side, floor, MessageRole.USER.value,
                MessageRole.ASSISTANT.value, MessageRole.TOOL.value).fetch(1);
        var last = newest.isEmpty() ? null : newest.getFirst();
        var failure = FAILURES.get(side.id);
        if (failure != null && (last == null || !failure.at().isBefore(last.createdAt))) {
            return new Side(side.id, title, State.FAILED, failure.at().toString(), failure.reason());
        }
        if (last == null) return new Side(side.id, title, State.FAILED, side.createdAt.toString(), NO_REPLY);
        var at = last.createdAt.toString();
        boolean reply = MessageRole.ASSISTANT.value.equals(last.role);
        if (reply && ConversationService.MESSAGE_KIND_STOP_MARKER.equals(last.messageKind)) {
            return new Side(side.id, title, State.FAILED, at, STOPPED);
        }
        if (reply && last.content != null && !last.content.isBlank()
                && (last.toolCalls == null || last.toolCalls.isBlank())) {
            return new Side(side.id, title, State.ANSWERED, at, null);
        }
        return new Side(side.id, title, State.FAILED, at, NO_REPLY);
    }
}
