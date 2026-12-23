import channels.SlackChannel;
import channels.SlackInbound;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.List;

/**
 * JF-1403: the thread a Slack message is matched in when it would interrupt a reply. One conversation holds every
 * thread of its channel, so a new message stops only a reply in its own thread.
 */
class SlackInboundThreadTest extends UnitTest {

    private static SlackChannel.InboundMessage message(String threadTs) {
        return new SlackChannel.InboundMessage("C42", "U42", "hi", threadTs, List.of(), "channel", false, null);
    }

    @Test
    void aMessageInAThreadIsMatchedByThatThread() {
        assertEquals("1700.0001", SlackInbound.thread(message("1700.0001")));
    }

    @Test
    void aMessageOutsideAnyThreadIsInTheChannelsOwnFlow() {
        assertEquals("", SlackInbound.thread(message(null)));
        assertEquals("", SlackInbound.thread(message(" ")));
    }
}
