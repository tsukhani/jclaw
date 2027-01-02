package services;

import agents.TelegramMessageAddressing;
import channels.Channel;
import channels.SlackChannel;
import channels.TelegramChannel;
import channels.WhatsAppChannelFactory;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.DeliveredMessage;
import models.Message;
import models.SlackBinding;
import models.Task;
import models.TelegramBinding;
import models.WhatsAppBinding;
import org.jspecify.annotations.Nullable;
import utils.GsonHolder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * JCLAW-327 / JCLAW-295: dispatch a text message to an external chat channel.
 *
 * <p>Single entry point for any code path that needs to deliver a string to a
 * Telegram chat, Slack channel, or WhatsApp number. Used by:
 * <ul>
 *   <li>{@link tools.MessageTool} — the agent-facing {@code message} tool
 *       that lets a running agent push a message to its channel mid-turn
 *       (JCLAW-327, the Radarr-monitor use case).</li>
 *   <li>Task-completion delivery (JCLAW-295) in {@link TaskExecutor}, which reads
 *       {@link models.Task#delivery} and surfaces task output to the
 *       configured channel when a {@link models.TaskRun} terminates.</li>
 * </ul>
 *
 * <p>Telegram, Slack, and WhatsApp all route via the per-agent
 * {@link TelegramBinding} / {@link SlackBinding} / {@link WhatsAppBinding}
 * (each agent has at most one binding by privacy design — see the {@code agent_id}
 * unique constraint on the binding tables), parent-walked so a subagent reaches the
 * user via an ancestor's binding. WhatsApp resolves its outbound channel through
 * {@link WhatsAppChannelFactory} so the transport (Cloud API / WhatsApp-Web) is
 * picked in one place (JCLAW-447, replacing the pre-447 app-global config).
 *
 * <p>Retry + rate-limit backoff are inherited from {@link Channel#sendWithRetry}
 * — a single retry with the platform's {@code Retry-After} hint, capped at
 * 60 seconds. Failures past that return a {@code FAILED} result so the caller
 * can surface a clear error envelope to the LLM (AC-6).
 */
public final class DeliveryDispatcher {

    private DeliveryDispatcher() {}

    private static final String TELEGRAM = ChannelType.TELEGRAM.value;
    private static final String SLACK = ChannelType.SLACK.value;
    private static final String WHATSAPP = ChannelType.WHATSAPP.value;

    /** Suffix for the per-channel "binding is disabled" no-config message. */
    private static final String BINDING_DISABLED_SUFFIX = "' is disabled.";

    /**
     * Outcome of a dispatch.
     *
     * @param ok     true on a successful push; false for any failure or
     *               unsupported channel
     * @param status fine-grained outcome — {@link Status#FAILED_NO_CONFIG}
     *               distinguishes "channel not set up yet" from generic
     *               delivery failure so the {@code message} tool can hint
     *               at setup steps
     * @param reason human-readable explanation
     * @param receipt where a delivered message landed, when the channel reports its id
     */
    public record DispatchResult(boolean ok, Status status, String reason, @Nullable Receipt receipt) {

        /** The platform's ids for a delivered message and the binding that sent it, for a reply that quotes it (JCLAW-1295). */
        public record Receipt(String channelType, long bindingId, String chatId, List<String> messageIds) {}

        public DispatchResult(boolean ok, Status status, String reason) {
            this(ok, status, reason, null);
        }

        public enum Status {
            /** Message accepted by the channel API. */
            DELIVERED,
            /** Channel type is unknown or unsupported. */
            CHANNEL_UNSUPPORTED,
            /** Channel binding/config row missing — operator hasn't connected this channel yet. */
            FAILED_NO_CONFIG,
            /** API call attempted but failed (network, auth, invalid target). */
            FAILED_DELIVERY
        }

        public static DispatchResult delivered() {
            return new DispatchResult(true, Status.DELIVERED, "Delivered");
        }
        public static DispatchResult delivered(String channelType, long bindingId, String chatId,
                                               List<String> messageIds) {
            return messageIds.isEmpty() ? delivered() : new DispatchResult(true, Status.DELIVERED, "Delivered",
                    new Receipt(channelType, bindingId, chatId, List.copyOf(messageIds)));
        }
        public static DispatchResult unsupported(String channelType) {
            return new DispatchResult(false, Status.CHANNEL_UNSUPPORTED,
                    "Channel '" + channelType + "' is not a deliverable channel "
                            + "(supported: " + String.join(", ", DeliverySpec.DISPATCH_CHANNELS) + ").");
        }
        public static DispatchResult noConfig(String channelType, String hint) {
            return new DispatchResult(false, Status.FAILED_NO_CONFIG,
                    "Channel '" + channelType + "' is not configured. " + hint);
        }
        public static DispatchResult failedDelivery(String reason) {
            return new DispatchResult(false, Status.FAILED_DELIVERY, reason);
        }
    }

    /**
     * Send {@code text} to {@code target} via {@code channelType}, on behalf
     * of {@code agent} (used to look up the per-agent Telegram bot token).
     *
     * <p>Wraps {@link Channel#sendWithRetry} so callers get one automatic
     * retry against the platform's rate-limit hint. Must run inside a JPA
     * transaction: every channel's binding or conversation lookup goes
     * through JPA.
     *
     * @param agent the agent owning the conversation that initiated the
     *              dispatch. Required for every channel (per-agent binding
     *              or conversation lookup).
     * @param channelType one of {@code telegram}, {@code slack}, {@code whatsapp}, {@code web}.
     *              Case-insensitive. Other values return {@code CHANNEL_UNSUPPORTED}.
     * @param target  channel-specific peer id. Telegram: numeric chat id.
     *              Slack: channel id ({@code Cxxxx}). WhatsApp: e.164 phone.
     * @param text    UTF-8 message body. Channel-specific formatting limits apply.
     */
    public static DispatchResult dispatch(Agent agent, String channelType, @Nullable String target, String text) {
        return dispatch(agent, channelType, target, text, false, true);
    }

    /**
     * @param operatorSetTarget whether this is a task's fire whose target the operator or {@code main} saved (JF-305)
     * @param outsideText whether {@code text} can carry what its sender read, which marks a web conversation it lands
     *                    in as having read outside content (JF-717)
     */
    private static DispatchResult dispatch(Agent agent, String channelType, @Nullable String target, String text,
                                           boolean operatorSetTarget, boolean outsideText) {
        if (channelType == null || channelType.isBlank()) {
            return DispatchResult.unsupported("(null)");
        }
        if (target == null || target.isBlank()) {
            return DispatchResult.failedDelivery("Target is required.");
        }
        return switch (ChannelType.fromValue(channelType.toLowerCase(Locale.ROOT))) {
            case TELEGRAM -> dispatchTelegram(agent, target, text);
            case SLACK -> dispatchSlack(agent, target, text);
            case WHATSAPP -> dispatchWhatsApp(agent, target, text);
            case WEB -> dispatchWeb(agent, target, text, operatorSetTarget, outsideText);
            case VOICE -> DispatchResult.unsupported(channelType);
            case null -> DispatchResult.unsupported(channelType);
        };
    }

    /** Whether {@link #dispatch} delivers to {@code type}; {@link DeliverySpec#DISPATCH_CHANNELS} lists those it does. */
    static boolean deliversTo(ChannelType type) {
        return switch (type) {
            case TELEGRAM, SLACK, WHATSAPP, WEB -> true;
            case VOICE -> false;
        };
    }

    /** Parse and dispatch a combined {@code channel:target} string — matches
     *  the format the {@link models.Task#delivery} column stores. Returns
     *  {@code FAILED_DELIVERY} when the spec doesn't contain a colon.
     *  Web specs may carry the target {@link Conversation} id (so a task
     *  fires-back to a specific chat, not just the agent's most-recent
     *  conversation); see {@link #dispatchWeb(Agent, String, String, boolean, boolean)}. */
    public static DispatchResult dispatchSpec(Agent agent, String deliverySpec, String text) {
        return dispatchSpec(agent, deliverySpec, text, false, true);
    }

    /**
     * The metadata {@code source} of a web row {@link #dispatchOwnText} writes, telling JClaw's own text apart in the
     * stored row from an agent's or a task's delivery ({@code message_tool}).
     */
    public static final String OWN_TEXT_SOURCE = "jclaw";

    /**
     * {@link #dispatchSpec(Agent, String, String)} for text JClaw wrote from its own state and the operator's settings
     * alone, with nothing an agent named in it, such as the unreadable-credentials alert: a web conversation it lands
     * in is not marked as having read outside content (JF-717).
     */
    public static DispatchResult dispatchOwnText(Agent agent, String deliverySpec, String text) {
        return dispatchSpec(agent, deliverySpec, text, false, false);
    }

    private static DispatchResult dispatchSpec(Agent agent, String deliverySpec, String text, boolean operatorSetTarget,
                                               boolean outsideText) {
        if (deliverySpec == null || deliverySpec.isBlank()) {
            return DispatchResult.unsupported("(null)");
        }
        // JCLAW-419: tool:<name> and 'none' are not dispatcher specs — tool
        // delivery is performed by the agent in-run, 'none' is no delivery.
        // Reject them here so a mis-routed spec never lands on the channel
        // switch (TaskExecutor already routes only CHANNEL kinds here).
        if (DeliverySpec.parse(deliverySpec).kind() != DeliverySpec.Kind.CHANNEL) {
            return DispatchResult.failedDelivery(
                    "Delivery '" + deliverySpec + "' is not a channel spec.");
        }
        var idx = deliverySpec.indexOf(':');
        if (idx <= 0 || idx == deliverySpec.length() - 1) {
            return DispatchResult.failedDelivery(
                    "Delivery spec must be 'channel:target' (got '" + deliverySpec + "').");
        }
        return dispatch(agent,
                deliverySpec.substring(0, idx),
                deliverySpec.substring(idx + 1),
                text, operatorSetTarget, outsideText);
    }

    /**
     * {@link #dispatchSpec(Agent, String, String)}, recording what was delivered so a reply quoting
     * it carries its text into the agent's turn (JCLAW-1295). Must run inside a JPA transaction.
     *
     * @param source completes "Replying to …" in the quoted block, e.g. "the result of task 'x'"
     */
    public static DispatchResult dispatchSpec(Agent agent, String deliverySpec, String text, String source) {
        return recorded(dispatchSpec(agent, deliverySpec, text), text, source);
    }

    /**
     * {@link #dispatchSpec(Agent, String, String, String)} for the output of a fire of {@code task}, sent to
     * its {@link Task#delivery} as its agent. JF-305: a {@code web:<id>} target the operator or {@code main}
     * saved ({@link Task#deliverySetByOperator}) is delivered to whatever that agent reaches, because their
     * save may name any conversation; one the agent saved is judged as every send of the agent's is.
     */
    public static DispatchResult dispatchTaskDelivery(Task task, String text, String source) {
        return recorded(dispatchSpec(task.agent, task.delivery, text, task.deliverySetByOperator, true), text, source);
    }

    /** {@link #dispatch(Agent, String, String, String)}, recorded as {@link #dispatchSpec(Agent, String, String, String)} is. */
    public static DispatchResult dispatch(Agent agent, String channelType, @Nullable String target, String text,
                                          String source) {
        return recorded(dispatch(agent, channelType, target, text), text, source);
    }

    /** {@code result}, its receipt's messages recorded as deliveries of {@code text} from {@code source}. */
    static DispatchResult recorded(DispatchResult result, String text, String source) {
        var receipt = result.receipt();
        if (receipt != null) {
            DeliveredMessage.record(receipt.channelType(), receipt.bindingId(), receipt.chatId(), receipt.messageIds(),
                    clippedSource(source), text);
        }
        return result;
    }

    /**
     * {@code source} cut to the column, ending in an ellipsis: it names a task, whose name alone may fill the column,
     * and a row that does not fit fails the caller's transaction after the message went out, so its run is never
     * stamped delivered.
     */
    private static String clippedSource(String source) {
        if (source.length() <= DeliveredMessage.SOURCE_LENGTH) return source;
        int end = DeliveredMessage.SOURCE_LENGTH - 1;
        if (Character.isHighSurrogate(source.charAt(end - 1))) end--;
        return source.substring(0, end) + "…";
    }

    private static DispatchResult dispatchTelegram(Agent agent, String chatId, String text) {
        if (agent == null) {
            return DispatchResult.failedDelivery(
                    "Telegram dispatch requires an agent context for per-binding bot-token lookup.");
        }
        // Walk the parentAgent chain: a sub-agent spawned by `main` (or any
        // ancestor with a Telegram binding) should reach the user via that
        // binding. Sub-agents don't have their own bot — only user-facing
        // root agents do — so a strict findByAgent on the sub-agent always
        // misses. Mirrors the workspace-path parent-walk pattern.
        var binding = TelegramBinding.findByAgentOrAncestor(agent);
        if (binding == null) {
            return DispatchResult.noConfig(TELEGRAM,
                    "Connect a Telegram bot for agent '" + agent.name
                            + "' (or any of its ancestors) in Channels → Telegram, "
                            + "or via POST /api/channels/telegram/bindings.");
        }
        if (!binding.enabled) {
            return DispatchResult.noConfig(TELEGRAM,
                    "Telegram binding for agent '" + binding.agent.name + BINDING_DISABLED_SUFFIX);
        }
        if (binding.botToken == null) {
            return DispatchResult.noConfig(TELEGRAM, TelegramBinding.unreadableBotToken(binding.agent.name));
        }
        return sendTelegram(binding, chatId, text, agent, "Telegram API rejected the message (see logs for details).");
    }

    /**
     * Send {@code text} to {@code target} through {@code binding}'s bot, whose token the caller has checked, with a
     * receipt naming every message it went out as: a reply quoting one is told apart from a reply to the bot's answer
     * by its id alone (JF-723).
     */
    static DispatchResult sendTelegram(TelegramBinding binding, String target, String text, Agent agent,
                                       String rejected) {
        // Use the agent-aware sendText path (not the raw trySend) so agent-emitted
        // markdown like **bold** and # heading is rendered through
        // TelegramMarkdownFormatter.toHtml before reaching the wire. The instance
        // trySend uses parseMode="HTML" and would otherwise leave literal asterisks
        // in the user's chat — Telegram's HTML parser finds no tags and renders the
        // markup as plain text. sendText also chunks safely at 4000 chars with
        // tag-aware splitting, matching the agent-reply flow's behavior.
        var sent = TelegramChannel.forToken(binding.botToken).sendText(target, text, agent);
        if (!sent.ok()) return DispatchResult.failedDelivery(rejected);
        // A reply in a forum topic names the chat alone, so a topic's address is recorded under its chat.
        return DispatchResult.delivered(TELEGRAM, binding.id, TelegramMessageAddressing.chatAddress(target).chatId(),
                sent.messageIds());
    }

    private static DispatchResult dispatchSlack(Agent agent, String channelId, String text) {
        if (agent == null) {
            return DispatchResult.failedDelivery(
                    "Slack dispatch requires an agent context for per-binding bot-token lookup.");
        }
        // Per-agent binding, parent-walked so a subagent reaches the user via an
        // ancestor's bot (JCLAW-441) — mirrors the Telegram path above.
        var binding = SlackBinding.findByAgentOrAncestor(agent);
        if (binding == null) {
            return DispatchResult.noConfig(SLACK,
                    "Connect a Slack bot for agent '" + agent.name
                            + "' (or any of its ancestors) in Channels → Slack.");
        }
        if (!binding.enabled) {
            return DispatchResult.noConfig(SLACK,
                    "Slack binding for agent '" + binding.agent.name + BINDING_DISABLED_SUFFIX);
        }
        // JCLAW-454: channelId may be a channel name (`daily-briefings` / `#daily-briefings`)
        // or a literal id — sendForDelivery resolves it and reports Slack's real error code
        // so a failure lands on the run's delivery_error, not just the log.
        var outcome = SlackChannel.sendForDelivery(binding.botToken, channelId, text);
        if (!outcome.ok()) return DispatchResult.failedDelivery(slackFailureReason(channelId, outcome.error()));
        var postedTo = outcome.channelId();
        var ts = outcome.ts();
        return postedTo != null && ts != null
                ? DispatchResult.delivered(SLACK, binding.id, postedTo, List.of(ts))
                : DispatchResult.delivered();
    }

    /** JCLAW-454: turn Slack's error code into an actionable {@code delivery_error}
     *  message that names the channel and the likeliest fix. */
    private static String slackFailureReason(String target, @Nullable String error) {
        if (error == null || error.isBlank()) {
            return "Slack rejected delivery to '" + target + "' (see logs for details).";
        }
        String remedy = switch (error) {
            case "channel_not_found", "not_in_channel" -> " The channel was not found or the bot is not a "
                    + "member — if it's private, invite the bot to it; if public, check the name or grant "
                    + "the bot the chat:write.public scope.";
            // JCLAW-458: missing_scope on resolution means the bot can't *list* channels to map the
            // name to an id — distinct from "not a member". Name the scope and the channel-id escape.
            case "missing_scope" -> " The bot token can't look up channels by name (missing the "
                    + "channels:read / groups:read scope). Add it under Bot Token Scopes and reinstall the "
                    + "app, or set the delivery to the channel id (slack:C…).";
            // JCLAW-1018: the target was a user id, so the fault is the DM, not channel membership.
            case "dm_missing_scope" -> " The bot token can't open a DM with that user (missing the "
                    + "im:write scope). Add it under Bot Token Scopes and reinstall the app.";
            case "dm_open_failed" -> " The bot couldn't open a DM with that user — check the owner user "
                    + "id on the agent's Slack binding (a bot or deactivated user can't be DM'd).";
            case "is_archived" -> " The channel is archived.";
            case "msg_too_long" -> " The message exceeds Slack's length limit.";
            case "not_authed", "invalid_auth", "token_revoked", "account_inactive" ->
                    " The bot token is no longer valid — reconnect the Slack bot.";
            default -> "";
        };
        return "Slack rejected delivery to '" + target + "': " + error + "." + remedy;
    }

    private static DispatchResult dispatchWhatsApp(Agent agent, String phoneNumber, String text) {
        if (agent == null) {
            return DispatchResult.failedDelivery(
                    "WhatsApp dispatch requires an agent context for per-binding lookup.");
        }
        // JCLAW-447: route via the per-agent binding (transport-aware through the
        // factory), parent-walked so a subagent reaches the user via an ancestor's
        // binding — mirrors the Telegram/Slack paths above.
        var binding = WhatsAppBinding.findByAgentOrAncestor(agent);
        if (binding == null) {
            return DispatchResult.noConfig(WHATSAPP,
                    "Connect a WhatsApp binding for agent '" + agent.name
                            + "' (or any of its ancestors) in Channels → WhatsApp.");
        }
        if (!binding.enabled) {
            return DispatchResult.noConfig(WHATSAPP,
                    "WhatsApp binding for agent '" + binding.agent.name + BINDING_DISABLED_SUFFIX);
        }
        var channel = WhatsAppChannelFactory.forBinding(binding);
        if (channel == null) {
            return DispatchResult.noConfig(WHATSAPP,
                    "WhatsApp transport '" + binding.transport
                            + "' for agent '" + binding.agent.name + "' has no outbound channel yet.");
        }
        var sent = channel.sendText(phoneNumber, text, agent);
        return sent.ok()
                ? DispatchResult.delivered(WHATSAPP, binding.id, phoneNumber, sent.messageIds())
                : DispatchResult.failedDelivery(
                        "WhatsApp API rejected the message (see logs for details).");
    }

    /**
     * Route a web-channel send to a specific {@link Conversation} (when
     * {@code target} parses as a numeric conversation id) or — for the
     * Radarr-monitor pattern where no explicit target was set — by walking
     * the calling agent's most-recent conversation up the
     * {@link Conversation#parentConversation} chain to the root (the
     * user-facing row the chat UI is polling). Either path appends a
     * USER-role message stamped with {@code messageKind="subagent_send"}.
     *
     * <p>Same shape JCLAW-326's {@link tools.ConversationSendTool} writes,
     * so the chat UI renders it through the existing "agent-initiated
     * message" path with no special-case in the frontend. Source is
     * distinguished from conversation_send via metadata
     * ({@code source="message_tool"}, or {@link #OWN_TEXT_SOURCE} for
     * {@link #dispatchOwnText}), but the UI treatment is the same.
     *
     * <p>Task auto-delivery (the
     * {@link services.TaskExecutor} → {@link #dispatchTaskDelivery} wire) stamps
     * the calling conversation id as the target so a fire that completes
     * on a virtual-thread carrier with no Conversation context still
     * lands in the right chat — the agent's "most-recent conversation"
     * heuristic isn't reliable when the agent has parallel chats open.
     *
     * <p>JF-289: an explicit conversation id is honored only when {@link WebDeliveryScope} lets
     * {@code agent} deliver into it: its own conversation or one in its parent chain, and any
     * for {@code main}. The message would otherwise land, as user input, in a chat of the
     * operator's with another agent. JF-305: the id a task's fire carries is honored for any
     * conversation when the operator or {@code main} saved it ({@code operatorSetTarget}). JF-717: text that can
     * carry what its sender read ({@code outsideText}) marks the root it lands in, in the transaction that writes it.
     */
    private static DispatchResult dispatchWeb(Agent agent, String target, String text, boolean operatorSetTarget,
                                              boolean outsideText) {
        if (agent == null) {
            return DispatchResult.failedDelivery(
                    "Web dispatch requires an agent context to resolve the active conversation.");
        }
        // Numeric target = explicit conversation id (the auto-delivery wire
        // from TaskExecutor stamps it this way so a fire pushes to the same
        // chat that created the task, not the agent's "most-recent" one).
        // Any other target value (legacy "ignored" sentinel from MessageTool's
        // pre-explicit-routing era, a peerId from an external-channel
        // conversation that doesn't apply to web) silently falls through to
        // the walk-up — that path predates this overload and the existing
        // callers depend on it.
        Conversation conv = null;
        var convId = WebDeliveryScope.conversationId(target);
        if (convId != null) {
            conv = WebDeliveryScope.reachable(agent, convId, operatorSetTarget);
            if (conv == null) {
                return DispatchResult.failedDelivery(WebDeliveryScope.notFound(convId));
            }
        }
        if (conv == null) {
            conv = (Conversation) Conversation.find(
                    "agent = ?1 ORDER BY updatedAt DESC", agent).first();
        }
        if (conv == null) {
            return DispatchResult.failedDelivery(
                    "No active conversation for agent '" + agent.name + "' to deliver to. "
                            + "Web dispatch routes to the calling agent's most-recent conversation; "
                            + "spawn the agent inside a chat first.");
        }
        // Walk up to the user-facing root. A subagent's child Conversation
        // has parentConversation set; the chat UI is watching the row at
        // the top of the chain. Safety cap prevents an unbounded walk if
        // the parent FK is ever corrupted (single-parent in current schema,
        // but defensive).
        int hops = 0;
        while (conv.parentConversation != null && hops++ < 64) {
            conv = conv.parentConversation;
        }
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("source", outsideText ? "message_tool" : OWN_TEXT_SOURCE);
        metadata.put("agentId", agent.id);
        metadata.put("agentName", agent.name);
        try {
            ConversationService.appendUserMessage(conv, text, null, null,
                    new Message.Kind("subagent_send", GsonHolder.GSON.toJson(metadata, Map.class)));
        } catch (ConversationDeletedException _) {
            return DispatchResult.failedDelivery(WebDeliveryScope.notFound(conv.id));
        }
        if (outsideText) ConversationService.markReadOutsideContent(conv.id);
        ConversationTurnStream.rowsSaved(conv.id);
        return DispatchResult.delivered();
    }

    /** Helper for callers (UI / docs / tool schemas): is {@code channelType}
     *  a deliverable channel via this dispatcher? Includes {@code web} —
     *  routes to the calling agent's parent-chain root conversation, which
     *  a chat open on it reads live on its stream's cue, even for agents
     *  that don't talk to an external chat platform. */
    public static boolean isSupported(String channelType) {
        return channelType != null && DeliverySpec.DISPATCH_CHANNELS.contains(channelType.toLowerCase(Locale.ROOT));
    }
}
