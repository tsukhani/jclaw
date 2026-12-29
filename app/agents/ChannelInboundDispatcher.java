package agents;

import channels.ChannelRegistry;
import channels.ChannelStreamingSink;
import channels.InboundOrder;
import channels.SlackChannel;
import channels.TelegramAnswers;
import channels.TelegramChannel;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.SlackBinding;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.CompactionProgress;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import slash.Commands;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * JCLAW-678: inbound-message orchestration for external channels — webhook
 * dispatch, binding-first Telegram dispatch (sync + streaming), and best-effort
 * outbound delivery back through the originating channel. Extracted from
 * {@link AgentRunner}; the {@code AgentRunner.process*} / {@code dispatchToChannel}
 * public/package delegators forward here so the channel and controller call sites
 * are unchanged.
 */
final class ChannelInboundDispatcher {

    private ChannelInboundDispatcher() {}

    /**
     * Shared webhook message handler: resolve agent route, find/create conversation,
     * run the agent synchronously, and send the response via the provided sender.
     *
     * @param channelType  channel identifier ("slack", "telegram", "whatsapp")
     * @param peerId       channel-specific peer/chat ID
     * @param text         inbound message text
     * @param sendResponse callback to deliver the response (receives peerId and response text)
     * @param sendNoRoute  callback when no agent is routed (receives peerId); may be null to silently drop
     */
    static void processWebhookMessage(String channelType, String peerId, String text,
                                      BiConsumer<String, String> sendResponse,
                                      Consumer<String> sendNoRoute) {
        var route = Tx.run(() -> AgentRouter.resolve(channelType, peerId));
        if (route == null) {
            if (sendNoRoute != null) sendNoRoute.accept(peerId);
            return;
        }

        var conversation = Tx.run(() ->
                ConversationService.findOrCreate(route.agent(), channelType, peerId));
        DangerousActionGate.proveInboundTagIn(conversation);
        AgentRunner.run(route.agent(), conversation, text, null, new AtomicBoolean(false),
                reply -> sendResponse.accept(peerId, reply));
    }

    /**
     * Binding-first inbound dispatch used by the Telegram channel. The caller has
     * already resolved (bot token → binding → agent) and verified the sender, so
     * we skip {@link AgentRouter} entirely and hand the message straight to the
     * bound agent. Conversation persistence still keys on (agent, channelType,
     * peerId) so history per end-user is preserved.
     *
     * @param agent        the bound agent the caller already resolved
     * @param channelType  channel identifier
     * @param peerId       channel-specific peer id (per-user conversation key)
     * @param text         inbound message text
     * @param sendResponse callback to deliver the response (receives
     *                     {@code peerId} and response text)
     */
    static void processInboundForAgent(Agent agent, String channelType, String peerId,
                                       String text, BiConsumer<String, String> sendResponse) {
        // JCLAW-26: intercept slash commands before the LLM round. /new creates
        // a fresh conversation and short-circuits; /reset + /help mutate the
        // current conversation and short-circuit. Unknown /foo falls through.
        var slashCmd = Commands.parse(text);
        if (slashCmd.isPresent()) {
            var cmd = slashCmd.orElseThrow();
            Conversation current = cmd == Commands.Command.NEW
                    ? null
                    : Tx.run(() -> ConversationService.findOrCreate(agent, channelType, peerId));
            if (current != null) DangerousActionGate.proveInboundTagIn(current);
            // JCLAW-1228: the ingress bound this around the whole turn — the dispatcher is
            // handed a peerId and never sees the sender id it would need to re-derive it.
            var result = Commands.execute(cmd, agent, channelType, peerId, current,
                    Commands.extractArgs(text), DangerousActionGate.ownerInitiatedIn(channelType, peerId));
            sendResponse.accept(peerId, result.responseText());
            return;
        }
        var conversation = Tx.run(() ->
                ConversationService.findOrCreate(agent, channelType, peerId));
        DangerousActionGate.proveInboundTagIn(conversation);
        AgentRunner.run(agent, conversation, text, null, new AtomicBoolean(false),
                reply -> sendResponse.accept(peerId, reply));
    }

