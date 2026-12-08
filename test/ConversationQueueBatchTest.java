import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConversationQueue;
import services.ConversationQueue.ItemChange;
import services.ConversationQueue.PendingView;
import services.ConversationQueue.QueuedMessage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The batches a Telegram, Slack or WhatsApp conversation's Queue shows (JF-690): each waiting message carries the turn
 * that answers it, and the drain hands over exactly the messages that share one. Conversations behind ids 69000 and up
 * exist only in the queue, and their messages carry an agent with no id, so the queue stores no row for them.
 */
class ConversationQueueBatchTest extends UnitTest {

    private Agent agent;
    private final List<Long> used = new ArrayList<>();

    @BeforeEach
    void setup() {
        agent = new Agent();
        agent.name = "queue-batch-agent";
    }

    @AfterEach
    void forget() {
        used.forEach(ConversationQueue::forgetForTest);
    }

    private long conversation(long id) {
        used.add(id);
        return id;
    }

    private QueuedMessage from(String channel, String sender, String text) {
        return new QueuedMessage(text, channel, "-1001", agent, false, List.of(), null, false, sender);
    }

    private QueuedMessage fromChat(String text) {
        return new QueuedMessage(text, "web", "admin", agent);
    }

    /** {@code running} takes the conversation; the rest wait behind it in order. */
    private static long busyWith(long convId, QueuedMessage running, QueuedMessage... waiting) {
        long generation = ConversationQueue.tryAcquireOwnership(convId, running, new AtomicBoolean());
        assertTrue(generation >= 0);
        for (var message : waiting) assertFalse(ConversationQueue.tryAcquire(convId, message));
        return generation;
    }

    private static List<PendingView> read(long convId, String channel) {
        return ConversationQueue.snapshot(convId, channel).pending();
    }

    private static List<Integer> batches(long convId, String channel) {
        return read(convId, channel).stream().map(PendingView::batch).toList();
    }

    private static List<String> drained(long convId, long generation) {
        return ConversationQueue.drain(convId, generation).stream().map(QueuedMessage::text).toList();
    }

    @Test
    void eachWaitingMessageCarriesTheTurnThatAnswersItAndTheDrainRunsExactlyThoseTogether() {
        long convId = conversation(69001L);
        long generation = busyWith(convId, from("telegram", "s1", "Hello"),
                from("telegram", "s1", "a"), from("telegram", "s1", "b"), from("telegram", "s2", "c"),
                fromChat("own"), from("telegram", "s1", "d"), from("telegram", "s1", "e"));

        assertEquals(List.of(1, 1, 2, 3, 4, 4), batches(convId, "telegram"));
        assertEquals(List.of(false, false, false, true, false, false),
                read(convId, "telegram").stream().map(PendingView::fromChat).toList());

        assertEquals(List.of("a", "b"), drained(convId, generation));
        assertEquals(List.of("c"), drained(convId, generation));
        assertEquals(List.of("own"), drained(convId, generation));
        assertEquals(List.of("d", "e"), drained(convId, generation));
        assertEquals(List.of(), drained(convId, generation));
    }

    @Test
    void theNextMessageAfterADrainStartsAtTurnOne() {
        long convId = conversation(69002L);
        long generation = busyWith(convId, from("telegram", "s1", "Hello"),
                from("telegram", "s1", "a"), from("telegram", "s2", "b"), from("telegram", "s2", "c"));

        assertEquals(List.of("a"), drained(convId, generation));

        assertEquals(List.of(1, 1), batches(convId, "telegram"));
    }

    @Test
    void slackAndWhatsAppBatchAsTelegramDoes() {
        for (var channel : List.of("slack", "whatsapp")) {
            long convId = conversation(channel.equals("slack") ? 69003L : 69004L);
            long generation = busyWith(convId, from(channel, "s1", "Hello"),
                    from(channel, "s1", "a"), from(channel, "s1", "b"), from(channel, "s2", "c"));

            assertEquals(List.of(1, 1, 2), batches(convId, channel), channel);
            assertEquals(List.of("a", "b"), drained(convId, generation), channel);
        }
    }

