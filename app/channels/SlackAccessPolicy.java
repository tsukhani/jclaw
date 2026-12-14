package channels;

import org.jspecify.annotations.Nullable;

/**
 * JCLAW-354 inbound access policy for Slack messages — the Slack analog of
 * {@link TelegramAccessPolicy}, collapsed to the per-agent binding's single owner.
 * Multi-user allowlists, per-channel user lists, group RBAC, and pairing stores are
 * out of scope by design (JClaw is single-operator).
 *
 * <p>The owner user id is the private/shared switch:
 *
 * <ul>
 *   <li><b>Owner set</b> → the binding is <b>private</b>: served only to the owner on
 *       every surface. A DM from the owner is served; a channel / group / group-DM
 *       message is served only when the owner {@code @}mentions the bot (the mention
 *       keeps the bot from reacting to every owner message). Anyone else is ignored —
 *       a guest mention does not reach a private binding.</li>
 *   <li><b>Owner unset</b> → the binding is <b>shared</b>: a DM from any workspace
 *       user is served, and a channel message from any member is served when it
 *       {@code @}mentions the bot (mention-gated guests). The exception is a binding
 *       that <i>requires</i> an owner ({@code ownerRequired} — the {@code main} agent,
 *       which has full filesystem / shell access): with no owner it fails
 *       <b>closed</b>, reaching no one, so a full-access agent is never open.</li>
 *   <li><b>The Main Agent</b> takes part in no channel, group or group DM, its owner's
 *       mentions included (JF-1070). The one message it serves there is its owner's reply in
 *       the thread of a post JClaw delivered, such as a task result: that continues JClaw's own
 *       post, and no one else reaches main through it.</li>
 * </ul>
 *
 * <p>Channel kind comes from the event's {@code channel_type}. Only the three explicit
 * group kinds ({@code channel}/{@code group}/{@code mpim}) are mention-gated; {@code im}
 * and anything unrecognized fall to the DM rule — the safer default for a bot whose
 * primary surface is its DM / Assistant pane, since an unknown type must not silently
 * lock the owner out.
 */
public final class SlackAccessPolicy {

    private SlackAccessPolicy() {}

    /** {@link #isAllowed(String, String, String, boolean, boolean, boolean)} for a message that replies to no delivered post. */
    public static boolean isAllowed(@Nullable String ownerUserId, String fromUserId, String channelType,
                                    boolean botMentioned, boolean ownerRequired) {
        return isAllowed(ownerUserId, fromUserId, channelType, botMentioned, false, ownerRequired);
    }

    /**
     * @param ownerUserId        the binding's owner Slack user id (null / blank = unset)
     * @param fromUserId         the sender's Slack user id
     * @param channelType        Slack {@code channel_type} ("im"/"channel"/"group"/"mpim"), nullable
     * @param botMentioned       whether the bot was @mentioned in this message
     * @param underDeliveredPost whether the message replies in the thread of a post JClaw delivered, which
     *                           addresses the bot as a mention does (JCLAW-1298)
     * @param ownerRequired      true for the Main Agent: in a channel only its owner's reply under a delivered
     *                           post is served, and with no owner configured it reaches no one (fail closed)
     * @return true to serve the message, false to silently ignore it
     */
    public static boolean isAllowed(@Nullable String ownerUserId, String fromUserId, String channelType,
                                    boolean botMentioned, boolean underDeliveredPost, boolean ownerRequired) {
        var ownerConfigured = ownerUserId != null && !ownerUserId.isBlank();
        if (ownerRequired && isGroupLike(channelType)) {
            return underDeliveredPost && ownerConfigured && fromUserId.equals(ownerUserId);
        }
        var addressed = botMentioned || underDeliveredPost;

        if (ownerConfigured) {
            // Private: only the owner. A channel still needs the @mention so the bot
            // isn't triggered by every owner message.
            var fromOwner = fromUserId.equals(ownerUserId);
            return isGroupLike(channelType) ? (addressed && fromOwner) : fromOwner;
        }
        if (ownerRequired) {
            return false; // a full-access agent (main) must have an owner — fail closed
        }
        // Shared: DM open to anyone; channels mention-gated (any member).
        return !isGroupLike(channelType) || addressed;
    }

    private static boolean isGroupLike(String channelType) {
        return "channel".equals(channelType)
                || "group".equals(channelType)
                || "mpim".equals(channelType);
    }
}