    /**
     * Streaming-aware counterpart to {@link #processInboundForAgent}: wires
     * LLM tokens into a {@link ChannelStreamingSink} so the user
     * sees progressive edits rather than waiting for the full response
     * (JCLAW-94). The turn runs on a virtual thread of its own, so this call returns
     * before the message is taken in; the stage it returns completes once it has been,
     * as the running turn, queued behind one, or answered as a command, which is what a
     * chat's next message waits for (JF-1024). The sink is sealed asynchronously when
     * the LLM call completes.
     *
     * <p>The sink receives text-only tokens (reasoning and status callbacks
     * are no-ops). On completion the full response is handed to
     * {@link ChannelStreamingSink#seal}, which on Telegram either performs
     * one final HTML edit or falls back to the chunked planner path for
     * oversize / media-rich responses.
     *
     * @param agent        the bound agent
     * @param channelType  channel identifier
     * @param peerId       channel-specific peer id
     * @param text         inbound message text
     * @param sinkFactory  factory that returns a streaming sink for the
     *                     given message id; called inside the streaming
     *                     virtual thread once the persisted message id is
     *                     known
     */
    static CompletionStage<?> processInboundForAgentStreaming(
            Agent agent, String channelType, String peerId, String text,
            Function<Long, ChannelStreamingSink> sinkFactory) {
        return processInboundForAgentStreaming(agent, channelType, peerId, text, sinkFactory,
                List.of(), null, false);
    }

    /**
     * JCLAW-136 overload: accepts inbound file attachments (images, audio,
     * documents, video) alongside the text. The caller (webhook or polling
     * runner) has already resolved Telegram file_ids via Bot API getFile and
     * streamed the bytes into the agent's {@code attachments/staging}
     * directory, so each {@link services.AttachmentService.Input} points at
     * a real staged file the runner can finalize. Empty list is the
     * text-only path — same behavior as before.
     *
     * @param agent       the bound agent
     * @param channelType channel identifier
     * @param peerId      channel-specific peer id
     * @param text        inbound message text
     * @param sinkFactory factory that returns a streaming sink for the
     *                    given message id
     * @param attachments staged file metadata to finalize against the new
     *                    user message; empty list is the text-only path
     */
    static CompletionStage<?> processInboundForAgentStreaming(
            Agent agent, String channelType, String peerId, String text,
            Function<Long, ChannelStreamingSink> sinkFactory,
            List<AttachmentService.Input> attachments) {
        return processInboundForAgentStreaming(agent, channelType, peerId, text, sinkFactory,
                attachments, null, false);
    }

