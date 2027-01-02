package tools;

import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.DangerousActionGate;
import agents.ToolContext;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.Tx;
import tools.SubagentSpawnTool.SyncRunOutcome;
import utils.GsonHolder;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * JCLAW-677: response shaping into the parent transcript: inline start/end
 * boundary markers, terminal lifecycle events, the async announce card, and the
 * parent's wake.
 */
final class SubagentResponses {

    /** What a chat receives when a background run fails or times out, unless the owner reads it alone. */
    static final String FAILURE_NOTICE = "A background task did not finish. Ask me if you want the details.";

    /** What {@link #wakeParent} throws first while bound: {@link SubagentSpawnTool#callWithFailingWakeForTest}. */
    static final ScopedValue<RuntimeException> WAKE_FAILURE_FOR_TEST = ScopedValue.newInstance();

    private SubagentResponses() {}

    /**
     * JCLAW-267: inline-mode boundary-start marker. Written into the parent
     * Conversation BEFORE the child reasons so the chat UI's collapsible
     * block can fold from this marker forward. The marker is an
     * assistant-role row carrying the task instruction and stamped with the
     * SubagentRun id so it groups with the child's own messages. The start
     * marker's content becomes the header label on the collapsed block.
     */
    static boolean writeInlineStartMarker(Long parentConvId, Long runId,
                                          @Nullable String label, @Nullable String task) {
        return ConversationQueue.commitUnlessCancelled(parentConvId, ToolContext.turnCancel(), () -> Tx.run(() -> {
            var conv = Conversation.<Conversation>findById(parentConvId);
            ConversationService.withSubagentRunIdMarker(runId, () -> {
                var startContent = "Spawning subagent: "
                        + (label != null && !label.isBlank() ? label + " — " : "")
                        + task;
                ConversationService.appendAssistantMessage(conv, startContent, null);
                return null;
            });
        }));
    }

    /**
     * JCLAW-267: inline-mode boundary-end marker. Written into the parent
     * Conversation AFTER the child run terminates so the chat UI's
     * collapsible block has a clear end. The marker carries the terminal
     * status in its content so the collapsed header can render
     * "Completed / Failed / Timed out" without a separate join to
     * SubagentRun.
     *
     * <p>JCLAW-291: when killed by operator, the kill confirmation in the
     * operator's slash-command response is the user-facing signal; the
     * caller skips this writer so a kill doesn't double-render as both
     * "Killed by operator" and a synthesized "Subagent killed" line.
     */
    static void writeInlineEndMarker(Long parentConvId, Long runId,
                                     SubagentRun.Status status, String reply,
                                     boolean replyTruncated) {
        Tx.run(() -> {
            var conv = Conversation.<Conversation>findById(parentConvId);
            ConversationService.withSubagentRunIdMarker(runId, () -> {
                var endContent = "Subagent " + status.name().toLowerCase()
                        + (reply != null && !reply.isBlank() ? ": " + reply : "");
                // JCLAW-291: stamp truncated on the inline run's terminal
                // marker so the chat UI surfaces the marker on the inline
                // subagent block's last assistant row.
                ConversationService.appendAssistantMessage(conv, endContent, null, null, null,
                        replyTruncated);
                return null;
            });
        });
    }

    static void emitTerminalEvent(String parentAgentName, @Nullable String childName,
                                  String runIdStr, @Nullable String mode, @Nullable String context,
                                  SubagentRun.Status status, @Nullable String errorReason) {
        switch (status) {
            case COMPLETED -> EventLogger.recordSubagentComplete(
                    parentAgentName, childName, runIdStr, mode, context, "ok");
            case TIMEOUT -> EventLogger.recordSubagentTimeout(parentAgentName, runIdStr);
            case RUNNING, FAILED, KILLED -> EventLogger.recordSubagentError(
                    parentAgentName, childName, runIdStr,
                    mode, context, errorReason);
        }
    }

