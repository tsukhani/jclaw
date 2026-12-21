package channels;

import org.jspecify.annotations.Nullable;
import org.telegram.telegrambots.meta.api.objects.Update;

import java.util.List;

/**
 * Generic inbound shape consumed by {@link controllers.WebhookTelegramController}
 * and {@link TelegramPollingRunner}; produced by {@link TelegramInboundParser#parseUpdate(Update)}.
 *
 * @param chatId       Telegram chat id (used as the conversation peer key)
 * @param chatType     Telegram Bot API chat.type string ({@code "private"}
 *                     / {@code "group"} / {@code "supergroup"} /
 *                     {@code "channel"}), read by the access policy and
 *                     recorded for structured logging. Nullable when an
 *                     update arrives without chat context.
 * @param text         message body text, a forward's inside its
 *                     {@link QuotedReply#forwardBlock}; empty (never null) for
 *                     media-only updates that are no forward —
 *                     {@code TelegramInboundParser} falls back to the caption
 *                     and then to {@code ""}
 * @param fromId          sender's Telegram user id (used for binding
 *                        authorization)
 * @param fromUsername    sender's Telegram @-handle if set
 * @param fromDisplayName sender's display name for transcript attribution
 *                        (JCLAW-367): first + last name when available,
 *                        falling back to the @-handle, else null. Distinct
 *                        from {@code fromUsername} so the UI can show a
 *                        human label even for users who never set a handle.
 * @param botMentioned    JCLAW-367 access-policy signal: true when the bot
 *                        was directly addressed in this message — via an
 *                        {@code @botusername} mention, a {@code text_mention}
 *                        resolving to the bot's own user id, a
 *                        {@code /cmd@botusername} bot_command suffix, or a
 *                        reply to one of the bot's own messages.
 *                        {@link TelegramAccessPolicy} gates on this; parsing
 *                        here does NOT itself gate or drop anything. Best-effort when
 *                        the bot identity is unknown (see
 *                        {@link TelegramInboundParser#parseUpdate(Update)}).
 * @param attachments     inbound file attachments (resolved lazily by the
 *                        webhook handler)
 * @param mediaGroupId    Telegram media-group identifier when multiple
 *                        attachments are part of one user upload; null for
 *                        single-attachment / text-only messages
 * @param messageId       JCLAW-368: the inbound {@code message_id}, copied
 *                        verbatim from the Update so replies/edits can
 *                        target the originating message. Null when the
 *                        Update carries no message id.
 * @param messageThreadId JCLAW-368: the forum-topic thread id
 *                        ({@code message_thread_id}) when the message lands
 *                        in a topic ({@code is_topic_message} true); null
 *                        for plain non-topic messages so a thread id is
 *                        only carried when Telegram actually scopes the
 *                        message to a topic.
 * @param replyContext    JCLAW-366: the {@link QuotedReply#block} for a
 *                        message that replies to (or natively quotes) an
 *                        earlier one: the quoted span when there is one, else
 *                        the replied-to text, else its media type. Null when
 *                        the message is not a reply. Kept out of {@code text};
 *                        {@link TelegramInboundTurn} folds it ahead of the
 *                        text, so it is stored with the user turn
 *                        (JCLAW-1296).
 * @param quotesOutsideText whether {@code replyContext} holds words the
 *                        sender did not write here: anything but a reply to
 *                        the sender's own message in this chat. A message of
 *                        the bot's counts: Telegram does not say whether it was
 *                        a reply in this conversation or a task's or another
 *                        agent's delivery, which can carry whatever its sender
 *                        read (JF-717).
 * @param forwardsOutsideText whether {@code text} is a forward of someone
 *                        else's message. Kept apart from the quote because a
 *                        command drops only the quote: its arguments are the
 *                        forward's words (JF-717).
 * @param botMessageRepliedTo the id of the bot's message, in this chat, that
 *                        {@code replyContext} quotes, when it is the bot's
 *                        message alone that sets {@code quotesOutsideText}: a
 *                        quote of what JClaw recorded as the bot's reply in the
 *                        turn's conversation carries no outside text (JF-723).
 *                        Null otherwise.
 */