    /**
     * Chat-type-aware variant: stamps the Telegram {@code chat.type} onto the
     * conversation at creation so {@link ConversationService#effectiveHistoryLimit}
     * (and any other chat-type-scoped behavior) can distinguish a plain DM from a
     * plain group. Only {@link channels.TelegramInboundTurn} and
     * {@link channels.WhatsAppInbound} pass a real value; every other
     * overload delegates with {@code chatType=null}, leaving the column null and
     * behavior unchanged. The chat type is stamped once at creation — an existing
     * conversation row is never re-stamped.
     *
     * @param agent       the bound agent
     * @param channelType channel identifier
     * @param peerId      channel-specific peer id
     * @param text        inbound message text
     * @param sinkFactory factory that returns a streaming sink for the given
     *                    message id
     * @param attachments staged file metadata to finalize; empty list is the
     *                    text-only path
     * @param chatType    Telegram {@code chat.type} ("private"/"group"/
     *                    "supergroup"), or null
     * @param carriesOutsideText whether {@code text} carries words its sender did not write,
     *                    such as a task's result quoted or forwarded into it
     */
    static CompletionStage<?> processInboundForAgentStreaming(
            Agent agent, String channelType, String peerId, String text,
            Function<Long, ChannelStreamingSink> sinkFactory,
            List<AttachmentService.Input> attachments,
            @Nullable String chatType, boolean carriesOutsideText) {
        // JCLAW-26: intercept slash commands before the LLM round. Reuse the
        // existing sink machinery to deliver the canned response — an unused
        // sink's seal() path falls through to the per-binding TelegramChannel's
        // sendTurn, which keeps the bot-token / chat-id routing owned by the caller.
        var slashCmd = Commands.parse(text);
        if (slashCmd.isPresent()) {
            var cmd = slashCmd.orElseThrow();
            var args = Commands.extractArgs(text);
            boolean ownerInitiated = DangerousActionGate.ownerInitiatedIn(channelType, peerId);
            // A refusal is all a non-owner's owner-only command gets, so it starts no conversation and no typing cue.
            boolean refused = Commands.refuses(cmd, args, channelType, peerId, ownerInitiated);
            var current = slashConversation(cmd, refused, agent, channelType, peerId, chatType);
            if (current != null) DangerousActionGate.proveInboundTagIn(current);
            // JF-717: a command's arguments can be someone else's forwarded words, which /prompt stores in its reply
            // and /btw hands to a model.
            if (carriesOutsideText && current != null) ConversationService.markReadOutsideContent(current.id);
            // A /compact runs for as long as its summary calls take, so its sink shows the typing cue and the
            // compaction notice while it does, and delivers the ack afterwards.
            var compactSink = cmd == Commands.Command.COMPACT && !refused && current != null
                    ? sinkFactory.apply(current.id) : null;
            if (compactSink != null) compactSink.startTypingHeartbeat();
            // A /btw waits on a model call, so its sink shows the typing cue meanwhile. It is built with no
            // conversation id: a sink holding one clears that conversation's stream checkpoint when it seals,
            // and the checkpoint belongs to the turn /btw runs beside (JF-213).
            var sideSink = cmd == Commands.Command.BTW && !refused ? sinkFactory.apply(null) : null;
            // Not beside a running turn, whose sink shows the cue already: Slack keeps one status line per thread,
            // and the side answer's seal would clear the turn's. Read once and per conversation, so a turn started
            // during the call loses its cue at this seal, and a /btw in another thread of a busy DM shows none; only
            // the cue is affected, never the turn or the answer.
            if (sideSink != null && (current == null || !ConversationQueue.isBusy(current.id))) {
                sideSink.startTypingHeartbeat();
            }
            // The side answer stays out of the conversation, so the chat's next message need not wait for it (JF-1024).
            if (sideSink != null) InboundOrder.takenIn();
            var result = compactSink == null
                    ? Commands.execute(cmd, agent, channelType, peerId, current, args, ownerInitiated)
                    : ScopedValue.where(CompactionProgress.SINK, (Consumer<String>) status -> {
                        var notice = CompactionProgress.startNotice(status);
                        if (notice != null) compactSink.compacting(notice);
                    }).call(() -> Commands.execute(cmd, agent, channelType, peerId, current, args, ownerInitiated));
            var slashConvo = result.conversation();
            // A refusal, like the side answer, comes while the owner's turn may run, so its sink holds no conversation.
            Long slashConvoId = slashConvo != null && !refused ? slashConvo.id : null;
            var heldSink = compactSink != null ? compactSink : sideSink;
            var slashSink = heldSink != null ? heldSink : sinkFactory.apply(slashConvoId);
            // JCLAW-109: an empty responseText is the handler's signal that
            // it already delivered the reply itself (e.g. /model on Telegram
            // sent an inline-keyboard message via a dedicated Bot API path).
            // Fall through to seal only when there's text to emit.
            if (result.responseText() != null && !result.responseText().isEmpty()) {
                slashSink.seal(result.responseText());
            }
            return CompletableFuture.completedFuture(null);
        }
        // JCLAW-430: /start always introduces the bot via the LLM. Telegram
        // auto-sends /start on first open, and a user can re-invoke it anytime.
        // Open a FRESH conversation (so the intro isn't muddied by prior context)
        // and replace the bare "/start" with an explicit intro instruction — the
        // agent's identity/persona comes from its md-file system prompt, and we
        // hand it the slash-command list, so it produces a proper self-
        // introduction instead of improvising from "/start" alone. Replaces the
        // first-contact-only deterministic welcome (JCLAW-97).
        final boolean isStart = Commands.isStart(text);
        final String turnText = isStart ? Commands.startIntroPrompt() : text;
        var conversation = Tx.run(() -> isStart
                ? ConversationService.create(agent, channelType, peerId)
                : ConversationService.findOrCreate(agent, channelType, peerId, chatType));
        DangerousActionGate.proveInboundTagIn(conversation);
        // JF-717: the turn holds words quoted or forwarded from someone other than its sender, a task's result among
        // them, which can carry whatever their writer read.
        if (carriesOutsideText) ConversationService.markReadOutsideContent(conversation.id);
        // The sink needs the conversation id so it can persist / clear the
        // stream checkpoint (JCLAW-95). Callers supply a factory — they own
        // botToken / chatId, we own conversation lookup.
        var sink = sinkFactory.apply(conversation.id);
        // JCLAW-98: show Telegram's native typing indicator during the
        // prologue gap (request received → first token). Cancels itself
        // on first sink.update(), seal(), or errorFallback(). Intentionally
        // NOT started for slash commands above — their responses are
        // instant and don't benefit from the indicator.
        sink.startTypingHeartbeat();
        var isCancelled = ConversationQueue.cancellationFlag(conversation.id);
        var cb = channelCallbacks(sink, isCancelled);
        var admission = new CompletableFuture<AgentRunner.TurnStart>();
        // A stop ends the sink with its notice itself (JF-197b): every sink's stop is safe from another thread. Should the
        // message queue, the turn that answers it streams through a sink of its own from the same factory (JF-1404).
        StreamingAgentRunner.runStreaming(agent, conversation.id, channelType, peerId, turnText,
                isCancelled, cb, null, attachments, admission, sink::stop, sinkFactory);
        return admission;
    }

