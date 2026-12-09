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
import services.AgentService;
import services.AttachmentService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.SessionCompactor;
import services.SideThreads;
import services.Tx;
import utils.AppClock;
import utils.ChannelErrorTemplates;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Side conversations (JF-233): {@code /side} with a prompt starts one from a web conversation, a new conversation of
 * the same agent whose first turn answers the prompt beside the parent's, with the same tools. It starts from a copy
 * of the parent's compacted view at the fork (M1 D20), so it keeps working once the parent is deleted or compacts
 * again: the live summary segments and the summarized user messages the parent's next turn would quote beside them,
 * behind a floor of its own, then the rows that turn would load, up to the turn running there, each with its uploads
 * and the tool images it names, and the parent's outside-content mark. Nothing it does is written into the parent.
 * Each runs at once, with its own queue (D19). A {@code /btw} exchange can start one too, holding that exchange after
 * the copy ({@link #continueExchange}, JF-693).
 */
public final class SideConversations {

    private SideConversations() {}

    public static final String WEB_ONLY = "Side conversations are available in web chat.";
    public static final String USAGE = "Put a prompt after the command, for example `/side which bindings use tokens "
            + "older than 90 days?`. It starts a side conversation that works on it beside this one, with the same "
            + "tools, and nothing it does is written here.";
    public static final String NO_CONVERSATION = "Send a message first: `/side` starts from a conversation, and this "
            + "one has none yet.";
    public static final String NOT_CHATS_OWN = "A side conversation starts only from one of Chat's own conversations, "
            + "and this one began outside Chat.";
    public static final String GONE = "This conversation was deleted, so no side conversation started.";
    public static final String NOT_HELD = "This side answer is no longer kept, so no side conversation started.";
    public static final String STARTED = "Started a side conversation. It runs beside this one, and the Side list in "
            + "the Queue panel opens it.";
    public static final String NOT_STARTED = "The side conversation was saved, but its first turn could not start. "
            + "Open it from the Side list to send the prompt again.";

    /** A side's failure reason when nothing more is known: its last turn saved no reply. */
    public static final String NO_REPLY = "It ended without a reply.";
    public static final String STOPPED = "It was stopped before it finished.";
    public static final String COULD_NOT_START = "Its first turn could not start. Open it to send the prompt again.";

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
     * @param reason why it failed: the failed turn's {@link utils.ErrorTemplate#whatBroke()}, or {@link #NO_REPLY},
     *               {@link #STOPPED} or {@link #COULD_NOT_START}; null in the other states
     */
    public record Side(long id, String title, State state, String at, @Nullable String reason) {}

    /** The side a {@code /side} started, and whether its first turn did; one that did not is listed as failed. */
    public record Started(long id, String title, boolean running) {}

    /** A side's parent, as its banner and the Conversations list name it; a deleted one by its title at the fork. */
    public record Parent(long id, String title, boolean deleted) {}

    /** A {@code /btw} exchange continued as a side conversation (JF-693), or why it was not. */
    public sealed interface Continuation {
        /** {@code sideId} is the side it was continued as, by this request or an earlier one. */
        record Continued(long sideId) implements Continuation {}

        record Refused(Refusal refusal) implements Continuation {}
    }

    /** Why a {@code /btw} exchange was not continued, with what the operator is told. */
    public enum Refusal {
        /** The thread no longer holds it: dismissed, past the day or the limit, or lost to a restart. */
        NOT_HELD(SideConversations.NOT_HELD),
        NOT_CHATS_OWN(SideConversations.NOT_CHATS_OWN),
        GONE(SideConversations.GONE);

        public final String message;

        Refusal(String message) {
            this.message = message;
        }
    }

    private record Failure(Instant at, String reason) {}

    // One continuation at a time, so a second Continue of an exchange, from another tab or a double click, finds the
    // side the first started rather than forking another.
    private static final Object CONTINUING = new Object();

    // A web turn's failure writes no row, so only this says why one failed; a restart leaves "ended without a reply".
    private static final Map<Long, Failure> FAILURES = new ConcurrentHashMap<>();

    /**
     * Starts a side of {@code parent} answering {@code prompt}, and returns it once its first turn has started; null
     * when {@code parent} was deleted first. The caller holds no transaction: the turn's thread reads the side.
     */
    public static @Nullable Started start(Agent agent, Conversation parent, String prompt, String peerId) {
        var side = fork(agent, parent.id, prompt, peerId, null);
        if (side == null) return null;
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

    /**
     * Continues {@code parent}'s {@code /btw} exchange {@code exchangeId} as a side conversation (JF-693): one that starts
     * from the copy a {@code /side} would, followed by that exchange's question and answer, and runs no turn until the
     * operator sends it one. Only that exchange goes along (M1 D21), which stays in the thread marked with the side. An
     * exchange already continued answers the side it was continued as. The caller holds no transaction, so the side is
     * committed before the parent's pages are told of it.
     */
    public static Continuation continueExchange(Agent agent, Conversation parent, long exchangeId) {
        if (!ChannelType.WEB.value.equals(parent.channelType)) return new Continuation.Refused(Refusal.NOT_CHATS_OWN);
        synchronized (CONTINUING) {
            var exchange = SideThreads.exchange(parent.id, exchangeId);
            if (exchange == null) return new Continuation.Refused(Refusal.NOT_HELD);
            if (exchange.sideId() != null) return new Continuation.Continued(exchange.sideId());
            var side = fork(agent, parent.id, exchange.question(), parent.peerId, exchange);
            if (side == null) return new Continuation.Refused(Refusal.GONE);
            SideThreads.continued(parent.id, exchangeId, side.id());
            EventLogger.info("slash", agent.name, ChannelType.WEB.value,
                    "/btw exchange %d of conversation %d continued as side conversation %d"
                            .formatted(exchangeId, parent.id, side.id()));
            publish(parent.id);
            return new Continuation.Continued(side.id());
        }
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
        SideThreads.sidesDeleted(ids);
    }

    /** Copies the parent as {@link SideConversations} says, then adds {@code continued}'s question and answer, if any. */
    private static @Nullable Started fork(Agent agent, long parentId, String title, String peerId,
                                          SideThreads.@Nullable Exchange continued) {
        var made = new Long[1];
        var workspace = AgentService.workspacePath(agent.name);
        try {
            return Tx.run(() -> {
                var parent = ConversationService.findById(parentId);
                if (parent == null) return null;
                var side = ConversationService.create(agent, ChannelType.WEB.value, peerId);
                made[0] = side.id;
                side.sideOfId = parent.id;
                side.sideOfTitle = parent.preview;
                side.preview = ConversationService.previewOf(title);
                side.modelProviderOverride = parent.modelProviderOverride;
                side.modelIdOverride = parent.modelIdOverride;
                side.thinkingModeOverride = parent.thinkingModeOverride;
                // A parent held to a task's tool list holds its sides to it as well.
                side.enabledToolNames = parent.enabledToolNames;
                // In the transaction that copies the rows, which may hold the outside text that marked the parent.
                if (ConversationService.hasReadOutsideContent(parent.id)) ConversationService.markReadOutsideContent(side.id);
                var segments = SessionCompaction.findLive(parent);
                for (var segment : segments) copySegment(segment, side);
                var copy = new RowCopy(side, workspace, new HashMap<>());
                var quoted = segments.isEmpty() ? null : copyQuoted(parent, side, copy);
                var loaded = copyBeforeRunningTurn(parentId, parent, side, copy);
                var firstLoaded = loaded.first();
                var lastLoaded = loaded.last();
                var last = lastLoaded != null ? lastLoaded : quoted;
                side.sideInheritedThrough = last != null ? last.id : null;
                var exchangeAt = continued == null ? null : appendExchange(side, continued, last);
                // A floor, as the parent has one: a history that opens past it on a tool call then leads with the note a
                // provider needs before an assistant row (JF-236), and the quote reads the rows behind it.
                if (parent.compactionSince != null) {
                    side.compactionSince = firstLoaded != null ? firstLoaded.createdAt
                            : Objects.requireNonNullElseGet(exchangeAt, AppClock::now);
                }
                side.save();
                return new Started(side.id, side.preview, false);
            });
        } catch (RuntimeException e) {
            if (made[0] != null) discardFiles(agent.name, workspace, made[0]);
            throw e;
        }
    }

    /**
     * Copies the rows of the user's summarized words that the parent's next turn quotes beside the summary (JF-418), so
     * they sit behind the side's floor as they do there; returns the last copy, or null when it copied none.
     */
    private static @Nullable Message copyQuoted(Conversation parent, Conversation side, RowCopy copy) {
        Message last = null;
        var quote = AgentPromptPreparer.userQuote(parent);
        for (var row : SessionCompactor.quotedUserMessages(parent, quote).reversed()) {
            last = copy.of(row);
            side.messageCount++;
        }
        return last;
    }

    /** The first and the last row a side copied from before its parent's running turn; null where it copied none. */
    private record Loaded(@Nullable Message first, @Nullable Message last) {}

    /**
     * Copies the parent's rows from before its running turn, whose request and what it has saved so far are its, not
     * yet the conversation's. Read again after the rows: a turn that took the parent meanwhile may have put its request
     * among them.
     */
    private static Loaded copyBeforeRunningTurn(long parentId, Conversation parent, Conversation side, RowCopy copy) {
        var rows = ConversationService.loadRecentMessagesBefore(parent, ConversationQueue.runningSince(parentId));
        var forkAt = ConversationQueue.runningSince(parentId);
        Message first = null;
        Message last = null;
        for (var row : rows) {
            if (forkAt != null && !row.createdAt.isBefore(forkAt)) break;
            last = copy.of(row);
            if (first == null) first = last;
            side.messageCount++;
        }
        return new Loaded(first, last);
    }

    private static void discardFiles(String agentName, Path workspace, long sideId) {
        AttachmentService.deleteConversationAttachments(agentName, sideId);
        try {
            ToolImages.deleteTaken(workspace, ToolImages.TakenIn.CONVERSATION, Set.of(sideId));
        } catch (IOException e) {
            EventLogger.warn("tool", agentName, ChannelType.WEB.value,
                    "The image copies of side conversation %d, which did not start, were not deleted: %s"
                            .formatted(sideId, e.getMessage()));
        }
    }

    /**
     * Appends {@code exchange}'s question and answer to {@code side}, and returns the time both are dated at: the
     * question's own, or just after {@code last}, the newest row the side inherits, when a parent row saved after the
     * question would otherwise sort behind it. Strictly after: a floor loads createdAt >= it and the quote reads
     * createdAt < it, so a floor on the exchange that tied an inherited row would load that row past the floor and drop
     * it from the quote.
     */
    private static Instant appendExchange(Conversation side, SideThreads.Exchange exchange, @Nullable Message last) {
        var at = last == null || exchange.askedAt().isAfter(last.createdAt) ? exchange.askedAt()
                : last.createdAt.plusMillis(1);
        datedAt(ConversationService.appendUserMessage(side, exchange.question()), at);
        datedAt(ConversationService.appendAssistantMessage(side, exchange.answer(), null), at);
        return at;
    }

    private static void datedAt(Message row, Instant at) {
        // The column is not updatable, and a new row's @PrePersist dates it now.
        JPA.em().createQuery("UPDATE Message m SET m.createdAt = :at WHERE m.id = :id")
                .setParameter("at", at)
                .setParameter("id", row.id)
                .executeUpdate();
        row.createdAt = at;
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

    /**
     * Copies the parent's rows into {@code into}, each dated as its row is and with copies of its uploads and of the
     * tool images it names, which deleting the parent would otherwise take from the side ({@code images} maps each
     * image's name to its copy's).
     */
    private record RowCopy(Conversation into, Path workspace, Map<String, String> images) {

        Message of(Message from) {
            var row = new Message();
            row.conversation = into;
            row.subagentRunId = from.subagentRunId;
            row.role = from.role;
            row.toolCalls = from.toolCalls;
            row.reasoning = from.reasoning;
            row.messageKind = from.messageKind;
            row.metadata = from.metadata;
            // The parent's replies were paid for there: a copy of their usage would count each twice in the costs.
            row.usageJson = null;
            row.truncated = from.truncated;
            row.receivedAt = from.receivedAt;
            try {
                row.content = imagesCopied(from.content);
                row.toolResults = imagesCopied(from.toolResults);
                row.toolResultStructured = imagesCopied(from.toolResultStructured);
                row.roundText = imagesCopied(from.roundText);
                row.save();
                if (from.attachments != null) {
                    for (var attachment : from.attachments) AttachmentService.copyInto(attachment, row).save();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            datedAt(row, from.createdAt);
            return row;
        }

        private @Nullable String imagesCopied(@Nullable String text) throws IOException {
            return ToolImages.copyConversationImages(text, workspace, into.id, images);
        }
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
