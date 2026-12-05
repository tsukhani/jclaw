import agents.ConversationSink;
import models.Conversation;
import models.Message;
import models.PendingInbound;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A queued message's USER row keeps when it arrived (M1 D40): the row is saved when its turn runs, and the chat's
 * outline shows when the operator sent it.
 */
class ConversationSinkReceivedAtTest extends UnitTest {

    private static final Instant FIRST = Instant.parse("2026-12-05T01:44:00Z");

    @Test
    void aQueuedMessageKeepsWhenItArrivedAndItsStoredRowGoes() {
        var conversation = conversation();
        var pending = List.of(pending(conversation, FIRST));

        var row = append(conversation, pending);

        assertEquals(FIRST, row.receivedAt);
        assertEquals(0L, Tx.run(() -> PendingInbound.count("id IN ?1", pending)));
    }

    @Test
    void aBatchOfQueuedMessagesKeepsWhenTheFirstArrived() {
        var conversation = conversation();
        var pending = new ArrayList<Long>();
        pending.add(pending(conversation, FIRST.plusSeconds(40)));
        pending.add(pending(conversation, FIRST));

        var row = append(conversation, pending);

        assertEquals(FIRST, row.receivedAt);
    }

    @Test
    void aMessageThatNeverWaitedHasNoArrivalTime() {
        var row = append(conversation(), List.of());

        assertNull(row.receivedAt);
    }

    private static Conversation conversation() {
        return Tx.run(() -> ConversationService.create(
                AgentService.create("jf232-sink-" + UUID.randomUUID().toString().substring(0, 12), "openrouter", "gpt-4.1"),
                "web", "received-at"));
    }

    private static long pending(Conversation conversation, Instant at) {
        return Tx.run(() -> {
            var row = new PendingInbound();
            row.conversation = Conversation.findById(conversation.id);
            row.agent = row.conversation.agent;
            row.channelType = "web";
            row.text = "queued words";
            AppClock.runWith(Clock.fixed(at, ZoneOffset.UTC), row::save);
            return row.id;
        });
    }

    private static Message append(Conversation conversation, List<Long> pendingIds) {
        Tx.run(() -> {
            var sink = ConversationSink.announcing(conversation, false, 0, null, pendingIds);
            sink.appendUserMessage("queued words", null);
        });
        return Tx.run(() -> Message.<Message>find("conversation.id = ?1 AND role = 'user'", conversation.id).first());
    }
}
