package channels;

import agents.AgentRunner;
import agents.DangerousActionGate;
import com.google.gson.JsonObject;
import models.DeliveredMessage;
import models.SlackBinding;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.EventLogger;
import services.Tx;
import slash.Commands;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Shared Slack inbound dispatch (JCLAW-351), independent of how the event arrived.
 * Both transports feed it the same Slack JSON:
 *
 * <ul>
 *   <li>The Events API webhook ({@link controllers.WebhookSlackController}) verifies
 *       the HMAC signature, then hands off here.</li>
 *   <li>Socket Mode ({@link SlackSocketModeRunner}) receives the same envelopes over a
 *       WebSocket (authenticated by the app token) and hands off here.</li>
 * </ul>
 *
 * <p>This keeps parse + access gate + agent dispatch (events) and approval resolution
 * (interactive) in one place, so the two transports can never drift.
 */
public final class SlackInbound {

    private SlackInbound() {}

    static final String CHANNEL_SLACK = "slack";
    static final String CATEGORY_CHANNEL = "channel";
    private static final String KEY_EVENT = "event";
    private static final String KEY_ACTIONS = "actions";
    /** JCLAW-344: cap inbound files per message (matches OpenClaw's MAX_SLACK_MEDIA_FILES). */
    private static final int MAX_INBOUND_FILES = 8;

