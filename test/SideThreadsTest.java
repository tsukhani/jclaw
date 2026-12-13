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

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * JF-213: the in-memory store of each conversation's {@code /btw} thread — kept oldest first, cut to the configured
 * limit from the oldest end, dropped with its conversation, a day after its last question, and past 500 threads.
 */
class SideThreadsTest extends UnitTest {

    private final long conversation = ThreadLocalRandom.current().nextLong(1L << 40, 1L << 50);
    private final long other = conversation + 1;

    private static final Instant ASKED = Instant.parse("2026-12-05T07:35:20Z");

    @AfterEach
    void tearDown() {
        SideThreads.forget(List.of(conversation, other));
        SideThreads.forget(LongStream.rangeClosed(1, SideThreads.MAX_THREADS + 1).map(i -> other + i).boxed().toList());
        SideThreads.setTickerForTest(null);
        Tx.run(() -> ConfigService.delete(SideThreads.LIMIT_KEY));
    }

    @Test
    void aConversationWithNoSideQuestionsHasAnEmptyThread() {
        assertEquals(List.of(), SideThreads.of(conversation));
    }

    @Test
    void aThreadKeepsItsExchangesOldestFirstEachWithItsOwnId() {
        var first = ask(conversation, "What does step two do?", "It moves the data.");
        var second = ask(conversation, "When does it run?", "After the backup.");

        assertEquals(List.of(first, second), SideThreads.of(conversation));
        assertEquals("What does step two do?", first.question());
        assertEquals("It moves the data.", first.answer());
        assertNotEquals(first.id(), second.id());
    }

    @Test
    void exchangeIdsCountUpFromTheProcessesStartSoAPageOpenAcrossARestartNeverHoldsANewOne() {
        // Every id an earlier process issued is below this one's start, short of more questions than milliseconds.
        long started = ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli();

        var first = ask(conversation, "What does step two do?", "It moves the data.");
        var second = ask(conversation, "When does it run?", "After the backup.");

        assertTrue(first.id() > started, first.id() + " is not past the process's start, " + started);
        assertTrue(second.id() > first.id(), "ids count up: " + first.id() + " then " + second.id());
    }

    @Test
    void anExchangeKeepsTheTimeItsQuestionWasAskedNotTheTimeItWasAdded() {
        var askedBeforeTheModelAnswered = Instant.parse("2026-12-05T07:30:00Z");

        var exchange = SideThreads.add(SideThreads.asking(conversation), "Which file?", "app/Foo.java",
                askedBeforeTheModelAnswered);
        assertNotNull(exchange);

        assertEquals(askedBeforeTheModelAnswered, exchange.askedAt());
        assertEquals(List.of(exchange), SideThreads.of(conversation));
    }

    @Test
    void eachConversationHasAThreadOfItsOwn() {
        var mine = ask(conversation, "Mine?", "Yes.");
        var theirs = ask(other, "Theirs?", "Also yes.");

        assertEquals(List.of(mine), SideThreads.of(conversation));
        assertEquals(List.of(theirs), SideThreads.of(other));
    }

    @Test
    void forgettingAConversationDropsOnlyItsThread() {
        ask(conversation, "Mine?", "Yes.");
        var theirs = ask(other, "Theirs?", "Also yes.");

        SideThreads.forget(List.of(conversation));

        assertEquals(List.of(), SideThreads.of(conversation));
        assertEquals(List.of(theirs), SideThreads.of(other));
    }

    @Test
    void aQuestionAskedBeforeItsConversationWasForgottenKeepsNoAnswerAndTellsNoOne() {
        var asking = SideThreads.asking(conversation);
        SideThreads.forget(List.of(conversation));

        var heard = listen(() -> assertNull(SideThreads.add(asking, "Still there?", "Yes.", ASKED)));

        assertEquals(List.of(), SideThreads.of(conversation));
        assertEquals(List.of(), heard);
    }

    @Test
    void forgettingAnotherConversationLeavesAQuestionBeingAskedItsAnswer() {
        var asking = SideThreads.asking(conversation);
        SideThreads.forget(List.of(other));

        var exchange = SideThreads.add(asking, "Still there?", "Yes.", ASKED);

        assertNotNull(exchange);
        assertEquals(List.of(exchange), SideThreads.of(conversation));
    }

    @Test
    void aQuestionAskedAfterItsConversationWasForgottenKeepsItsAnswer() {
        ask(conversation, "Before?", "Yes.");
        SideThreads.forget(List.of(conversation));

        var after = ask(conversation, "After?", "Also yes.");

        assertEquals(List.of(after), SideThreads.of(conversation));
    }