    /**
     * How a channel turn on {@code isCancelled} streams its reply through {@code sink}: the live preview, a compaction's
     * start, tool progress and generated media, the seal, the error notice, and its end as its stop decided. An inbound
     * turn and a drained one (JF-1404) stream through the same.
     */
    static AgentRunner.StreamingCallbacks channelCallbacks(ChannelStreamingSink sink, AtomicBoolean isCancelled) {
        return new AgentRunner.StreamingCallbacks(
                _ -> {},                 // onInit — nothing to do for Telegram
                token -> {               // onToken — live preview edits
                    if (!stopped(isCancelled)) sink.update(token);
                },
                _ -> {},                 // onReasoning — not surfaced on Telegram
                status -> {              // onStatus — only a compaction's start is surfaced
                    var notice = CompactionProgress.startNotice(status);
                    if (notice != null && !stopped(isCancelled)) sink.compacting(notice);
                },
                tc -> {                  // onToolCall — tool progress in the live reply (JCLAW-346, JF-1398); out-of-band media
                    if (stopped(isCancelled)) return;
                    sink.toolProgress(tc.name());
                    if (!tc.generatedAttachmentUuids().isEmpty()) {
                        sink.collectGeneratedAttachments(tc.generatedAttachmentUuids());
                    }
                },
                sink::seal,              // onComplete — final edit / planner fallback
                sink::errorFallback,     // onError — delete placeholder + send error
                () -> endCancelled(sink, isCancelled));
    }

    /** The conversation {@code cmd} acts on: none for {@code /new}, and for a refused command only one that exists. */
    private static @Nullable Conversation slashConversation(Commands.Command cmd, boolean refused, Agent agent,
                                                            String channelType, String peerId,
                                                            @Nullable String chatType) {
        if (cmd == Commands.Command.NEW) return null;
        return Tx.run(() -> refused
                ? ConversationService.find(agent, channelType, peerId)
                : ConversationService.findOrCreate(agent, channelType, peerId, chatType));
    }

    /**
     * Whether a stop, not a bare cancel, set the turn's flag (JF-197b): nothing more of the turn reaches the channel,
     * the fallback text a stopped tool round writes included.
     */
    private static boolean stopped(AtomicBoolean isCancelled) {
        return isCancelled.get() && ConversationQueue.channelStop(isCancelled) != null;
    }

    /**
     * A stopped turn ends as its stop decided (JF-197b): with nothing more when the stop already ended the sink with
     * its notice. A cancel with no stop behind it only quiesces the sink.
     */
    private static void endCancelled(ChannelStreamingSink sink, AtomicBoolean isCancelled) {
        var stop = ConversationQueue.channelStop(isCancelled);
        if (stop == null) {
            sink.cancel();
            return;
        }
        switch (stop) {
            case NOTICE -> sink.stop(AgentRunner.STOP_NOTICE);
            case SILENT -> sink.stop(null);
            case RETRACTED -> sink.retract();
            case SENT -> { /* the stop ended the sink itself */ }
        }
    }

