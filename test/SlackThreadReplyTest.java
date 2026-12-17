import channels.QuotedReply;
import channels.SlackChannel;
import channels.SlackInbound;
import models.DeliveredMessage;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.Tx;

import java.util.List;

/** JCLAW-1298: a reply in the thread under a post JClaw delivered. */
class SlackThreadReplyTest extends UnitTest {

    private static final String OWNER = "UOWNER";
    private static final long BINDING = 7L;
    private static final long OTHER_BINDING = 8L;

    private static SlackChannel.InboundMessage reply(String channel, String threadTs, String user, String text) {
        return new SlackChannel.InboundMessage(channel, user, text, threadTs, List.of(), "channel", false, null);
    }

    /** A delivered post in a fresh channel; returns that channel's id, the post's ts is "1700.000100". */
    private static String deliveredPost(String text) {
        var channel = "CTHREAD" + System.nanoTime();
        Tx.run(() -> {
            DeliveredMessage.record("slack", BINDING, channel, List.of("1700.000100"), "the result of task 'brief'", text);
            return null;
        });
        return channel;
    }

    @Test
    void theOwnersPlainReplyUnderADeliveredPostIsHeard() {
        var msg = reply(deliveredPost("the briefing"), "1700.000100", OWNER, "why?");
        var parent = SlackInbound.deliveredParent(BINDING, msg);

        assertNotNull(parent);
        assertTrue(SlackInbound.admitted(OWNER, msg, parent, false),
                "a reply under the bot's own post answers the bot, like a mention");
    }

    @Test
    void aPlainReplyUnderAnyOtherThreadStillNeedsTheMention() {
        var msg = reply(deliveredPost("the briefing"), "1700.999999", OWNER, "why?");

        assertNull(SlackInbound.deliveredParent(BINDING, msg));
        assertFalse(SlackInbound.admitted(OWNER, msg, null, false));
    }

    @Test
    void anotherMemberUnderADeliveredPostIsNotServedWhenAnOwnerIsSet() {
        var msg = reply(deliveredPost("the briefing"), "1700.000100", "UOTHER", "why?");

        assertFalse(SlackInbound.admitted(OWNER, msg, SlackInbound.deliveredParent(BINDING, msg), false));
    }

    @Test
    void theOwnersReplyUnderADeliveredPostReachesTheMainAgentInAChannel() {
        var channel = deliveredPost("the briefing");
        var ownerReply = reply(channel, "1700.000100", OWNER, "why?");
        var guestReply = reply(channel, "1700.000100", "UOTHER", "why?");
        var parent = SlackInbound.deliveredParent(BINDING, ownerReply);

        assertEquals(List.of(true, false, false), List.of(
                        SlackInbound.admitted(OWNER, ownerReply, parent, true),
                        SlackInbound.admitted(OWNER, guestReply, parent, true),
                        SlackInbound.admitted(null, ownerReply, parent, true)),
                "[the owner's reply, another member's reply, any reply with no owner set]");
    }

    @Test
    void theMainAgentStillIgnoresItsOwnersReplyUnderAnyOtherThread() {
        var msg = reply(deliveredPost("the briefing"), "1700.999999", OWNER, "why?");

        assertFalse(SlackInbound.admitted(OWNER, msg, SlackInbound.deliveredParent(BINDING, msg), true));
    }

    @Test
    void aReplyUnderAnotherBotsPostIsNotAddressedToThisBot() {
        var msg = reply(deliveredPost("the briefing"), "1700.000100", "UMEMBER", "why?");
        var parent = SlackInbound.deliveredParent(OTHER_BINDING, msg);

        assertNull(parent, "only the binding whose bot delivered the post finds it");
        assertFalse(SlackInbound.admitted(null, msg, parent, false), "a shared binding still needs its @mention");
    }

    @Test
    void aPostRecordedBeforeItsBindingWasIsFoundByAnyBinding() {
        var channel = "CLEGACY" + System.nanoTime();
        Tx.run(() -> {
            var row = new DeliveredMessage();
            row.channelType = "slack";
            row.chatId = channel;
            row.platformMessageId = "1700.000100";
            row.source = "the result of task 'brief'";
            row.text = "the old briefing";
            row.save();
            return null;
        });

        var parent = SlackInbound.deliveredParent(OTHER_BINDING, reply(channel, "1700.000100", OWNER, "why?"));

        assertNotNull(parent);
        assertEquals("the old briefing", parent.text);
    }

    @Test
    void onlyTheThreadsFirstReplyCarriesThePost() {
        var parent = SlackInbound.deliveredParent(BINDING, reply(deliveredPost("the briefing"), "1700.000100", OWNER, "x"));

        assertEquals(new QuotedReply.Turn("[Replying to the result of task 'brief']\n> the briefing\n\nwhy?", true),
                SlackInbound.turnText("why?", parent));
        assertEquals(new QuotedReply.Turn("and then?", false), SlackInbound.turnText("and then?", parent),
                "later replies find the post in the conversation already");
    }

    @Test
    void aCommandInTheThreadLeavesTheQuoteForTheNextReply() {
        var parent = SlackInbound.deliveredParent(BINDING, reply(deliveredPost("the briefing"), "1700.000100", OWNER, "x"));

        assertEquals(new QuotedReply.Turn("/model", false), SlackInbound.turnText("/model", parent));
        assertEquals(new QuotedReply.Turn("[Replying to the result of task 'brief']\n> the briefing\n\nwhy?", true),
                SlackInbound.turnText("why?", parent));
    }

    @Test
    void aMessageOutsideAThreadIsTheTextAlone() {
        assertEquals(new QuotedReply.Turn("hello", false), SlackInbound.turnText("hello", null));
    }
}
