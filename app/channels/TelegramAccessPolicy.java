package channels;

import org.jspecify.annotations.Nullable;

/**
 * JCLAW-371 inbound access policy for Telegram message updates, shared by the
 * polling runner ({@link TelegramPollingRunner}) and the webhook controller so
 * both gate identically.
 *
 * <ul>
 *   <li><b>Private chat (DM)</b> — served only when the sender is the binding's
 *       owner ({@code from.id == binding.telegramUserId}). Unchanged DM behavior.</li>
 *   <li><b>Group / supergroup</b> — served for any member, but only when the bot
 *       was directly addressed ({@code botMentioned}: an {@code @mention} /
 *       {@code text_mention} / {@code /cmd@botname} / reply-to-bot). Unaddressed
 *       group chatter is silently ignored. Groups are intentionally NOT
 *       owner-restricted (mention-gated guests) and there is no multi-owner
 *       allowlist (out of scope by design). The Main Agent takes part in no group,
 *       its owner's messages included (JF-1070).</li>
 * </ul>
 *
 * <p>Chat kind is taken from the inbound {@code chat.type} string; anything that
 * isn't {@code "private"} is treated as a group — the more restrictive default,
 * since a non-DM context requires the bot to be explicitly addressed.
 *
 * <p>The callback ({@code callback_query}) gate is {@link #callbackAllowed}, shared by
 * the same two call sites.
 */
public final class TelegramAccessPolicy {

    private static final String CHAT_TYPE_PRIVATE = "private";

    private TelegramAccessPolicy() {}

    /**
     * @param ownerMatches  whether the sender's id equals the binding owner's id
     * @param chatType      Telegram {@code chat.type} string (nullable)
     * @param botMentioned  whether the bot was directly addressed in this message
     * @param mainAgent     whether the binding's agent is the Main Agent
     * @return true when the message should be served, false to silently ignore
     */
    public static boolean isAllowed(boolean ownerMatches, @Nullable String chatType, boolean botMentioned,
                                    boolean mainAgent) {
        if (ownerOnlyChat(chatType)) {
            return ownerMatches;
        }
        return botMentioned && !mainRefusesChat(chatType, mainAgent);
    }

    /** A private chat's peer id resolves to the binding owner's own conversation, so it serves nobody else. */
    static boolean ownerOnlyChat(@Nullable String chatType) {
        return CHAT_TYPE_PRIVATE.equals(chatType);
    }

    /** The Main Agent takes part in no group. */
    static boolean mainRefusesChat(@Nullable String chatType, boolean mainAgent) {
        return mainAgent && !ownerOnlyChat(chatType);
    }

    /**
     * Whether a button tap goes on to {@link TelegramCallbackDispatcher}: any of the owner's, and of anyone else's
     * only an approve/deny tap, which {@link TelegramApprovalService#resolve} accepts only from the user its prompt
     * was issued for, such as the member a {@code confirmation_request} asks (JF-1398). The {@code /model}
     * selector's taps stay the owner's.
     *
     * @param ownerMatches whether the tapper's id equals the binding owner's id
     * @param data         the tap's {@code callback_data}
     */
    public static boolean callbackAllowed(boolean ownerMatches, @Nullable String data) {
        return ownerMatches || (data != null && TelegramApprovalCallback.parse(data).isPresent());
    }
}