    /**
     * Best-effort delivery of a response to an external channel. Web channel
     * responses are already persisted to the DB by {@link AgentRunner#run}, and an open chat
     * page fetches them as they commit. External channels need explicit
     * dispatch because there is no persistent connection to push through.
     *
     * <p>JCLAW-141: resolves the right {@link channels.Channel} via
     * {@link channels.ChannelRegistry#forChannel} (which carries Telegram's
     * per-binding bot token, looked up from (agent, peerId)) and calls the generic
     * {@link channels.Channel#sendText(String, String, Agent)} — no channel-type
     * switch.
     * The agent-aware overload lets Telegram's planner resolve workspace file
     * links; the other channels ignore the agent. A null channel (unknown type,
     * or a Telegram conversation with no enabled binding) drops the dispatch,
     * matching the prior null-branch behavior.
     */
    static void dispatchToChannel(Agent agent, String channelType, @Nullable String peerId, String text) {
        if (peerId == null || text == null) return;
        try {
            var channel = Tx.run(() ->
                    ChannelRegistry.forChannel(channelType, agent, peerId));
            if (channel == null) {
                if (ChannelType.TELEGRAM == ChannelType.fromValue(channelType)) warnNoTelegramBinding(agent, peerId);
                return;
            }
            channel.sendText(peerId, text, agent);
        } catch (Exception e) {
            failedToDispatch(channelType, peerId, e);
        }
    }

    /**
     * {@link #dispatchToChannel} into {@code thread} of a Slack channel (JF-1403): a waiting message's reply, or its
     * stop's notice, goes to the thread it was sent in, since one conversation holds every thread of its channel. The
     * channel's own flow ({@code ""}), or any other channel, goes as {@link #dispatchToChannel}.
     */
    static void dispatchToChannel(Agent agent, String channelType, @Nullable String peerId, @Nullable String thread,
                                  String text) {
        if (!inSlackThread(channelType, thread) || peerId == null || text == null) {
            dispatchToChannel(agent, channelType, peerId, text);
            return;
        }
        try {
            var binding = Tx.run(() -> SlackBinding.findByAgentOrAncestor(agent));
            if (binding == null || !binding.enabled || binding.botToken == null) return;
            SlackChannel.sendMessage(peerId, text, thread, binding.botToken);
        } catch (Exception e) {
            failedToDispatch(channelType, peerId, e);
        }
    }

    /** Whether {@code thread} names a Slack thread, which a reply goes to rather than the channel's own flow. */
    static boolean inSlackThread(String channelType, @Nullable String thread) {
        return thread != null && !thread.isBlank() && ChannelType.SLACK == ChannelType.fromValue(channelType);
    }

    /**
     * {@link #dispatchToChannel}, for the reply of the turn that ran in {@code conversationId}. On Telegram the
     * messages it went out as are recorded as that conversation's reply, as the inbound turn's sink records its own,
     * under the bot the binding named when it sent them (JF-723).
     */
    static void dispatchReplyToChannel(Agent agent, String channelType, @Nullable String peerId, String text,
                                       long conversationId) {
        if (ChannelType.TELEGRAM != ChannelType.fromValue(channelType) || peerId == null || text == null) {
            dispatchToChannel(agent, channelType, peerId, text);
            return;
        }
        try {
            var binding = Tx.run(() -> ChannelRegistry.telegramBinding(agent, peerId));
            if (binding == null) {
                warnNoTelegramBinding(agent, peerId);
                return;
            }
            var botToken = binding.botToken;
            var sent = TelegramChannel.forToken(botToken).sendText(peerId, text, agent);
            if (!sent.ok()) return;
            TelegramAnswers.record(conversationId, binding.id, botToken,
                    TelegramMessageAddressing.chatAddress(peerId).chatId(),
                    sent.messageIds().stream().map(Integer::valueOf).toList(), Agent.nameOf(agent));
        } catch (Exception e) {
            failedToDispatch(channelType, peerId, e);
        }
    }

    private static void warnNoTelegramBinding(Agent agent, String peerId) {
        EventLogger.warn("channel", Agent.nameOf(agent), "telegram",
                "No enabled binding for (agent=%s, userId=%s); dropping queued response"
                        .formatted(agent != null ? agent.name : "?", peerId));
    }

    private static void failedToDispatch(String channelType, String peerId, Exception e) {
        EventLogger.error("channel", null, channelType,
                "Failed to dispatch queued response to %s/%s: %s"
                        .formatted(channelType, peerId, e.getMessage()));
    }
}