    /**
     * Handle one Events API {@code event_callback} payload: parse it, apply the
     * JCLAW-354 access gate, and dispatch the bound agent off-thread. Bot/own/subtype
     * messages and gate-rejected messages are silently dropped. {@code binding}'s simple
     * columns are read directly (works on a detached entity from the socket thread); the
     * main-agent flag is resolved in its own tx to avoid touching the lazy association.
     */
    public static void dispatchEvent(SlackBinding binding, JsonObject eventCallbackPayload) {
        // Parsed ahead of the dedup: an app_mention copy carries its message's channel and ts, so claiming the key for an
        // event JClaw ignores would drop the message that follows it (JF-1812).
        var message = SlackChannel.parseEvent(eventCallbackPayload, binding.botUserId);
        if (message == null) {
            return; // non-message event, subtype, or the bot's own message
        }
        // JCLAW-357: drop redelivered events (Slack retries when it doesn't get a fast
        // ack) so the agent processes each message exactly once — across either transport.
        var dedupKey = dedupKey(binding.id, eventCallbackPayload);
        if (!InboundEventDedup.firstSeen(dedupKey)) {
            EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_SLACK,
                    "Duplicate Slack event %s dropped".formatted(dedupKey));
            return;
        }
        var bindingId = binding.id;
        var agentIsMain = Boolean.TRUE.equals(Tx.run(() -> {
            SlackBinding b = SlackBinding.findById(bindingId);
            return b != null && b.agent != null && b.agent.isMain();
        }));
        var parent = deliveredParent(bindingId, message);
        if (!admitted(binding.ownerUserId, message, parent, agentIsMain)) {
            EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_SLACK,
                    "Message from %s in %s (%s) dropped by access policy (main=%s)".formatted(
                            message.userId(), message.channelId(), message.channelType(), agentIsMain));
            return;
        }
        EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_SLACK,
                "Message received from %s in %s".formatted(message.userId(), message.channelId()));

        // Process async. The bot token (immutable) crosses the thread boundary; the
        // lazy agent association is re-resolved inside a fresh tx on that thread.
        var botToken = binding.botToken;
        var teamId = binding.teamId;
        var senderName = message.userName() != null ? message.userName()
                : SlackMemberNames.nameOrFill(bindingId, teamId, botToken, message.userId());
        // JCLAW-1061: the access policy above already established whether this is the owner —
        // with an owner configured it serves nobody else. Carry that answer to the dangerous-
        // action gate instead of letting it re-ask the operator to confirm their own identity.
        // Bound around the whole virtual thread, which is where the turn actually runs.
        final boolean ownerInitiated = binding.ownerUserId != null
                && binding.ownerUserId.equals(message.userId());
        InboundOrder.shared().submit(CHANNEL_SLACK, chatKey(bindingId, message), "slack-inbound",
                () -> DangerousActionGate.withOwnerInitiated(ownerInitiated, CHANNEL_SLACK, message.channelId(),
                        () -> DangerousActionGate.withSender(message.userId(), senderName, thread(message),
                                () -> processMessage(bindingId, botToken, teamId, message, parent))));
    }

    /**
     * The thread {@code message} was written in, which a new message must share to interrupt a reply (JF-1403): one
     * conversation holds every thread of its channel. A message outside any thread is in the channel's own flow, where
     * its reply goes too.
     */
    public static String thread(SlackChannel.InboundMessage message) {
        var threadTs = message.threadTs();
        return threadTs == null || threadTs.isBlank() ? "" : threadTs;
    }

    /**
     * Handle one {@code block_actions} interactivity payload: resolve every exec-approval
     * button tap (JCLAW-350) against the pending-approval registry. The resolution is
     * keyed by the action's approval id and gated on the issuing user, so no binding
     * context is needed here.
     */
    public static void dispatchInteractive(JsonObject blockActionsPayload) {
        if (!blockActionsPayload.has("type")
                || !"block_actions".equals(blockActionsPayload.get("type").getAsString())) {
            return; // only block_actions carries button taps
        }
        var fromUserId = blockActionsPayload.has("user")
                && blockActionsPayload.getAsJsonObject("user").has("id")
                ? blockActionsPayload.getAsJsonObject("user").get("id").getAsString() : null;
        if (!blockActionsPayload.has(KEY_ACTIONS) || !blockActionsPayload.get(KEY_ACTIONS).isJsonArray()) {
            return;
        }
        for (var el : blockActionsPayload.getAsJsonArray(KEY_ACTIONS)) {
            if (!el.isJsonObject()) continue;
            JsonObject action = el.getAsJsonObject();
            if (!action.has("action_id")) continue;
            var actionId = action.get("action_id").getAsString();
            SlackApprovalCallback.parse(actionId).ifPresent(p ->
                    Thread.ofVirtual().name("slack-approval").start(() ->
                            SlackApprovalService.resolve(p.approvalId(), p.decision(), fromUserId)));
        }
    }

    /**
     * Dedup key for an {@code event_callback}, scoped to {@code bindingId}: every bot in a channel is sent
     * its own copy of a message, under the same channel and ts. Null when {@link #eventIdentity} is —
     * {@link InboundEventDedup#firstSeen} then processes.
     */
    private static @Nullable String dedupKey(Long bindingId, JsonObject eventCallbackPayload) {
        var identity = eventIdentity(eventCallbackPayload);
        return identity == null ? null : CHANNEL_SLACK + ":" + bindingId + ":" + identity;
    }

    /**
     * The message's identity {@code channel:ts} (its own ts, stable across redeliveries), falling back to
     * the envelope's {@code event_id} (carried verbatim on Events API retries) when the inner event has no
     * channel/ts. Null when neither is present.
     */
    private static @Nullable String eventIdentity(JsonObject eventCallbackPayload) {
        if (eventCallbackPayload.has(KEY_EVENT) && eventCallbackPayload.get(KEY_EVENT).isJsonObject()) {
            var event = eventCallbackPayload.getAsJsonObject(KEY_EVENT);
            if (event.has(CATEGORY_CHANNEL) && event.has("ts")) {
                return event.get(CATEGORY_CHANNEL).getAsString() + ":" + event.get("ts").getAsString();
            }
        }
        return eventCallbackPayload.has("event_id") ? eventCallbackPayload.get("event_id").getAsString() : null;
    }

    /**
     * Whether the access policy serves {@code message}. A reply in the thread under a post JClaw
     * delivered answers the bot, as a Telegram reply to the bot does, so it needs no @mention (JCLAW-1298).
     */
    public static boolean admitted(@Nullable String ownerUserId, SlackChannel.InboundMessage message,
                                   @Nullable DeliveredMessage parent, boolean agentIsMain) {
        return SlackAccessPolicy.isAllowed(ownerUserId, message.userId(), message.channelType(),
                message.botMentioned(), parent != null, agentIsMain);
    }

    /**
     * The post {@code bindingId}'s bot delivered that a thread reply sits under (JCLAW-1298), or null for any other
     * message, a reply under another bot's post included.
     */
    public static @Nullable DeliveredMessage deliveredParent(long bindingId, SlackChannel.InboundMessage message) {
        var parentTs = message.threadTs();
        return parentTs == null ? null
                : Tx.run(() -> DeliveredMessage.findDelivered(CHANNEL_SLACK, bindingId, message.channelId(), parentTs));
    }

    /**
     * {@code text} with the delivered parent quoted ahead of it on the thread's first reply only:
     * every later reply sits under the same parent and finds it in the conversation already.
     */
    public static QuotedReply.Turn turnText(String text, @Nullable DeliveredMessage parent) {
        if (parent == null || QuotedReply.isCommand(text)
                || !Boolean.TRUE.equals(Tx.run(() -> DeliveredMessage.markFirstQuote(parent.id)))) {
            return new QuotedReply.Turn(text, false);
        }
        return QuotedReply.fold(text, QuotedReply.block(parent.source, parent.text, false), true);
    }

    /** Whether a conversation's peer (the Slack channel id) names a group: only a DM's id starts with {@code D}. */
    public static boolean isGroupPeer(String peerId) {
        return !peerId.startsWith("D");
    }

    private static CompletionStage<?> processMessage(Long bindingId, String botToken, @Nullable String teamId,
                                                     SlackChannel.InboundMessage message,
                                                     @Nullable DeliveredMessage parent) {
        try {
            // JCLAW-83: capture the inbound thread_ts so the reply lands in-thread
            // (null for a non-threaded message → posts at channel level).
            var threadTs = message.threadTs();
            // Binding-first dispatch: the bound agent handles the message. Re-resolve
            // it (and re-check enabled) inside a tx on this virtual thread.
            var agent = Tx.run(() -> {
                SlackBinding b = SlackBinding.findById(bindingId);
                return (b == null || !b.enabled) ? null : b.agent;
            });
            if (agent == null) {
                return CompletableFuture.completedFuture(null); // binding deleted/disabled between accept and dispatch
            }
            // JCLAW-344: download inbound files (files:read) into the agent's staging
            // dir so the runner gets a vision / transcription turn. Rejected files
            // (too large / unreadable) get a user-visible note; the rest proceed.
            var attachments = downloadFiles(botToken, message, agent.name);
            // JCLAW-349: Slack reserves / for native slash commands, which it refuses
            // to deliver inside a thread (the Assistant pane is a thread). So lifecycle
            // commands use a ! prefix in messages; rewrite !cmd → /cmd here so the
            // shared slash interception below handles it and the canned reply lands
            // in-thread via the sink.
            var turn = turnText(Commands.rewriteBangCommand(message.text()), parent);
            // JCLAW-442: route through the shared higher-level entry (as Telegram does)
            // so slash commands + the conversation lifecycle are handled centrally. The
            // factory owns the per-binding bot token + channel/thread;
            // processInboundForAgentStreaming invokes startTypingHeartbeat before the
            // LLM. The sink streams natively in assistant threads, else posts a reply.
            return AgentRunner.processInboundForAgentStreaming(
                    agent, CHANNEL_SLACK, message.channelId(), turn.text(),
                    _ -> new SlackStreamingSink(message.channelId(), threadTs, message.userId(), botToken, teamId,
                            agent.name),
                    attachments, null, turn.carriesOutsideText());
        } catch (Exception e) {
            EventLogger.error(CATEGORY_CHANNEL, null, CHANNEL_SLACK,
                    "Error processing message: %s".formatted(e.getMessage()));
            return CompletableFuture.completedFuture(null);
        }
    }

    /** The chat {@code message} came from, as {@link InboundOrder} keeps it: its channel, one conversation. */
    public static String chatKey(Long bindingId, SlackChannel.InboundMessage message) {
        return bindingId + ":" + message.channelId();
    }

    /**
     * JCLAW-344: download up to {@link #MAX_INBOUND_FILES} inbound Slack files into the
     * agent's staging dir, returning the staged {@link services.AttachmentService.Input}s
     * the runner finalizes. Each failure (too large / unreadable / non-file host) is
     * logged and counted; a single note is sent to the channel if any were rejected, so
     * the user isn't left wondering why an attachment was ignored.
     */
    private static List<AttachmentService.Input> downloadFiles(
            String botToken, SlackChannel.InboundMessage message, String agentName) {
        var files = message.files();
        if (files == null || files.isEmpty()) {
            return List.of();
        }
        var inputs = new ArrayList<AttachmentService.Input>();
        int rejected = 0;
        for (int i = 0; i < files.size() && i < MAX_INBOUND_FILES; i++) {
            var file = files.get(i);
            var result = SlackFileDownloader.download(botToken, file, agentName);
            if (result instanceof SlackFileDownloader.Ok(var input)) {
                inputs.add(input);
            } else {
                rejected++;
                String reason = result instanceof SlackFileDownloader.SizeExceeded
                        ? "exceeds the 20 MB limit"
                        : "could not be downloaded";
                EventLogger.warn(CATEGORY_CHANNEL, null, CHANNEL_SLACK,
                        "Slack inbound file '%s' %s".formatted(file.name(), reason));
            }
        }
        if (rejected > 0) {
            SlackChannel.sendMessage(message.channelId(),
                    "⚠️ %d attachment(s) couldn't be processed (too large or unreadable).".formatted(rejected),
                    message.threadTs(), botToken);
        }
        return inputs;
    }
}