    @Test
    void aQuestionAskedBeforeADismissKeepsItsAnswerWhileTheDismissedOnesStayGone() {
        ask(conversation, "Dismissed?", "Yes.");
        var asking = SideThreads.asking(conversation);

        var heard = listen(() -> SideThreads.dismiss(conversation));
        var kept = SideThreads.add(asking, "Still there?", "Yes.", ASKED);

        assertEquals(List.of(conversation), heard);
        assertNotNull(kept);
        assertEquals(List.of(kept), SideThreads.of(conversation));
    }

    @Test
    void anEndedQuestionIsNoLongerOneAForgetMarks() {
        var asking = SideThreads.asking(conversation);
        SideThreads.end(asking);
        SideThreads.forget(List.of(conversation));

        var exchange = SideThreads.add(asking, "Late?", "Yes.", ASKED);

        assertNotNull(exchange, "an ended question is out of the store's list, so a forget cannot reach it");
        assertEquals(List.of(exchange), SideThreads.of(conversation));
    }

    @Test
    void eachExchangeAddedTellsTheOpenChatPagesWhichConversationChanged() {
        var heard = listen(() -> {
            ask(conversation, "Mine?", "Yes.");
            ask(other, "Theirs?", "Also yes.");
        });

        assertEquals(List.of(conversation, other), heard);
    }

    @Test
    void forgettingTellsTheOpenChatPagesOnlyOfTheThreadsItDropped() {
        ask(conversation, "Mine?", "Yes.");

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
        IntStream.rangeClosed(1, asked).forEach(i -> ask(conversation, "q" + i, "a" + i));

        assertEquals(IntStream.rangeClosed(firstKept, asked).mapToObj(i -> "q" + i).toList(),
                SideThreads.of(conversation).stream().map(SideThreads.Exchange::question).toList());
        assertEquals(kept, SideThreads.of(conversation).size());
    }

    @Test
    void aLoweredLimitShortensWhatAThreadAlreadyHolds() {
        IntStream.rangeClosed(1, 5).forEach(i -> ask(conversation, "q" + i, "a" + i));

        Tx.run(() -> ConfigService.set(SideThreads.LIMIT_KEY, "2"));

        assertEquals(List.of("q4", "q5"),
                SideThreads.of(conversation).stream().map(SideThreads.Exchange::question).toList());
    }