public record InboundMessage(String chatId, @Nullable String chatType, String text,
                             @Nullable String fromId, @Nullable String fromUsername,
                             @Nullable String fromDisplayName, boolean botMentioned,
                             List<PendingAttachment> attachments,
                             @Nullable String mediaGroupId,
                             @Nullable Integer messageId, @Nullable Integer messageThreadId,
                             @Nullable String replyContext, boolean quotesOutsideText,
                             boolean forwardsOutsideText, @Nullable Integer botMessageRepliedTo) {
    public InboundMessage(String chatId, @Nullable String chatType, String text,
                          @Nullable String fromId, @Nullable String fromUsername) {
        this(chatId, chatType, text, fromId, fromUsername, null, false,
                List.of(), null, null, null, null, false, false);
    }

    /** A message that replies to no message of the bot's, or whose provenance its quote does not rest on. */
    public InboundMessage(String chatId, @Nullable String chatType, String text,
                          @Nullable String fromId, @Nullable String fromUsername,
                          @Nullable String fromDisplayName, boolean botMentioned,
                          List<PendingAttachment> attachments,
                          @Nullable String mediaGroupId,
                          @Nullable Integer messageId, @Nullable Integer messageThreadId,
                          @Nullable String replyContext, boolean quotesOutsideText,
                          boolean forwardsOutsideText) {
        this(chatId, chatType, text, fromId, fromUsername, fromDisplayName, botMentioned, attachments, mediaGroupId,
                messageId, messageThreadId, replyContext, quotesOutsideText, forwardsOutsideText, null);
    }

    /**
     * JCLAW-367: pre-sender-capture convenience overload. Callers that
     * carry attachments + media-group context but no per-message sender
     * display name / addressed-bot signal (tests)
     * use this; {@code fromDisplayName} defaults to null and
     * {@code botMentioned} to false. {@code messageId}, {@code messageThreadId}
     * and {@code replyContext} default to null.
     */
    public InboundMessage(String chatId, @Nullable String chatType, String text,
                          @Nullable String fromId, @Nullable String fromUsername,
                          List<PendingAttachment> attachments,
                          @Nullable String mediaGroupId) {
        this(chatId, chatType, text, fromId, fromUsername, null, false,
                attachments, mediaGroupId, null, null, null, false, false);
    }

    /**
     * JCLAW-368 convenience overload preserved for callers that carry the
     * full sender/attachment shape but pre-date the {@code replyContext}
     * field (JCLAW-366) — defaults it to null so those call sites compile
     * unchanged.
     */
    public InboundMessage(String chatId, @Nullable String chatType, String text,
                          @Nullable String fromId, @Nullable String fromUsername,
                          @Nullable String fromDisplayName, boolean botMentioned,
                          List<PendingAttachment> attachments,
                          @Nullable String mediaGroupId,
                          @Nullable Integer messageId, @Nullable Integer messageThreadId) {
        this(chatId, chatType, text, fromId, fromUsername, fromDisplayName,
                botMentioned, attachments, mediaGroupId, messageId,
                messageThreadId, null, false, false);
    }

    /** Whether the turn this message becomes carries words its sender did not write here, quoted or forwarded. */
    public boolean carriesOutsideText() {
        return quotesOutsideText || forwardsOutsideText;
    }

    /**
     * Coalescing key {@code (chatId, messageThreadId, fromId)} shared by the
     * Telegram inbound-text and forward-coalesce lanes. Topics and senders stay
     * distinct so concurrent bursts never interleave into one turn.
     */
    public String bufferKey() {
        return chatId + "|" + messageThreadId + "|" + fromId;
    }

    /**
     * This message as the flushed product of a coalescing buffer: every
     * sender / chat / message component preserved, {@code text} and
     * {@code attachments} replaced by the burst's merged content, and
     * {@code mediaGroupId} cleared because the group has been consumed into
     * this one inbound.
     *
     * <p>A wither rather than a 14-arg constructor re-listed at each lane: the
     * media-group lane once merged through a 7-arg overload that silently
     * dropped five components (JCLAW-397).
     */
    public InboundMessage coalesced(String text, List<PendingAttachment> attachments) {
        return coalesced(text, attachments, forwardsOutsideText);
    }

    /**
     * {@link #coalesced(String, List)} for a forward burst, whose merged text is someone else's when any piece's was.
     * Only this message's {@code replyContext} goes into the turn, so its quote flag stays.
     */
    public InboundMessage coalesced(String text, List<PendingAttachment> attachments, boolean forwardsOutsideText) {
        return new InboundMessage(chatId, chatType, text, fromId, fromUsername,
                fromDisplayName, botMentioned, attachments, null,
                messageId, messageThreadId, replyContext, quotesOutsideText, forwardsOutsideText,
                botMessageRepliedTo);
    }
}