    /**
     * JCLAW-273: read the yield flag inside the same Tx that persists the
     * announce so the role-decision and the message insert see a consistent
     * snapshot of {@link SubagentRun#yielded}. A parent that called
     * subagent_yield, or any parent while {@link BackgroundCompletion#WAKE_KEY}
     * is on (JF-206), is woken to read the announce as its next user message;
     * any other async caller gets a SYSTEM-role card (JCLAW-270), which the
     * model reads as its own earlier reply (JCLAW-1602). So does a parent whose
     * subagent_yield has already read the run's result ({@code readInline}):
     * waking it would have it answer the same result twice.
     *
     * <p>NB: the local {@code displayTruncatedBody} is the 4000-char display
     * cap on the announce body, NOT the JCLAW-291 model-output truncation
     * flag: {@link AnnounceBody} carries them as {@code cut} and {@code modelTruncated}.
     *
     * <p>An announce that nothing would wake the parent for is also sent, after the commit, as plain text to
     * the parent conversation's channel: nothing else carries it to Telegram, Slack or WhatsApp. Web chat
     * has no peer and stays card-only. One that wakes the parent sends it only if no turn reads it
     * ({@link BackgroundCompletion#whenUnread}); otherwise the woken turn's reply is the message, as the
     * yielding turn's is for a result its yield read.
     *
     * <p>A failure's text is an exception message, so it is sent only when the owner started the
     * run in a chat that is not a group; any other chat gets {@link #FAILURE_NOTICE} (JCLAW-1603).
     * The saved row keeps the text, and the model reads it there. The async thread inherits the
     * spawning turn's owner flag.
     *
     * <p>A kill posts only to a parent yielded on the run, which waits for it (JF-220): to anyone else the
     * kill's own reply is the confirmation (JCLAW-291).
     *
     * @return the notice that wakes the parent to read the announce, or null when nothing wakes it
     */
    @SuppressWarnings("java:S1181")
    static @Nullable Long postAnnounce(Long runId, @Nullable Long childConvId, Long parentConvId,
                                       @Nullable String label, SyncRunOutcome outcome, BooleanSupplier readInline) {
        var status = outcome.terminalStatus();
        var failureBody = Objects.requireNonNullElse(outcome.failure(), "");
        // JCLAW-424 (AC5): on a timeout, append the child's partial output (carried
        // on outcome.reply()) to the timeout reason so the async parent salvages it
        // too — the reason itself is preserved for the announce's terminal semantics.
        var failureOrPartialBody = status == SubagentRun.Status.TIMEOUT && SubagentSpawnTool.notBlank(outcome.reply())
                ? failureBody + "\n\nPartial output before timeout:\n" + outcome.reply()
                : failureBody;
        var announceBody = status == SubagentRun.Status.COMPLETED
                ? outcome.reply()
                : failureOrPartialBody;
        var displayTruncatedBody = truncateForAnnounce(announceBody);
        boolean displayCut = announceBody != null
                && announceBody.length() > SubagentSpawnTool.ANNOUNCE_REPLY_MAX_CHARS;
        final var modelOutputTruncated = outcome.replyTruncated();
        var delivery = new AtomicReference<@Nullable PostedAnnounce>();
        try {
            Tx.run(() -> {
                var run = (SubagentRun) SubagentRun.findById(runId);
                boolean isYielded = run != null && run.yielded;
                if (outcome.killedByOperator() && !isYielded) return;
                boolean answered = isYielded || BackgroundCompletion.wakesOnEveryCompletion();
                AnnounceRoute route;
                if (!answered) route = AnnounceRoute.SEND_TEXT;
                else route = readInline.getAsBoolean() ? AnnounceRoute.CARD : AnnounceRoute.WAKE;
                delivery.set(postAnnounceMessage(parentConvId, runId, label,
                        new AnnounceBody(status, displayTruncatedBody, displayCut, modelOutputTruncated),
                        childConvId, isYielded, route));
            });
            var posted = delivery.get();
            if (posted == null) return null;
            var text = status == SubagentRun.Status.COMPLETED
                    || DangerousActionGate.ownerReadsAlone(posted.chat())
                    ? posted.text()
                    : FAILURE_NOTICE;
            var chat = posted.chat();
            Runnable send = () -> AgentRunner.dispatchToChannel(chat.agent, chat.channelType, chat.peerId, text);
            var notice = posted.notice();
            if (notice != null) {
                BackgroundCompletion.whenUnread(notice, send);
            } else if (posted.route() == AnnounceRoute.SEND_TEXT) {
                send.run();
            }
            return notice;
        } catch (Throwable t) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL,
                    "Failed to post announce Message for run " + runId
                            + ": " + t.getMessage());
            var posted = delivery.get();
            var notice = posted != null ? posted.notice() : null;
            if (notice != null) BackgroundCompletion.release(parentConvId, notice);
            return null;
        }
    }

    /** How a finished run's announce reaches its parent. */
    private enum AnnounceRoute {
        /** A notice the parent is woken to read. */
        WAKE,
        /** A card alone: the parent has read the result inline. */
        CARD,
        /** A card, and its text sent to the chat at once: nobody wakes the parent. */
        SEND_TEXT
    }

    /** The run's end as the announce shows it, its text {@code cut} for display here or {@code modelTruncated} by its model. */
    private record AnnounceBody(SubagentRun.Status status, String shown, boolean cut, boolean modelTruncated) {}

    /** Where a saved announce row can be sent, read inside the transaction that saved it; {@code notice} on a wake alone. */
    private record PostedAnnounce(Conversation chat, String text, AnnounceRoute route, @Nullable Long notice) {}

    /**
     * JCLAW-273: wake the parent to read {@code notice}, the announce {@link #postAnnounce} saved for it, through
     * {@link BackgroundCompletion#wake}, as the woken turn of any other background completion is.
     *
     * <p>Runs in the announce VT (so the call is naturally outside any
     * other turn's queue acquisition). Failures are caught + logged at the
     * caller — losing the wake must not lose the audit row or the
     * announce. The VT inherits the spawning turn's owner flag, which the woken turn runs as.
     */
    static void wakeParent(Long parentConvId, Long runId, Long notice) {
        if (WAKE_FAILURE_FOR_TEST.isBound()) throw WAKE_FAILURE_FOR_TEST.get();
        var conv = Tx.run(() -> (Conversation) Conversation.findById(parentConvId));
        var parentAgent = conv == null ? null : agentOf(parentConvId);
        if (conv == null || parentAgent == null) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL, "Wake skipped: "
                    + (conv == null ? "parent conversation " + parentConvId + " not found"
                            : "no agent on parent conversation " + parentConvId)
                    + " for run " + runId);
            BackgroundCompletion.release(parentConvId, notice);
            return;
        }
        SubagentSpawnTool.runParentWakeHookIfBoundForTest();
        BackgroundCompletion.wake(parentAgent, conv, notice, DangerousActionGate.ownerInitiatedIn(conv));
    }

    private static @Nullable Agent agentOf(Long conversationId) {
        return Tx.run(() -> {
            var c = (Conversation) Conversation.findById(conversationId);
            return c != null ? c.agent : null;
        });
    }

    /**
     * Withdraw {@code notice}, the announce that would wake the parent to read a result its subagent_yield has read
     * inline: the row stays where it was saved, as the SYSTEM-role card the parent reads as its own earlier reply.
     */
    static void withdrawAnnounce(Long parentConvId, Long notice) {
        if (!BackgroundCompletion.withdraw(parentConvId, notice)) return;
        Tx.run(() -> {
            Message row = Message.findById(notice);
            if (row == null) return;
            row.role = MessageRole.SYSTEM.value;
            row.save();
        });
    }

    /**
     * Hard-truncate to {@link SubagentSpawnTool#ANNOUNCE_REPLY_MAX_CHARS} with an
     * ellipsis marker so the reader can tell the preview is bounded. The full reply
     * stays accessible via the announce card's "View full" link to the
     * child Conversation.
     */
    private static String truncateForAnnounce(String s) {
        if (s == null) return "";
        if (s.length() <= SubagentSpawnTool.ANNOUNCE_REPLY_MAX_CHARS) return s;
        // Reserve 3 chars for the ellipsis so the visible char count
        // including the marker matches ANNOUNCE_REPLY_MAX_CHARS exactly.
        return s.substring(0, SubagentSpawnTool.ANNOUNCE_REPLY_MAX_CHARS - 3) + "...";
    }

    /**
     * Persist the announce Message into the parent Conversation. The role
     * depends on whether it wakes the parent (JCLAW-273, JF-206): a parent
     * nobody wakes gets a {@link MessageRole#SYSTEM}-role row, which the LLM
     * reads as its own earlier reply, while a woken one gets the
     * {@link MessageRole#USER}-role notice {@link BackgroundCompletion#post}
     * saves, its woken turn's input. Either way the row is
     * stamped with {@link SubagentSpawnTool#MESSAGE_KIND_ANNOUNCE} so the chat UI
     * renders the same structured card (run id, label, status, truncated reply,
     * "View full" link to the child Conversation).
     *
     * <p>{@code content} carries a plain-text fallback for transports that
     * don't understand the card. The plain text is what the LLM sees in
     * the rebuilt context — keep it the rich-prose form (status + reply)
     * so a model that doesn't understand the metadata still gets a
     * coherent turn. When the reply was cut for display it says so and
     * names the run, since a bare ellipsis reads as the whole reply.
     *
     * @return the parent's channel and the plain text, or null when the parent conversation is gone
     */
    private static @Nullable PostedAnnounce postAnnounceMessage(Long parentConvId, Long runId, @Nullable String label,
                                                                AnnounceBody body, @Nullable Long childConvId,
                                                                boolean yielded, AnnounceRoute route) {
        var parentConv = (Conversation) Conversation.findById(parentConvId);
        if (parentConv == null) return null;

        var payload = new LinkedHashMap<String, Object>();
        payload.put(SubagentSpawnTool.BUS_RUN_ID, runId);
        payload.put(SubagentSpawnTool.FIELD_LABEL, label != null ? label : "");
        payload.put(SubagentSpawnTool.FIELD_STATUS, body.status().name());
        payload.put(SubagentSpawnTool.FIELD_REPLY, body.shown());
        payload.put("childConversationId", childConvId);
        payload.put("yielded", yielded);
        // JCLAW-291: separate from {@code body.shown()} (which is the
        // 4000-char display cap on the announce body) — this flag means the
        // CHILD'S underlying reply was cut off by max_tokens. The chat-page
        // announce card reads this and renders a "Reply was truncated by
        // the model" marker.
        if (body.modelTruncated()) payload.put(SubagentSpawnTool.FIELD_TRUNCATED, Boolean.TRUE);

        var fallbackLabel = label != null && !label.isBlank() ? label : "subagent run";
        var fallback = "Subagent " + body.status().name().toLowerCase() + " (" + fallbackLabel + ")"
                + (body.shown().isBlank() ? "" : ": " + body.shown())
                + (body.cut()
                        ? " [cut at " + SubagentSpawnTool.ANNOUNCE_REPLY_MAX_CHARS + " characters; subagent run "
                                + runId + "'s conversation has the full text]"
                        : "");

        var metadata = GsonHolder.GSON.toJson(payload, Map.class);
        // The child's reply can carry whatever it read, so the chat it lands in is marked however the run started.
        ConversationService.markReadOutsideContent(parentConv.id);
        if (route == AnnounceRoute.WAKE) {
            var notice = BackgroundCompletion.post(parentConv, fallback, SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE,
                    metadata);
            if (body.modelTruncated()) {
                notice.truncated = true;
                notice.save();
            }
            return new PostedAnnounce(parentConv, fallback, route, notice.id);
        }
        var msg = new Message();
        msg.conversation = parentConv;
        msg.role = MessageRole.SYSTEM.value;
        msg.content = fallback;
        msg.messageKind = SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE;
        msg.metadata = metadata;
        // JCLAW-291: also stamp the column on the announce row itself so
        // queries that count truncated messages see it without parsing JSON.
        msg.truncated = body.modelTruncated();

        // First: it finds a conversation deleted meanwhile gone, before the row is saved.
        ConversationService.countRows(parentConv, 1);
        msg.save();
        ConversationService.touch(parentConv);
        // No wake follows, so no turn's frames tell an open chat of this row.
        ConversationTurnStream.rowsSaved(parentConv.id);
        return new PostedAnnounce(parentConv, fallback, route, null);
    }
}
