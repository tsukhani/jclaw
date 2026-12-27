import channels.TelegramAccessPolicy;
import channels.TelegramChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;

/**
 * Unit coverage for the JCLAW-371 access matrix in {@link TelegramAccessPolicy}.
 * The four canonical cases the story calls out:
 *
 * <ul>
 *   <li>DM from owner → allowed</li>
 *   <li>DM from non-owner → rejected</li>
 *   <li>group message WITH mention → allowed (not main)</li>
 *   <li>group message WITHOUT mention → ignored</li>
 * </ul>
 *
 * <p>Exercising the pure predicate keeps these network-free; the full HTTP
 * wiring through the webhook controller is covered (for the rejection branches)
 * by {@code WebhookTelegramControllerTest}.
 */
class TelegramAccessPolicyTest extends UnitTest {

    @Test
    void dmFromOwnerIsAllowed() {
        assertTrue(TelegramAccessPolicy.isAllowed(true, "private", false, false),
                "owner DM is always served, mention irrelevant");
    }

    @Test
    void dmFromNonOwnerIsRejected() {
        assertFalse(TelegramAccessPolicy.isAllowed(false, "private", true, false),
                "a non-owner DM is rejected even if it mentions the bot");
    }

    @Test
    void theMainAgentTakesPartInNoGroupEvenWhenItsOwnerMentionsIt() {
        for (var chatType : new String[] {"group", "supergroup", "channel"}) {
            for (var owner : new boolean[] {false, true}) {
                assertFalse(TelegramAccessPolicy.isAllowed(owner, chatType, true, true),
                        chatType + " owner=" + owner);
            }
        }
        assertFalse(TelegramAccessPolicy.isAllowed(true, null, true, true), "an unknown chat type counts as a group");
        assertTrue(TelegramAccessPolicy.isAllowed(true, "private", false, true), "control: the owner's private chat");
        assertFalse(TelegramAccessPolicy.isAllowed(false, "private", true, true), "a stranger's private chat");
    }

    @Test
    void groupMessageWithMentionIsAllowed() {
        // ownerMatches=false: any group member may address the bot.
        assertTrue(TelegramAccessPolicy.isAllowed(false, "group", true, false),
                "a mention-addressed group message is served regardless of sender");
        assertTrue(TelegramAccessPolicy.isAllowed(false, "supergroup", true, false),
                "supergroups behave like groups");
    }

    @Test
    void groupMessageWithoutMentionIsIgnored() {
        assertFalse(TelegramAccessPolicy.isAllowed(true, "group", false, false),
                "unaddressed group chatter is ignored even from the owner");
        assertFalse(TelegramAccessPolicy.isAllowed(false, "supergroup", false, false),
                "unaddressed supergroup chatter is ignored");
    }

    @Test
    void unknownChatTypeDefaultsToMentionGated() {
        // Anything that isn't "private" — including null or "channel" — is
        // treated as a group: served only when the bot is addressed.
        assertFalse(TelegramAccessPolicy.isAllowed(true, null, false, false),
                "null chat type defaults to the restrictive mention-gated branch");
        assertTrue(TelegramAccessPolicy.isAllowed(false, "channel", true, false),
                "an addressed message in a non-private context is served");
    }

    // ─── JCLAW-387 (B3): wake-word match feeds the access decision ───────

    @AfterEach
    void clearWakeWordConfig() {
        ConfigService.delete("telegram.mentionPatterns");
    }

    @Test
    void wakeWordMatchAdmitsGroupMessageViaIsAllowed() {
        // A configured wake-word match surfaces as botMentioned=true, which the
        // existing group branch of isAllowed admits — no policy change needed.
        ConfigService.set("telegram.mentionPatterns", "(?i)\\bjarvis\\b");
        boolean addressed = TelegramChannel.matchesWakeWord("Jarvis, what's up");
        assertTrue(addressed, "the configured wake-word must match");
        assertTrue(TelegramAccessPolicy.isAllowed(false, "group", addressed, false),
                "a wake-word-addressed group message is served");
    }

    @Test
    void nonMatchingGroupMessageStillIgnored() {
        ConfigService.set("telegram.mentionPatterns", "(?i)\\bjarvis\\b");
        boolean addressed = TelegramChannel.matchesWakeWord("just chatting");
        assertFalse(addressed, "an unrelated message must not match the wake-word");
        assertFalse(TelegramAccessPolicy.isAllowed(false, "group", addressed, false),
                "an unaddressed group message stays ignored");
    }

    // JF-1398: an approve/deny tap reaches the registry from anyone, which accepts it only from the user it asked.

    @Test
    void everyTapOfTheOwnersGoesOn() {
        assertTrue(TelegramAccessPolicy.callbackAllowed(true, "m:b:12"));
        assertTrue(TelegramAccessPolicy.callbackAllowed(true, "a:o:1a2b3c4d"));
        assertTrue(TelegramAccessPolicy.callbackAllowed(true, null));
    }

    @Test
    void anotherMembersApproveOrDenyTapGoesOnToTheRegistry() {
        assertTrue(TelegramAccessPolicy.callbackAllowed(false, "a:o:1a2b3c4d"));
        assertTrue(TelegramAccessPolicy.callbackAllowed(false, "a:d:1a2b3c4d"));
    }

    @Test
    void anotherMembersModelSelectorOrUnknownTapIsDropped() {
        assertFalse(TelegramAccessPolicy.callbackAllowed(false, "m:b:12"));
        assertFalse(TelegramAccessPolicy.callbackAllowed(false, "a:"));
        assertFalse(TelegramAccessPolicy.callbackAllowed(false, "x:o:1a2b3c4d"));
        assertFalse(TelegramAccessPolicy.callbackAllowed(false, null));
    }
}
