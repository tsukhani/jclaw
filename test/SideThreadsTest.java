import com.github.benmanes.caffeine.cache.Ticker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;
import services.ConfigService;
import services.NotificationBus;
import services.SideThreads;
import services.Tx;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

/**
 * JF-213: the in-memory store of each conversation's {@code /btw} thread — kept oldest first, cut to the configured
 * limit from the oldest end, dropped with its conversation and after a day unused.
 */
class SideThreadsTest extends UnitTest {

    private final long conversation = ThreadLocalRandom.current().nextLong(1L << 40, 1L << 50);
    private final long other = conversation + 1;

    @AfterEach
    void tearDown() {
        SideThreads.forget(List.of(conversation, other));
        SideThreads.setTickerForTest(null);
        Tx.run(() -> ConfigService.delete(SideThreads.LIMIT_KEY));
    }

    @Test
    void aConversationWithNoSideQuestionsHasAnEmptyThread() {
        assertEquals(List.of(), SideThreads.of(conversation));
    }

    @Test
    void aThreadKeepsItsExchangesOldestFirstEachWithItsOwnId() {
        var first = SideThreads.add(conversation, "What does step two do?", "It moves the data.");
        var second = SideThreads.add(conversation, "When does it run?", "After the backup.");

        assertEquals(List.of(first, second), SideThreads.of(conversation));
        assertEquals("What does step two do?", first.question());
        assertEquals("It moves the data.", first.answer());
        assertNotEquals(first.id(), second.id());
    }

    @Test
    void eachConversationHasAThreadOfItsOwn() {
        var mine = SideThreads.add(conversation, "Mine?", "Yes.");
        var theirs = SideThreads.add(other, "Theirs?", "Also yes.");

        assertEquals(List.of(mine), SideThreads.of(conversation));
        assertEquals(List.of(theirs), SideThreads.of(other));
    }

    @Test
    void forgettingAConversationDropsOnlyItsThread() {
        SideThreads.add(conversation, "Mine?", "Yes.");
        var theirs = SideThreads.add(other, "Theirs?", "Also yes.");

        SideThreads.forget(List.of(conversation));

        assertEquals(List.of(), SideThreads.of(conversation));
        assertEquals(List.of(theirs), SideThreads.of(other));
    }

    @Test
    void eachExchangeAddedTellsTheOpenChatPagesWhichConversationChanged() {
        var heard = listen(() -> {
            SideThreads.add(conversation, "Mine?", "Yes.");
            SideThreads.add(other, "Theirs?", "Also yes.");
        });

        assertEquals(List.of(conversation, other), heard);
    }

    @Test
    void forgettingTellsTheOpenChatPagesOnlyOfTheThreadsItDropped() {
        SideThreads.add(conversation, "Mine?", "Yes.");

        var heard = listen(() -> SideThreads.forget(List.of(conversation, other)));

        assertEquals(List.of(conversation), heard);
    }

    @Test
    void forgettingAConversationWithNoThreadTellsNoOne() {
        var heard = listen(() -> SideThreads.forget(List.of(conversation)));

        assertEquals(List.of(), heard);
    }

    @ParameterizedTest(name = "limit {0}: {1} asked keeps {2}, from question {3}")
    @CsvSource(nullValues = "-", value = {
            "-,  20, 20, 1",
            "-,  21, 20, 2",
            "1,  1,  1,  1",
            "1,  2,  1,  2",
            "50, 50, 50, 1",
            "50, 51, 50, 2",
    })
    void aThreadKeepsTheConfiguredNumberOfExchangesDroppingTheOldest(String limit, int asked, int kept,
                                                                     int firstKept) {
        if (limit != null) Tx.run(() -> ConfigService.set(SideThreads.LIMIT_KEY, limit));
        IntStream.rangeClosed(1, asked).forEach(i -> SideThreads.add(conversation, "q" + i, "a" + i));

        assertEquals(IntStream.rangeClosed(firstKept, asked).mapToObj(i -> "q" + i).toList(),
                SideThreads.of(conversation).stream().map(SideThreads.Exchange::question).toList());
        assertEquals(kept, SideThreads.of(conversation).size());
    }

    @Test
    void aLoweredLimitShortensWhatAThreadAlreadyHolds() {
        IntStream.rangeClosed(1, 5).forEach(i -> SideThreads.add(conversation, "q" + i, "a" + i));

        Tx.run(() -> ConfigService.set(SideThreads.LIMIT_KEY, "2"));

        assertEquals(List.of("q4", "q5"),
                SideThreads.of(conversation).stream().map(SideThreads.Exchange::question).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "51", "-3", "twenty", ""})
    void aStoredLimitOutsideOneToFiftyReadsAsTwenty(String stored) {
        Tx.run(() -> ConfigService.set(SideThreads.LIMIT_KEY, stored));

        assertEquals(20, SideThreads.limit());
    }

    @Test
    void aStoredLimitWithSpacesAroundItIsTheNumber() {
        Tx.run(() -> ConfigService.set(SideThreads.LIMIT_KEY, " 7 "));

        assertEquals(7, SideThreads.limit());
    }

    @ParameterizedTest(name = "[{0}] is {1}")
    @CsvSource(nullValues = "-", value = {
            "1,      -",
            "20,     -",
            "50,     -",
            "' 7 ',  -",
            "0,      chat.btw.threadLimit must be a whole number of exchanges from 1 to 50.",
            "51,     chat.btw.threadLimit must be a whole number of exchanges from 1 to 50.",
            "2.5,    chat.btw.threadLimit must be a whole number of exchanges from 1 to 50.",
            "twenty, chat.btw.threadLimit must be a whole number of exchanges from 1 to 50.",
            "'',     chat.btw.threadLimit must be a whole number of exchanges from 1 to 50.",
    })
    void settingsAcceptAWholeNumberFromOneToFiftyAndRefuseAnythingElse(String value, String refusal) {
        assertEquals(refusal, ConfigService.rejectionFor(SideThreads.LIMIT_KEY, value));
    }

    @Test
    void aThreadUnusedForADayIsDroppedAndEachReadOrWriteRestartsTheDay() {
        var now = new AtomicLong(System.nanoTime());
        Ticker clock = now::get;
        SideThreads.setTickerForTest(clock);
        long day = SideThreads.IDLE.toNanos();
        var asked = SideThreads.add(conversation, "Still there?", "Yes.");

        now.addAndGet(day - 1);
        assertEquals(List.of(asked), SideThreads.of(conversation), "a nanosecond short of a day, it stays");
        now.addAndGet(day - 1);
        assertEquals(List.of(asked), SideThreads.of(conversation), "the read a day ago started the day again");
        now.addAndGet(day);
        assertEquals(List.of(), SideThreads.of(conversation), "a whole day unused, it is gone");
    }

    /** The conversations {@code action} told the chat pages about, in order; other classes' events are left out. */
    private List<Long> listen(Runnable action) {
        var heard = new CopyOnWriteArrayList<Long>();
        var mine = Set.of(conversation, other);
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_BTW.equals(type) && data.get("conversationId") instanceof Long id
                    && mine.contains(id)) {
                heard.add(id);
            }
        });
        try {
            action.run();
        } finally {
            unsubscribe.run();
        }
        return List.copyOf(heard);
    }
}
