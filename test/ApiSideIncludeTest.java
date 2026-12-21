import agents.AgentRunner;
import agents.ConversationSink;
import agents.QueueDrainOrchestrator;
import agents.SideConversations;
import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import jobs.TelegramStreamingRecoveryJob;
import memory.MemoryAutoCapture;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.PendingInbound;
import org.h2.api.Trigger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.InboundRecoverySweep;
import services.InterruptedRequests;
import services.NotificationBus;
import services.Tx;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * JF-692 over HTTP: Include queues a side conversation's latest answer in its parent's line as the operator's request,
 * under a line naming the side, saved with a kind the transcript labels and links by, and only once per answer; the
 * Side list shows it included, and the operator reorders that list without changing how any side runs.
 */
class ApiSideIncludeTest extends FunctionalTest {

    private static final String TITLE = "Find which certbot hook reloads nginx";
    private static final String OLD_ANSWER = "The deploy hook, I think.";
    private static final String ANSWER = "Only /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh reloads nginx.";
    private static final String FRAMED = "From side conversation \u201c" + TITLE + "\u201d:\n\n" + ANSWER;
    private static final String NOOP = "jf692_noop";
    /**
     * The system clock with a part below the microsecond, as Linux's has and macOS's lacks. H2 keeps microseconds,
     * rounding half up, so seeding under it shows on any OS whether a test expects the time the API reads back, or
     * probes a boundary from the time in memory.
     */
    private static final Clock SUB_MICROSECOND = Clock.offset(Clock.systemUTC(), Duration.ofNanos(600));
    private final List<Long> used = new ArrayList<>();

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void tearDown() {
        used.forEach(ConversationQueue::forgetForTest);
    }