    @Test
    void exchangesALoweredLimitDroppedStayGoneWhenTheLimitIsRaisedAgain() {
        IntStream.rangeClosed(1, 5).forEach(i -> ask(conversation, "q" + i, "a" + i));
        Tx.run(() -> ConfigService.set(SideThreads.LIMIT_KEY, "2"));
        SideThreads.of(conversation);

        Tx.run(() -> ConfigService.set(SideThreads.LIMIT_KEY, "20"));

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
    void aThreadEndsADayAfterItsLastExchangeHoweverOftenItIsRead() {
        var now = new AtomicLong(System.nanoTime());
        SideThreads.setTickerForTest(now::get);
        long day = SideThreads.IDLE.toNanos();
        var asked = ask(conversation, "Still there?", "Yes.");

        now.addAndGet(day - 1);
        assertEquals(List.of(asked), SideThreads.of(conversation), "a nanosecond short of a day, it stays");
        now.addAndGet(1);
        assertEquals(List.of(), SideThreads.of(conversation), "a day after the question, the read did not keep it");
    }

    @Test
    void aNewExchangeStartsTheDayAgain() {
        var now = new AtomicLong(System.nanoTime());
        SideThreads.setTickerForTest(now::get);
        long day = SideThreads.IDLE.toNanos();
        var first = ask(conversation, "Still there?", "Yes.");
        now.addAndGet(day - 1);
        var second = ask(conversation, "And now?", "Still yes.");

        now.addAndGet(day - 1);
        assertEquals(List.of(first, second), SideThreads.of(conversation), "a nanosecond short of a day since the last");
        now.addAndGet(1);
        assertEquals(List.of(), SideThreads.of(conversation), "a day since the last question");
    }

    @Test
    void aQuestionAddedADayAfterTheLastWithNoReadBetweenStartsAFreshThread() {
        var now = new AtomicLong(System.nanoTime());
        SideThreads.setTickerForTest(now::get);
        ask(conversation, "Still there?", "Yes.");

        // The day ends while the next question's model call runs, after the read that started it.
        now.addAndGet(SideThreads.IDLE.toNanos());
        var second = ask(conversation, "And now?", "Still yes.");

        assertEquals(List.of(second), SideThreads.of(conversation), "the expired exchange did not come back");
    }

    @Test
    void pastFiveHundredThreadsTheLeastRecentlyUsedIsDropped() {
        var held = LongStream.rangeClosed(1, SideThreads.MAX_THREADS)
                .mapToObj(i -> ask(other + i, "q" + i, "a" + i)).toList();
        assertEquals(List.of(held.getFirst()), SideThreads.of(other + 1), "all 500 are kept; reading the first uses it");

        var newest = ask(other + SideThreads.MAX_THREADS + 1, "q501", "a501");

        assertEquals(List.of(), SideThreads.of(other + 2), "the second was the least recently used");
        assertEquals(List.of(held.getFirst()), SideThreads.of(other + 1));
        assertEquals(List.of(held.get(2)), SideThreads.of(other + 3));
        assertEquals(List.of(newest), SideThreads.of(other + SideThreads.MAX_THREADS + 1));
    }

    @Test
    void aContinuedExchangeStaysInItsThreadMarkedWithItsSideAndTheOthersStayUnmarked() {
        var first = ask(conversation, "How many guests wrote in?", "Fourteen.");
        var second = ask(conversation, "Which file are you editing?", "None yet.");

        assertTrue(SideThreads.continued(conversation, second.id(), 9306L));

        assertEquals(List.of(first, withSide(second, 9306L)), SideThreads.of(conversation));
        assertEquals(withSide(second, 9306L), SideThreads.exchange(conversation, second.id()));
        assertEquals(first, SideThreads.exchange(conversation, first.id()));
        assertNull(first.sideId());
    }

    @Test
    void anExchangeTheThreadDoesNotHoldIsNeitherFoundNorMarked() {
        var held = ask(conversation, "Which file are you editing?", "None yet.");

        assertFalse(SideThreads.continued(conversation, held.id() + 1, 9306L));
        assertFalse(SideThreads.continued(other, held.id(), 9306L), "another conversation's thread holds none of it");

        assertNull(SideThreads.exchange(conversation, held.id() + 1));
        assertNull(SideThreads.exchange(other, held.id()));
        assertEquals(List.of(held), SideThreads.of(conversation));
    }

    @Test
    void anExchangeOfAThreadADayIdleIsNeitherFoundNorMarked() {
        var now = new AtomicLong(System.nanoTime());
        SideThreads.setTickerForTest(now::get);
        var held = ask(conversation, "Which file are you editing?", "None yet.");
        now.addAndGet(SideThreads.IDLE.toNanos());

        assertFalse(SideThreads.continued(conversation, held.id(), 9306L));
        assertNull(SideThreads.exchange(conversation, held.id()));
    }

    @Test
    void markingAnExchangeTellsTheOpenChatPagesOfItsThreadAndAMarkThatMissesTellsNoOne() {
        var held = ask(conversation, "Which file are you editing?", "None yet.");

        var heard = listen(() -> {
            SideThreads.continued(conversation, held.id(), 9306L);
            SideThreads.continued(other, held.id(), 9306L);
        });

        assertEquals(List.of(conversation), heard);
    }

    @Test
    void deletingSidesUnmarksEachExchangeContinuedAsOneInEveryThreadAndNoOther() {
        // Never continued, as most are, and ahead of the marked ones, so the walk meets an exchange with no side first.
        var plain = ask(conversation, "Who wrote in?", "Fourteen guests.");
        var mine = ask(conversation, "Which file are you editing?", "None yet.");
        var kept = ask(conversation, "How many guests wrote in?", "Fourteen.");
        var theirs = ask(other, "Which bot?", "The bookings bot.");
        SideThreads.continued(conversation, mine.id(), 9306L);
        SideThreads.continued(conversation, kept.id(), 9307L);
        SideThreads.continued(other, theirs.id(), 9308L);

        var heard = listen(() -> SideThreads.sidesDeleted(List.of(9306L, 9308L, 1L)));

        assertEquals(List.of(plain, mine, withSide(kept, 9307L)), SideThreads.of(conversation));
        assertEquals(List.of(theirs), SideThreads.of(other));
        assertEquals(List.of(conversation, other), heard);
    }

    @Test
    void deletingConversationsNoExchangeWasContinuedAsTellsNoOne() {
        var held = ask(conversation, "Which file are you editing?", "None yet.");
        SideThreads.continued(conversation, held.id(), 9306L);

        var heard = listen(() -> SideThreads.sidesDeleted(List.of(9307L)));

        assertEquals(List.of(), heard);
        assertEquals(List.of(withSide(held, 9306L)), SideThreads.of(conversation));
    }

    private static SideThreads.Exchange withSide(SideThreads.Exchange exchange, Long sideId) {
        return new SideThreads.Exchange(exchange.id(), exchange.question(), exchange.answer(), exchange.askedAt(), sideId);
    }

    private static SideThreads.Exchange ask(long conversationId, String question, String answer) {
        var exchange = SideThreads.add(SideThreads.asking(conversationId), question, answer, ASKED);
        assertNotNull(exchange);
        return exchange;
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
