import channels.QuotedReply;
import com.google.gson.JsonObject;
import llm.routing.ModelRouter;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import models.Agent;
import models.Conversation;
import models.ConversationTopic;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationOutline;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTopics;
import services.ConversationTopics.Heading;
import services.ConversationTopics.ReloadStep;
import services.ConversationTopics.Unavailable;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * The outline's topic headings (JF-691): when a part of a conversation closes (M1 D32), what the summary model is sent
 * (D31) and by which model (D30), how its answer becomes a new topic or extends the last one (D33), and what is left when
 * the model cannot answer. The models are {@link TopicModelStub}'s, on a loopback server of the class's own.
 */
class ConversationTopicsTest extends UnitTest {

    private static final String NO_LAST_TOPIC =
            "There is no last topic: these are the conversation's first exchanges, so they start a new topic.";
    private static final String NO_TOPIC_TO_CONTINUE = "There is no last topic to continue: these exchanges start a new topic.";
    private static final String FOLDED = "Earlier messages (not summarized)";
    private static final String FOLDED_BY = "jclaw";

    private TopicModelStub stub;
    private final List<Long> conversations = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        stub = new TopicModelStub();
        ConversationTopics.install();
    }

    @AfterEach
    void tearDown() {
        try {
            for (var id : conversations) {
                awaitSummary(id);
                ConversationQueue.forgetForTest(id);
                ConversationTopics.forget(id);
            }
        } finally {
            stub.close();
        }
    }

    // ─── When a part closes (D32) ─────────────────────────────────────

    @Test
    void fiveEndedExchangesBecomeATopicTheCompactionModelNamesAndItsTokensAreRecorded() {
        var seeded = seed(this::withCompactionModel, recent(), 5);

        var logged = EventLogger.captureMatchingForTest(e -> "outline".equals(e.category())
                && seeded.agentName().equals(e.agentId()), _ -> {
            assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
            awaitSummary(seeded.conversationId());
        });

        assertEquals(0, stub.requests(stub.own).size(), "the conversation's own model is sent nothing");
        assertEquals(List.of(stub.model(stub.compaction)),
                stub.requests(stub.compaction).stream().map(r -> r.get("model").getAsString()).toList());
        assertEquals(List.of(ConversationTopics.INSTRUCTIONS), stub.contents(stub.compaction, 0));
        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 5)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.compaction)), topics(seeded.conversationId()));
        assertEquals(List.of("INFO Outlined 5 exchanges of conversation %d as a new topic via %s/%s in N ms (412 prompt and 17 completion tokens)"
                        .formatted(seeded.conversationId(), stub.compaction, stub.model(stub.compaction))),
                logged.stream().map(e -> e.level() + " " + e.message().replaceAll("in \\d+ ms", "in N ms")).toList());
    }

    @Test
    void fourEndedExchangesWaitForTenQuietMinutesFromTheLastRow() {
        var start = recent();
        var seeded = seed(this::withCompactionModel, start, 4);
        var lastRow = start.plusSeconds(7);

        boolean early = AppClock.callWith(Clock.fixed(lastRow.plus(ConversationTopics.QUIET).minusSeconds(1), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true));
        assertFalse(early);
        assertEquals(0, stub.requests(stub.compaction).size());

        boolean quiet = AppClock.callWith(Clock.fixed(lastRow.plus(ConversationTopics.QUIET), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertTrue(quiet);
        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 4)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(4), stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void oneQuietExchangeIsNoPartButTwoAre() {
        var seeded = seed(this::withCompactionModel, longAgo(), 1);

        assertFalse(ConversationTopics.nudge(seeded.conversationId(), true));
        assertEquals(0, stub.requests(stub.compaction).size());

        var second = append(seeded.conversationId(), longAgo().plusSeconds(60), 2);
        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 2)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(topic("A topic", second, stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void tenQuietMinutesAfterATurnEndsCloseAPartOfTwoWithNoOutlineRead() {
        var start = recent();
        var seeded = seed(this::withCompactionModel, start, 2);
        var lastRow = start.plusSeconds(3);
        assertFalse(ConversationTopics.nudge(seeded.conversationId(), true), "two exchanges a minute old are no part yet");

        endATurn(seeded);
        assertTrue(AppClock.callWith(Clock.fixed(lastRow.plus(ConversationTopics.QUIET).minusSeconds(1), ZoneOffset.UTC),
                () -> ConversationTopics.runQuietCheckForTest(seeded.conversationId())), "the turn's end armed a quiet check");
        assertEquals(0, stub.requests(stub.compaction).size());
        assertEquals(List.of(), topics(seeded.conversationId()));

        endATurn(seeded);
        assertTrue(AppClock.callWith(Clock.fixed(lastRow.plus(ConversationTopics.QUIET), ZoneOffset.UTC),
                () -> ConversationTopics.runQuietCheckForTest(seeded.conversationId())));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 2)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(2), stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void aChatsReadArmsTheQuietCheckThatClosesAPartOfTwoThoughNoTurnEnds() {
        var start = recent();
        var seeded = seed(this::withCompactionModel, start, 1);
        var readAt = start.plus(Duration.ofMinutes(3));
        assertFalse(AppClock.callWith(Clock.fixed(readAt, ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "one exchange is no part to wait for");

        var lastRow = start.plusSeconds(3);
        long second = append(seeded.conversationId(), start.plusSeconds(2), 2);
        assertFalse(AppClock.callWith(Clock.fixed(readAt, ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        var dueIn = ConversationTopics.quietCheckDueInForTest(seeded.conversationId());
        var quietLeft = Duration.between(readAt, lastRow.plus(ConversationTopics.QUIET));
        assertTrue(dueIn != null && dueIn.compareTo(quietLeft) > 0 && dueIn.compareTo(quietLeft.plusSeconds(5)) <= 0,
                "the check runs 5 s past the quiet minutes left, not " + dueIn);
        assertEquals(0, stub.requests(stub.compaction).size());

        assertTrue(AppClock.callWith(Clock.fixed(lastRow.plus(ConversationTopics.QUIET), ZoneOffset.UTC),
                () -> ConversationTopics.runQuietCheckForTest(seeded.conversationId())), "the read armed the check");
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 2)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(topic("A topic", second, stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void aTurnsEndArmsNoCheckForAConversationNeitherShownNorKnownToHaveTopics() {
        var unknown = seed(this::withCompactionModel, longAgo(), 6);
        var outlined = seed(this::withCompactionModel, recent(), 6);
        Tx.run(() -> storeTopic(outlined.conversationId(), "Webhook outage", outlined.lastIdOf(5)));

        endATurn(unknown);
        assertFalse(ConversationTopics.runQuietCheckForTest(unknown.conversationId()));
        assertEquals(0, stub.requests(stub.compaction).size());

        assertFalse(ConversationTopics.nudge(outlined.conversationId(), false), "one exchange after its topic is no part");
        endATurn(outlined);
        assertTrue(ConversationTopics.runQuietCheckForTest(outlined.conversationId()), "reading its topics made it known");
    }

    @Test
    void aShownOutlineIsRememberedForTheLast200ConversationsShown() {
        var dropped = seed(this::withCompactionModel, recent(), 1);
        var kept = seed(this::withCompactionModel, recent(), 1);
        assertFalse(ConversationTopics.nudge(dropped.conversationId(), true));
        assertFalse(ConversationTopics.nudge(kept.conversationId(), true));
        LongStream.range(1, 200).forEach(other -> {
            conversations.add(-other);
            assertFalse(ConversationTopics.nudge(-other, true), "no conversation " + -other);
        });
        IntStream.rangeClosed(2, 5).forEach(n -> {
            append(dropped.conversationId(), recent().plusSeconds(2L * n), n);
            append(kept.conversationId(), recent().plusSeconds(2L * n), n);
        });

        assertFalse(ConversationTopics.nudge(dropped.conversationId(), false), "the 201st shown is forgotten");
        assertTrue(ConversationTopics.nudge(kept.conversationId(), false), "the 200th shown is still known");
        awaitSummary(kept.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 5)), stub.contents(stub.compaction, 1));
    }

    @Test
    void aReplyStillRunningIsLeftOutAndItsEndClosesThePart() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        var agent = Tx.run(() -> (Agent) Agent.findById(seeded.agentId()));
        assertTrue(ConversationQueue.tryAcquire(seeded.conversationId(),
                new ConversationQueue.QueuedMessage("Prompt 5", "web", "outline", agent)));

        assertFalse(ConversationTopics.nudge(seeded.conversationId(), true), "four have ended while the fifth runs");
        assertEquals(0, stub.requests(stub.compaction).size());

        // The queue going idle is the turn's end on the bus, which the listener answers.
        ConversationQueue.releaseOwnership(seeded.conversationId());
        AwaitFixture.await().untilAsserted(() -> assertEquals(
                List.of(topic("A topic", seeded.lastIdOf(5), stub.compaction)), topics(seeded.conversationId()),
                "the turn's end on the bus summarized the part"));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 5)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void aConversationNoChatHasShownIsLeftAloneUntilOneDoes() {
        var seeded = seed(this::withCompactionModel, longAgo(), 6);

        assertFalse(ConversationTopics.nudge(seeded.conversationId(), false));
        assertEquals(0, stub.requests(stub.compaction).size());
        assertEquals(List.of(), topics(seeded.conversationId()));

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());
        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 5)), stub.contents(stub.compaction, 1),
                "the sixth waits for four more, or for quiet minutes with another");
    }

    // ─── Backfill and the running topic (D32, D33) ─────────────────────

    @Test
    void aBackfillSendsFiveExchangesACallAndAPartThatContinuesExtendsTheLastTopic() {
        var seeded = seed(this::withCompactionModel, longAgo(), 12);
        stub.answer(stub.compaction,
                "{\"continues\": false, \"heading\": \"Telegram webhook outage\"}",
                "{\"continues\": true, \"heading\": \"Telegram webhook outage and the token\"}",
                "{\"continues\": false, \"heading\": \"Drafting the FAQ\"}");

        var announced = new CopyOnWriteArrayList<Object>();
        var ended = new CompletableFuture<Void>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_OUTLINE.equals(type)
                    && Long.valueOf(seeded.conversationId()).equals(data.get("conversationId"))) {
                announced.add(data.get("summarizing"));
                if (Boolean.FALSE.equals(data.get("summarizing"))) ended.complete(null);
            }
        });
        try {
            assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
            awaitSummary(seeded.conversationId());
            // The run's future completes before its end is announced, and the bus delivers on a thread of its own.
            ended.orTimeout(30, TimeUnit.SECONDS).join();
        } finally {
            unsubscribe.run();
        }

        assertEquals(List.of(true, true, true, true, false), announced, "the start, each stored part, and the end");
        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 5),
                        "The last topic's heading: Telegram webhook outage" + exchanges(6, 10),
                        "The last topic's heading: Telegram webhook outage and the token" + exchanges(11, 12)),
                stub.contents(stub.compaction, 1));
        assertEquals(List.of(topic("Telegram webhook outage and the token", seeded.lastIdOf(10), stub.compaction),
                topic("Drafting the FAQ", seeded.lastIdOf(12), stub.compaction)), topics(seeded.conversationId()));

        assertFalse(ConversationTopics.nudge(seeded.conversationId(), true), "nothing is left to summarize");
        assertEquals(3, stub.requests(stub.compaction).size());
    }

    @Test
    void aPartAfterALastTopicWhoseRowsWereAllDeletedStartsATopicAndRewritesNoHeading() {
        var start = recent();
        var seeded = seed(this::withCompactionModel, start, 10);
        Tx.run(() -> storeTopic(seeded.conversationId(), "Webhook outage", seeded.lastIdOf(5)));
        Tx.run(() -> storeTopic(seeded.conversationId(), "Token rotation", seeded.lastIdOf(10)));
        Tx.run(() -> Message.delete("conversation.id = ?1 AND id > ?2", seeded.conversationId(), seeded.lastIdOf(5)));
        long lastReply = 0;
        for (int n = 11; n <= 15; n++) lastReply = append(seeded.conversationId(), start.plusSeconds(30L + 2L * n), n);
        stub.answer(stub.compaction, "{\"continues\": true, \"heading\": \"Webhook outage and its fix\"}");

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of("There is no last topic to continue: these exchanges start a new topic." + exchanges(11, 15)),
                stub.contents(stub.compaction, 1));
        assertEquals(List.of(new StoredTopic("Webhook outage", seeded.lastIdOf(5), "seeded"),
                new StoredTopic("Token rotation", seeded.lastIdOf(10), "seeded"),
                topic("Webhook outage and its fix", lastReply, stub.compaction)), topics(seeded.conversationId()));
        assertEquals(List.of("Webhook outage", "Webhook outage and its fix"), Tx.run(() -> ConversationOutline.of(
                Conversation.findById(seeded.conversationId())).topics().stream().map(ConversationOutline.Topic::heading).toList()));
    }

    @Test
    void aFirstPartAnsweredAsContinuingStillStartsATopic() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        stub.answer(stub.compaction, "{\"continues\": true, \"heading\": \"Rotating the bot token\"}");

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(topic("Rotating the bot token", seeded.lastIdOf(5), stub.compaction)),
                topics(seeded.conversationId()));
    }

    // ─── A backlog's bound ─────────────────────────────────────────────

    @Test
    void aBacklogOfTenPartsIsReadFiveExchangesACallWithNothingFolded() {
        var seeded = seed(this::withCompactionModel, longAgo(), 50);

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(fives(NO_LAST_TOPIC, 1, 50), stub.contents(stub.compaction, 1));
        assertEquals(defaultTopics(seeded, 1, 50), topics(seeded.conversationId()));
    }

    @Test
    void oneExchangePastTenPartsIsFoldedAloneAndTheNewestTenPartsAreRead() {
        var seeded = seed(this::withCompactionModel, longAgo(), 51);

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(fives(NO_TOPIC_TO_CONTINUE, 2, 51), stub.contents(stub.compaction, 1));
        var stored = new ArrayList<>(List.of(new StoredTopic(FOLDED, seeded.lastIdOf(1), FOLDED_BY)));
        stored.addAll(defaultTopics(seeded, 2, 51));
        assertEquals(stored, topics(seeded.conversationId()));
    }

    @Test
    void aBacklogOfElevenPartsFoldsTheOldestUnderAHeadingNoModelWritesOrContinues() {
        var start = longAgo();
        var seeded = seed(this::withCompactionModel, start, 55);
        stub.answer(stub.compaction, "{\"continues\": true, \"heading\": \"Rotating the bot token\"}");

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        var sent = new ArrayList<>(fives(NO_TOPIC_TO_CONTINUE, 6, 55));
        sent.set(1, "The last topic's heading: Rotating the bot token" + exchanges(11, 15));
        assertEquals(sent, stub.contents(stub.compaction, 1));
        var stored = new ArrayList<>(List.of(new StoredTopic(FOLDED, seeded.lastIdOf(5), FOLDED_BY),
                topic("Rotating the bot token", seeded.lastIdOf(10), stub.compaction)));
        stored.addAll(defaultTopics(seeded, 11, 55));
        assertEquals(stored, topics(seeded.conversationId()));

        var outline = Tx.run(() -> ConversationOutline.of(Conversation.findById(seeded.conversationId())));
        var shown = new ArrayList<>(List.of(FOLDED + " 1-10", "Rotating the bot token 11-20"));
        for (int row = 21; row < 110; row += 10) shown.add("A topic " + row + "-" + (row + 9));
        assertEquals(shown, outline.topics().stream().map(t -> t.heading() + " " + t.from() + "-" + t.to()).toList());
        var prompts = IntStream.rangeClosed(1, 55).mapToObj(n -> "Prompt " + n).toList();
        assertEquals(prompts, outline.prompts().stream().map(ConversationOutline.Prompt::line).toList());

        long lastReply = 0;
        for (int n = 56; n <= 60; n++) lastReply = append(seeded.conversationId(), start.plusSeconds(200L + 2L * n), n);
        assertTrue(ConversationTopics.nudge(seeded.conversationId(), false));
        awaitSummary(seeded.conversationId());

        assertEquals(11, stub.requests(stub.compaction).size(), "the exchanges after the backlog are one part");
        assertEquals("The last topic's heading: A topic" + exchanges(56, 60), stub.contents(stub.compaction, 1).getLast());
        assertEquals(topic("A topic", lastReply, stub.compaction), topics(seeded.conversationId()).getLast());
    }

    @Test
    void aBacklogOfManyTimesTenPartsAfterATopicCallsTheModelTenTimes() {
        var seeded = seed(this::withCompactionModel, longAgo(), 402);
        Tx.run(() -> storeTopic(seeded.conversationId(), "Webhook outage", seeded.lastIdOf(3)));

        var logged = EventLogger.captureMatchingForTest(e -> "outline".equals(e.category())
                && seeded.agentName().equals(e.agentId()), _ -> {
            assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
            awaitSummary(seeded.conversationId());
        });

        assertEquals(fives(NO_TOPIC_TO_CONTINUE, 353, 402), stub.contents(stub.compaction, 1));
        var stored = new ArrayList<>(List.of(new StoredTopic("Webhook outage", seeded.lastIdOf(3), "seeded"),
                new StoredTopic(FOLDED, seeded.lastIdOf(352), FOLDED_BY)));
        stored.addAll(defaultTopics(seeded, 353, 402));
        assertEquals(stored, topics(seeded.conversationId()));
        var lines = new ArrayList<String>();
        lines.add("INFO Outlined 349 exchanges of conversation %d as one topic of earlier messages with no model call, leaving the newest 50 to its model"
                .formatted(seeded.conversationId()));
        IntStream.range(0, 10).forEach(_ -> lines.add(
                "INFO Outlined 5 exchanges of conversation %d as a new topic via %s/%s in N ms (412 prompt and 17 completion tokens)"
                        .formatted(seeded.conversationId(), stub.compaction, stub.model(stub.compaction))));
        assertEquals(lines, logged.stream().map(e -> e.level() + " " + e.message().replaceAll("in \\d+ ms", "in N ms")).toList());
    }

    @Test
    void aFoldStaysWhenItsFirstPartNamesNoHeadingAndTheRetryStillStartsATopicOfItsOwn() {
        var start = longAgo();
        var seeded = seed(this::withCompactionModel, start, 55);
        stub.answer(stub.compaction, "\n");
        Consumer<Integer> askAt = hour -> AppClock.runWith(Clock.fixed(start.plus(Duration.ofHours(hour)), ZoneOffset.UTC),
                () -> {
                    assertTrue(ConversationTopics.nudge(seeded.conversationId(), true), "a part is due at hour " + hour);
                    awaitSummary(seeded.conversationId());
                });

        askAt.accept(1);
        assertEquals(List.of(new StoredTopic(FOLDED, seeded.lastIdOf(5), FOLDED_BY)), topics(seeded.conversationId()));
        askAt.accept(2);

        var sent = new ArrayList<>(List.of(NO_TOPIC_TO_CONTINUE + exchanges(6, 10)));
        sent.addAll(fives(NO_TOPIC_TO_CONTINUE, 6, 55));
        assertEquals(sent, stub.contents(stub.compaction, 1));
        var stored = new ArrayList<>(List.of(new StoredTopic(FOLDED, seeded.lastIdOf(5), FOLDED_BY)));
        stored.addAll(defaultTopics(seeded, 6, 55));
        assertEquals(stored, topics(seeded.conversationId()));
    }

    // ─── After a restart ───────────────────────────────────────────────

    @Test
    void aConversationWithTopicsIsOutlinedAtItsNextTurnsEndAfterARestartThoughNoChatShowsIt() {
        var start = recent();
        var seeded = seed(this::withCompactionModel, start, 5);
        Tx.run(() -> storeTopic(seeded.conversationId(), "Webhook outage", seeded.lastIdOf(5)));
        restart(() -> {});
        long lastReply = 0;
        for (int n = 6; n <= 10; n++) lastReply = append(seeded.conversationId(), start.plusSeconds(2L * n), n);

        awaitSummaryStartedBy(seeded.conversationId(), () -> {
            endATurn(seeded);
            assertNotNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "its turn's end armed a quiet check");
        });
        awaitSummary(seeded.conversationId());

        assertEquals(List.of("The last topic's heading: Webhook outage" + exchanges(6, 10)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(new StoredTopic("Webhook outage", seeded.lastIdOf(5), "seeded"),
                topic("A topic", lastReply, stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void aTurnThatEndsBeforeTheStartsReloadIsDoneIsAnsweredOnceItIs() {
        var seeded = seed(this::withCompactionModel, recent(), 10);
        Tx.run(() -> storeTopic(seeded.conversationId(), "Webhook outage", seeded.lastIdOf(5)));

        awaitSummaryStartedBy(seeded.conversationId(), () -> {
            restart(() -> endATurn(seeded));
            assertNotNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the reload armed a quiet check");
        });
        awaitSummary(seeded.conversationId());

        assertEquals(List.of("The last topic's heading: Webhook outage" + exchanges(6, 10)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(new StoredTopic("Webhook outage", seeded.lastIdOf(5), "seeded"),
                topic("A topic", seeded.lastIdOf(10), stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void aTurnsEndHeardInTheReloadButKeptOnlyOnceItIsDoneIsAnsweredByItsListener() {
        var seeded = seedAPartAfterATopic();
        try (var held = new HeldReload(ReloadStep.END_HEARD)) {
            awaitSummaryStartedBy(seeded.conversationId(), () -> {
                restart(() -> held.endATurnUpTo(ReloadStep.END_HEARD, seeded));
                assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the reload was told of no end");

                held.letTheTurnGoOnFrom(ReloadStep.END_HEARD);
                assertNotNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the listener answered it");
            });
        }
        assertThePartWasSummarizedOnce(seeded);
    }

    @Test
    void aTurnsEndTheReloadAnsweredIsNotAnsweredAgainByItsListener() {
        var seeded = seedAPartAfterATopic();
        try (var held = new HeldReload(ReloadStep.END_KEPT)) {
            awaitSummaryStartedBy(seeded.conversationId(),
                    () -> restart(() -> held.endATurnUpTo(ReloadStep.END_KEPT, seeded)));
            takeTheQuietCheckTheAnswerArmed(seeded);

            held.letTheTurnGoOnFrom(ReloadStep.END_KEPT);

            assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the listener answered it again");
        }
        assertThePartWasSummarizedOnce(seeded);
    }

    @Test
    void aTurnsEndItsListenerAnsweredIsNotAnsweredAgainByTheReload() {
        var seeded = seedAPartAfterATopic();
        try (var held = new HeldReload(ReloadStep.END_KEPT, ReloadStep.RELOAD_ENDED)) {
            var reloaded = ConversationTopics.restartForTest(() -> held.endATurnUpTo(ReloadStep.END_KEPT, seeded));
            held.awaitReached(ReloadStep.RELOAD_ENDED);
            awaitSummaryStartedBy(seeded.conversationId(), () -> held.letTheTurnGoOnFrom(ReloadStep.END_KEPT));
            takeTheQuietCheckTheAnswerArmed(seeded);

            held.release(ReloadStep.RELOAD_ENDED);
            reloaded.orTimeout(30, TimeUnit.SECONDS).join();

            assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the reload answered it again");
        }
        assertThePartWasSummarizedOnce(seeded);
    }

    @Test
    void aTurnThatEndsAsTheReloadIsDoneButHasAnsweredNoneIsAnswered() {
        var seeded = seedAPartAfterATopic();
        try (var held = new HeldReload(ReloadStep.RELOAD_ENDED)) {
            var reloaded = ConversationTopics.restartForTest(() -> {});
            held.awaitReached(ReloadStep.RELOAD_ENDED);
            awaitSummaryStartedBy(seeded.conversationId(), () -> {
                endATurn(seeded);
                held.release(ReloadStep.RELOAD_ENDED);
                reloaded.orTimeout(30, TimeUnit.SECONDS).join();
                assertNotNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the turn's end was answered");
            });
        }
        assertThePartWasSummarizedOnce(seeded);
    }

    @Test
    void aTurnsEndTheReloadHasCopiedIsLeftToItByItsListener() {
        var seeded = seedAPartAfterATopic();
        try (var held = new HeldReload(ReloadStep.END_KEPT, ReloadStep.ENDS_COPIED)) {
            var reloaded = ConversationTopics.restartForTest(() -> held.endATurnUpTo(ReloadStep.END_KEPT, seeded));
            held.awaitReached(ReloadStep.ENDS_COPIED);
            held.letTheTurnMeetTheReloadFrom(ReloadStep.END_KEPT);
            assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the listener answered it too");

            awaitSummaryStartedBy(seeded.conversationId(), () -> {
                held.release(ReloadStep.ENDS_COPIED);
                reloaded.orTimeout(30, TimeUnit.SECONDS).join();
                held.awaitTheTurn();
                assertNotNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the reload answered it");
            });
        }
        assertThePartWasSummarizedOnce(seeded);
    }

    @Test
    void aTurnsEndHeardAsTheReloadTakesTheOthersIsAnsweredByItsListener() {
        var seeded = seedAPartAfterATopic();
        try (var held = new HeldReload(ReloadStep.END_HEARD, ReloadStep.END_KEPT, ReloadStep.ENDS_COPIED)) {
            var reloaded = ConversationTopics.restartForTest(() -> held.endATurnUpTo(ReloadStep.END_HEARD, seeded));
            held.awaitReached(ReloadStep.ENDS_COPIED);
            held.letTheTurnMeetTheReloadFrom(ReloadStep.END_HEARD);
            held.release(ReloadStep.ENDS_COPIED);
            reloaded.orTimeout(30, TimeUnit.SECONDS).join();
            assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the reload had not copied it");

            awaitSummaryStartedBy(seeded.conversationId(), () -> {
                held.letTheTurnGoOnFrom(ReloadStep.END_KEPT);
                assertNotNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "the turn's end was lost");
            });
        }
        assertThePartWasSummarizedOnce(seeded);
    }

    @Test
    void aConversationWithNoTopicsIsNotWorkedOnAtItsTurnsEndsAfterARestart() {
        var seeded = seed(this::withCompactionModel, longAgo(), 6);

        restart(() -> endATurn(seeded));
        assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "a turn's end before the reload was done");
        endATurn(seeded);
        assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "a turn's end after it");

        assertFalse(ConversationTopics.nudge(seeded.conversationId(), false));
        assertEquals(0, stub.requests(stub.compaction).size());
        assertEquals(List.of(), topics(seeded.conversationId()));
    }

    @Test
    void theStartsReloadKnowsThe200MostRecentlyActiveConversationsWithTopicsAndNoOther() {
        var oldest = seed(this::withCompactionModel, recent(), 1);
        Tx.run(() -> storeTopic(oldest.conversationId(), "Webhook outage", oldest.lastIdOf(1)));
        List<Long> newer = Tx.run(() -> {
            Agent agent = Agent.findById(oldest.agentId());
            var ids = new ArrayList<Long>();
            IntStream.range(0, 200).forEach(i -> {
                long id = ConversationService.create(agent, "web", "outline").id;
                storeTopic(id, "Topic " + i, 0L);
                ids.add(id);
            });
            return ids;
        });
        conversations.addAll(newer);
        var the200th = new Seeded(oldest.agentId(), oldest.agentName(), newer.getFirst(), List.of());

        var logged = EventLogger.captureMatchingForTest(e -> "outline".equals(e.category()) && e.agentId() == null,
                _ -> restart(() -> {}));
        endATurn(oldest);
        endATurn(the200th);

        assertNull(ConversationTopics.quietCheckDueInForTest(oldest.conversationId()), "the 201st is not known");
        assertNotNull(ConversationTopics.quietCheckDueInForTest(the200th.conversationId()), "the 200th is");
        assertEquals(List.of("INFO Outlining 200 conversations with topics as their turns end, found in N ms"),
                logged.stream().map(e -> e.level() + " " + e.message().replaceAll("in \\d+ ms", "in N ms")).toList());
    }

    @Test
    void theTranscriptCutsThePromptAndTheReplyAndNamesToolsOnly() {
        var start = longAgo();
        var prompt = "p".repeat(ConversationTopics.PROMPT_CHARS) + "q";
        var seeded = seed(this::withCompactionModel, start, 0,
                user(prompt),
                m -> {
                    m.role = MessageRole.ASSISTANT.value;
                    m.toolCalls = "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"arguments\":\"{\\\"name\\\":\\\"x\\\"}\"}}";
                },
                m -> {
                    m.role = MessageRole.TOOL.value;
                    m.content = "a tool's result is never sent";
                },
                assistant("r".repeat(1_000)),
                assistant("s".repeat(300)),
                m -> {
                    assistant("an inline child's reply is not this reply").accept(m);
                    m.subagentRunId = 77L;
                },
                user(""),
                assistant("Both files read."));
        Tx.run(() -> {
            Message files = Message.findById(seeded.ids().get(6));
            attach(files, "incident-timeline.png");
            attach(files, "guest-faq-notes.md");
        });

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC
                + "\n\nExchange 1\nUser: " + "p".repeat(ConversationTopics.PROMPT_CHARS) + "…"
                + "\nAssistant: " + "r".repeat(1_000) + "\n" + "s".repeat(199) + "…"
                + "\nTools used: web_search"
                + "\n\nExchange 2\nUser: [attached: incident-timeline.png, guest-faq-notes.md]"
                + "\nAssistant: Both files read."), stub.contents(stub.compaction, 1));
    }

    @Test
    void aRequestSteeredIntoATurnReachesTheModelInTheOperatorsWordsInsideThatTurnsExchange() {
        var seeded = seed(this::withCompactionModel, longAgo(), 0,
                user("Check the three nginx configs, then summarise them."),
                m -> {
                    m.role = MessageRole.ASSISTANT.value;
                    m.toolCalls = "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}";
                },
                m -> {
                    m.role = MessageRole.TOOL.value;
                    m.content = "three files";
                },
                steered(ConversationQueue.SteerForm.ASK, "Is staging among them?"),
                steered(ConversationQueue.SteerForm.REDIRECT, "Only staging, skip production."),
                assistant("Staging is fine."),
                user("Prompt 2"),
                assistant("Reply 2"));

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC
                + "\n\nExchange 1\nUser: Check the three nginx configs, then summarise them."
                + "\nUser: Is staging among them?\nUser: Only staging, skip production."
                + "\nAssistant: Staging is fine.\nTools used: exec"
                + "\n\nExchange 2\nUser: Prompt 2\nAssistant: Reply 2"), stub.contents(stub.compaction, 1));
    }

    @Test
    void oneQuietExchangeARequestWasSteeredIntoIsStillNoPart() {
        var seeded = seed(this::withCompactionModel, longAgo(), 0, user("Check the configs"),
                steered(ConversationQueue.SteerForm.REDIRECT, "Only staging."), assistant("Staging is fine."));

        assertFalse(ConversationTopics.nudge(seeded.conversationId(), true));
        assertEquals(0, stub.requests(stub.compaction).size());
    }

    @Test
    void aSideConversationsIncludedAnswerReachesTheModelAsTheSidesWordsQueuedAsAnExchangeOrSteeredIntoOne() {
        var seeded = seed(this::withCompactionModel, longAgo(), 0,
                user("Check the three nginx configs, then summarise them."),
                m -> {
                    m.role = MessageRole.ASSISTANT.value;
                    m.toolCalls = "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}";
                },
                m -> {
                    m.role = MessageRole.TOOL.value;
                    m.content = "three files";
                },
                included(ConversationQueue.SteerForm.REDIRECT, "Certbot", "Only the deploy hook reloads nginx."),
                included(ConversationQueue.SteerForm.ASK, "Staging", "Staging serves from the old pool."),
                assistant("Staging is fine."),
                included(null, "Ferries", "The ferries stop in " + "o".repeat(ConversationTopics.PROMPT_CHARS)),
                assistant("Noted."));

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        var ferries = ("The ferries stop in " + "o".repeat(ConversationTopics.PROMPT_CHARS))
                .substring(0, ConversationTopics.PROMPT_CHARS) + "…";
        assertEquals(List.of(NO_LAST_TOPIC
                + "\n\nExchange 1\nUser: Check the three nginx configs, then summarise them."
                + "\nFrom side conversation \u201cCertbot\u201d: Only the deploy hook reloads nginx."
                + "\nFrom side conversation \u201cStaging\u201d: Staging serves from the old pool."
                + "\nAssistant: Staging is fine.\nTools used: exec"
                + "\n\nExchange 2\nFrom side conversation \u201cFerries\u201d: " + ferries
                + "\nAssistant: Noted."), stub.contents(stub.compaction, 1));
    }

    /**
     * A side conversation's answer the operator included (JF-692): queued, its row of the included kind holding the line
     * naming the side; steered in as {@code form}, of the steer's kind; either way with the side in its metadata.
     */
    private static Consumer<Message> included(ConversationQueue.SteerForm form, String title, String answer) {
        return m -> {
            var framed = "From side conversation \u201c" + title + "\u201d:\n\n" + answer;
            m.role = MessageRole.USER.value;
            m.content = form == null ? framed : form.content(framed);
            m.messageKind = form == null ? "side_answer" : form.messageKind;
            var metadata = new JsonObject();
            metadata.addProperty("sideId", 4242);
            metadata.addProperty("title", title);
            metadata.addProperty("text", answer);
            m.metadata = metadata.toString();
        };
    }

    /** A request the operator steered into the running reply, saved as the turn saves one (JF-205). */
    private static Consumer<Message> steered(ConversationQueue.SteerForm form, String words) {
        return m -> {
            m.role = MessageRole.USER.value;
            m.content = form.content(words);
            m.messageKind = form.messageKind;
            m.metadata = "{\"text\":\"" + words + "\"}";
        };
    }

    @Test
    void aPromptAndAReplyAtTheirLimitsArriveWhole() {
        var prompt = "p".repeat(ConversationTopics.PROMPT_CHARS);
        var reply = "r".repeat(ConversationTopics.REPLY_CHARS);
        var seeded = seed(this::withCompactionModel, longAgo(), 0, user(prompt), assistant(reply), user("Prompt 2"),
                assistant("Reply 2"));

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC + "\n\nExchange 1\nUser: " + prompt + "\nAssistant: " + reply
                + "\n\nExchange 2\nUser: Prompt 2\nAssistant: Reply 2"), stub.contents(stub.compaction, 1));
    }

    @Test
    void aPromptQuotingALongReplyReachesTheModelByItsWordsAfterTheQuote() {
        var prompt = QuotedReply.fold("Why does the webhook fail?", QuotedReply.webBlock("assistant", "q".repeat(10_000)));
        var seeded = seed(this::withCompactionModel, longAgo(), 0, user(prompt), assistant("Because."), user("Prompt 2"),
                assistant("Reply 2"));

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(NO_LAST_TOPIC + "\n\nExchange 1\nUser: Why does the webhook fail?\nAssistant: Because."
                + "\n\nExchange 2\nUser: Prompt 2\nAssistant: Reply 2"), stub.contents(stub.compaction, 1));
    }

    // ─── Which model (D30) and when it cannot answer ───────────────────

    @Test
    void withoutACompactionModelTheAgentsOwnModelNamesTheTopic() {
        var seeded = seed(_ -> {}, recent(), 5);

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(0, stub.requests(stub.compaction).size());
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.own)), topics(seeded.conversationId()));
    }

    @Test
    void aConversationsOwnModelOverrideIsAskedForNoHeading() {
        var seeded = seed(_ -> {}, recent(), 5);
        Tx.run(() -> {
            Conversation conversation = Conversation.findById(seeded.conversationId());
            conversation.modelProviderOverride = stub.compaction;
            conversation.modelIdOverride = stub.model(stub.compaction);
            conversation.save();
        });

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(0, stub.requests(stub.compaction).size(), "the chat's model is sent nothing");
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.own)), topics(seeded.conversationId()));
    }

    @Test
    void aRouterAgentsPartGoesToTheRoutersSummarizerAndItsFailureIsTheRouters() {
        var chatKey = RouterPolicy.modelsKey(TaskClass.CHAT);
        var summarizeKey = RouterPolicy.modelsKey(TaskClass.SUMMARIZE);
        var chatBefore = ConfigService.get(chatKey);
        var summarizeBefore = ConfigService.get(summarizeKey);
        ConfigService.set(chatKey, candidate(stub.own));
        ConfigService.set(summarizeKey, candidate(stub.compaction));
        try {
            var routed = seed(ConversationTopicsTest::onTheRouter, recent(), 5);

            assertTrue(ConversationTopics.nudge(routed.conversationId(), true));
            awaitSummary(routed.conversationId());

            assertEquals(0, stub.requests(stub.own).size(), "the router's chat model is sent nothing");
            assertEquals(List.of(stub.model(stub.compaction)),
                    stub.requests(stub.compaction).stream().map(r -> r.get("model").getAsString()).toList());
            assertEquals(List.of(topic("A topic", routed.lastIdOf(5), stub.compaction)), topics(routed.conversationId()));

            var failing = seed(ConversationTopicsTest::onTheRouter, recent(), 5);
            stub.fail(stub.compaction, 400);
            stub.fail(stub.own, 400);

            assertTrue(ConversationTopics.nudge(failing.conversationId(), true));
            awaitSummary(failing.conversationId());

            assertEquals(Unavailable.ROUTER, ConversationTopics.unavailable(failing.conversationId()));
            assertEquals("router", Unavailable.ROUTER.wire());
            assertEquals(List.of(), topics(failing.conversationId()));
        } finally {
            restore(chatKey, chatBefore);
            restore(summarizeKey, summarizeBefore);
        }
    }

    @Test
    void anUnavailableModelLeavesThePromptsWaitingAndIsAskedAgainFiveMinutesLater() {
        var start = recent();
        var seeded = seed(this::withCompactionModel, start, 5);
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);
        var startedAt = start.plusSeconds(60);
        long before = System.nanoTime();

        AppClock.runWith(Clock.fixed(startedAt, ZoneOffset.UTC), () -> {
            assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
            awaitSummary(seeded.conversationId());
        });
        // It failed this long after the frozen clock's start at most.
        var took = Duration.ofNanos(System.nanoTime() - before);

        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()));
        assertEquals(List.of(), topics(seeded.conversationId()));
        assertEquals(1, stub.requests(stub.compaction).size());
        assertEquals(1, stub.requests(stub.own).size(), "the agent's own model is the Compaction model's fallback");

        stub.recover(stub.compaction);
        stub.recover(stub.own);
        // A part is due all along, but the model is asked again only five minutes after it failed.
        var retryAt = startedAt.plus(ConversationTopics.RETRY_AFTER);
        assertFalse(AppClock.callWith(Clock.fixed(retryAt.minusSeconds(1), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        assertEquals(1, stub.requests(stub.compaction).size());
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()),
                "the part is still due while it waits");

        boolean retried = AppClock.callWith(Clock.fixed(retryAt.plus(took), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertTrue(retried);
        assertNull(ConversationTopics.unavailable(seeded.conversationId()));
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void aModelThatFailsLateWaitsFiveMinutesFromItsFailureNotFromItsStart() throws InterruptedException {
        var seeded = seed(this::withCompactionModel, longAgo(), 5);
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);
        var startedAt = longAgo().plus(Duration.ofHours(1));
        stub.hold();
        long before = System.nanoTime();
        try {
            assertTrue(AppClock.callWith(Clock.fixed(startedAt, ZoneOffset.UTC),
                    () -> ConversationTopics.nudge(seeded.conversationId(), true)));
            // Not a wait: the call must take 1.5 s, as its failure is stamped by System.nanoTime run on from its start.
            SimulatedDelay.of(1_500);
        } finally {
            stub.release();
        }
        awaitSummary(seeded.conversationId());
        var took = Duration.ofNanos(System.nanoTime() - before);
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()));
        stub.recover(stub.compaction);
        stub.recover(stub.own);

        assertFalse(AppClock.callWith(Clock.fixed(startedAt.plus(ConversationTopics.RETRY_AFTER).plusMillis(500), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)), "it failed 1.5 s or more after it started");
        assertEquals(1, stub.requests(stub.compaction).size());

        assertTrue(AppClock.callWith(Clock.fixed(startedAt.plus(ConversationTopics.RETRY_AFTER).plus(took), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        awaitSummary(seeded.conversationId());
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void anAnswerWithNoHeadingStoresNothingNamesNoModelAndWaitsForItsRetry() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        stub.answer(stub.compaction, "\n");
        var at = AppClock.now();

        assertTrue(AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        awaitSummary(seeded.conversationId());

        assertEquals(List.of(), topics(seeded.conversationId()));
        assertNull(ConversationTopics.unavailable(seeded.conversationId()), "the model answered, so it is not unavailable");
        assertFalse(AppClock.callWith(Clock.fixed(at.plusSeconds(60), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        assertEquals(1, stub.requests(stub.compaction).size());
        assertEquals(0, stub.requests(stub.own).size(), "an answer is no failure the fallback takes over");
    }

    @Test
    void aFailedPartIsAskedAgainFiveMinutesOnThoughNoTurnEndsAndNoChatReads() {
        var start = recent();
        var seeded = seed(this::withCompactionModel, start, 5);
        assertFalse(ConversationTopics.runRetryCheckForTest(seeded.conversationId()), "nothing failed yet");
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);
        var startedAt = start.plusSeconds(60);
        long before = System.nanoTime();
        AppClock.runWith(Clock.fixed(startedAt, ZoneOffset.UTC), () -> {
            assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
            awaitSummary(seeded.conversationId());
        });
        var took = Duration.ofNanos(System.nanoTime() - before);
        var dueIn = ConversationTopics.retryCheckDueInForTest(seeded.conversationId());
        assertTrue(dueIn != null && dueIn.compareTo(ConversationTopics.RETRY_AFTER) > 0
                        && dueIn.compareTo(ConversationTopics.RETRY_AFTER.plusSeconds(5)) <= 0,
                "the check runs 5 s past the five minutes, not " + dueIn);
        stub.recover(stub.compaction);
        stub.recover(stub.own);

        boolean armed = AppClock.callWith(Clock.fixed(startedAt.plus(ConversationTopics.RETRY_AFTER).plus(took), ZoneOffset.UTC),
                () -> ConversationTopics.runRetryCheckForTest(seeded.conversationId()));
        awaitSummary(seeded.conversationId());

        assertTrue(armed, "the failure armed a check of its own");
        assertNull(ConversationTopics.unavailable(seeded.conversationId()));
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.compaction)), topics(seeded.conversationId()));
        assertFalse(ConversationTopics.runRetryCheckForTest(seeded.conversationId()), "a stored part arms none");
    }

    @Test
    void aModelThatStaysDownIsAskedByTheTimerThreeTimesThenOnlyOnTheNextNudge() {
        var start = longAgo();
        var seeded = seed(this::withCompactionModel, start, 5);
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);
        AppClock.runWith(Clock.fixed(start.plus(Duration.ofHours(1)), ZoneOffset.UTC), () -> {
            assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
            awaitSummary(seeded.conversationId());
        });

        for (int hour = 2; hour <= 1 + ConversationTopics.TIMED_RETRIES; hour++) {
            boolean armed = AppClock.callWith(Clock.fixed(start.plus(Duration.ofHours(hour)), ZoneOffset.UTC),
                    () -> ConversationTopics.runRetryCheckForTest(seeded.conversationId()));
            awaitSummary(seeded.conversationId());
            assertTrue(armed, "failure " + (hour - 1) + " armed a check");
        }

        assertFalse(ConversationTopics.runRetryCheckForTest(seeded.conversationId()), "failure 4 armed none");
        assertEquals(4, stub.requests(stub.compaction).size());
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()));
        stub.recover(stub.compaction);
        assertTrue(AppClock.callWith(Clock.fixed(start.plus(Duration.ofHours(6)), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        awaitSummary(seeded.conversationId());
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void aPartWhoseModelNamesNoHeadingInThreeAnswersIsHeadedByItsFirstPromptAndTheNextPartGoesOn() {
        var start = longAgo();
        var seeded = seed(this::withCompactionModel, start, 10);
        stub.answer(stub.compaction, "\n", "{\"continues\": false}", "Here is the heading:\n{\"heading\": \"Draft\",}");
        Consumer<Integer> askAt = hour -> AppClock.runWith(Clock.fixed(start.plus(Duration.ofHours(hour)), ZoneOffset.UTC),
                () -> {
                    assertTrue(ConversationTopics.nudge(seeded.conversationId(), true), "a part is due at hour " + hour);
                    awaitSummary(seeded.conversationId());
                });

        askAt.accept(1);
        askAt.accept(2);
        assertEquals(List.of(), topics(seeded.conversationId()), "two answers with no heading store nothing");
        assertNull(ConversationTopics.unavailable(seeded.conversationId()));

        var logged = EventLogger.captureMatchingForTest(e -> "outline".equals(e.category())
                && seeded.agentName().equals(e.agentId()), _ -> askAt.accept(3));

        assertEquals(List.of(topic("Prompt 1", seeded.lastIdOf(5), stub.compaction),
                topic("A topic", seeded.lastIdOf(10), stub.compaction)), topics(seeded.conversationId()));
        var firstPart = NO_LAST_TOPIC + exchanges(1, 5);
        assertEquals(List.of(firstPart, firstPart, firstPart, "The last topic's heading: Prompt 1" + exchanges(6, 10)),
                stub.contents(stub.compaction, 1));
        assertEquals(List.of(
                        "INFO Outlined 5 exchanges of conversation %d as a new topic headed by its first prompt after 3 answers named none via %s/%s in N ms (412 prompt and 17 completion tokens)"
                                .formatted(seeded.conversationId(), stub.compaction, stub.model(stub.compaction)),
                        "INFO Outlined 5 exchanges of conversation %d as a new topic via %s/%s in N ms (412 prompt and 17 completion tokens)"
                                .formatted(seeded.conversationId(), stub.compaction, stub.model(stub.compaction))),
                logged.stream().map(e -> e.level() + " " + e.message().replaceAll("in \\d+ ms", "in N ms")).toList());
    }

    @Test
    void aPartHeadedByItsFirstPromptReadsThatPromptPastALongQuote() {
        var start = longAgo();
        var prompt = QuotedReply.fold("Why does the webhook fail?", QuotedReply.webBlock("assistant", "q".repeat(10_000)));
        var seeded = seed(this::withCompactionModel, start, 0, user(prompt), assistant("Because."), user("Prompt 2"),
                assistant("Reply 2"));

        var logged = answeredWithNoHeadingThreeTimes(seeded, start);

        assertEquals(List.of(topic("Why does the webhook fail?", seeded.ids().get(3), stub.compaction)),
                topics(seeded.conversationId()));
        assertEquals(List.of("INFO Outlined 2 exchanges of conversation %d as a new topic headed by its first prompt after 3 answers named none via %s/%s in N ms (412 prompt and 17 completion tokens)"
                        .formatted(seeded.conversationId(), stub.compaction, stub.model(stub.compaction))), logged);
    }

    @Test
    void aPartWhosePromptsHoldNoWordsIsHeadedByItsFirstReplysLine() {
        var start = longAgo();
        var seeded = seed(this::withCompactionModel, start, 0, user(""),
                assistant("Checking the webhook logs now.\nThey show a 404."), user(""), assistant("Reply 2"));

        var logged = answeredWithNoHeadingThreeTimes(seeded, start);

        assertEquals(List.of(topic("Checking the webhook logs now", seeded.ids().get(3), stub.compaction)),
                topics(seeded.conversationId()));
        assertEquals(List.of("INFO Outlined 2 exchanges of conversation %d as a new topic headed by its first reply after 3 answers named none via %s/%s in N ms (412 prompt and 17 completion tokens)"
                        .formatted(seeded.conversationId(), stub.compaction, stub.model(stub.compaction))), logged);
    }

    @Test
    void aPartWithNoWordsInItsPromptsOrRepliesIsHeadedUntitledAndTheNextPartGoesOn() {
        var start = longAgo();
        Consumer<Message> toolsOnly = m -> {
            m.role = MessageRole.ASSISTANT.value;
            m.toolCalls = "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"arguments\":\"{}\"}}";
        };
        var shapes = new ArrayList<Consumer<Message>>();
        IntStream.range(0, ConversationTopics.PART_EXCHANGES).forEach(_ -> {
            shapes.add(user(""));
            shapes.add(toolsOnly);
        });
        IntStream.rangeClosed(1, 2).forEach(i -> {
            shapes.add(user("Prompt " + i));
            shapes.add(assistant("Reply " + i));
        });
        @SuppressWarnings("unchecked")
        var seeded = seed(this::withCompactionModel, start, 0, shapes.toArray(Consumer[]::new));

        var logged = answeredWithNoHeadingThreeTimes(seeded, start);

        assertEquals(List.of(topic(ConversationTopics.UNTITLED, seeded.ids().get(9), stub.compaction),
                topic("A topic", seeded.ids().getLast(), stub.compaction)), topics(seeded.conversationId()));
        assertEquals(List.of(
                        "INFO Outlined 5 exchanges of conversation %d as a new topic headed by a fixed heading after 3 answers named none via %s/%s in N ms (412 prompt and 17 completion tokens)"
                                .formatted(seeded.conversationId(), stub.compaction, stub.model(stub.compaction)),
                        "INFO Outlined 2 exchanges of conversation %d as a new topic via %s/%s in N ms (412 prompt and 17 completion tokens)"
                                .formatted(seeded.conversationId(), stub.compaction, stub.model(stub.compaction))),
                logged);
    }

    @Test
    void aCompactionModelsFailoverIsLoggedAsTheOutlinesAndNamesWhatItWrites() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        stub.fail(stub.compaction, 400);
        var compaction = stub.compaction + "/" + stub.model(stub.compaction);

        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith("Compaction model " + compaction), _ -> {
            assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
            awaitSummary(seeded.conversationId());
        });

        assertEquals(List.of("outline WARN Compaction model %s failed (…); %s/%s writes the outline's headings"
                        .formatted(compaction, stub.own, stub.model(stub.own))),
                logged.stream().map(e -> e.category() + " " + e.level() + " "
                        + e.message().replaceFirst("failed \\(.*\\); ", "failed (…); ")).toList());
        assertEquals(List.of(topic("A topic", seeded.lastIdOf(5), stub.own)), topics(seeded.conversationId()));
    }

    @Test
    void aFailureIsForgottenOnceItsExchangesNoLongerMakeAPart() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);
        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()));

        Tx.run(() -> Message.delete("conversation.id = ?1 AND id > ?2", seeded.conversationId(), seeded.lastIdOf(2)));
        assertFalse(ConversationTopics.nudge(seeded.conversationId(), true), "two exchanges a minute old are not due yet");
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()),
                "two are still a part once quiet");

        Tx.run(() -> Message.delete("conversation.id = ?1 AND id > ?2", seeded.conversationId(), seeded.lastIdOf(1)));
        assertFalse(ConversationTopics.nudge(seeded.conversationId(), true));
        assertNull(ConversationTopics.unavailable(seeded.conversationId()), "one exchange is no part");
    }

    @Test
    void aQuietPartsFailureOutlastsTheNextReplyWhoseEndWaitsForTheRetry() {
        var start = recent();
        var seeded = seed(this::withCompactionModel, start, 4);
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);
        var failedAt = start.plus(ConversationTopics.QUIET).plusSeconds(60);
        long before = System.nanoTime();
        AppClock.runWith(Clock.fixed(failedAt, ZoneOffset.UTC), () -> {
            assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
            awaitSummary(seeded.conversationId());
        });
        var took = Duration.ofNanos(System.nanoTime() - before);
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()));
        stub.recover(stub.compaction);
        stub.recover(stub.own);

        // A minute later the operator's fifth prompt runs.
        Tx.run(() -> save(Conversation.findById(seeded.conversationId()), user("Prompt 5"), failedAt.plusSeconds(60)));
        var agent = Tx.run(() -> (Agent) Agent.findById(seeded.agentId()));
        assertTrue(ConversationQueue.tryAcquire(seeded.conversationId(),
                new ConversationQueue.QueuedMessage("Prompt 5", "web", "outline", agent)));
        assertFalse(AppClock.callWith(Clock.fixed(failedAt.plusSeconds(61), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()),
                "the four that failed are still a part while the reply runs");

        // Its reply ends a minute after that, five exchanges in all, inside the five minutes the failure waits.
        long reply = Tx.run(() -> save(Conversation.findById(seeded.conversationId()), assistant("Reply 5"),
                failedAt.plusSeconds(120)));
        ConversationQueue.forgetForTest(seeded.conversationId());
        assertFalse(AppClock.callWith(Clock.fixed(failedAt.plusSeconds(120), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        assertEquals(1, stub.requests(stub.compaction).size());

        assertTrue(AppClock.callWith(Clock.fixed(failedAt.plus(ConversationTopics.RETRY_AFTER).plus(took), ZoneOffset.UTC),
                () -> ConversationTopics.nudge(seeded.conversationId(), true)));
        awaitSummary(seeded.conversationId());
        assertEquals(List.of(NO_LAST_TOPIC + exchanges(1, 4), NO_LAST_TOPIC + exchanges(1, 5)),
                stub.contents(stub.compaction, 1));
        assertEquals(List.of(topic("A topic", reply, stub.compaction)), topics(seeded.conversationId()));
    }

    @Test
    void aCompactionModelWithNoOtherModelBehindItIsUnavailableAsTheCompactionModelAlone() {
        var seeded = seed(a -> {
            a.compactionProvider = stub.own;
            a.compactionModel = stub.model(stub.own);
        }, recent(), 5);
        stub.fail(stub.own, 400);

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(Unavailable.COMPACTION, ConversationTopics.unavailable(seeded.conversationId()));
        assertEquals("compaction", Unavailable.COMPACTION.wire());
        assertEquals(1, stub.requests(stub.own).size(), "the agent's own model is that same model, asked once");
    }

    @Test
    void anOwnModelThatFailsIsUnavailableAsTheAgents() {
        var seeded = seed(_ -> {}, recent(), 5);
        stub.fail(stub.own, 400);

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(Unavailable.AGENT, ConversationTopics.unavailable(seeded.conversationId()));
        assertEquals("agent", Unavailable.AGENT.wire());
    }

    @Test
    void anAgentWithNoModelToAskIsUnavailableAsNone() {
        var seeded = seed(a -> a.modelProvider = "jf691-missing-" + UUID.randomUUID().toString().substring(0, 8),
                recent(), 5);

        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());

        assertEquals(Unavailable.NONE, ConversationTopics.unavailable(seeded.conversationId()));
        assertEquals(0, stub.requests(stub.own).size() + stub.requests(stub.compaction).size());
        assertEquals(List.of(), topics(seeded.conversationId()));
    }

    @Test
    void deletingTheConversationDeletesItsTopics() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());
        assertEquals(1, topics(seeded.conversationId()).size());

        assertEquals(1, Tx.run(() -> ConversationService.deleteByIds(List.of(seeded.conversationId()))));

        assertEquals(0L, (long) Tx.run(() -> ConversationTopic.count("conversation.id = ?1", seeded.conversationId())));
    }

    @Test
    void deletingAConversationForgetsWhyItsHeadingsStopped() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);
        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()));

        assertEquals(1, Tx.run(() -> ConversationService.deleteByIds(List.of(seeded.conversationId()))));

        assertNull(ConversationTopics.unavailable(seeded.conversationId()));
    }

    @Test
    void deletingTheAgentForgetsWhyItsConversationsHeadingsStopped() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);
        assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
        awaitSummary(seeded.conversationId());
        assertEquals(Unavailable.COMPACTION_AND_AGENT, ConversationTopics.unavailable(seeded.conversationId()));

        Tx.run(() -> AgentService.delete(Agent.findById(seeded.agentId())));

        assertNull(ConversationTopics.unavailable(seeded.conversationId()));
    }

    @Test
    void aConversationDeletedWhileItsModelAnswersStoresNoTopicAndLogsNone() {
        var seeded = seed(this::withCompactionModel, recent(), 5);

        var logged = deletedMidCall(seeded);

        assertEquals(0L, (long) Tx.run(() -> ConversationTopic.count("conversation.id = ?1", seeded.conversationId())));
        assertEquals(List.of(), logged);
    }

    @Test
    void aConversationDeletedWhileItsModelFailsKeepsNoFailure() {
        var seeded = seed(this::withCompactionModel, recent(), 5);
        stub.fail(stub.compaction, 400);
        stub.fail(stub.own, 400);

        var logged = deletedMidCall(seeded);

        assertNull(ConversationTopics.unavailable(seeded.conversationId()));
        assertEquals(List.of(), logged);
    }

    // ─── Reading the answer ─────────────────────────────────────────────

    @Test
    void anAnswerIsReadAsJsonOrAsItsFirstLine() {
        assertEquals(new Heading(true, "Rotating the bot token"),
                ConversationTopics.parse("{\"continues\": true, \"heading\": \"Rotating the bot token\"}"));
        assertEquals(new Heading(false, "Drafting FAQ.md"),
                ConversationTopics.parse("```json\n{\"continues\": false, \"heading\": \"**Drafting FAQ.md.**\"}\n```"));
        assertEquals(new Heading(false, "Scraping Penang hotel prices"),
                ConversationTopics.parse("\nHeading: \"Scraping Penang hotel prices.\"\nIt is a new topic."));
        assertEquals(new Heading(false, "A heading with no verdict"), ConversationTopics.parse("{\"heading\": \"A heading with no verdict\"}"));
    }

    @Test
    void aHeadingLosesTheMarkdownAroundItsWords() {
        assertEquals("Rotating the bot token", ConversationTopics.clean("## Rotating the bot token"));
        assertEquals("Rotating the bot token", ConversationTopics.clean("> *Rotating the bot token*"));
        assertEquals("web_search results", ConversationTopics.clean("`web_search` results"));
        assertEquals("Retrying the scrape", ConversationTopics.clean("__Retrying the scrape__"));
        assertEquals("Rotating the bot token", ConversationTopics.clean("**Heading:** Rotating the bot token"));
        assertEquals("Rotating the bot token", ConversationTopics.clean("**Rotating the bot token"));
    }

    @Test
    void aHeadingKeepsTheSymbolsItsOwnWordsUse() {
        assertEquals("Debugging the web_search tool", ConversationTopics.clean("Debugging the web_search tool"));
        assertEquals("C# migration of the snake_case keys", ConversationTopics.clean("C# migration of the snake_case keys"));
        assertEquals("Moving prices from A > B", ConversationTopics.clean("Moving prices from A > B"));
        assertEquals("Sizing 2 * 3 * 4 rooms", ConversationTopics.clean("Sizing 2 * 3 * 4 rooms"));
        assertEquals("C# migration", ConversationTopics.clean("# C# migration"));
    }

    @Test
    void anAnswerIsReadFromItsFirstJsonObjectWhateverFollowsIt() {
        assertEquals(new Heading(false, "Webhook outage"), ConversationTopics.parse(
                "{\"continues\": false, \"heading\": \"Webhook outage\"}\n\nNote: I treated {these} as new."));
        assertEquals(new Heading(true, "Webhook outage"), ConversationTopics.parse(
                "{\"continues\": true, \"heading\": \"Webhook outage\"}\n{\"continues\": false, \"heading\": \"Billing\"}"));
        assertEquals(new Heading(true, "Rotating the bot token"), ConversationTopics.parse(
                "I kept {the} last topic: {\"continues\": true, \"heading\": \"Rotating the bot token\"}"));
        assertEquals(new Heading(false, "Fixing {x} in the template"),
                ConversationTopics.parse("{\"continues\": false, \"heading\": \"Fixing {x} in the template\"}"));
    }

    @Test
    void reasoningAheadOfTheAnswerIsNeverItsHeading() {
        assertEquals(new Heading(false, "Webhook outage"), ConversationTopics.parse(
                "<think>Maybe {\"continues\": true, \"heading\": \"Draft\"}, but no.</think>\n"
                        + "{\"continues\": false, \"heading\": \"Webhook outage\"}"));
        assertEquals(new Heading(false, "Webhook outage"), ConversationTopics.parse(
                "<think>The user asked about {webhooks}.</think>\n\nWebhook outage"));
        // A chat template that opens the block in the prompt leaves only its close in the answer.
        assertEquals(new Heading(true, "Webhook outage"), ConversationTopics.parse(
                "The last topic was {billing}.\n</think>\n{\"continues\": true, \"heading\": \"Webhook outage\"}"));
        assertNull(ConversationTopics.parse("<think>The exchanges are about {\"heading\": \"Draft\"} and"));
        assertEquals(new Heading(false, "Webhook outage"), ConversationTopics.parse(
                "The user asked about webhooks.\n</think>\n\nWebhook outage"));
        assertEquals(new Heading(false, "Webhook outage"), ConversationTopics.parse(
                "<think>About </think> tags, no: webhooks.</think>\n{\"continues\": false, \"heading\": \"Webhook outage\"}"));
    }

    @Test
    void aHeadingThatNamesAReasoningTagKeepsItsWords() {
        assertEquals(new Heading(false, "Stripping <think> blocks from Qwen replies"), ConversationTopics.parse(
                "{\"continues\": false, \"heading\": \"Stripping <think> blocks from Qwen replies\"}"));
        assertEquals(new Heading(false, "Handling <think> and </think> tags in streams"), ConversationTopics.parse(
                "{\"continues\": false, \"heading\": \"Handling <think> and </think> tags in streams\"}"));
        assertEquals(new Heading(true, "Handling </think> in streams"), ConversationTopics.parse(
                "<think>Maybe {\"continues\": false, \"heading\": \"Draft\"}.</think>\n"
                        + "{\"continues\": true, \"heading\": \"Handling </think> in streams\"}"));
        assertEquals(new Heading(false, "Parsing <reasoning> blocks"), ConversationTopics.parse(
                "The last topic was {billing}.\n</think>\n{\"continues\": false, \"heading\": \"Parsing <reasoning> blocks\"}"));
        // As a plain line, where nothing tells its words from reasoning left behind, it waits for the retry.
        assertNull(ConversationTopics.parse("Handling </think> tags in streams"));
        assertNull(ConversationTopics.parse("<think>Streams.</think>\n\nHandling </think> tags in streams"));
    }

    @Test
    void aLineOfJsonOrMarkupThatDidNotParseIsNoHeading() {
        assertNull(ConversationTopics.parse("{\"continues\": false, \"heading\": \"Webhook"));
        assertNull(ConversationTopics.parse("```json\n{continues: false, heading: Webhook outage\n```"));
        assertNull(ConversationTopics.parse("<answer>Webhook outage</answer>"));
        assertEquals(new Heading(false, "Webhook outage"), ConversationTopics.parse("```\nWebhook outage\n```"));
    }

    @Test
    void aLineAheadOfJsonThatDidNotParseIsNoHeading() {
        assertNull(ConversationTopics.parse(
                "Sure, here is the heading:\n{\"continues\": false, \"heading\": \"Webhook outage\",}"));
        assertNull(ConversationTopics.parse("Webhook outage\n{\"continues\": false, \"heading\": \"Webhook"));
        assertNull(ConversationTopics.parse("Here is the heading:\nWebhook outage"));
        assertEquals(new Heading(false, "Fixing {x} in the template"),
                ConversationTopics.parse("Fixing {x} in the template\nIt is a new topic."));
    }

    @Test
    void anAnswerWithNoHeadingIsNone() {
        assertNull(ConversationTopics.parse(""));
        assertNull(ConversationTopics.parse("\n  \n"));
        assertNull(ConversationTopics.parse("{\"continues\": true, \"heading\": \"  \"}"));
        assertNull(ConversationTopics.parse("{\"continues\": true}"));
    }

    @Test
    void aHeadingIsCutAtAWordPastItsLimit() {
        var atTheLimit = "word ".repeat(24).strip() + "s";
        assertEquals(ConversationTopics.HEADING_CHARS, atTheLimit.length());
        assertEquals(atTheLimit, ConversationTopics.clean(atTheLimit));
        assertEquals("word ".repeat(23).strip() + "…", ConversationTopics.clean(atTheLimit + "x"));
    }

    // ─── Helpers ────────────────────────────────────────────────────────

    private record Seeded(long agentId, String agentName, long conversationId, List<Long> ids) {
        /** The id of exchange {@code n}'s reply, its last row, in a conversation of prompt and reply pairs. */
        long lastIdOf(int n) {
            return ids.get(2 * n - 1);
        }
    }

    private record StoredTopic(String heading, long throughMessageId, String model) {}

    private StoredTopic topic(String heading, long throughMessageId, String provider) {
        return new StoredTopic(heading, throughMessageId, provider + "/" + stub.model(provider));
    }

    private void withCompactionModel(Agent a) {
        a.compactionProvider = stub.compaction;
        a.compactionModel = stub.model(stub.compaction);
    }

    private static void onTheRouter(Agent a) {
        a.modelProvider = ModelRouter.PROVIDER;
        a.modelId = ModelRouter.MODEL_ID;
    }

    private String candidate(String provider) {
        return "[{\"provider\":\"%s\",\"model\":\"%s\"}]".formatted(provider, stub.model(provider));
    }

    private static void restore(String key, String before) {
        if (before == null) ConfigService.delete(key);
        else ConfigService.set(key, before);
    }

    /** A turn of the conversation starts and ends, as the queue tells the bus. */
    private static void endATurn(Seeded seeded) {
        var agent = Tx.run(() -> (Agent) Agent.findById(seeded.agentId()));
        assertTrue(ConversationQueue.tryAcquire(seeded.conversationId(),
                new ConversationQueue.QueuedMessage("A turn", "web", "outline", agent)));
        ConversationQueue.releaseOwnership(seeded.conversationId());
    }

    /** Ten exchanges with a topic over the first five, so one part is due once a turn's end is answered. */
    private Seeded seedAPartAfterATopic() {
        var seeded = seed(this::withCompactionModel, recent(), 10);
        Tx.run(() -> storeTopic(seeded.conversationId(), "Webhook outage", seeded.lastIdOf(5)));
        return seeded;
    }

    /** Runs the quiet check a turn's answered end armed, after which one is armed again only if the end is answered again. */
    private static void takeTheQuietCheckTheAnswerArmed(Seeded seeded) {
        awaitSummary(seeded.conversationId());
        assertTrue(ConversationTopics.runQuietCheckForTest(seeded.conversationId()), "the turn's end was answered");
        assertNull(ConversationTopics.quietCheckDueInForTest(seeded.conversationId()), "nothing is left to wait for");
    }

    private void assertThePartWasSummarizedOnce(Seeded seeded) {
        awaitSummary(seeded.conversationId());
        assertEquals(List.of("The last topic's heading: Webhook outage" + exchanges(6, 10)), stub.contents(stub.compaction, 1));
        assertEquals(List.of(new StoredTopic("Webhook outage", seeded.lastIdOf(5), "seeded"),
                topic("A topic", seeded.lastIdOf(10), stub.compaction)), topics(seeded.conversationId()));
    }

    /** Holds the start's reload, or a turn's end it hears, at the steps given until the test lets each go on. */
    private static final class HeldReload implements AutoCloseable {

        private final Map<ReloadStep, CountDownLatch> reached = new EnumMap<>(ReloadStep.class);
        private final Map<ReloadStep, CountDownLatch> released = new EnumMap<>(ReloadStep.class);
        private CompletableFuture<Boolean> turn = CompletableFuture.completedFuture(true);
        private volatile Thread turnsThread;

        HeldReload(ReloadStep... steps) {
            for (var step : steps) {
                reached.put(step, new CountDownLatch(1));
                released.put(step, new CountDownLatch(1));
            }
            ConversationTopics.hookReloadStepsForTest(step -> {
                if (!reached.containsKey(step)) return;
                reached.get(step).countDown();
                goOnOnceReleased(step);
            });
        }

        /** Never throws: a reload cut short here would never complete, and the next test's restart waits for it. */
        private void goOnOnceReleased(ReloadStep step) {
            try {
                released.get(step).await(60, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }

        /** Ends a turn of the conversation on a thread of its own, and returns once it is held at {@code step}. */
        void endATurnUpTo(ReloadStep step, Seeded seeded) {
            turn = RaceFixture.fork(() -> {
                turnsThread = Thread.currentThread();
                endATurn(seeded);
                return true;
            });
            awaitReached(step);
        }

        /** Releases the turn's thread held at {@code step}, and returns once its end is heard. */
        void letTheTurnGoOnFrom(ReloadStep step) {
            release(step);
            awaitTheTurn();
        }

        /**
         * Releases the turn's thread held at {@code step} while the reload is held at {@link ReloadStep#ENDS_COPIED},
         * and returns once it waits for the reload, or got past it: is held at a later step, or is done.
         */
        void letTheTurnMeetTheReloadFrom(ReloadStep step) {
            release(step);
            AwaitFixture.await().until(() -> turnsThread.getState() == Thread.State.BLOCKED || turn.isDone()
                    || step == ReloadStep.END_HEARD && reached.get(ReloadStep.END_KEPT).getCount() == 0);
        }

        void awaitTheTurn() {
            turn.orTimeout(30, TimeUnit.SECONDS).join();
        }

        void awaitReached(ReloadStep step) {
            RaceFixture.awaitLatch(reached.get(step));
        }

        void release(ReloadStep step) {
            released.get(step).countDown();
        }

        @Override
        public void close() {
            released.values().forEach(CountDownLatch::countDown);
            ConversationTopics.hookReloadStepsForTest(null);
        }
    }

    private static Instant recent() {
        // Whole seconds, which H2 stores exactly: it keeps microseconds and rounds a finer clock's (Linux's nanoseconds)
        // half up, which puts the stored last row past the instant a test measures its boundary from.
        return AppClock.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS);
    }

    private static Instant longAgo() {
        return Instant.parse("2026-12-04T01:02:00Z");
    }

    /** {@code exchanges} prompt and reply pairs, then each of {@code shapes}, a second apart from {@code start}. */
    @SafeVarargs
    private Seeded seed(Consumer<Agent> agentShape, Instant start, int exchanges, Consumer<Message>... shapes) {
        var seeded = Tx.run(() -> {
            var agent = AgentService.create("jf691-" + UUID.randomUUID().toString().substring(0, 12), stub.own,
                    stub.model(stub.own));
            agentShape.accept(agent);
            agent.save();
            Conversation conversation = ConversationService.create(agent, "web", "outline");
            var all = new ArrayList<Consumer<Message>>();
            IntStream.rangeClosed(1, exchanges).forEach(i -> {
                all.add(user("Prompt " + i));
                all.add(assistant("Reply " + i));
            });
            all.addAll(List.of(shapes));
            var ids = new ArrayList<Long>();
            IntStream.range(0, all.size()).forEach(i -> ids.add(save(conversation, all.get(i), start.plusSeconds(i))));
            return new Seeded(agent.id, agent.name, conversation.id, ids);
        });
        conversations.add(seeded.conversationId());
        return seeded;
    }

    /** Exchange {@code n}, a prompt and its reply, at {@code at}; the reply's id. */
    private static long append(long conversationId, Instant at, int n) {
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            save(conversation, user("Prompt " + n), at);
            return save(conversation, assistant("Reply " + n), at.plusSeconds(1));
        });
    }

    private static long save(Conversation conversation, Consumer<Message> shape, Instant at) {
        var m = new Message();
        m.conversation = conversation;
        shape.accept(m);
        AppClock.runWith(Clock.fixed(at, ZoneOffset.UTC), m::save);
        return m.id;
    }

    private static Consumer<Message> user(String content) {
        return m -> {
            m.role = MessageRole.USER.value;
            m.content = content;
        };
    }

    private static Consumer<Message> assistant(String content) {
        return m -> {
            m.role = MessageRole.ASSISTANT.value;
            m.content = content;
        };
    }

    private static String exchanges(int from, int to) {
        var out = new StringBuilder();
        IntStream.rangeClosed(from, to)
                .forEach(i -> out.append("\n\nExchange ").append(i - from + 1).append("\nUser: Prompt ").append(i)
                        .append("\nAssistant: Reply ").append(i));
        return out.toString();
    }

    /** What the model is sent for each part of five from exchange {@code from} to {@code to}, the first opened by {@code opening}. */
    private static List<String> fives(String opening, int from, int to) {
        var out = new ArrayList<String>();
        for (int n = from; n <= to; n += 5) {
            out.add((n == from ? opening : "The last topic's heading: A topic") + exchanges(n, n + 4));
        }
        return out;
    }

    /** The default answer's topic for each part of five from exchange {@code from} to {@code to}. */
    private List<StoredTopic> defaultTopics(Seeded seeded, int from, int to) {
        var out = new ArrayList<StoredTopic>();
        for (int n = from + 4; n <= to; n += 5) out.add(topic("A topic", seeded.lastIdOf(n), stub.compaction));
        return out;
    }

    private static void attach(Message message, String name) {
        var a = new MessageAttachment();
        a.message = message;
        a.uuid = UUID.randomUUID().toString();
        a.originalFilename = name;
        a.storagePath = "attachments/" + a.uuid;
        a.mimeType = name.endsWith(".png") ? "image/png" : "text/markdown";
        a.sizeBytes = 42;
        a.kind = name.endsWith(".png") ? MessageAttachment.KIND_IMAGE : MessageAttachment.KIND_FILE;
        a.save();
    }

    private static long storeTopic(long conversationId, String heading, long throughMessageId) {
        var t = new ConversationTopic();
        t.conversation = Conversation.findById(conversationId);
        t.heading = heading;
        t.throughMessageId = throughMessageId;
        t.model = "seeded";
        t.save();
        return t.id;
    }

    private static List<StoredTopic> topics(long conversationId) {
        return Tx.run(() -> {
            List<ConversationTopic> rows = ConversationTopic.find("conversation.id = ?1 ORDER BY throughMessageId",
                    conversationId).fetch();
            return rows.stream().map(t -> new StoredTopic(t.heading, t.throughMessageId, t.model)).toList();
        });
    }

    private static void awaitSummary(long conversationId) {
        var running = ConversationTopics.runningForTest(conversationId);
        if (running == null) return;
        try {
            running.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the summary of conversation " + conversationId + " did not end", e);
        }
    }

    /** Forgets what a restart forgets, ends {@code turnsFirst}'s turns, and waits for the start's reload to be done. */
    private static void restart(Runnable turnsFirst) {
        try {
            ConversationTopics.restartForTest(turnsFirst).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the start's reload did not end", e);
        }
    }

    /** Runs {@code action}, then waits until a summary of the conversation that it started on another thread ends. */
    private static void awaitSummaryStartedBy(long conversationId, Runnable action) {
        var ended = new CompletableFuture<Void>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_OUTLINE.equals(type)
                    && Long.valueOf(conversationId).equals(data.get("conversationId"))
                    && Boolean.FALSE.equals(data.get("summarizing"))) {
                ended.complete(null);
            }
        });
        try {
            action.run();
            ended.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("no summary of conversation " + conversationId + " ended", e);
        } finally {
            unsubscribe.run();
        }
    }

    /**
     * Asks for the conversation's due part at hours 1 to 3 after {@code start}, the model answering with no heading each
     * time, so the third stores a heading of the part's own; the outline's INFO lines from the third ask on.
     */
    private List<String> answeredWithNoHeadingThreeTimes(Seeded seeded, Instant start) {
        stub.answer(stub.compaction, "\n", "\n", "\n");
        Consumer<Integer> askAt = hour -> AppClock.runWith(Clock.fixed(start.plus(Duration.ofHours(hour)), ZoneOffset.UTC),
                () -> {
                    assertTrue(ConversationTopics.nudge(seeded.conversationId(), true), "a part is due at hour " + hour);
                    awaitSummary(seeded.conversationId());
                });
        askAt.accept(1);
        askAt.accept(2);
        assertEquals(List.of(), topics(seeded.conversationId()), "two answers with no heading store nothing");
        return EventLogger.captureMatchingForTest(e -> "outline".equals(e.category())
                        && seeded.agentName().equals(e.agentId()) && e.level().equals("INFO"), _ -> askAt.accept(3)).stream()
                .map(e -> e.level() + " " + e.message().replaceAll("in \\d+ ms", "in N ms")).toList();
    }

    /** Deletes the conversation while its part's model call is held, then lets the call answer; what it logged. */
    private List<String> deletedMidCall(Seeded seeded) {
        stub.hold();
        try {
            return EventLogger.captureMatchingForTest(e -> "outline".equals(e.category())
                    && seeded.agentName().equals(e.agentId()), _ -> {
                assertTrue(ConversationTopics.nudge(seeded.conversationId(), true));
                AwaitFixture.await().untilAsserted(() -> assertEquals(1, stub.requests(stub.compaction).size(),
                        "the part's call reached its model"));
                assertEquals(1, Tx.run(() -> ConversationService.deleteByIds(List.of(seeded.conversationId()))));
                stub.release();
                awaitSummary(seeded.conversationId());
            }).stream().map(e -> e.level() + " " + e.message()).toList();
        } finally {
            stub.release();
        }
    }
}