    @Test
    void includingAnAnswerWhileNothingRunsInTheParentRunsItThereUnderALineNamingTheSide() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonObject>();
        try (var model = HeldModel.replying(request -> {
            requests.add(request);
            return HeldModel.replyCompletion();
        })) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + OLD_ANSWER,
                    "user Check the deploy folder too.", "assistant " + ANSWER);
            var heard = new CopyOnWriteArrayList<Object>();
            var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
                if (NotificationBus.BUS_CONVERSATION_SIDES.equals(type)) heard.add(data.get("conversationId"));
            });
            try {
                assertBody("{\"result\":\"started\"}", include(parent, side));
                awaitIdle(parent.id);
            } finally {
                unsubscribe.run();
            }

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(1, requests.size());
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED),
                    wire(requests.getFirst()).subList(1, 4), "the parent's model reads the answer under its line");
            var row = savedRow(parent.id, FRAMED);
            assertEquals("side_answer", row.get("messageKind").getAsString());
            assertEquals(metadata(side, ANSWER), row.get("metadata"));
            var listed = new JsonArray();
            listed.add(sideJson(side, "included", includedAt(side), null));
            assertEquals(listed, sides(parent));
            assertEquals(List.of(parent.id), heard, "a page open on the parent heard the side's state change");
        }
    }

    @Test
    void anIncludedAnswersTurnCapturesNoMemoryFromTheSidesWordsWhileTheOperatorsOwnTurnDoes() throws Exception {
        try (var model = HeldModel.answering()) {
            var included = seedParent(model.provider);
            var side = seedSide(included, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            var plain = seedParent(model.provider);
            var skipped = "Auto-capture skipped: conversation %d's turn answered a side conversation's included answer, "
                    .formatted(included.id) + "whose words are the side's, not the operator's";

            EventLogger.captureMatchingForTest(e -> skipped.equals(e.message()), seen -> {
                try {
                    assertBody("{\"result\":\"started\"}", include(included, side));
                    awaitIdle(included.id);
                    assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(plain,
                            "Summarize the incident."))).get("status").getAsString());
                    awaitIdle(plain.id);
                    // Capture follows the turn's release of its line, so wait for each turn's decision.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while ((seen.isEmpty() || !MemoryAutoCapture.captureRequestedForTest(plain.id))
                            && System.nanoTime() < deadline) {
                        Thread.sleep(50);
                    }
                } catch (InterruptedException e) {
                    // The flag stays clear: this thread reads H2 next, and an interrupt there closes the database file.
                    throw new AssertionError("interrupted while waiting for the turns' capture decisions", e);
                }
                assertEquals(1, seen.size(), "the included answer's turn says why it captured nothing");
            });

            var shown = transcript(included.id);
            assertEquals(List.of("user " + FRAMED, "assistant " + HeldModel.REPLY),
                    shown.subList(shown.size() - 2, shown.size()), "test precondition: the included answer's turn replied");
            assertEquals(List.of(false, true), List.of(MemoryAutoCapture.captureRequestedForTest(included.id),
                    MemoryAutoCapture.captureRequestedForTest(plain.id)),
                    "the side's words are never captured as the operator's; the operator's own turn still is");
        }
    }

    @Test
    void anAnswerIncludedWhileTheParentsReplyRunsWaitsInItsLineAndRunsInItsTurn() throws Exception {
        try (var model = new HeldModel((held, exchange, request) -> {
            // The parent's own turn, the first call; the included answer's turn answers at once.
            if (!wire(request).contains("user " + FRAMED)) held.awaitRelease();
            LlmReplyFixture.send(exchange, HeldModel.replyCompletion());
        })) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(parent,
                    "Summarize the incident."))).get("status").getAsString());
            assertTrue(model.called.await(30, TimeUnit.SECONDS), "the parent's turn never called the model");

            assertBody("{\"result\":\"queued\"}", include(parent, side));

            var pending = queue(parent).getAsJsonArray("pending");
            assertEquals(1, pending.size());
            var waiting = pending.get(0).getAsJsonObject();
            assertEquals(List.of(FRAMED, "side_answer", metadata(side, ANSWER).toString()),
                    List.of(waiting.get("text").getAsString(), waiting.get("messageKind").getAsString(),
                            waiting.get("metadata").toString()),
                    "the page draws it waiting under its label, as its saved row");
            var stored = storedRow(parent.id);
            assertEquals("side_answer", stored.messageKind);
            assertEquals(metadata(side, ANSWER), JsonParser.parseString(stored.metadata));
            assertEquals(new Message.Kind("side_answer", stored.metadata), ConversationQueue.restore(stored).kind(),
                    "a restart runs it as an included answer too");
            model.release();
            awaitIdle(parent.id);

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user Summarize the incident.",
                    "assistant " + HeldModel.REPLY, "user " + FRAMED, "assistant " + HeldModel.REPLY),
                    transcript(parent.id));
            assertEquals(metadata(side, ANSWER), savedRow(parent.id, FRAMED).get("metadata"));
        }
    }

    @Test
    void anAnswerIsIncludedOnceUntilTheSideAnswersAgain() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + OLD_ANSWER);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);

            assertError(409, "side_already_included", "Its latest answer is already included.", include(parent, side));
            assertEquals(4, transcript(parent.id).size(), "nothing more was queued");

            var newer = append(side, "user Check the deploy folder too.", "assistant " + ANSWER);
            var answered = new JsonArray();
            answered.add(sideJson(side, "answered", newer, null));
            assertEquals(answered, sides(parent), "a new answer makes it answered again");
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);

            var rows = transcript(parent.id);
            assertEquals(List.of("user From side conversation \u201c" + TITLE + "\u201d:\n\n" + OLD_ANSWER,
                    "assistant " + HeldModel.REPLY, "user " + FRAMED, "assistant " + HeldModel.REPLY),
                    rows.subList(2, 6));
        }
    }

    @Test
    void aSideThatRunsFailedOrHasNotAnsweredHasNothingToIncludeAndNothingChanges() {
        var parent = seedParent("no-such-provider");
        var stopped = seedSide(parent, "stopped", "user Check it.", "stop Stopped.");
        var unanswered = seedSide(parent, "unanswered", "user Is it up?");
        var empty = seedSide(parent, "empty");
        var running = seedSide(parent, "running", "user Is it up?", "assistant It is.");
        assertTrue(ConversationQueue.tryAcquire(running.id(), new ConversationQueue.QueuedMessage("Again?", "web",
                "admin", parent.agent)));
        used.add(running.id());

        var message = "It has no answer to include: it is still running, it failed, or it has not answered yet.";
        for (var side : List.of(stopped, unanswered, empty, running)) {
            assertError(409, "side_not_answered", message, include(parent, side));
        }

        assertEquals(List.of("user Is the hook fixed?", "assistant Not yet."), transcript(parent.id));
        assertEquals(0, queue(parent).getAsJsonArray("pending").size());
        assertEquals(List.of("running", "failed", "failed", "failed"), states(parent));
    }

    @Test
    void aSideHoldingOnlyTheRowsItCopiedHasFailedAndItsParentsReplyIsNoAnswerToInclude() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Is the hook fixed?", "assistant Not yet.");
        // The rows a fork copies, whose turn then saved nothing, once a restart has dropped the failure it recorded.
        var createdAt = Tx.run(() -> {
            Conversation row = Conversation.findById(side.id());
            row.sideInheritedThrough = rowIds(side.id()).getLast();
            row.save();
            return row.createdAt.toString();
        });
        busyWith(parent, 0);

        var listed = new JsonArray();
        listed.add(sideJson(side, "failed", createdAt, SideConversations.NO_REPLY));
        assertEquals(listed, sides(parent));
        assertError(409, "side_not_answered",
                "It has no answer to include: it is still running, it failed, or it has not answered yet.",
                include(parent, side));
        assertEquals(List.of(), pendingTexts(parent), "the parent's own reply was not sent back to it");
    }

    @Test
    void anIncludeWithNineteenWaitingQueuesItAndWithTwentyIsRefusedAndChangesNothing() {
        var parent = seedParent("no-such-provider");
        var first = seedSide(parent, "first", "user Is it up?", "assistant It is up.");
        var second = seedSide(parent, "second", "user Is it down?", "assistant It is not.");
        busyWith(parent, 19);

        assertBody("{\"result\":\"queued\"}", include(parent, first));
        assertError(409, "queue_full", "20 messages are waiting.", include(parent, second));

        var pending = queue(parent).getAsJsonArray("pending");
        assertEquals(20, pending.size());
        assertEquals("From side conversation \u201cfirst\u201d:\n\nIt is up.",
                pending.get(19).getAsJsonObject().get("text").getAsString());
        assertEquals(List.of("answered", "included"), states(parent), "the refused side can be included later");
    }

    @Test
    void anIncludeIntoAFullLineNeverMarksItsSideSoAnotherTabsIncludeIsNotRefusedAsIncluded() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 20);
        var outcome = new AtomicReference<SideConversations.Include>();
        Thread include = null;
        var gate = holdRow(side.id());
        try {
            include = Thread.ofPlatform().start(() -> outcome.set(SideConversations.include(parent.id, side.id())));
            for (int i = 0; i < 600 && include.isAlive() && gate[0].getCount() == 1; i++) Thread.sleep(50);
            assertEquals(1, gate[0].getCount(), "a full line refused the Include before it wrote the side's row");
        } finally {
            releaseRow(gate, include);
        }

        assertEquals(SideConversations.Include.FULL, outcome.get());
        assertEquals(List.of("answered"), states(parent));
        assertEquals(20, pendingTexts(parent).size());
    }

    @Test
    void aLineThatFillsWhileItsSideIsMarkedPutsTheMarkBackAndTellsEveryTab() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 19);
        var outcome = new AtomicReference<SideConversations.Include>();
        var heard = new CopyOnWriteArrayList<Object>();
        Runnable unsubscribe = () -> {};
        Thread include = null;
        var gate = holdRow(side.id());
        try {
            include = Thread.ofPlatform().start(() -> outcome.set(SideConversations.include(parent.id, side.id())));
            assertTrue(gate[0].await(30, TimeUnit.SECONDS), "test precondition: the Include found room and marks");
            ConversationQueue.tryAcquire(parent.id, request(parent, "Msg 20"));
            assertEquals(20, pendingTexts(parent).size(), "test precondition: the line filled meanwhile");
            unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
                if (NotificationBus.BUS_CONVERSATION_SIDES.equals(type)) heard.add(data.get("conversationId"));
            });
        } finally {
            releaseRow(gate, include);
            unsubscribe.run();
        }

        assertEquals(SideConversations.Include.FULL, outcome.get());
        assertEquals(List.of("answered"), states(parent));
        assertEquals(List.of(parent.id), heard, "a page open on the parent reads the side answered again");
    }

    @Test
    void anIncludeNamingNoSideOfTheConversationIsNotFound() {
        var parent = seedParent("no-such-provider");
        var other = seedParent("no-such-provider");
        var ofOther = seedSide(other, "of another", "user Is it up?", "assistant It is up.");

        var gone = "It's no side conversation of this one: it may have been deleted.";
        assertError(404, "not_found", gone, include(parent, ofOther));
        assertError(404, "not_found", gone, POST("/api/conversations/" + parent.id + "/sides/999999/include",
                "application/json", "{}"));
        assertError(404, "not_found", gone, POST("/api/conversations/" + ofOther.id() + "/sides/" + parent.id
                + "/include", "application/json", "{}"));
        assertError(400, "invalid_request", "The side conversation id is not a number.",
                POST("/api/conversations/" + parent.id + "/sides/abc/include", "application/json", "{}"));
        assertIsNotFound(POST("/api/conversations/999999/sides/" + ofOther.id() + "/include", "application/json", "{}"));
        assertEquals(List.of("user Is the hook fixed?", "assistant Not yet."), transcript(parent.id));
        assertEquals(List.of(), pendingTexts(parent));
        assertEquals(List.of("answered"), states(other));
    }

    @Test
    void aSideThatReadOutsideTextMarksTheParentItsAnswerIsIncludedInAndAnotherSideDoesNot() {
        var marked = seedParent("no-such-provider");
        var plain = seedParent("no-such-provider");
        var markedSide = seedSide(marked, "marked", "user Read the page.", "assistant It says hello.");
        var plainSide = seedSide(plain, "plain", "user Is it up?", "assistant It is up.");
        ConversationService.markReadOutsideContent(markedSide.id());
        busyWith(marked, 0);
        busyWith(plain, 0);

        assertBody("{\"result\":\"queued\"}", include(marked, markedSide));
        assertBody("{\"result\":\"queued\"}", include(plain, plainSide));

        assertEquals(List.of(true, false), Tx.run(() -> List.of(
                Conversation.<Conversation>findById(marked.id).readOutsideContent,
                Conversation.<Conversation>findById(plain.id).readOutsideContent)));
    }

    @Test
    void anIncludeWhoseParentsOutsideTextMarkCannotBeWrittenStillQueuesItAndTheParentCountsAsHavingReadIt() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Read the page.", "assistant " + ANSWER);
        ConversationService.markReadOutsideContent(side.id());
        busyWith(parent, 0);

        // A check the parent's mark breaks fails its write, as a row its own turn holds past the lock timeout would.
        refusing("jf692_parent_mark", "id <> " + parent.id + " OR read_outside_content = FALSE",
                () -> assertBody("{\"result\":\"queued\"}", include(parent, side)));

        assertEquals(List.of(FRAMED), pendingTexts(parent));
        assertEquals(List.of("included"), states(parent));
        assertTrue(ConversationService.hasReadOutsideContent(parent.id), "the parent's turn finds the mark in memory");
    }

    @Test
    void anIncludeWhoseMarkCannotBeWrittenIs500AndLeavesTheSideAnsweredToIncludeAgain() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);

        refusing("jf692_side_mark", "id <> " + side.id() + " OR side_included_through IS NULL", () -> {
            assertError(500, "internal_error", "Its answer could not be marked included, so it was not queued.",
                    include(parent, side));
            assertEquals(List.of(), pendingTexts(parent));
            assertEquals(List.of("answered"), states(parent));
        });

        assertBody("{\"result\":\"queued\"}", include(parent, side));
        assertEquals(List.of(FRAMED), pendingTexts(parent));
        assertEquals(List.of("included"), states(parent));
    }

    @Test
    void anIncludeWhoseQueueingFailsAfterTheMarkPutsTheMarkBackSoTheAnswerCanBeIncludedAgain() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);

        // FunctionalTest hands the request's exception back rather than rendering the 500 a browser sees.
        var thrown = new AtomicReference<Throwable>();
        refusingReadsOnceMarked(side, () -> thrown.set(assertThrows(RuntimeException.class, () -> include(parent, side))));

        var cause = thrown.get();
        while (cause.getCause() != null) cause = cause.getCause();
        assertEquals("reads of the message table are refused", cause.getMessage(), "the line's check failed");
        assertEquals(List.of(), pendingTexts(parent));
        assertEquals(List.of("answered"), states(parent), "the side shows its answer not included");
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        assertEquals(List.of(FRAMED), pendingTexts(parent));
    }

    @Test
    void twoIncludesOfOneAnswerAtOnceQueueItOnceAndRefuseTheOther() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        var outcomes = new CopyOnWriteArrayList<SideConversations.Include>();
        var threads = new ArrayList<Thread>();
        // Both have read the side answered before either marks it.
        synchronized (markLock()) {
            for (int i = 0; i < 2; i++) {
                threads.add(Thread.ofPlatform().start(() -> outcomes.add(SideConversations.include(parent.id,
                        side.id()))));
            }
            for (var thread : threads) awaitBlockedIn(thread, SideConversations.class, "includeLatest");
        }
        for (var thread : threads) thread.join(TimeUnit.SECONDS.toMillis(30));

        assertEquals(List.of(SideConversations.Include.QUEUED, SideConversations.Include.ALREADY_INCLUDED),
                outcomes.stream().sorted().toList());
        assertEquals(List.of(FRAMED), pendingTexts(parent));
        assertEquals(List.of("included"), states(parent));
    }

    @Test
    void anIncludeWaitingOnItsSidesRowLeavesTheParentsLineFreeAndThenQueuesTheAnswer() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 1);
        var outcome = new AtomicReference<SideConversations.Include>();
        Thread include = null;
        // The side's row held while its mark waits, as the side's own turn holds it while it builds a prompt.
        var gate = holdRow(side.id());
        try {
            include = Thread.ofPlatform().start(() -> outcome.set(SideConversations.include(parent.id, side.id())));
            assertTrue(gate[0].await(30, TimeUnit.SECONDS), "test precondition: the Include reached the side's row");

            var line = CompletableFuture.supplyAsync(() -> ConversationQueue.waitingLine(parent.id, null, null, null)
                    .stream().map(w -> w.message().text()).toList());
            assertEquals(List.of("Msg 1"), line.get(5, TimeUnit.SECONDS), "the parent's line answers meanwhile");
        } finally {
            releaseRow(gate, include);
        }

        assertEquals(SideConversations.Include.QUEUED, outcome.get());
        assertEquals(List.of("Msg 1", FRAMED), pendingTexts(parent));
        assertEquals(List.of("included"), states(parent));
    }

    @Test
    void sendingAnIncludedAnswerAgainRunsTheSameRequestOfTheSameKindInPlaceOfItsRow() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            var included = savedRow(parent.id, FRAMED).get("id").getAsLong();
            var before = rowIds(parent.id);

            assertBody("{\"result\":\"started\"}", requeue(parent, included));
            awaitIdle(parent.id);

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            var after = rowIds(parent.id);
            assertEquals(before.subList(0, 2), after.subList(0, 2), "the rows above the answer stay as they were");
            assertEquals(List.of(), after.subList(2, 4).stream().filter(before::contains).toList(),
                    "the answer and its reply were taken out, and its turn saved both again");
            var again = savedRow(parent.id, FRAMED);
            assertEquals(List.of("side_answer", metadata(side, ANSWER).toString()),
                    List.of(again.get("messageKind").getAsString(), again.get("metadata").toString()));
            assertEquals(List.of("included"), states(parent), "the side still shows its answer included");
        }
    }

    @Test
    void sendingAnIncludedAnswerAgainTakesOutTheParentsRowsAloneAndNoNewerRowOfAnotherConversation()
            throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            var other = seedParent(model.provider);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            var included = savedRow(parent.id, FRAMED).get("id").getAsLong();
            // Rows saved after the answer, with higher ids: the side keeps working after its answer went.
            append(side, "user And the renew hook?", "assistant It only logs.");
            Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(other.id), "Unrelated words."));
            var sideRows = rowIds(side.id());
            var otherRows = rowIds(other.id);
            var parentAbove = rowIds(parent.id).subList(0, 2);

            assertBody("{\"result\":\"started\"}", requeue(parent, included));
            awaitIdle(parent.id);

            assertEquals(List.of(sideRows, otherRows, parentAbove),
                    List.of(rowIds(side.id()), rowIds(other.id), rowIds(parent.id).subList(0, 2)),
                    "the side's rows, the other conversation's and the parent's rows above the answer all stay");
        }
    }

    @Test
    void anIncludedAnswerRedirectedIntoAReplyIsSentAgainAsAnIncludedAnswerUnderItsLine() throws Exception {
        sendSteeredIncludedAnswerAgain(ConversationQueue.SteerForm.REDIRECT);
    }

    @Test
    void anIncludedAnswerAskedDuringAReplyIsSentAgainAsAnIncludedAnswerWithoutTheAsksFraming() throws Exception {
        sendSteeredIncludedAnswerAgain(ConversationQueue.SteerForm.ASK);
    }

    @Test
    void anIncludeWhoseSideIsDeletedWhileItWaitsForTheLineIsNotFoundAndQueuesNothing() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);

        var outcome = includeWhileTheLineIsHeld(parent, side,
                () -> Tx.run(() -> ConversationService.deleteByIds(List.of(side.id()))));

        assertEquals(SideConversations.Include.NOT_A_SIDE, outcome);
        assertEquals(List.of(), pendingTexts(parent));
        assertEquals(new JsonArray(), sides(parent));
    }

    @Test
    void anIncludeWhoseSideAnswersAgainWhileItWaitsForTheLineIncludesTheNewerAnswer() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + OLD_ANSWER);
        busyWith(parent, 0);

        var outcome = includeWhileTheLineIsHeld(parent, side,
                () -> append(side, "user Check the deploy folder too.", "assistant " + ANSWER));

        assertEquals(SideConversations.Include.QUEUED, outcome);
        assertEquals(List.of(FRAMED), pendingTexts(parent), "only the side's latest answer goes (D22)");
        assertEquals(List.of("included"), states(parent));
    }

    @Test
    void anIncludeWhoseSideTakesANewPromptWhileItWaitsForTheLineHasNoAnswerToIncludeAndQueuesNothing()
            throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);

        var outcome = includeWhileTheLineIsHeld(parent, side, () -> append(side, "user Check the deploy folder too."));

        assertEquals(SideConversations.Include.NO_ANSWER, outcome);
        assertEquals(List.of(), pendingTexts(parent));
        assertNull(Tx.run(() -> Conversation.<Conversation>findById(side.id()).sideIncludedThrough),
                "the answer it read is not marked included");
    }

    @Test
    void anIncludedAnswerSteeredIntoTheRunningReplyIsSavedAsARedirectHoldingItsSideAndTheAnswerAlone()
            throws Exception {
        steerIncludedAnswer(ConversationQueue.SteerForm.REDIRECT, FRAMED);
    }

    @Test
    void anIncludedAnswerAskedDuringTheRunningReplyIsSavedAsAnAskHoldingItsSideAndTheAnswerAlone() throws Exception {
        steerIncludedAnswer(ConversationQueue.SteerForm.ASK, ConversationQueue.SteerForm.ASK.content(FRAMED));
    }

    @Test
    void anIncludedAnswerStoppedWhileItRunsAndQueuedAgainIsSavedAgainAsAnIncludedAnswer() throws Exception {
        try (var model = HeldModel.held()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            assertTrue(model.called.await(30, TimeUnit.SECONDS), "the included answer's turn never called the model");
            var turn = queue(parent).getAsJsonObject("running").get("turn").getAsLong();
            assertBody("{\"stopped\":true}", POST("/api/conversations/" + parent.id + "/stop", "application/json",
                    "{\"turn\":" + turn + "}"));
            model.release();
            awaitIdle(parent.id);
            var interrupted = queue(parent).getAsJsonArray("interrupted");
            assertEquals(1, interrupted.size(), "the stop listed the included answer as interrupted");
            var entry = interrupted.get(0).getAsJsonObject().get("id").getAsLong();

            assertBody("{\"result\":\"started\"}", POST("/api/conversations/" + parent.id + "/queue/interrupted/"
                    + entry + "/requeue", "application/json", "{}"));
            awaitIdle(parent.id);

            var rows = savedRows(parent.id, FRAMED);
            assertEquals(2, rows.size(), "the stopped request's row, and the one its run again saved");
            for (var row : rows) assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(row));
            var shown = transcript(parent.id);
            assertEquals(List.of("user " + FRAMED, "assistant " + HeldModel.REPLY),
                    shown.subList(shown.size() - 2, shown.size()));
        }
    }

    @Test
    void anIncludedAnswerSentAgainWithNineteenPausedTakesOutItsReplyAndItsFilesAndRunsAgainUnderItsLabel()
            throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            var included = seedIncluded(parent, side);
            long reply = Tx.run(() -> {
                Conversation conversation = Conversation.findById(parent.id);
                ConversationService.appendAssistantMessage(conversation, "Checking the hook.", null);
                var saved = ConversationService.appendAssistantMessage(conversation, "It reloads nginx.", null);
                var file = new MessageAttachment();
                file.message = saved;
                file.uuid = UUID.randomUUID().toString();
                file.originalFilename = "reload-nginx.sh";
                file.storagePath = "attachments/reload-nginx.sh";
                file.mimeType = "text/x-shellscript";
                file.sizeBytes = 42;
                file.kind = MessageAttachment.KIND_FILE;
                file.save();
                return saved.id;
            });
            pausedLine(parent, 19);

            assertBody("{\"result\":\"started\"}", requeue(parent, included));
            awaitIdle(parent.id);

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(savedRow(parent.id, FRAMED)));
            assertEquals(0L, Tx.run(() -> MessageAttachment.count("message.id = ?1", reply)),
                    "the reply's file went with it");
            var pending = queue(parent).getAsJsonArray("pending");
            assertEquals(19, pending.size(), "the paused requests kept their places");
            pending.forEach(p -> assertTrue(p.getAsJsonObject().get("paused").getAsBoolean()));
            assertError(404, "not_found", "No message of this conversation has that id: it was sent again or deleted.",
                    requeue(parent, included));
        }
    }

    @Test
    void anIncludedAnswerSentAgainDeletesTheFilesOfTheVideosInTheRowsItTookOutAndNoOtherUpload() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            var above = upload(parent, "Is the hook fixed?", "notes.txt");
            var included = seedIncluded(parent, side);
            var after = Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(parent.id),
                    "And this clip?").id);
            var video = upload(parent, after, "clip.mp4");
            var transcode = video.resolveSibling(video.getFileName() + ".llm.mp3");
            var frames = video.resolveSibling(video.getFileName() + ".frames");
            Files.write(transcode, new byte[] {1});
            Files.createDirectories(frames.resolve("2"));
            Files.writeString(frames.resolve("duration"), "4.0");
            Files.write(frames.resolve("2/0.jpg"), new byte[] {(byte) 0xFF, (byte) 0xD8});

            assertBody("{\"result\":\"started\"}", requeue(parent, included));
            awaitIdle(parent.id);

            assertEquals(List.of(false, false, false, true),
                    List.of(Files.exists(video), Files.exists(transcode), Files.exists(frames), Files.exists(above)));
        }
    }

    /** An upload of {@code filename}, with a file of its own, on the parent's first row holding {@code content}. */
    private static Path upload(Conversation parent, String content, String filename) throws IOException {
        long row = Tx.run(() -> {
            Message message = Message.find("conversation.id = ?1 AND content = ?2 ORDER BY id", parent.id, content)
                    .first();
            return message.id;
        });
        return upload(parent, row, filename);
    }

    /** An upload of {@code filename}, with a file of its own, on the row {@code messageId}; its file. */
    private static Path upload(Conversation parent, long messageId, String filename) throws IOException {
        var uuid = UUID.randomUUID().toString();
        var leaf = uuid + filename.substring(filename.lastIndexOf('.'));
        var agentName = Tx.run(() -> {
            Message message = Message.findById(messageId);
            var file = new MessageAttachment();
            file.message = message;
            file.uuid = uuid;
            file.originalFilename = filename;
            file.storagePath = message.conversation.agent.name + "/attachments/" + parent.id + "/" + leaf;
            file.mimeType = filename.endsWith(".mp4") ? "video/mp4" : "text/plain";
            file.sizeBytes = 4;
            file.kind = MessageAttachment.kindForMime(file.mimeType);
            file.save();
            return message.conversation.agent.name;
        });
        var path = AgentService.acquireWorkspacePath(agentName, "attachments/" + parent.id + "/" + leaf);
        Files.createDirectories(path.getParent());
        Files.write(path, new byte[] {0, 0, 0, 24});
        return path;
    }

    @Test
    void anIncludedAnswerSentAgainWhileATurnRunsInTheParentIsRefusedAndTakesNoRowOut() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        var included = seedIncluded(parent, side);
        Tx.run(() -> ConversationService.appendAssistantMessage(Conversation.findById(parent.id), HeldModel.REPLY,
                null));
        busyWith(parent, 0);
        // The running turn's request and first round, saved after the reply the rewind would start above.
        Tx.run(() -> {
            Conversation conversation = Conversation.findById(parent.id);
            ConversationService.appendUserMessage(conversation, "Summarize the incident.");
            ConversationService.appendAssistantMessage(conversation, "Reading the log.", null);
        });

        assertError(409, "reply_running", "A reply is running in this conversation: send it again once it ends.",
                requeue(parent, included));

        assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                "assistant " + HeldModel.REPLY, "user Summarize the incident.", "assistant Reading the log."),
                transcript(parent.id));
        assertEquals(List.of(), pendingTexts(parent));
    }

    @Test
    void anIncludedAnswerThatCannotBeSentAgainIsRefusedAndStaysWhereItIs() {
        var parent = seedParent("no-such-provider");
        var other = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        var included = seedIncluded(parent, side);
        var plain = Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(other.id), "Plain words.")
                .id);

        assertError(404, "not_found", "No message of this conversation has that id: it was sent again or deleted.",
                requeue(parent, plain));
        assertError(404, "not_found", "No message of this conversation has that id: it was sent again or deleted.",
                requeue(parent, 999_999_999L));
        assertError(400, "invalid_request", "It is no side conversation's included answer.", requeue(other, plain));
        assertError(400, "invalid_request", "The message id is not a number.",
                POST("/api/conversations/" + parent.id + "/messages/abc/requeue", "application/json", "{}"));
        Tx.run(() -> ConversationService.appendAssistantMessage(Conversation.findById(parent.id), HeldModel.REPLY,
                null));
        pausedLine(parent, 20);
        assertError(409, "queue_full", "20 messages are waiting.", requeue(parent, included));

        assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                "assistant " + HeldModel.REPLY), transcript(parent.id), "a refusal leaves its reply under it");
        assertEquals(20, queue(parent).getAsJsonArray("pending").size());
    }

    @Test
    void anIncludedAnswerWhoseRowCannotBeTakenOutIs500AndKeepsItsReplyInTheTranscriptAndTheSearchIndex()
            throws Exception {
        try (var model = HeldModel.answering(); var _ = LuceneTestIndex.openLease()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            var included = seedIncluded(parent, side);
            var reply = "The deploy hook reloads it: jf692reloadtoken.";
            long replyId = Tx.run(() -> ConversationService.appendAssistantMessage(Conversation.findById(parent.id),
                    reply, null).id);
            var search = new DirectLuceneMessageSearchRepository();
            assertEquals(List.of(replyId), search.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE,
                    "jf692reloadtoken", 10), "test precondition: the reply is indexed");
            // A row that references it makes its delete fail, after its reply's, as a database refusing the write would.
            Tx.run(() -> {
                JPA.em().createNativeQuery("CREATE TABLE jf692_hold (message_id BIGINT NOT NULL REFERENCES message(id))")
                        .executeUpdate();
                JPA.em().createNativeQuery("INSERT INTO jf692_hold VALUES (?1)").setParameter(1, included)
                        .executeUpdate();
            });
            try {
                assertError(500, "internal_error",
                        "It could not be taken out of the transcript, so it was not queued again.",
                        requeue(parent, included));
            } finally {
                Tx.run(() -> JPA.em().createNativeQuery("DROP TABLE IF EXISTS jf692_hold").executeUpdate());
            }

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED, "assistant " + reply),
                    transcript(parent.id));
            assertEquals(List.of(), pendingTexts(parent));
            assertEquals(List.of(replyId), search.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE,
                    "jf692reloadtoken", 10), "the reply kept is still found");

            assertBody("{\"result\":\"started\"}", requeue(parent, included));
            awaitIdle(parent.id);
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(List.of(), search.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE, "jf692reloadtoken", 10),
                    "the reply taken out is no longer found");
        }
    }

    @Test
    void cancelingAWaitingIncludeLeavesItsSideAnsweredAndTellsEveryTabSoItCanBeIncludedAgain() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        assertEquals(List.of("included"), states(parent), "test precondition: the side shows its answer included");

        var heard = sidesHeard(() -> assertBody("{\"result\":\"done\"}", cancel(parent, pendingId(parent, FRAMED))));

        assertEquals(List.of(), pendingTexts(parent));
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of(parent.id), heard, "a page open on the parent reads the side answered again");
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        assertEquals(List.of(FRAMED), pendingTexts(parent));
    }

    @Test
    void aCancelWhoseSideCannotBeMarkedAnsweredStillCancelsAndSaysWhyItsSideStaysIncluded() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        var why = "Side conversation %d stays marked included though its answer left conversation %d: "
                .formatted(side.id(), parent.id);
        var heard = new ArrayList<Object>();

        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith(why), _ ->
                refusing("jf955_side_mark", "id <> " + side.id() + " OR side_included_through IS NOT NULL", () ->
                        heard.addAll(sidesHeard(() -> assertBody("{\"result\":\"done\"}",
                                cancel(parent, pendingId(parent, FRAMED)))))));

        assertEquals(List.of(), pendingTexts(parent));
        assertEquals(List.of("included"), states(parent));
        assertEquals(List.of(), heard, "nothing changed in the Side list");
        assertEquals(List.of(List.of("WARN", "queue")), logged.stream().map(e -> List.of(e.level(), e.category()))
                .toList());
    }

    @Test
    void aCopyTakenOutWhileAnIncludeOfItsSideWaitsForTheLineLeavesThatIncludesMark() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);

        var outcome = includeWhileTheLineIsHeld(parent, side, () -> {
            // As a Cancel of an earlier answer's copy does once that copy has left the line.
            var recheck = Thread.ofPlatform().start(() -> SideConversations.takenOut(parent.id,
                    List.of(new Message.Kind("side_answer", metadata(side, OLD_ANSWER).toString()))));
            try {
                assertTrue(recheck.join(Duration.ofSeconds(10)),
                        "the recheck leaves the side to the Include under way, and waits for no line");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(SideConversations.Include.QUEUED, outcome);
        assertEquals(List.of(FRAMED), pendingTexts(parent));
        assertEquals(List.of("included"), states(parent));
    }

    @Test
    void cancelingAnIncludeWhileItWritesTheParentsOutsideTextMarkOffersItsSideAgainWithoutWaitingForThatWrite()
            throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Read the page.", "assistant " + ANSWER);
        ConversationService.markReadOutsideContent(side.id());
        busyWith(parent, 0);
        var outcome = new AtomicReference<SideConversations.Include>();
        // As the parent's running turn holds its row, which the Include's write of the outside-text mark waits on.
        var gate = holdRow(parent.id);
        Thread include = null;
        JsonArray whileWritten;
        try {
            include = Thread.ofPlatform().start(() -> outcome.set(SideConversations.include(parent.id, side.id())));
            assertTrue(gate[0].await(30, TimeUnit.SECONDS), "the Include never wrote the parent's outside-text mark");
            assertEquals(List.of(FRAMED), pendingTexts(parent), "test precondition: the answer already waits");
            assertBody("{\"result\":\"done\"}", cancel(parent, pendingId(parent, FRAMED)));
            whileWritten = sides(parent);
        } finally {
            releaseRow(gate, include);
        }

        assertEquals(answered(side), whileWritten, "Include is offered again while the parent's row is still held");
        assertEquals(SideConversations.Include.QUEUED, outcome.get());
        assertEquals(List.of(), pendingTexts(parent));
        assertEquals(answered(side), sides(parent));
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        assertEquals(List.of(FRAMED), pendingTexts(parent));
    }

    @Test
    void cancelingAnIncludeBeforeItsQueueingReturnsLeavesItsSideAnsweredOnceItDoes() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        var outcome = new AtomicReference<SideConversations.Include>();
        var includer = new AtomicReference<Thread>();
        var announced = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        // Holds the Include on its own news that the line changed: its answer waits there, and its queueing has not
        // returned, so the Cancel's recheck finds the Include still under way.
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (!NotificationBus.BUS_CONVERSATION_BUSY.equals(type) || Thread.currentThread() != includer.get()) return;
            announced.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        List<String> whileUnderWay;
        try {
            includer.set(Thread.ofPlatform().unstarted(() -> outcome.set(SideConversations.include(parent.id,
                    side.id()))));
            includer.get().start();
            assertTrue(announced.await(30, TimeUnit.SECONDS), "the Include never queued the answer");
            assertBody("{\"result\":\"done\"}", cancel(parent, pendingId(parent, FRAMED)));
            whileUnderWay = states(parent);
        } finally {
            release.countDown();
            unsubscribe.run();
        }
        var heard = sidesHeard(() -> {
            try {
                assertTrue(includer.get().join(Duration.ofSeconds(30)), "the Include never ended");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(List.of("included"), whileUnderWay, "test precondition: the recheck left the side to the Include");
        assertEquals(SideConversations.Include.QUEUED, outcome.get());
        assertEquals(List.of(), pendingTexts(parent));
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of(parent.id, parent.id), heard, "the side answered again, then the Include's own news");
        assertBody("{\"result\":\"queued\"}", include(parent, side));
    }

    @Test
    void cancelingAPlainRequestLeavesAnIncludedSideAlone() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 1);
        assertBody("{\"result\":\"queued\"}", include(parent, side));

        var heard = sidesHeard(() -> assertBody("{\"result\":\"done\"}", cancel(parent, pendingId(parent, "Msg 1"))));

        assertEquals(List.of(FRAMED), pendingTexts(parent));
        assertEquals(List.of("included"), states(parent));
        assertEquals(List.of(), heard);
    }

    @Test
    void clearAllLeavesEverySideWhoseAnswerWaitedAnsweredAgain() {
        var parent = seedParent("no-such-provider");
        var first = seedSide(parent, "first", "user Is it up?", "assistant It is up.");
        var second = seedSide(parent, "second", "user Is it down?", "assistant It is not.");
        busyWith(parent, 1);
        assertBody("{\"result\":\"queued\"}", include(parent, first));
        assertBody("{\"result\":\"queued\"}", include(parent, second));

        var heard = sidesHeard(() -> assertBody("{\"changed\":3}", DELETE("/api/conversations/" + parent.id + "/queue")));

        assertEquals(List.of(), pendingTexts(parent));
        assertEquals(List.of("answered", "answered"), states(parent));
        assertEquals(List.of(parent.id), heard, "one event for both sides, as one recheck released them");
        assertBody("{\"result\":\"queued\"}", include(parent, first));
        assertBody("{\"result\":\"queued\"}", include(parent, second));
        assertEquals(List.of("From side conversation \u201cfirst\u201d:\n\nIt is up.",
                "From side conversation \u201csecond\u201d:\n\nIt is not."), pendingTexts(parent));
    }

    @Test
    void cancelingAnIncludeQueuedAgainWhileTheStoppedRowStaysInTheTranscriptLeavesItsSideIncluded() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        long row = writeIncludedRow(parent, handOverUnrun(parent));
        stop(parent);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", POST("/api/conversations/" + parent.id + "/queue/interrupted/"
                + interruptedIds(parent).getFirst() + "/requeue", "application/json", "{}"));

        assertBody("{\"result\":\"done\"}", cancel(parent, pendingId(parent, FRAMED)));

        assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(savedRow(parent.id, FRAMED)),
                "the transcript still shows the answer under its label");
        assertEquals(List.of("included"), states(parent));
        assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row));
        assertEquals(answered(side), sides(parent), "with its last copy gone, Include is offered again");
    }

    @Test
    void dismissingAnIncludeStoppedBeforeItsRowWasWrittenLeavesItsSideAnswered() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        stoppedBeforeItsRow(parent, side);
        assertEquals(List.of("included"), states(parent), "test precondition: a stopped Include keeps its side included");

        var heard = sidesHeard(() -> assertBody("{\"result\":\"done\"}",
                DELETE("/api/conversations/" + parent.id + "/queue/interrupted/" + interruptedIds(parent).getFirst())));

        assertEquals(List.of(), interruptedIds(parent));
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of(parent.id), heard);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
    }

    @Test
    void clearingTheInterruptedListLeavesTheSideOfAnIncludeItHeldAnswered() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        stoppedBeforeItsRow(parent, side);

        assertBody("{\"changed\":1}", DELETE("/api/conversations/" + parent.id + "/queue/interrupted"));

        assertEquals(answered(side), sides(parent));
    }

    @Test
    void anIncludeTheInterruptedListsLimitDropsLeavesItsSideAnsweredAndOneItKeepsLeavesItIncluded() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        stoppedBeforeItsRow(parent, side);
        for (int i = 2; i <= InterruptedRequests.MAX; i++) {
            busyWith(parent, 0);
            stop(parent);
        }
        var kept = new ArrayList<>(Collections.nCopies(InterruptedRequests.MAX - 1, "running"));
        kept.add(FRAMED);
        assertEquals(kept, interruptedTexts(parent), "test precondition: the oldest of 20 is the Include");
        assertEquals(List.of("included"), states(parent), "the twentieth keeps the Include listed");

        busyWith(parent, 0);
        stop(parent);

        assertEquals(Collections.nCopies(InterruptedRequests.MAX, "running"), interruptedTexts(parent),
                "the oldest went");
        assertEquals(answered(side), sides(parent));
    }

    @Test
    void anIncludeTheInterruptedListsLimitDropsWhoseFilesCannotBeReadStillLeavesItsSideAnsweredAndLogsItsFilesNotDeleted() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        stoppedBeforeItsRow(parent, side);
        long include = interruptedIds(parent).getFirst();
        IntStream.rangeClosed(2, InterruptedRequests.MAX).forEach(_ -> {
            busyWith(parent, 0);
            stop(parent);
        });
        assertEquals(include, interruptedIds(parent).getLast(), "test precondition: the oldest of 20 is the Include");
        assertEquals(List.of("included"), states(parent), "test precondition: the twentieth keeps the Include listed");
        // Last: the Queue panel's read of the list fails on a row whose files cannot be read.
        InterruptedRequestsFixture.damageTheFilesOf(include);
        busyWith(parent, 0);

        var log = EventLogger.captureForTest(() -> stop(parent));

        assertEquals(answered(side), sides(parent), "the dropped Include's kind reached the recheck");
        assertEquals(Collections.nCopies(InterruptedRequests.MAX, "running"), interruptedTexts(parent),
                "the oldest went");
        var notDeleted = "Could not delete the staged files of a dismissed request: ";
        var prefixes = List.of(notDeleted, ("Dropping the interrupted requests of conversation %d past the last 20 "
                + "failed, so they stay listed: ").formatted(parent.id));
        assertEquals(List.of("WARN queue " + parent.agent.name + " " + notDeleted), log.stream()
                .flatMap(e -> prefixes.stream().filter(e.message()::startsWith)
                        .map(prefix -> String.join(" ", e.level(), e.category(), e.agentId(), prefix)))
                .toList(), "only its staged files went undeleted; the drop itself did not fail");
    }

    @Test
    void aStopWhoseLimitDropsAnIncludeRunsTheNextRequestBeforeItWaitsOnAnotherSidesInclude() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            stoppedBeforeItsRow(parent, side);
            for (int i = 2; i <= InterruptedRequests.MAX; i++) {
                busyWith(parent, 0);
                stop(parent);
            }
            busyWith(parent, 1);
            Thread stopper;

            // As an Include of another side holds it while that side's row is locked.
            synchronized (markLock()) {
                stopper = Thread.ofPlatform().start(() -> stop(parent));
                assertTrue(model.called.await(30, TimeUnit.SECONDS), "the request behind the stopped one never ran");
                awaitBlockedIn(stopper, SideConversations.class, "releaseUnheld");
            }
            stopper.join(TimeUnit.SECONDS.toMillis(30));
            awaitIdle(parent.id);

            assertFalse(stopper.isAlive(), "the stop never ended");
            assertEquals(List.of("user Msg 1", "assistant " + HeldModel.REPLY), transcript(parent.id).subList(2, 4));
            assertEquals(answered(side), sides(parent));
        }
    }

    @Test
    void dismissingAnIncludeWhoseRowTheStopLeftInTheTranscriptLeavesItsSideIncludedUntilThatRowIsDeleted() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        long row = writeIncludedRow(parent, handOverUnrun(parent));
        stop(parent);

        assertBody("{\"result\":\"done\"}",
                DELETE("/api/conversations/" + parent.id + "/queue/interrupted/" + interruptedIds(parent).getFirst()));

        assertEquals(List.of("included"), states(parent), "the transcript shows the answer under its label");
        var heard = sidesHeard(() -> assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row)));
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of(parent.id), heard);
    }

    @Test
    void rewindingOverAnIncludedAnswerLeavesItsSideAnsweredOnceItsRowGoesAndItCanBeIncludedAgain() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            var rows = rowIds(parent.id);
            assertEquals(4, rows.size(), "test precondition: the request, its reply, the answer and its reply");

            // Newest first, as Regenerate of the operator's first message deletes the rows from it down.
            var seen = new ArrayList<List<String>>();
            for (var row : rows.reversed()) {
                assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row));
                seen.add(states(parent));
            }

            assertEquals(List.of(List.of("included"), List.of("answered"), List.of("answered"), List.of("answered")),
                    seen, "only the answer's own row takes the Include back");
            assertEquals(answered(side), sides(parent));
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            assertEquals(List.of("user " + FRAMED, "assistant " + HeldModel.REPLY), transcript(parent.id));
        }
    }

    @Test
    void sendingAnIncludedAnswerAgainLeavesAnotherSideWhoseIncludedAnswerItsRowsTookOutAnsweredToIncludeAgain()
            throws Exception {
        var renewTitle = "Find which timer renews the certificate";
        var renewAnswer = "certbot.timer renews it twice a day.";
        var renewFramed = "From side conversation \u201c" + renewTitle + "\u201d:\n\n" + renewAnswer;
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var first = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            var second = seedSide(parent, renewTitle, "user What renews it?", "assistant " + renewAnswer);
            assertBody("{\"result\":\"started\"}", include(parent, first));
            awaitIdle(parent.id);
            var firstIncludedAt = includedAt(first);
            assertBody("{\"result\":\"started\"}", include(parent, second));
            awaitIdle(parent.id);
            assertEquals(List.of("included", "included"), states(parent), "test precondition: both answers included");
            var included = savedRow(parent.id, FRAMED).get("id").getAsLong();

            // Regenerate on the first answer's reply: the rows from that answer down go, the second answer's among them.
            var heard = sidesHeard(() -> assertBody("{\"result\":\"started\"}", requeue(parent, included)));
            awaitIdle(parent.id);

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            var listed = answered(second);
            listed.add(sideJson(first, "included", firstIncludedAt, null));
            assertEquals(listed, sides(parent), "the answer sent again keeps its side included, the one taken out not");
            assertEquals(List.of(parent.id), heard, "a page open on the parent heard the second side's state change");
            assertBody("{\"result\":\"started\"}", include(parent, second));
            awaitIdle(parent.id);
            assertEquals(List.of("user " + renewFramed, "assistant " + HeldModel.REPLY),
                    transcript(parent.id).subList(4, 6));
        }
    }

    @Test
    void sendingAnOlderIncludedAnswerAgainLeavesItsSideAnsweredWhenItsRowsTookOutTheNewerOneItMarks()
            throws Exception {
        var oldFramed = "From side conversation \u201c" + TITLE + "\u201d:\n\n" + OLD_ANSWER;
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + OLD_ANSWER);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            append(side, "user Check the deploy folder too.", "assistant " + ANSWER);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            assertEquals(List.of("included"), states(parent), "test precondition: the newer answer is included");
            var older = savedRow(parent.id, oldFramed).get("id").getAsLong();

            var heard = sidesHeard(() -> assertBody("{\"result\":\"started\"}", requeue(parent, older)));
            awaitIdle(parent.id);

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + oldFramed,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(answered(side), sides(parent), "the newer answer left the parent, so the side is answered");
            assertEquals(List.of(parent.id), heard);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            assertEquals(List.of("user " + FRAMED, "assistant " + HeldModel.REPLY), transcript(parent.id).subList(4, 6));
        }
    }

    @Test
    void deletingAnIncludedAnswerSteeredIntoAReplyLeavesItsSideAnswered() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        var running = new AtomicBoolean();
        assertTrue(ConversationQueue.tryAcquireOwnership(parent.id, request(parent, "running"), running) >= 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        assertEquals(ConversationQueue.SteerResult.MARKED, ConversationQueue.steer(parent.id, pendingId(parent, FRAMED),
                ConversationQueue.SteerForm.REDIRECT, null));
        // What the running turn's boundary does (SteerJoin): its sink saves the steered request's row.
        var sink = new ConversationSink(Tx.run(() -> (Conversation) Conversation.findById(parent.id)));
        var steered = ConversationQueue.takeSteered(parent.id, running, joining -> {
            Tx.run(() -> joining.forEach(sink::appendSteeredMessage));
            return true;
        });
        assertEquals(1, steered.size(), "test precondition: the answer joined the running reply");
        var row = savedRow(parent.id, FRAMED);
        assertEquals(kind("steer_redirect", metadata(side, ANSWER)), kindOf(row));
        assertEquals(List.of("included"), states(parent));

        assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row.get("id").getAsLong()));

        assertEquals(answered(side), sides(parent));
    }

    @Test
    void deletingTheRowOfAnIncludeStoppedAfterItWasWrittenLeavesItsSideIncludedWhileItsInterruptedEntryStays() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        var marked = listedIncluded(side);
        long row = writeIncludedRow(parent, handOverUnrun(parent));
        stop(parent);
        assertEquals(1, interruptedIds(parent).size(), "test precondition: the stop listed the answer under Interrupted");

        var heard = sidesHeard(() -> assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row)));

        assertEquals(marked, sides(parent), "Queue again on the entry would send the answer again");
        assertEquals(List.of(), heard);
        var dismissed = sidesHeard(() -> assertBody("{\"result\":\"done\"}",
                DELETE("/api/conversations/" + parent.id + "/queue/interrupted/" + interruptedIds(parent).getFirst())));
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of(parent.id), dismissed);
    }

    @Test
    void deletingTheRowOfAnIncludeQueuedAgainLeavesItsSideIncludedWhileTheCopyWaits() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        var marked = queuedAgainBehindItsRow(parent, side);
        long row = savedRow(parent.id, FRAMED).get("id").getAsLong();

        var heard = sidesHeard(() -> assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row)));

        assertEquals(marked, sides(parent), "the copy waiting in the line still holds the answer");
        assertEquals(List.of(), heard);
        assertEquals(List.of(FRAMED), pendingTexts(parent));
        var canceled = sidesHeard(() -> assertBody("{\"result\":\"done\"}", cancel(parent, pendingId(parent, FRAMED))));
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of(parent.id), canceled);
    }

    @Test
    void deletingTheRowOfAnIncludeWhoseCopyTheRunningTurnHasNotSavedLeavesItsSideIncludedUntilThatTurnEnds() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        var marked = queuedAgainBehindItsRow(parent, side);
        long row = savedRow(parent.id, FRAMED).get("id").getAsLong();
        handOverUnrun(parent);

        var heard = sidesHeard(() -> assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row)));

        assertEquals(marked, sides(parent), "the running turn's request still holds the answer");
        assertEquals(List.of(), heard);
        // The turn ends without saving its request, as one whose save failed does.
        var ended = sidesHeard(() -> ConversationQueue.releaseOwnership(parent.id));
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of(parent.id), ended);
    }

    @Test
    void anIncludeWhoseRowTheDatabaseRefusesLeavesItsSideAnsweredToIncludeAgain() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            var heard = new ArrayList<Object>();

            refusingAnswerRows(() -> heard.addAll(sidesHeard(() -> {
                assertBody("{\"result\":\"started\"}", include(parent, side));
                awaitIdleUnchecked(parent.id);
                awaitAnswered(parent, side);
            })));

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet."), transcript(parent.id));
            assertEquals(answered(side), sides(parent));
            assertEquals(List.of(parent.id, parent.id), heard, "marked by the Include, then answered once it failed");
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            assertEquals(List.of("user " + FRAMED, "assistant " + HeldModel.REPLY), transcript(parent.id).subList(2, 4));
        }
    }

    @Test
    void anIncludeStartedAtOnceWhoseRowIsRefusedWhileItWritesTheParentsOutsideTextMarkLeavesItsSideAnswered()
            throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Read the page.", "assistant " + ANSWER);
            ConversationService.markReadOutsideContent(side.id());
            var outcome = new AtomicReference<SideConversations.Include>();
            var gate = holdRow(parent.id);
            // The turn saves the answer's row only once the Include waits on the parent's row, as a slower Include
            // thread would leave it.
            var unobserve = AgentRunner.observeRequestSavesForTest(id -> {
                if (!parent.id.equals(id)) return;
                try {
                    gate[0].await(30, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            var include = new AtomicReference<Thread>();
            var whileWritten = new AtomicReference<JsonArray>();
            try {
                refusingAnswerRows(() -> {
                    include.set(Thread.ofPlatform().start(() -> outcome.set(SideConversations.include(parent.id,
                            side.id()))));
                    try {
                        assertTrue(gate[0].await(30, TimeUnit.SECONDS),
                                "the Include never wrote the parent's outside-text mark");
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    awaitIdleUnchecked(parent.id);
                    awaitAnswered(parent, side);
                    whileWritten.set(sides(parent));
                });
            } finally {
                unobserve.run();
                releaseRow(gate, include.get());
            }

            assertEquals(answered(side), whileWritten.get());
            assertEquals(SideConversations.Include.STARTED, outcome.get());
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet."), transcript(parent.id));
            assertEquals(answered(side), sides(parent));
        }
    }

    @Test
    void aTurnWhoseIncludedAnswersRowIsRefusedRunsTheNextRequestBeforeItWaitsOnAnotherSidesInclude() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            busyWith(parent, 0);
            assertBody("{\"result\":\"queued\"}", include(parent, side));
            ConversationQueue.tryAcquire(parent.id, request(parent, "Msg 1"));
            var marking = markLock();
            var whileHeld = new AtomicReference<List<String>>();

            refusingAnswerRows(() -> {
                // As an Include of another side holds it while that side's row is locked.
                synchronized (marking) {
                    long generation = ConversationQueue.currentGeneration(parent.id);
                    QueueDrainOrchestrator.runOwned(parent.id, generation, handOverUnrun(parent));
                    try {
                        assertTrue(model.called.await(30, TimeUnit.SECONDS),
                                "the request behind the refused one never ran");
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    whileHeld.set(states(parent));
                }
                awaitIdleUnchecked(parent.id);
                awaitAnswered(parent, side);
            });

            assertEquals(List.of("included"), whileHeld.get(), "test precondition: the recheck waited on the lock");
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user Msg 1",
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(answered(side), sides(parent));
        }
    }

    @Test
    void aHoldThatLeftAnIncludeUnrunHandsOnTheNextRequestBeforeItWaitsOnAnotherSidesInclude() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            busyWith(parent, 0);
            assertBody("{\"result\":\"queued\"}", include(parent, side));
            var copy = handOverUnrun(parent).getFirst();
            // Ends the copy's turn unrun and rechecks nothing, so the hold below owes the recheck.
            var unrun = ConversationQueue.drainTurn(parent.id, ConversationQueue.currentGeneration(parent.id)).unrun();
            assertEquals(copy.kind(), unrun, "test precondition: the copy left unrun");
            long held = ConversationQueue.holdForNotice(parent.id);
            ConversationQueue.tryAcquire(parent.id, request(parent, "Msg 1"));
            assertTrue(ConversationQueue.leaveUnrunOnHoldForTest(parent.id, held, unrun),
                    "test precondition: the hold took the copy");
            Thread handOn;
            List<String> whileHeld;

            // As an Include of another side holds it while that side's row is locked.
            synchronized (markLock()) {
                handOn = Thread.ofPlatform().start(() -> ConversationQueue.handOn(parent.id, held));
                assertTrue(model.called.await(30, TimeUnit.SECONDS), "the request behind the hold never ran");
                awaitBlockedIn(handOn, SideConversations.class, "releaseUnheld");
                whileHeld = states(parent);
            }
            handOn.join(TimeUnit.SECONDS.toMillis(30));
            awaitIdle(parent.id);

            assertFalse(handOn.isAlive(), "the hand-on never ended");
            assertEquals(List.of("included"), whileHeld, "test precondition: the recheck waited on the lock");
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user Msg 1",
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(answered(side), sides(parent));
        }
    }

    @Test
    void aStopLandingAfterAnIncludesRowWasRefusedListsNothingAndLeavesItsSideAnswered() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            var stopped = new CompletableFuture<ConversationQueue.OperatorStop>();
            // Between the turn giving its request up and its release, as a stop can land (JF-951).
            var unobserve = AgentRunner.observeUnsavedRequestsForTest(id -> {
                if (parent.id.equals(id)) stopped.complete(ConversationQueue.stopOperatorTurn(parent.id, "web", true));
            });
            try {
                refusingAnswerRows(() -> {
                    assertBody("{\"result\":\"started\"}", include(parent, side));
                    awaitIdleUnchecked(parent.id);
                    awaitAnswered(parent, side);
                });
            } finally {
                unobserve.run();
            }

            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopped.get(30, TimeUnit.SECONDS));
            assertEquals(List.of(), interruptedIds(parent));
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet."), transcript(parent.id));
            assertEquals(answered(side), sides(parent));
        }
    }

    @Test
    void aRecheckOfAConversationWithNoLineSeesTheCopyAQueueAgainMakingTheLineTakesFromTheInterruptedList()
            throws Exception {
        try (var model = new HeldModel((held, exchange, request) -> {
            held.awaitRelease();
            LlmReplyFixture.send(exchange, HeldModel.replyCompletion());
        })) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            stoppedBeforeItsRow(parent, side);
            long entry = interruptedIds(parent).getFirst();
            ConversationQueue.forgetForTest(parent.id);
            var marked = listedIncluded(side);
            // The recheck reads the side's marked answer, then waits on its read of the parent's rows, which it reads
            // before the Interrupted list, each read in a statement of its own.
            var gate = holdRead("message", 1);
            Thread recheck = null;
            try {
                // As a Cancel of an earlier copy of the answer rechecks its side.
                recheck = Thread.ofPlatform().start(() -> SideConversations.takenOut(parent.id,
                        List.of(new Message.Kind("side_answer", metadata(side, ANSWER).toString()))));
                assertTrue(gate[0].await(30, TimeUnit.SECONDS), "the recheck never read the parent's rows");
                assertTrue(Arrays.stream(recheck.getStackTrace()).anyMatch(f -> f.getMethodName().equals("savedCopy")),
                        "test precondition: the gate holds the recheck's read of the parent's rows");
                assertBody("{\"result\":\"started\"}", POST("/api/conversations/" + parent.id + "/queue/interrupted/"
                        + entry + "/requeue", "application/json", "{}"));
            } finally {
                releaseRead(gate, recheck);
            }

            assertEquals(marked, sides(parent), "the answer Queue again took from the list runs in the parent");
            assertTrue(model.called.await(30, TimeUnit.SECONDS), "the answer queued again never ran");
            model.release();
            awaitIdle(parent.id);
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(marked, sides(parent));
        }
    }

    @Test
    void deletingAnIncludedAnswerOfAConversationWithNoLineLeavesItsSideAnsweredAndMakesNoLine() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            long row = savedRow(parent.id, FRAMED).get("id").getAsLong();
            // As evictIdle leaves a conversation nothing has run in for a while.
            ConversationQueue.forgetForTest(parent.id);

            assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row));

            assertNull(queueState(parent), "the recheck read the line, and made none");
            assertEquals(answered(side), sides(parent));
        }
    }

    @Test
    void aStopThatCannotListAnIncludeLeavesItsSideAnswered() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        handOverUnrun(parent);
        var heard = new ArrayList<Object>();

        refusing("interrupted_request", "jf955_unlisted", "message_kind IS NULL", () ->
                heard.addAll(sidesHeard(() -> stop(parent))));

        assertEquals(List.of(), interruptedIds(parent));
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of(parent.id), heard);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
    }

    @Test
    void dismissingAnIncludeStoppedWhileItsRowIsWrittenLeavesItsSideIncludedAndTheRowKeepsItsLabel()
            throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        var writing = stoppedWhileItsRowIsWritten(parent, side);
        var marked = listedIncluded(side);

        var heard = sidesHeard(() -> assertBody("{\"result\":\"done\"}",
                DELETE("/api/conversations/" + parent.id + "/queue/interrupted/" + interruptedIds(parent).getFirst())));

        assertEquals(marked, sides(parent), "the row being written holds the answer");
        assertEquals(List.of(), heard);
        Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(parent.id), FRAMED, null, null,
                writing.request().kind()));
        ConversationQueue.endRequestWrite(parent.id, writing.generation(), true);
        awaitIdle(parent.id);
        assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(savedRow(parent.id, FRAMED)));
        assertEquals(marked, sides(parent));
    }

    @Test
    void dismissingAnIncludeStoppedWhileItsRowIsWrittenLeavesItsSideAnsweredOnceThatRowRollsBack() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        var writing = stoppedWhileItsRowIsWritten(parent, side);
        var marked = listedIncluded(side);
        assertBody("{\"result\":\"done\"}",
                DELETE("/api/conversations/" + parent.id + "/queue/interrupted/" + interruptedIds(parent).getFirst()));
        assertEquals(marked, sides(parent), "test precondition: the row being written holds the answer");

        var heard = new CopyOnWriteArrayList<Object>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_SIDES.equals(type)) heard.add(data.get("conversationId"));
        });
        try {
            ConversationQueue.endRequestWrite(parent.id, writing.generation(), false);
            // The recheck runs on the stop marker's thread, once the line is handed on.
            for (int i = 0; i < 200 && heard.isEmpty(); i++) Thread.sleep(50);
        } finally {
            unsubscribe.run();
        }

        assertEquals(List.of(parent.id), heard);
        assertEquals(answered(side), sides(parent));
        assertEquals(List.of("user Is the hook fixed?", "assistant Not yet."), transcript(parent.id));
    }

    @Test
    void deletingAnIncludedAnswerTellsAPageOnlyOnceAnotherConnectionReadsItsSideAnswered() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        long row = writeIncludedRow(parent, handOverUnrun(parent));
        ConversationQueue.releaseOwnership(parent.id);
        var read = new CopyOnWriteArrayList<List<String>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_SIDES.equals(type)) read.add(committedMark(side));
        });

        try {
            assertBody("{\"status\":\"deleted\"}", deleteRow(parent, row));
        } finally {
            unsubscribe.run();
        }

        assertEquals(List.of(List.of("through null", "at null")), read,
                "a page rereading its Side list on the event reads the side answered");
    }

    @Test
    void anIncludeWhoseStoredRowCannotBeWrittenStillWaitsAndRunsUnderItsLabel() throws Exception {
        try (var model = new HeldModel((held, exchange, request) -> {
            if (!wire(request).contains("user " + FRAMED)) held.awaitRelease();
            LlmReplyFixture.send(exchange, HeldModel.replyCompletion());
        })) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(parent,
                    "Summarize the incident."))).get("status").getAsString());
            assertTrue(model.called.await(30, TimeUnit.SECONDS), "the parent's turn never called the model");

            refusingStore(() -> assertBody("{\"result\":\"queued\"}", include(parent, side)));
            assertEquals(0L, (long) Tx.run(() -> PendingInbound.count("conversation.id = ?1", parent.id)),
                    "test precondition: the waiting answer was not stored");
            model.release();
            awaitIdle(parent.id);

            assertEquals(List.of("user Summarize the incident.", "assistant " + HeldModel.REPLY, "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id).subList(2, 6));
            assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(savedRow(parent.id, FRAMED)));
        }
    }

    @Test
    void anIncludeStartedAtOnceWhoseStoredRowCannotBeWrittenRunsUnderItsLabelAndSoDoesItsRegenerate()
            throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);

            refusingStore(() -> assertBody("{\"result\":\"started\"}", include(parent, side)));
            awaitIdle(parent.id);
            var first = savedRow(parent.id, FRAMED);
            assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(first));

            refusingStore(() -> assertBody("{\"result\":\"started\"}", requeue(parent, first.get("id").getAsLong())));
            awaitIdle(parent.id);

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(savedRow(parent.id, FRAMED)));
            assertEquals(List.of("included"), states(parent));
        }
    }

    @Test
    void anIncludeARestartLeftStoredRunsUnderItsLabel() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            busyWith(parent, 0);
            assertBody("{\"result\":\"queued\"}", include(parent, side));
            var marked = listedIncluded(side);
            ConversationQueue.forgetForTest(parent.id);

            assertEquals(1, TelegramStreamingRecoveryJob.sweep(AppClock.now()).requeued());
            assertEquals(marked, sides(parent));
            awaitIdle(parent.id);

            assertEquals(List.of("user " + FRAMED, "assistant " + HeldModel.REPLY),
                    transcript(parent.id).subList(2, 4));
            assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(savedRow(parent.id, FRAMED)));
            assertEquals(marked, sides(parent));
        }
    }

    @Test
    void aRestartThatLostAnIncludeItCouldNotStoreLeavesItsSideAnsweredToIncludeAgain() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            busyWith(parent, 0);
            refusingStore(() -> assertBody("{\"result\":\"queued\"}", include(parent, side)));
            assertEquals(0L, storedRows(parent), "test precondition: the waiting answer was not stored");
            ConversationQueue.forgetForTest(parent.id);
            assertEquals(List.of("included"), states(parent), "test precondition: the restart left its side included");

            var heard = new ArrayList<Object>();
            var events = EventLogger.captureForTest(() -> heard.addAll(sidesHeard(() -> assertEquals(0,
                    TelegramStreamingRecoveryJob.sweep(AppClock.now()).requeued()))));

            assertEquals(answered(side), sides(parent));
            assertEquals(List.of(parent.id), heard);
            assertEquals(List.of("Boot recovery: 1 side conversation(s) whose included answer the restart lost show it "
                    + "answered again"), events.stream().filter(e -> e.category().equals("queue"))
                    .map(EventLogger.Captured::message).toList());
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
        }
    }

    @Test
    void aRestartThatCannotReadTheMarkedSidesStillEndsItsSweepAndTheNextOneOffersIncludeAgain() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        refusingStore(() -> assertBody("{\"result\":\"queued\"}", include(parent, side)));
        var marked = listedIncluded(side);
        ConversationQueue.forgetForTest(parent.id);
        var outcome = new AtomicReference<InboundRecoverySweep.Outcome>();

        var events = EventLogger.captureForTest(() -> refusingConversationReads(
                () -> outcome.set(InboundRecoverySweep.run(AppClock.now(), null, Set.of(), null))));

        assertEquals(new InboundRecoverySweep.Outcome(0, 0), outcome.get());
        var warned = events.stream().filter(e -> e.category().equals("queue") && e.level().equals("WARN"))
                .map(EventLogger.Captured::message).toList();
        assertEquals(1, warned.size(), warned.toString());
        var prefix = "Boot recovery: the side conversations marked included were not read, so none whose answer a "
                + "restart lost is offered Include again: ";
        assertTrue(warned.getFirst().startsWith(prefix) && warned.getFirst().contains(ConversationReadsRefused.WHY),
                warned.getFirst());
        assertEquals(marked, sides(parent));
        InboundRecoverySweep.run(AppClock.now(), null, Set.of(), null);
        assertEquals(answered(side), sides(parent));
    }

    @Test
    void aRestartWhoseRecheckOfASideFailsLeavesItIncludedAndTheNextOneOffersIncludeAgain() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        refusingStore(() -> assertBody("{\"result\":\"queued\"}", include(parent, side)));
        var marked = listedIncluded(side);
        ConversationQueue.forgetForTest(parent.id);
        var why = "Boot recovery: the recheck of side conversation %d of conversation %d failed, so it stays included: "
                .formatted(side.id(), parent.id);

        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith(why), _ ->
                refusing("jf1015_side_mark", "id <> " + side.id() + " OR side_included_through IS NOT NULL",
                        () -> InboundRecoverySweep.run(AppClock.now(), null, Set.of(), null)));

        assertEquals(List.of(List.of("WARN", "queue")), logged.stream().map(e -> List.of(e.level(), e.category()))
                .toList());
        assertEquals(marked, sides(parent));
        InboundRecoverySweep.run(AppClock.now(), null, Set.of(), null);
        assertEquals(answered(side), sides(parent));
    }

    @Test
    void aRestartRechecksOnlyTheSidesMarkedBeforeItsCutoff() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        refusingStore(() -> assertBody("{\"result\":\"queued\"}", include(parent, side)));
        var marked = listedIncluded(side);
        var markedAt = Instant.parse(includedAt(side));
        // As a DEV reload's sweep, whose cutoff is the JVM's start, meets a mark of this process: its line is out of sight.
        ConversationQueue.forgetForTest(parent.id);

        var heard = sidesHeard(() -> InboundRecoverySweep.run(markedAt, null, Set.of(), null));

        assertEquals(marked, sides(parent));
        assertEquals(List.of(), heard);
        // The next instant H2 keeps.
        InboundRecoverySweep.run(markedAt.plusNanos(1_000), null, Set.of(), null);
        assertEquals(answered(side), sides(parent));
    }

    @Test
    void aRestartLeavesASideIncludedWhileTheLineItRestoredHoldsItsAnswer() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        var marked = listedIncluded(side);
        ConversationQueue.forgetForTest(parent.id);
        // A turn of this process holds the parent, so the restored answer waits behind it.
        busyWith(parent, 0);

        var heard = sidesHeard(() -> assertEquals(1, TelegramStreamingRecoveryJob.sweep(AppClock.now()).requeued()));

        assertEquals(List.of(FRAMED), pendingTexts(parent));
        assertEquals(marked, sides(parent));
        assertEquals(List.of(), heard);
    }

    @Test
    void aRestartLeavesASideIncludedWhileItsAnswerWaitsUnderInterrupted() {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        stoppedBeforeItsRow(parent, side);
        var marked = listedIncluded(side);
        // As the stopped turn's end deletes it: the turn handed the answer never ran.
        Tx.run(() -> PendingInbound.delete("conversation.id = ?1", parent.id));
        ConversationQueue.forgetForTest(parent.id);

        assertEquals(0, TelegramStreamingRecoveryJob.sweep(AppClock.now()).requeued());

        assertEquals(1, interruptedIds(parent).size());
        assertEquals(marked, sides(parent));
    }

    @Test
    void aRestartLeavesASideIncludedWhileTheTranscriptHoldsItsAnswer() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            var marked = listedIncluded(side);
            ConversationQueue.forgetForTest(parent.id);

            TelegramStreamingRecoveryJob.sweep(AppClock.now());

            assertEquals(List.of("user " + FRAMED, "assistant " + HeldModel.REPLY), transcript(parent.id).subList(2, 4));
            assertEquals(marked, sides(parent));
        }
    }

    @Test
    void aDrainedIncludeWhoseConversationCannotBeReadLeavesItsSideAnsweredToIncludeAgain() throws Exception {
        try (var model = HeldModel.answering()) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            busyWith(parent, 0);
            assertBody("{\"result\":\"queued\"}", include(parent, side));
            assertEquals(1L, storedRows(parent), "test precondition: the waiting answer was stored");
            var unobserve = QueueDrainOrchestrator.observeConversationReadsForTest(id -> {
                if (parent.id.equals(id)) throw new IllegalStateException("The database cannot be read.");
            });
            List<Object> heard;
            try {
                heard = sidesHeard(1, () -> {
                    long generation = ConversationQueue.currentGeneration(parent.id);
                    QueueDrainOrchestrator.runOwned(parent.id, generation, handOverUnrun(parent));
                    awaitIdleUnchecked(parent.id);
                    awaitAnswered(parent, side);
                });
            } finally {
                unobserve.run();
            }

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet."), transcript(parent.id));
            assertEquals(0L, storedRows(parent), "a restart would run the dropped answer again");
            assertEquals(List.of(), interruptedIds(parent));
            assertEquals(answered(side), sides(parent));
            assertEquals(List.of(parent.id), heard);
            assertBody("{\"result\":\"started\"}", include(parent, side));
            awaitIdle(parent.id);
            assertEquals(List.of("user " + FRAMED, "assistant " + HeldModel.REPLY), transcript(parent.id).subList(2, 4));
        }
    }

    @Test
    void reorderingTheSideListChangesOnlyItsOrderAndTellsEveryPage() {
        var parent = seedParent("no-such-provider");
        var a = seedSide(parent, "a", "user Is it up?", "assistant It is up.");
        var b = seedSide(parent, "b", "user Is it down?", "assistant It is not.");
        var c = seedSide(parent, "c", "user Is it slow?", "assistant It is fast.");
        assertEquals(List.of("c", "b", "a"), titles(parent), "newest first until the operator orders them");
        var heard = new CopyOnWriteArrayList<Object>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_SIDES.equals(type)) heard.add(data.get("conversationId"));
        });
        try {
            assertBody("{\"result\":\"done\"}", move(parent, a, 0, c, b, a));
        } finally {
            unsubscribe.run();
        }

        assertEquals(List.of("a", "c", "b"), titles(parent));
        assertEquals(List.of(parent.id), heard);
        assertEquals(List.of("answered", "answered", "answered"), states(parent), "every side is as it was");
        assertBody("{\"result\":\"done\"}", move(parent, a, 2, a, c, b));
        assertEquals(List.of("c", "b", "a"), titles(parent), "to the bottom");

        seedSide(parent, "d", "user Is it new?", "assistant It is.");
        assertEquals(List.of("d", "c", "b", "a"), titles(parent), "a side started since lists first");
        assertBody("{\"result\":\"done\"}", move(parent, b, 0, c, b, a));
        assertEquals(List.of("d", "b", "c", "a"), titles(parent),
                "a move from a page that had not read it yet leaves it ahead of the ones placed");
    }

    @Test
    void aMoveFromAPageThatHadNotReadASidePlacedSinceKeepsThatSideAheadOfTheOnesItPlaces() {
        var parent = seedParent("no-such-provider");
        var a = seedSide(parent, "a", "user Is it up?", "assistant It is up.");
        var b = seedSide(parent, "b", "user Is it down?", "assistant It is not.");
        var c = seedSide(parent, "c", "user Is it slow?", "assistant It is fast.");
        var d = seedSide(parent, "d", "user Is it new?", "assistant It is.");
        assertBody("{\"result\":\"done\"}", move(parent, d, 1, d, c, b, a));
        assertEquals(List.of("c", "d", "b", "a"), titles(parent));

        assertBody("{\"result\":\"done\"}", move(parent, a, 0, c, b, a));

        assertEquals(List.of("d", "a", "c", "b"), titles(parent));
    }

    /** A side's own turn that read its row before a move and saves it after leaves the side where it was moved. */
    @Test
    void aSidesTurnSavingItsRowAcrossAMoveLeavesTheSideWhereItWasMoved() throws Exception {
        var parent = seedParent("no-such-provider");
        var a = seedSide(parent, "a", "user Is it up?", "assistant It is up.");
        var b = seedSide(parent, "b", "user Is it down?", "assistant It is not.");
        var c = seedSide(parent, "c", "user Is it slow?", "assistant It is fast.");

        whileASidesTurnHoldsItsRow(c, "Is it still slow?",
                () -> assertBody("{\"result\":\"done\"}", move(parent, c, 2, c, b, a)));

        assertEquals(List.of("b", "a", "c"), titles(parent));
    }

    /** A side's own turn that read its row before an Include and saves it after leaves the side marked included. */
    @Test
    void aSidesTurnSavingItsRowAcrossAnIncludeLeavesTheIncludesMark() throws Exception {
        var parent = seedParent("no-such-provider");
        var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
        busyWith(parent, 0);
        var answer = savedRow(side.id(), ANSWER).get("id").getAsLong();
        var marked = new AtomicReference<List<Object>>();

        whileASidesTurnHoldsItsRow(side, "Check the deploy folder too.", () -> {
            assertBody("{\"result\":\"queued\"}", include(parent, side));
            marked.set(includeMark(side));
        });

        assertEquals(answer, marked.get().getFirst(), "test precondition: the Include marked the answer");
        assertEquals(marked.get(), includeMark(side));
    }

    /**
     * An Include still running when releaseRow's wait ends fails the test naming the stall, and its trigger stays: a
     * DROP TRIGGER while the held update is inside it would throw into that update, which reads as NOT_MARKED.
     */
    @Test
    void releasingAHeldRowWhoseIncludeNeverEndsFailsNamingTheStallAndKeepsTheTrigger() throws Exception {
        var parent = seedParent("no-such-provider");
        var gate = holdRow(parent.id);
        var stall = new Semaphore(0);
        var include = Thread.ofPlatform().start(stall::acquireUninterruptibly);
        try {
            var failure = assertThrows(AssertionError.class, () -> releaseRow(gate, include, Duration.ofMillis(100)));
            assertEquals("the Include never ended ==> expected: <true> but was: <false>", failure.getMessage());
            assertEquals(1L, triggers("JF692_ROW_GATE"));
        } finally {
            stall.release();
            releaseRow(gate, include);
        }
        assertEquals(0L, triggers("JF692_ROW_GATE"), "dropped once the Include ended");
    }

    /** As releaseRow does: a read still held when releaseRead's wait ends fails naming the stall and keeps the trigger. */
    @Test
    void releasingAHeldReadWhoseReaderNeverEndsFailsNamingTheStallAndKeepsTheTrigger() throws Exception {
        Tx.run(() -> JPA.em().createNativeQuery("CREATE TABLE IF NOT EXISTS jf983_unread (id INT)").executeUpdate());
        try {
            var gate = holdRead("jf983_unread", 0);
            var stall = new Semaphore(0);
            var reader = Thread.ofPlatform().start(stall::acquireUninterruptibly);
            try {
                var failure = assertThrows(AssertionError.class, () -> releaseRead(gate, reader, Duration.ofMillis(100)));
                assertEquals("the read never ended ==> expected: <true> but was: <false>", failure.getMessage());
                assertEquals(1L, triggers("JF955_READ_GATE"));
            } finally {
                stall.release();
                releaseRead(gate, reader);
            }
            assertEquals(0L, triggers("JF955_READ_GATE"), "dropped once the read ended");
        } finally {
            Tx.run(() -> JPA.em().createNativeQuery("DROP TABLE IF EXISTS jf983_unread").executeUpdate());
        }
    }

    @Test
    void aMoveTheListCannotTakeIsRefusedAndChangesNothing() {
        var parent = seedParent("no-such-provider");
        var a = seedSide(parent, "a", "user Is it up?", "assistant It is up.");
        var b = seedSide(parent, "b", "user Is it down?", "assistant It is not.");
        var ofOther = seedSide(seedParent("no-such-provider"), "other", "user Is it slow?", "assistant It is.");
        var path = "/api/conversations/" + parent.id + "/sides/" + a.id() + "/move";

        assertError(400, "invalid_request", "A move needs to and order.", POST(path, "application/json", "{\"to\":0}"));
        assertError(400, "invalid_request", "order lists side conversation ids.",
                POST(path, "application/json", "{\"to\":0,\"order\":[\"x\"]}"));
        assertError(400, "invalid_request", "order does not list the side conversation moved.",
                move(parent, a, 0, b));
        assertError(400, "invalid_request", "order lists a side conversation twice.", move(parent, a, 0, a, a, b));
        assertError(400, "invalid_request", "to is no place in order.", move(parent, a, 2, b, a));
        assertError(400, "invalid_request", "to is no place in order.", move(parent, a, -1, b, a));
        assertError(404, "not_found", "It's no side conversation of this one: it may have been deleted.",
                move(parent, ofOther, 0, ofOther, b, a));
        assertError(400, "invalid_request", "The side conversation id is not a number.",
                POST("/api/conversations/" + parent.id + "/sides/abc/move", "application/json",
                        "{\"to\":0,\"order\":[" + a.id() + "," + b.id() + "]}"));

        assertEquals(List.of("b", "a"), titles(parent));
        assertBody("{\"result\":\"done\"}", move(parent, a, 1, a, b));
        assertEquals(List.of("b", "a"), titles(parent), "the last place is one");
    }

    // --- helpers ---

    private record Side(long id, String title) {}

    /**
     * Includes the side's answer while the parent's reply holds on its first model call, which then calls a tool, and
     * steers it in as {@code form}: the next call reads {@code sent}, and the row the join saves is of that form, with
     * the side's metadata, whose text is the answer alone.
     */
    private void steerIncludedAnswer(ConversationQueue.SteerForm form, String sent) throws Exception {
        var requests = new CopyOnWriteArrayList<JsonObject>();
        ToolRegistryFixture.withTools(List.of(noopTool()), () -> {
            try (var model = new HeldModel((held, exchange, request) -> {
                requests.add(request);
                if (!wire(request).contains("tool ok")) {
                    held.awaitRelease();
                    LlmReplyFixture.send(exchange, toolCall());
                } else {
                    LlmReplyFixture.send(exchange, HeldModel.replyCompletion());
                }
            })) {
                var parent = seedParent(model.provider);
                var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
                assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(parent,
                        "Summarize the incident."))).get("status").getAsString());
                assertTrue(model.called.await(30, TimeUnit.SECONDS), "the parent's turn never called the model");
                assertBody("{\"result\":\"queued\"}", include(parent, side));
                var read = queue(parent);
                var item = read.getAsJsonArray("pending").get(0).getAsJsonObject().get("id").getAsLong();
                var turn = read.getAsJsonObject("running").get("turn").getAsLong();

                assertBody("{\"result\":\"steered\"}", POST("/api/conversations/" + parent.id + "/queue/" + item
                        + "/steer", "application/json", "{\"form\":\"%s\",\"turn\":%d}".formatted(form.wire, turn)));
                model.release();
                awaitIdle(parent.id);

                assertEquals(2, requests.size(), "the steer made no model call of its own");
                var second = wire(requests.get(1));
                assertEquals("user " + sent, second.getLast());
                assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user Summarize the incident.",
                        "assistant ", "tool ok", "user " + sent, "assistant " + HeldModel.REPLY), transcript(parent.id));
                var row = savedRow(parent.id, sent);
                assertEquals(kind(form.messageKind, metadata(side, ANSWER)), kindOf(row));
                assertEquals(0, queue(parent).getAsJsonArray("pending").size(), "the steered answer left the line");
            }
        });
    }

    /**
     * Regenerate on the reply to an included answer steered in as {@code form}, once that reply is deleted: the same
     * answer runs again as an included answer, under the line naming its side, with the Ask's framing gone, as a plain
     * steered request goes again without it.
     */
    private void sendSteeredIncludedAnswerAgain(ConversationQueue.SteerForm form) throws Exception {
        var requests = new CopyOnWriteArrayList<JsonObject>();
        try (var model = HeldModel.replying(request -> {
            requests.add(request);
            return HeldModel.replyCompletion();
        })) {
            var parent = seedParent(model.provider);
            var side = seedSide(parent, TITLE, "user Which hook reloads nginx?", "assistant " + ANSWER);
            long steered = Tx.run(() -> ConversationService.appendSteeredMessage(Conversation.findById(parent.id),
                    new ConversationQueue.Steered(FRAMED, form, Instant.now(), null,
                            new Message.Kind("side_answer", metadata(side, ANSWER).toString()))).id);

            assertBody("{\"result\":\"started\"}", requeue(parent, steered));
            awaitIdle(parent.id);

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED,
                    "assistant " + HeldModel.REPLY), transcript(parent.id));
            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + FRAMED),
                    wire(requests.getFirst()).subList(1, 4));
            var again = savedRow(parent.id, FRAMED);
            assertEquals(kind("side_answer", metadata(side, ANSWER)), kindOf(again));
        }
    }

    /**
     * Runs {@code meanwhile} while a turn of {@code side} holds its transaction open between reading the side's row and
     * saving it with {@code request}, as a turn that read the row before {@code meanwhile} and saves after it does.
     */
    private static void whileASidesTurnHoldsItsRow(Side side, String request, Runnable meanwhile) throws Exception {
        var read = new CountDownLatch(1);
        var save = new Semaphore(0);
        var failed = new AtomicReference<RuntimeException>();
        var turn = Thread.ofPlatform().start(() -> {
            try {
                Tx.run(() -> {
                    Conversation row = Conversation.findById(side.id());
                    read.countDown();
                    save.acquireUninterruptibly();
                    ConversationService.appendUserMessage(row, request);
                });
            } catch (RuntimeException e) {
                failed.set(e);
            }
        });
        try {
            assertTrue(read.await(30, TimeUnit.SECONDS), "test precondition: the turn read the side's row");
            meanwhile.run();
        } finally {
            save.release();
        }
        assertTrue(turn.join(Duration.ofSeconds(30)), "the side's turn never saved its row");
        if (failed.get() != null) throw failed.get();
    }

    /** The side's Include mark as stored: the answer it marks and when. */
    private static List<Object> includeMark(Side side) {
        return Tx.run(() -> {
            Conversation row = Conversation.findById(side.id());
            return Arrays.asList(row.sideIncludedThrough, row.sideIncludedAt);
        });
    }

    /** How many triggers named {@code name} the test database holds. */
    private static long triggers(String name) {
        return ((Number) Tx.run(() -> JPA.em().createNativeQuery(
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TRIGGERS WHERE TRIGGER_NAME = ?1")
                .setParameter(1, name).getSingleResult())).longValue();
    }

    /**
     * Includes {@code side}'s answer on a thread of its own, which reads the answer, marks the side and then waits for
     * the parent's line while another thread holds it, runs {@code meanwhile}, then lets the Include go on; returns
     * what it did.
     */
    private static SideConversations.Include includeWhileTheLineIsHeld(Conversation parent, Side side,
                                                                       Runnable meanwhile) throws Exception {
        var outcome = new AtomicReference<SideConversations.Include>();
        var line = queueState(parent);
        var held = new CountDownLatch(1);
        var release = new Semaphore(0);
        Thread include;
        Thread holder;
        // The line is taken only once the Include waits to mark, past the room check that reads the line under its lock.
        synchronized (markLock()) {
            include = Thread.ofPlatform().start(() -> outcome.set(SideConversations.include(parent.id, side.id())));
            awaitBlockedIn(include, SideConversations.class, "includeLatest");
            holder = Thread.ofPlatform().start(() -> {
                synchronized (line) {
                    held.countDown();
                    release.acquireUninterruptibly();
                }
            });
            assertTrue(held.await(30, TimeUnit.SECONDS), "test precondition: the line is held");
        }
        try {
            awaitAtTheLine(include);
            meanwhile.run();
        } finally {
            release.release();
        }
        holder.join(TimeUnit.SECONDS.toMillis(30));
        include.join(TimeUnit.SECONDS.toMillis(30));
        assertFalse(include.isAlive(), "the Include never ended");
        return outcome.get();
    }

    private static ToolRegistry.Tool noopTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return NOOP; }
            @Override public String description() { return "Does nothing, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) { return "ok"; }
        };
    }

    private static String toolCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_noop","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(NOOP);
    }

    /** An agent on {@code provider} and its web conversation holding one exchange. */
    private Conversation seedParent(String provider) {
        var parent = Tx.run(() -> {
            var agent = AgentService.create("side-include-" + UUID.randomUUID().toString().substring(0, 8), provider,
                    HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, "web", "admin");
            ConversationService.appendUserMessage(conversation, "Is the hook fixed?");
            ConversationService.appendAssistantMessage(conversation, "Not yet.", null);
            return conversation;
        });
        used.add(parent.id);
        return parent;
    }

    /** A side of {@code parent} holding {@code rows} as "role text", {@code stop} a stop marker. */
    private Side seedSide(Conversation parent, String title, String... rows) {
        long id = Tx.run(() -> {
            Conversation owner = Conversation.findById(parent.id);
            var side = ConversationService.create(owner.agent, "web", "admin");
            side.sideOfId = parent.id;
            side.preview = title;
            side.save();
            return side.id;
        });
        var made = new Side(id, title);
        append(made, rows);
        return made;
    }

    /** Appends {@code rows} to the side; returns the last one's time as the database keeps it. */
    private static String append(Side side, String... rows) {
        Long lastId = AppClock.callWith(SUB_MICROSECOND, () -> Tx.run(() -> {
            Conversation conversation = Conversation.findById(side.id());
            Long last = null;
            for (var row : rows) {
                var cut = row.indexOf(' ');
                var text = row.substring(cut + 1);
                var message = switch (row.substring(0, cut)) {
                    case "user" -> ConversationService.appendUserMessage(conversation, text);
                    case "assistant" -> ConversationService.appendAssistantMessage(conversation, text, null);
                    case "stop" -> {
                        var marker = ConversationService.appendAssistantMessage(conversation, text, null);
                        marker.messageKind = ConversationService.MESSAGE_KIND_STOP_MARKER;
                        marker.save();
                        yield marker;
                    }
                    default -> throw new IllegalArgumentException(row);
                };
                last = message.id;
            }
            return last;
        }));
        // Read in a transaction of its own: the saved entity's field keeps the clock's nanoseconds.
        return Tx.run(() -> lastId == null
                ? Conversation.<Conversation>findById(side.id()).createdAt.toString()
                : Message.<Message>findById(lastId).createdAt.toString());
    }

    /** Holds {@code parent} as if a turn ran, with {@code waiting} requests behind it, so nothing it queues runs. */
    private static void busyWith(Conversation parent, int waiting) {
        assertTrue(ConversationQueue.tryAcquireOwnership(parent.id, request(parent, "running"), new AtomicBoolean())
                >= 0);
        for (int i = 1; i <= waiting; i++) ConversationQueue.tryAcquire(parent.id, request(parent, "Msg " + i));
    }

    private static ConversationQueue.QueuedMessage request(Conversation parent, String text) {
        return new ConversationQueue.QueuedMessage(text, "web", "admin", parent.agent);
    }

    private static Http.Response include(Conversation parent, Side side) {
        return POST("/api/conversations/" + parent.id + "/sides/" + side.id() + "/include", "application/json", "{}");
    }

    private static Http.Response move(Conversation parent, Side side, int to, Side... order) {
        var ids = new JsonArray();
        for (var s : order) ids.add(s.id());
        var body = new JsonObject();
        body.addProperty("to", to);
        body.add("order", ids);
        return POST("/api/conversations/" + parent.id + "/sides/" + side.id() + "/move", "application/json",
                body.toString());
    }

    private static Http.Response requeue(Conversation parent, long messageId) {
        return POST("/api/conversations/" + parent.id + "/messages/" + messageId + "/requeue", "application/json", "{}");
    }

    private static Http.Response cancel(Conversation parent, long itemId) {
        return DELETE("/api/conversations/" + parent.id + "/queue/" + itemId);
    }

    private static Http.Response deleteRow(Conversation parent, long messageId) {
        return DELETE("/api/conversations/" + parent.id + "/messages/" + messageId);
    }

    /** The id the Queue panel names the waiting request holding {@code text} by. */
    private static long pendingId(Conversation parent, String text) {
        for (var item : queue(parent).getAsJsonArray("pending")) {
            var pending = item.getAsJsonObject();
            if (text.equals(pending.get("text").getAsString())) return pending.get("id").getAsLong();
        }
        throw new AssertionError("nothing waiting holds " + text);
    }

    private static List<Long> interruptedIds(Conversation parent) {
        var out = new ArrayList<Long>();
        queue(parent).getAsJsonArray("interrupted").forEach(i -> out.add(i.getAsJsonObject().get("id").getAsLong()));
        return out;
    }

    /** The Interrupted list's requests as the Queue panel shows them, newest first. */
    private static List<String> interruptedTexts(Conversation parent) {
        var out = new ArrayList<String>();
        queue(parent).getAsJsonArray("interrupted").forEach(i -> out.add(i.getAsJsonObject().get("text").getAsString()));
        return out;
    }

    /**
     * Waits until the parent's Side list shows {@code side} answered, as a recheck on another thread leaves it once
     * the turn it follows has let the conversation go, then asserts it.
     */
    private static void awaitAnswered(Conversation parent, Side side) {
        var expected = answered(side);
        for (int i = 0; i < 200 && !expected.equals(sides(parent)); i++) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        assertEquals(expected, sides(parent));
    }

    /** The parent's Side list holding only {@code side}, answered at its latest row's time as the database keeps it. */
    private static JsonArray answered(Side side) {
        String at = Tx.run(() -> {
            Message latest = Message.find("conversation.id = ?1 ORDER BY id DESC", side.id()).first();
            return latest.createdAt.toString();
        });
        var listed = new JsonArray();
        listed.add(sideJson(side, "answered", at, null));
        return listed;
    }

    /** The conversations a {@code conversation.sides} event named while {@code body} ran. */
    private static List<Object> sidesHeard(Runnable body) {
        return sidesHeard(0, body);
    }

    /**
     * {@link #sidesHeard}, waiting after {@code body} until {@code count} events came: a recheck on another thread
     * sends its event only once its write commits, which a read in {@code body} may already have seen.
     */
    private static List<Object> sidesHeard(int count, Runnable body) {
        var heard = new CopyOnWriteArrayList<Object>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_SIDES.equals(type)) heard.add(data.get("conversationId"));
        });
        try {
            body.run();
            for (int i = 0; i < 200 && heard.size() < count; i++) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        } finally {
            unsubscribe.run();
        }
        return heard;
    }

    /** How many of {@code parent}'s waiting requests are stored for a restart to run. */
    private static long storedRows(Conversation parent) {
        return Tx.run(() -> PendingInbound.count("conversation.id = ?1", parent.id));
    }

    /**
     * Hands {@code parent}'s line to its first waiting request, as the running turn's end does, and runs nothing, so a
     * stop then finds it running; returns what was handed over.
     */
    private static List<ConversationQueue.QueuedMessage> handOverUnrun(Conversation parent) {
        var handed = ConversationQueue.drain(parent.id, ConversationQueue.currentGeneration(parent.id));
        assertEquals(List.of(FRAMED), handed.stream().map(ConversationQueue.QueuedMessage::text).toList());
        return handed;
    }

    /**
     * The row of {@code handed}, the included answer handed over, written as its turn's sink writes it, its stored row
     * going with it, so a stop leaves a marker under it; returns its id.
     */
    private static long writeIncludedRow(Conversation parent, List<ConversationQueue.QueuedMessage> handed) {
        var request = handed.getFirst();
        var sink = new ConversationSink(Tx.run(() -> (Conversation) Conversation.findById(parent.id)),
                ConversationQueue.currentGeneration(parent.id), null, ConversationQueue.pendingIdsOf(handed),
                request.kind());
        Tx.run(() -> sink.appendUserMessage(request.text(), null));
        return Objects.requireNonNull(sink.savedRequestId());
    }

    private static void stop(Conversation parent) {
        assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(parent.id, "web", true));
    }

    /** Includes {@code side}'s answer and stops its turn before it wrote the answer's row, which lists it Interrupted. */
    private static void stoppedBeforeItsRow(Conversation parent, Side side) {
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        handOverUnrun(parent);
        stop(parent);
        assertEquals(List.of("user Is the hook fixed?", "assistant Not yet."), transcript(parent.id),
                "test precondition: no row of the answer was written");
        assertEquals(1, interruptedIds(parent).size(), "test precondition: the stop listed it Interrupted");
    }

    /**
     * Includes {@code side}'s answer, writes its row, stops its turn, which lists it Interrupted, and queues it again
     * from there behind a running turn, so the parent holds the answer as that row and as the copy waiting in the line;
     * returns the Side list as the Include marked it.
     */
    private static JsonArray queuedAgainBehindItsRow(Conversation parent, Side side) {
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        var marked = listedIncluded(side);
        writeIncludedRow(parent, handOverUnrun(parent));
        stop(parent);
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", POST("/api/conversations/" + parent.id + "/queue/interrupted/"
                + interruptedIds(parent).getFirst() + "/requeue", "application/json", "{}"));
        assertEquals(List.of(), interruptedIds(parent), "test precondition: Queue again took the entry");
        assertEquals(List.of(FRAMED), pendingTexts(parent), "test precondition: the copy waits");
        return marked;
    }

    /** The included answer handed over and stopped while its turn writes its row, and the generation writing it. */
    private record Writing(ConversationQueue.QueuedMessage request, long generation) {}

    /**
     * Includes {@code side}'s answer and stops its turn while the transaction writing the answer's row is still open,
     * as a turn's sync prologue holds it, so the stop lists it Interrupted and owes that row its marker.
     */
    private static Writing stoppedWhileItsRowIsWritten(Conversation parent, Side side) {
        busyWith(parent, 0);
        assertBody("{\"result\":\"queued\"}", include(parent, side));
        var request = handOverUnrun(parent).getFirst();
        long generation = ConversationQueue.currentGeneration(parent.id);
        assertTrue(ConversationQueue.startRequestWrite(parent.id, generation), "test precondition: the row is written");
        stop(parent);
        assertEquals(1, interruptedIds(parent).size(), "test precondition: the stop listed it Interrupted");
        return new Writing(request, generation);
    }

    /** The parent's Side list holding only {@code side}, included at the time its mark holds. */
    private static JsonArray listedIncluded(Side side) {
        var listed = new JsonArray();
        listed.add(sideJson(side, "included", includedAt(side), null));
        return listed;
    }

    /**
     * {@code side}'s Include mark as a connection of its own reads it at READ COMMITTED, outside Hibernate, as a page's
     * reread on hearing an event does. Never throws: it runs inside the publish, so a failed read is its one entry.
     */
    private static List<String> committedMark(Side side) {
        try (var connection = DB.getDataSource().getConnection()) {
            connection.setAutoCommit(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                return List.of("read at isolation " + connection.getTransactionIsolation());
            }
            try (var query = connection.prepareStatement(
                    "SELECT side_included_through, side_included_at FROM conversation WHERE id = ?")) {
                query.setLong(1, side.id());
                try (var result = query.executeQuery()) {
                    if (!result.next()) return List.of("no row");
                    return List.of("through " + result.getObject(1), "at " + result.getObject(2));
                }
            }
        } catch (SQLException e) {
            return List.of("unreadable: " + e.getMessage());
        }
    }

    private static void awaitIdleUnchecked(long conversationId) {
        try {
            awaitIdle(conversationId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** Runs {@code body} while the parent's row of an included answer cannot be saved, as a failed save leaves it. */
    private static void refusingAnswerRows(Runnable body) {
        refusing("message", "jf955_no_answer_row", "message_kind IS NULL OR message_kind <> 'side_answer'", body);
    }

    /** Runs {@code body} while a waiting request of a kind cannot be stored, as a failed write of its row would leave it. */
    private static void refusingStore(Runnable body) {
        refusing("pending_inbound", "jf955_unstored", "message_kind IS NULL", body);
    }

    /** The parent's row an Include of {@code side}'s {@link #ANSWER} saves, as its turn saves it; returns its id. */
    private static long seedIncluded(Conversation parent, Side side) {
        return Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(parent.id), FRAMED, null, null,
                new Message.Kind("side_answer", metadata(side, ANSWER).toString())).id);
    }

    private static List<String> pendingTexts(Conversation parent) {
        var out = new ArrayList<String>();
        queue(parent).getAsJsonArray("pending").forEach(p -> out.add(p.getAsJsonObject().get("text").getAsString()));
        return out;
    }

    /** Runs {@code body} while the conversation table refuses a row that breaks {@code check}. */
    private static void refusing(String name, String check, Runnable body) {
        refusing("conversation", name, check, body);
    }

    /** Runs {@code body} while {@code table} refuses a row that breaks {@code check}. */
    private static void refusing(String table, String name, String check, Runnable body) {
        Tx.run(() -> JPA.em().createNativeQuery("ALTER TABLE " + table + " ADD CONSTRAINT " + name + " CHECK (" + check
                + ")").executeUpdate());
        try {
            body.run();
        } finally {
            Tx.run(() -> JPA.em().createNativeQuery("ALTER TABLE " + table + " DROP CONSTRAINT IF EXISTS " + name)
                    .executeUpdate());
        }
    }

    /**
     * Runs {@code body} with every read of the message table refused from the moment {@code side}'s Include mark is
     * written, so the Include's next step, the line's check that the answer is still the side's latest, throws.
     */
    private static void refusingReadsOnceMarked(Side side, Runnable body) {
        ReadsRefusedOnceMarked.arm(side.id());
        var trigger = "CALL '" + ReadsRefusedOnceMarked.class.getName() + "'";
        Tx.run(() -> {
            JPA.em().createNativeQuery("CREATE TRIGGER jf1007_mark AFTER UPDATE ON conversation FOR EACH ROW " + trigger)
                    .executeUpdate();
            return JPA.em().createNativeQuery("CREATE TRIGGER jf1007_reads BEFORE SELECT ON message " + trigger)
                    .executeUpdate();
        });
        try {
            body.run();
        } finally {
            ReadsRefusedOnceMarked.disarm();
            Tx.run(() -> {
                JPA.em().createNativeQuery("DROP TRIGGER IF EXISTS jf1007_mark").executeUpdate();
                return JPA.em().createNativeQuery("DROP TRIGGER IF EXISTS jf1007_reads").executeUpdate();
            });
        }
    }

    /** The lock the parent's line is changed under. */
    private static Object queueState(Conversation parent) throws ReflectiveOperationException {
        var queues = ConversationQueue.class.getDeclaredField("queues");
        queues.setAccessible(true);
        return ((Map<?, ?>) queues.get(null)).get(parent.id);
    }

    /** The lock Includes mark their sides under, one at a time. */
    private static Object markLock() throws ReflectiveOperationException {
        var marking = SideConversations.class.getDeclaredField("MARKING");
        marking.setAccessible(true);
        return marking.get(null);
    }

    /** Waits until {@code thread} waits for the parent's line, or has ended without reaching it. */
    private static void awaitAtTheLine(Thread thread) throws InterruptedException {
        // Queue again, as every acquire, takes the line's lock in this helper.
        awaitBlockedIn(thread, ConversationQueue.class, "underLiveLock");
    }

    /** Waits until {@code thread} waits for a lock in {@code owner}'s {@code method}, or has ended short of it. */
    private static void awaitBlockedIn(Thread thread, Class<?> owner, String method) throws InterruptedException {
        for (int i = 0; i < 600 && thread.isAlive() && !blockedIn(thread, owner, method); i++) Thread.sleep(50);
        assertTrue(blockedIn(thread, owner, method), "test precondition: the Include reached " + method);
    }

    /** The top frame only: a thread blocked on a lock deeper down, as inside a transaction, is not at this one. */
    private static boolean blockedIn(Thread thread, Class<?> owner, String method) {
        if (thread.getState() != Thread.State.BLOCKED) return false;
        var stack = thread.getStackTrace();
        return stack.length > 0 && stack[0].getClassName().equals(owner.getName())
                && stack[0].getMethodName().equals(method);
    }

    /** Leaves {@code waiting} paused requests in {@code parent}'s line and no turn running, as Pause all does. */
    private static void pausedLine(Conversation parent, int waiting) {
        busyWith(parent, waiting);
        ConversationQueue.setAllPaused(parent.id, true);
        ConversationQueue.releaseOwnership(parent.id);
        assertFalse(ConversationQueue.isBusy(parent.id), "test precondition: no turn runs");
    }

    /** Holds the next update of {@code conversationId}'s row, from whichever thread makes it, through {@link RowGate}. */
    private static CountDownLatch[] holdRow(long conversationId) {
        var gate = RowGate.arm(conversationId);
        Tx.run(() -> JPA.em().createNativeQuery("CREATE TRIGGER jf692_row_gate BEFORE UPDATE ON conversation FOR EACH ROW"
                + " CALL '" + RowGate.class.getName() + "'").executeUpdate());
        return gate;
    }

    private static void releaseRow(CountDownLatch[] gate, @Nullable Thread include) throws InterruptedException {
        releaseRow(gate, include, Duration.ofSeconds(30));
    }

    /**
     * Lets the held update go, and drops the trigger only once {@code include} has ended: H2 iterates the table's
     * trigger list around each row it fires on, so a DROP TRIGGER while the update is still inside it throws a
     * {@code ConcurrentModificationException} into that update, which the Include reports as NOT_MARKED. An Include
     * still running after {@code wait} fails the test as a stall and leaves the trigger.
     */
    private static void releaseRow(CountDownLatch[] gate, @Nullable Thread include, Duration wait)
            throws InterruptedException {
        gate[1].countDown();
        if (include != null) assertTrue(include.join(wait), "the Include never ended");
        RowGate.disarm();
        Tx.run(() -> JPA.em().createNativeQuery("DROP TRIGGER IF EXISTS jf692_row_gate").executeUpdate());
    }

    /**
     * An H2 trigger that holds the first update of one conversation's row once {@link #arm armed} until its release
     * latch counts down, as a turn's open transaction holds its conversation's row, for as long as the test needs:
     * a row lock would end on H2's lock timeout. Any other row's update passes, so another thread's write can neither
     * trip the gate nor use it up. H2 loads the class by name, and its copy's static fields are not this test's (a gate
     * kept in them never fired), so the gate's state lives in the system properties, as JDK objects both copies see.
     */
    public static final class RowGate implements Trigger {
        private static final String GATE = "jf692.rowGate";
        private int idColumn = -1;

        /**
         * Arms the gate on {@code conversationId}'s row; returns the latch the held update counts down, and the one that
         * lets it go.
         */
        static CountDownLatch[] arm(long conversationId) {
            var latches = new CountDownLatch[] {new CountDownLatch(1), new CountDownLatch(1)};
            System.getProperties().put(GATE, new Object[] {new AtomicBoolean(true), latches[0], latches[1],
                    conversationId});
            return latches;
        }

        static void disarm() {
            System.getProperties().remove(GATE);
        }

        @Override
        public void init(Connection conn, String schemaName, String triggerName, String tableName, boolean before,
                         int type) throws SQLException {
            try (var columns = conn.getMetaData().getColumns(null, schemaName, tableName, "ID")) {
                if (!columns.next()) throw new SQLException("RowGate found no ID column on " + tableName);
                idColumn = columns.getInt("ORDINAL_POSITION") - 1;
            }
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            if (!(System.getProperties().get(GATE) instanceof Object[] gate)
                    || !(newRow[idColumn] instanceof Number id) || id.longValue() != (long) gate[3]
                    || !((AtomicBoolean) gate[0]).compareAndSet(true, false)) {
                return;
            }
            ((CountDownLatch) gate[1]).countDown();
            try {
                if (!((CountDownLatch) gate[2]).await(60, TimeUnit.SECONDS)) {
                    throw new SQLException("RowGate was never released");
                }
            } catch (InterruptedException e) {
                // The flag stays clear: this is H2's own thread, inside the statement.
                throw new SQLException("RowGate's wait was interrupted", e);
            }
        }
    }

    /**
     * Holds the read of {@code table} that follows the next {@code skip}, from whichever thread makes it, through
     * {@link ReadGate}.
     */
    private static CountDownLatch[] holdRead(String table, int skip) {
        var gate = ReadGate.arm(skip);
        Tx.run(() -> JPA.em().createNativeQuery("CREATE TRIGGER jf955_read_gate BEFORE SELECT ON " + table
                + " CALL '" + ReadGate.class.getName() + "'").executeUpdate());
        return gate;
    }

    private static void releaseRead(CountDownLatch[] gate, @Nullable Thread reader) throws InterruptedException {
        releaseRead(gate, reader, Duration.ofSeconds(30));
    }

    /**
     * Lets the held read go, and drops the trigger only once {@code reader} has ended, as
     * {@link #releaseRow(CountDownLatch[], Thread, Duration)} does.
     */
    private static void releaseRead(CountDownLatch[] gate, @Nullable Thread reader, Duration wait)
            throws InterruptedException {
        gate[1].countDown();
        if (reader != null) assertTrue(reader.join(wait), "the read never ended");
        ReadGate.disarm();
        Tx.run(() -> JPA.em().createNativeQuery("DROP TRIGGER IF EXISTS jf955_read_gate").executeUpdate());
    }

    /**
     * An H2 trigger that, once {@link #arm armed}, lets a number of reads of its table pass and holds the next until its
     * release latch counts down, as a slow read leaves a thread between two of its queries. H2 fires it as the statement
     * starts, which has then read what it reads. Its state lives in the system properties for the reason {@link RowGate}
     * gives.
     */
    public static final class ReadGate implements Trigger {
        private static final String GATE = "jf955.readGate";

        /**
         * Arms the gate to let {@code skip} reads pass; returns the latch the held read counts down, and the one that
         * lets it go.
         */
        static CountDownLatch[] arm(int skip) {
            var latches = new CountDownLatch[] {new CountDownLatch(1), new CountDownLatch(1)};
            System.getProperties().put(GATE, new Object[] {new AtomicInteger(skip), latches[0], latches[1]});
            return latches;
        }

        static void disarm() {
            System.getProperties().remove(GATE);
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            if (!(System.getProperties().get(GATE) instanceof Object[] gate)
                    || ((AtomicInteger) gate[0]).getAndDecrement() != 0) {
                return;
            }
            ((CountDownLatch) gate[1]).countDown();
            try {
                if (!((CountDownLatch) gate[2]).await(60, TimeUnit.SECONDS)) {
                    throw new SQLException("ReadGate was never released");
                }
            } catch (InterruptedException e) {
                throw new SQLException("ReadGate's wait was interrupted", e);
            }
        }
    }

    /** Runs {@code body} with every read of the conversation table made on this thread refused. */
    private static void refusingConversationReads(Runnable body) {
        var trigger = "CALL '" + ConversationReadsRefused.class.getName() + "'";
        Tx.run(() -> JPA.em().createNativeQuery("CREATE TRIGGER jf1015_reads BEFORE SELECT ON conversation " + trigger)
                .executeUpdate());
        ConversationReadsRefused.arm();
        try {
            body.run();
        } finally {
            ConversationReadsRefused.disarm();
            Tx.run(() -> JPA.em().createNativeQuery("DROP TRIGGER IF EXISTS jf1015_reads").executeUpdate());
        }
    }

    /**
     * Refuses each read of its table made on the thread that armed it. H2 loads it apart from the test's classes, so the
     * armed thread is kept in a system property; the trigger fires on the thread making the read.
     */
    public static final class ConversationReadsRefused implements Trigger {
        static final String WHY = "reads of the conversation table are refused";
        private static final String STATE = "jf1015.conversationReadsRefused";

        static void arm() {
            System.getProperties().put(STATE, Thread.currentThread());
        }

        static void disarm() {
            System.getProperties().remove(STATE);
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            if (System.getProperties().get(STATE) == Thread.currentThread()) throw new SQLException(WHY);
        }
    }

    /**
     * Once {@link #arm armed} on a side, notes the update that writes its Include mark, and from then on refuses every
     * read of the message table, until {@link #disarm}. Its state lives in the system properties for the reason
     * {@link RowGate} gives.
     */
    public static final class ReadsRefusedOnceMarked implements Trigger {
        private static final String STATE = "jf1007.readsRefusedOnceMarked";
        private int idColumn = -1;
        private int markColumn = -1;

        static void arm(long sideId) {
            System.getProperties().put(STATE, new Object[] {sideId, new AtomicBoolean()});
        }

        static void disarm() {
            System.getProperties().remove(STATE);
        }

        @Override
        public void init(Connection conn, String schemaName, String triggerName, String tableName, boolean before,
                         int type) throws SQLException {
            if (type != SELECT) {
                idColumn = column(conn, schemaName, tableName, "ID");
                markColumn = column(conn, schemaName, tableName, "SIDE_INCLUDED_THROUGH");
            }
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            if (!(System.getProperties().get(STATE) instanceof Object[] state)) return;
            var refusing = (AtomicBoolean) state[1];
            if (newRow == null) {
                if (refusing.get()) throw new SQLException("reads of the message table are refused");
                return;
            }
            if (newRow[idColumn] instanceof Number id && id.longValue() == (long) state[0] && newRow[markColumn] != null) {
                refusing.set(true);
            }
        }

        private static int column(Connection conn, String schema, String table, String name) throws SQLException {
            try (var columns = conn.getMetaData().getColumns(null, schema, table, name)) {
                if (!columns.next()) throw new SQLException("no " + name + " column on " + table);
                return columns.getInt("ORDINAL_POSITION") - 1;
            }
        }
    }

    private static JsonArray sides(Conversation parent) {
        var response = GET("/api/conversations/" + parent.id + "/sides");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray();
    }

    private static List<String> titles(Conversation parent) {
        var out = new ArrayList<String>();
        sides(parent).forEach(s -> out.add(s.getAsJsonObject().get("title").getAsString()));
        return out;
    }

    private static List<String> states(Conversation parent) {
        var out = new ArrayList<String>();
        sides(parent).forEach(s -> out.add(s.getAsJsonObject().get("state").getAsString()));
        return out;
    }

    private static JsonObject queue(Conversation parent) {
        var response = GET("/api/conversations/" + parent.id + "/queue");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    /** The parent's saved row holding {@code content}, as the messages read returns it. */
    private static JsonObject savedRow(long conversationId, String content) {
        var response = GET("/api/conversations/" + conversationId + "/messages");
        assertIsOk(response);
        for (var element : JsonParser.parseString(getContent(response)).getAsJsonArray()) {
            var row = element.getAsJsonObject();
            if (row.get("content") instanceof JsonPrimitive text && content.equals(text.getAsString())) return row;
        }
        throw new AssertionError("no row holds " + content);
    }

    /** Every saved row of the conversation holding {@code content}, oldest first, as the messages read returns them. */
    private static List<JsonObject> savedRows(long conversationId, String content) {
        var response = GET("/api/conversations/" + conversationId + "/messages");
        assertIsOk(response);
        var rows = new ArrayList<JsonObject>();
        for (var element : JsonParser.parseString(getContent(response)).getAsJsonArray()) {
            var row = element.getAsJsonObject();
            if (row.get("content") instanceof JsonPrimitive text && content.equals(text.getAsString())) rows.add(row);
        }
        return rows;
    }

    private static JsonObject kind(String messageKind, JsonObject metadata) {
        var kind = new JsonObject();
        kind.addProperty("messageKind", messageKind);
        kind.add("metadata", metadata);
        return kind;
    }

    /** A read row's kind and metadata, JSON null for either it lacks. */
    private static JsonObject kindOf(JsonObject row) {
        var kind = new JsonObject();
        kind.add("messageKind", row.get("messageKind"));
        kind.add("metadata", row.get("metadata"));
        return kind;
    }

    private static PendingInbound storedRow(long conversationId) {
        return Tx.run(() -> {
            List<PendingInbound> rows = PendingInbound.find("conversation.id = ?1", conversationId).fetch();
            assertEquals(1, rows.size(), "the waiting answer is stored for a restart");
            return rows.getFirst();
        });
    }

    private static JsonObject metadata(Side side, String text) {
        var metadata = new JsonObject();
        metadata.addProperty("sideId", side.id());
        metadata.addProperty("title", side.title());
        metadata.addProperty("text", text);
        return metadata;
    }

    private static String includedAt(Side side) {
        return Tx.run(() -> Conversation.<Conversation>findById(side.id()).sideIncludedAt.toString());
    }

    private static JsonObject sideJson(Side side, String state, String at, String reason) {
        var json = new JsonObject();
        json.addProperty("id", side.id());
        json.addProperty("title", side.title());
        json.addProperty("state", state);
        json.addProperty("at", at);
        json.addProperty("reason", reason);
        return json;
    }

    private static String turnBody(Conversation parent, String message) {
        return "{\"agentId\": %d, \"conversationId\": %d, \"message\": %s}"
                .formatted(parent.agent.id, parent.id, new com.google.gson.Gson().toJson(message));
    }

    private static JsonObject json(Http.Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static void assertBody(String expected, Http.Response response) {
        assertIsOk(response);
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(getContent(response)));
    }

    private static void assertError(int status, String code, String message, Http.Response response) {
        assertStatus(status, response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of(code, message), List.of(body.get("code").getAsString(), body.get("message").getAsString()));
    }

    /** Each message the request carried, as its role and text. */
    private static List<String> wire(JsonObject request) {
        var out = new ArrayList<String>();
        for (var element : request.getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            var content = message.get("content");
            out.add(message.get("role").getAsString() + " "
                    + (content == null || content instanceof JsonNull ? "" : content.isJsonPrimitive()
                    ? content.getAsString() : content.toString()));
        }
        return out;
    }

    private static void awaitIdle(long conversationId) throws InterruptedException {
        for (int i = 0; i < 200 && ConversationQueue.isBusy(conversationId); i++) Thread.sleep(50);
        assertFalse(ConversationQueue.isBusy(conversationId), "the turn never ended");
    }

    private static List<Long> rowIds(long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return rows.stream().map(m -> m.id).toList();
        });
    }

    private static List<String> transcript(long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return rows.stream().map(m -> m.role + " " + (m.content == null ? "" : m.content)).toList();
        });
    }
}