    @Test
    void aSendersMessageUnderOtherTrustStartsATurnOfItsOwn() {
        long convId = conversation(69005L);
        var owner = new QueuedMessage("as owner", "telegram", "-1001", agent, false, List.of(), null, true, "s1");
        long generation = busyWith(convId, from("telegram", "s1", "Hello"),
                from("telegram", "s1", "a"), owner, from("telegram", "s1", "b"));

        assertEquals(List.of(1, 2, 3), batches(convId, "telegram"));
        assertEquals(List.of("a"), drained(convId, generation));
        assertEquals(List.of("as owner"), drained(convId, generation));
    }

    @Test
    void aResultAlreadySavedTakesATurnOfItsOwnBetweenASendersMessagesThoughItIsNotListed() {
        long convId = conversation(69006L);
        var announce = new QueuedMessage("[subagent result]", "telegram", "-1001", agent, true);
        long generation = busyWith(convId, from("telegram", "s1", "Hello"),
                from("telegram", "s1", "a"), announce, from("telegram", "s1", "b"));

        assertEquals(List.of("a", "b"), read(convId, "telegram").stream().map(PendingView::text).toList());
        assertEquals(List.of(1, 3), batches(convId, "telegram"));
        assertEquals(List.of("a"), drained(convId, generation));
        assertEquals(List.of("[subagent result]"), drained(convId, generation));
        assertEquals(List.of("b"), drained(convId, generation));
    }

    @Test
    void aWebLineCarriesNoBatchAndMarksEveryRequestFromChat() {
        long convId = conversation(69007L);
        busyWith(convId, fromChat("A"), fromChat("B"), fromChat("C"));

        assertEquals(Arrays.asList(null, null), batches(convId, "web"));
        assertEquals(List.of(true, true), read(convId, "web").stream().map(PendingView::fromChat).toList());
    }

    @Test
    void aVoiceLineCarriesNoBatch() {
        long convId = conversation(69008L);
        busyWith(convId, from("voice", "s1", "A"), from("voice", "s1", "B"), from("voice", "s1", "C"));

        assertEquals(Arrays.asList(null, null), batches(convId, "voice"));
        assertEquals(List.of(false, false), read(convId, "voice").stream().map(PendingView::fromChat).toList());
    }

    @Test
    void anEmptyLineListsNothing() {
        long convId = conversation(69009L);
        busyWith(convId, from("telegram", "s1", "Hello"));

        assertEquals(List.of(), read(convId, "telegram"));
    }

    // ── Cancel on a channel line (M1 D11) ──

    @Test
    void cancelFromChatTakesTheOperatorsOwnMessageAndTheTurnsCloseUpBehindIt() {
        long convId = conversation(69010L);
        busyWith(convId, from("telegram", "s1", "Hello"),
                from("telegram", "s1", "a"), fromChat("own"), from("telegram", "s1", "b"));
        long own = read(convId, "telegram").get(1).id();

        assertEquals(ItemChange.DONE, ConversationQueue.cancelFromChat(convId, own));

        assertEquals(List.of("a", "b"), read(convId, "telegram").stream().map(PendingView::text).toList());
        assertEquals(List.of(1, 1), batches(convId, "telegram"), "the sender's two messages now run as one");
        assertEquals(1, ConversationQueue.snapshot(convId, "telegram").clears());
    }

    @Test
    void cancelFromChatLeavesASendersMessageWhereItIs() {
        long convId = conversation(69011L);
        busyWith(convId, from("telegram", "s1", "Hello"), from("telegram", "s1", "a"), fromChat("own"));
        long guest = read(convId, "telegram").getFirst().id();

        assertEquals(ItemChange.NOT_FROM_CHAT, ConversationQueue.cancelFromChat(convId, guest));

        assertEquals(List.of("a", "own"), read(convId, "telegram").stream().map(PendingView::text).toList());
        assertEquals(0, ConversationQueue.snapshot(convId, "telegram").clears());
    }

    @Test
    void cancelFromChatOnAMessageThatNoLongerWaitsIsGone() {
        long convId = conversation(69012L);
        busyWith(convId, from("telegram", "s1", "Hello"), fromChat("own"));
        long own = read(convId, "telegram").getFirst().id();
        assertEquals(ItemChange.DONE, ConversationQueue.cancelFromChat(convId, own));

        assertEquals(ItemChange.GONE, ConversationQueue.cancelFromChat(convId, own));
        assertEquals(ItemChange.GONE, ConversationQueue.cancelFromChat(conversation(69013L), own), "no line at all");
    }
}
