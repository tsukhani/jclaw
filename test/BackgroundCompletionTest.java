import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.CurrentTimeInjector;
import agents.QueueDrainOrchestrator;
import agents.ToolContext;
import channels.ChannelTransport;
import channels.TelegramChannel;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import jakarta.persistence.RollbackException;
import llm.LlmResilience;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import llm.ProviderRegistry;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import models.TelegramBinding;
import org.hibernate.Session;
import org.hibernate.exception.DataException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.SessionCompactor;
import services.SubagentRegistry;
import services.TaskRunReports;
import services.Tx;
import tools.SubagentSpawnTool;
import tools.SubagentYieldTool;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.GsonHolder;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

/**
 * A background completion posts its notice into the chat that started it and wakes the agent to read it, each
 * notice in a turn of its own, after whatever turn holds the conversation when it lands (JF-206).
 *
 * <p>A subagent run whose child agent cannot be found fails at once without a model call. One whose child runs gets
 * {@link #CHILD_REPLY} from the stub model, which records only the parent's requests.
 */
class BackgroundCompletionTest extends UnitTest {

    private static final String MODEL = "wake-model";
    private static final Long MISSING_CHILD = 999_999_999L;
    private static final String CHILD_TASK = "Summarize the deploy logs.";
    private static final String CHILD_REPLY = "The deploy logs show one failed migration.";
    private static final Duration WAIT = Duration.ofSeconds(20);

    private final List<List<String>> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger replies = new AtomicInteger();
    private HttpServer llm;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        provider = "wake-" + UUID.randomUUID().toString().substring(0, 8);
        llm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llm.createContext("/chat/completions", exchange -> {
            var transcript = transcript(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (transcript.stream().anyMatch(line -> line.contains(CHILD_TASK))) {
                LlmReplyFixture.send(exchange, completion(CHILD_REPLY));
                return;
            }
            requests.add(transcript);
            LlmReplyFixture.send(exchange, completion("reply " + replies.incrementAndGet()));
        });
        llm.start();
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llm.getAddress().getPort());
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"" + MODEL + "\",\"name\":\"Wake\",\"contextWindow\":100000,\"maxTokens\":4096}]");
            return null;
        });
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        });
    }

    @AfterEach
    void tearDown() {
        llm.stop(0);
        Tx.run(() -> {
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            ConfigService.delete(BackgroundCompletion.WAKE_KEY);
            return null;
        });
        ProviderRegistry.refresh();
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
    }

    // ==================== which completions wake the agent ====================

    @Test
    void withWakingOnARunTheAgentDidNotWaitForWakesItToReadTheAnnounce() {
        setWaking("true");
        var chat = chat("wake-on");
        var run = run(chat, "alpha", false);

        complete(chat, run, "alpha");

        var announce = announce(chat, "alpha");
        assertEquals(MessageRole.USER.value, announce.role, "the agent reads the announce as its next input");
        assertEquals(List.of(List.of("user: " + announce.content)), requests);
        assertEquals(List.of("user: " + announce.content, "assistant: reply 1"), rows(chat));
    }

    @Test
    void withWakingUnsetARunTheAgentDidNotWaitForWakesNothing() {
        var chat = chat("wake-unset");
        var run = run(chat, "alpha", false);

        complete(chat, run, "alpha");

        var announce = announce(chat, "alpha");
        assertEquals(MessageRole.SYSTEM.value, announce.role, "the card the agent reads as its own reply");
        assertEquals(List.of(), requests);
        assertEquals(List.of("system: " + announce.content), rows(chat));
    }

    @Test
    void withWakingOffARunTheAgentDidNotWaitForWakesNothing() {
        setWaking("false");
        var chat = chat("wake-off");
        var run = run(chat, "alpha", false);

        complete(chat, run, "alpha");

        var announce = announce(chat, "alpha");
        assertEquals(MessageRole.SYSTEM.value, announce.role);
        assertEquals(List.of(), requests);
        assertEquals(List.of("system: " + announce.content), rows(chat));
    }

    @Test
    void withWakingOnAnAnnounceReachesAViewAsARowsCueThenTheTurnThatReadsIt() {
        setWaking("true");
        var chat = chat("cue-wake-on");
        var run = run(chat, "alpha", false);

        var heard = StreamCues.viewWhile(chat.conversationId(), () -> complete(chat, run, "alpha"));

        assertEquals(List.of("cue rows", "cue queue", "frame init", "frame token", "frame status", "frame status",
                "frame complete", "cue queue"), heard,
                "the notice, which no turn's frames carry, then the woken turn, whose rows a view reads at its end");
    }

    @Test
    void withWakingUnsetAnAnnounceReachesAViewAsOneRowsCueAndNoTurn() {
        var chat = chat("cue-wake-unset");
        var run = run(chat, "alpha", false);

        var heard = StreamCues.viewWhile(chat.conversationId(), () -> complete(chat, run, "alpha"));

        assertEquals(List.of("cue rows"), heard, "no wake follows the card, so the cue alone shows it");
    }

    @Test
    void withWakingOnARunThatCompletesWakesTheAgentToReadItsReply() {
        setWaking("true");
        var chat = chat("wake-done");
        var run = run(chat, "alpha", false);

        completeWithChild(chat, run, "alpha");

        var announce = announce(chat, "alpha");
        assertEquals("Subagent completed (alpha): " + CHILD_REPLY, announce.content);
        assertEquals(MessageRole.USER.value, announce.role);
        assertEquals(List.of(List.of("user: " + announce.content)), requests);
        assertEquals(List.of("user: " + announce.content, "assistant: reply 1"), rows(chat));
    }

    // ==================== JF-717: the child's reply can carry whatever it read ====================

    @Test
    void withWakingOnAChildsAnnounceMarksTheChatAsHavingReadOutsideContent() {
        setWaking("true");
        var chat = chat("wake-mark");
        var run = run(chat, "alpha", false);

        completeWithChild(chat, run, "alpha");

        assertEquals(MessageRole.USER.value, announce(chat, "alpha").role, "the announce went out as the wake's notice");
        assertTrue(ConversationService.hasReadOutsideContent(chat.conversationId()));
        assertTrue(storedReadOutsideContent(chat), "the mark is written with the notice");
    }

    @Test
    void withWakingUnsetAChildsAnnounceMarksTheChatAsHavingReadOutsideContent() {
        var chat = chat("wake-unset-mark");
        var run = run(chat, "alpha", false);

        completeWithChild(chat, run, "alpha");

        assertEquals(MessageRole.SYSTEM.value, announce(chat, "alpha").role, "the announce went out as the card");
        assertTrue(ConversationService.hasReadOutsideContent(chat.conversationId()));
        assertTrue(storedReadOutsideContent(chat), "the mark is written with the card");
    }

    // ==================== a result the turn already read ====================

    @Test
    void withWakingOnAResultTheRunningTurnReadsWithAOneRunYieldWakesNoSecondTurn() {
        setWaking("true");
        var chat = chat("yield-one");
        var run = run(chat, "alpha", false);
        long held = hold(chat);
        completeWithChild(chat, run, "alpha");
        assertEquals(1, ConversationQueue.getQueueSize(chat.conversationId()),
                "test precondition: the run's wake waits behind the turn");

        var answer = yieldIn(chat, "{\"runId\":\"" + run.id() + "\"}");
        release(chat, held);
        AwaitFixture.awaitIdle(chat.conversationId());

        assertEquals("{\"action\":\"already_terminal\",\"runId\":\"" + run.id() + "\",\"status\":\"COMPLETED\","
                + "\"reply\":\"" + CHILD_REPLY + "\",\"conversation_id\":\"" + run.childConversationId() + "\"}", answer);
        assertEquals(List.of(), requests, "the turn that yielded answers the result, and no turn reads it again");
        var announce = announce(chat, "alpha");
        assertEquals(List.of("system: " + announce.content), rows(chat),
                "the announce stays where it arrived, the card the agent reads as its own reply");
    }

    @Test
    void withWakingOnAResultTheRunningTurnCollectsWithYieldAllWakesNoSecondTurn() {
        setWaking("true");
        var chat = chat("yield-all");
        long held = hold(chat);
        var spawned = JsonParser.parseString(ToolContext.withConversation(chat.conversationId(),
                () -> new SubagentSpawnTool().execute("{\"task\":\"" + CHILD_TASK + "\",\"async\":true,"
                        + "\"label\":\"alpha\"}", agent(chat)))).getAsJsonObject();
        var runId = spawned.get("run_id").getAsString();
        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> assertEquals(1,
                ConversationQueue.getQueueSize(chat.conversationId()), "the run's wake waits behind the turn"));

        var answer = yieldIn(chat, "{\"all\":true}");
        release(chat, held);
        AwaitFixture.awaitIdle(chat.conversationId());

        assertEquals("{\"results\":[{\"run_id\":\"" + runId + "\",\"reply\":\"" + CHILD_REPLY
                + "\",\"status\":\"COMPLETED\"}],\"count\":1}", answer);
        assertEquals(List.of(), requests, "the turn that yielded answers the result, and no turn reads it again");
        assertEquals(List.of("system: " + announce(chat, "alpha").content), rows(chat));
    }

    @Test
    void withWakingOnARunAYieldReadBeforeItsAnnounceWasPostedWakesNobody() {
        setWaking("true");
        var chat = chat("yield-first");
        var run = run(chat, "alpha", false);
        Tx.run(() -> {
            SubagentRun row = SubagentRun.findById(run.id());
            row.status = SubagentRun.Status.COMPLETED;
            row.outcome = CHILD_REPLY;
            row.save();
        });

        var answer = yieldIn(chat, "{\"runId\":\"" + run.id() + "\"}");
        complete(chat, run, "alpha");
        AwaitFixture.awaitIdle(chat.conversationId());

        assertEquals("{\"action\":\"already_terminal\",\"runId\":\"" + run.id() + "\",\"status\":\"COMPLETED\","
                + "\"reply\":\"" + CHILD_REPLY + "\",\"conversation_id\":\"" + run.childConversationId() + "\"}", answer);
        var announce = announce(chat, "alpha");
        assertEquals(List.of(), requests);
        assertEquals(List.of("system: " + announce.content), rows(chat));
    }

    // ==================== in arrival order, each once ====================

    @Test
    void twoCompletionsArrivingTogetherAreEachReadOnceInATurnOfItsOwnInArrivalOrder() {
        var chat = chat("together");
        var alpha = run(chat, "alpha", true);
        var beta = run(chat, "beta", true);
        long held = hold(chat);

        complete(chat, alpha, "alpha");
        complete(chat, beta, "beta");
        assertEquals(List.of(), requests, "both wait for the turn holding the conversation");

        release(chat, held);
        awaitTurns(chat, 2);

        var first = "user: " + announce(chat, "alpha").content;
        var second = "user: " + announce(chat, "beta").content;
        assertEquals(List.of(List.of(first), List.of(first, "assistant: reply 1", second)), requests);
        assertEquals(List.of(first, "assistant: reply 1", second, "assistant: reply 2"), rows(chat));
    }

    @Test
    void aCompletionWhileATurnRunsWakesTheAgentOnceThatTurnHasReplied() {
        var chat = chat("mid-turn");
        var beta = run(chat, "beta", true);
        long held = hold(chat);
        append(chat, MessageRole.USER, "What did the logs say?");

        complete(chat, beta, "beta");
        assertEquals(List.of(), requests, "the completion waits for the running turn");
        append(chat, MessageRole.ASSISTANT, "I am still reading them.");

        release(chat, held);
        awaitTurns(chat, 1);

        var notice = "user: " + announce(chat, "beta").content;
        var expected = List.of("user: What did the logs say?", "assistant: I am still reading them.", notice);
        assertEquals(List.of(expected), requests);
        assertEquals(List.of("user: What did the logs say?", "assistant: I am still reading them.", notice,
                "assistant: reply 1"), rows(chat));
    }

    @Test
    void aMessageQueuedBeforeACompletionRunsFirstWithoutIt() {
        var chat = chat("queued-first");
        var beta = run(chat, "beta", true);
        long held = hold(chat);
        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(chat.conversationId(),
                new ConversationQueue.QueuedMessage("And the deploy?", "web", chat.peer(), agent(chat)), null));

        complete(chat, beta, "beta");
        release(chat, held);
        awaitTurns(chat, 2);

        var notice = "user: " + announce(chat, "beta").content;
        assertEquals(List.of(List.of("user: And the deploy?"),
                List.of("user: And the deploy?", "assistant: reply 1", notice)), requests);
        assertEquals(List.of("user: And the deploy?", "assistant: reply 1", notice, "assistant: reply 2"), rows(chat));
    }

    @Test
    void withWakingOnATelegramParentGetsTheWokenReplyAndNotTheAnnounce() throws Exception {
        setWaking("true");
        var token = "wake-tg-" + System.nanoTime();
        var chat = chat("wake-tg", "telegram", "20601");
        Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = Agent.findById(chat.agentId());
            binding.botToken = token;
            binding.telegramUserId = chat.peer();
            binding.transport = ChannelTransport.POLLING;
            binding.enabled = true;
            binding.save();
            return null;
        });
        var run = run(chat, "alpha", false);

        try (var mock = new MockTelegramServer()) {
            mock.start();
            TelegramChannel.installForTest(token, mock.telegramUrl());
            try {
                complete(chat, run, "alpha");
                assertEquals(List.of("reply 1"), mock.requests().stream()
                        .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                        .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                        .toList());
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void withWakingOnAKilledRunTheAgentDidNotWaitForPostsNothingAndWakesNothing() throws Exception {
        setWaking("true");
        var chat = chat("wake-kill");
        var run = run(chat, "alpha", false);
        var held = new CountDownLatch(1);
        llm.removeContext("/chat/completions");
        llm.createContext("/chat/completions", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(transcript(body));
            try {
                held.await(WAIT.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            LlmReplyFixture.send(exchange, completion("too late"));
        });

        try {
            var announcer = Thread.ofVirtual().start(() -> SubagentSpawnTool.runAsyncAndAnnounce(run.id(),
                    run.childAgentId(), run.childConversationId(), chat.conversationId(), chat.agentName(),
                    "session", "fresh", "alpha", 30, "read the logs"));
            AwaitFixture.await().atMost(WAIT).untilAsserted(() -> assertEquals(1, requests.size(),
                    "the child calls its model"));
            assertTrue(SubagentRegistry.kill(run.id(), "operator stop").killed());
            announcer.join(WAIT.toMillis());
            assertFalse(announcer.isAlive(), "the run's thread ends after the kill");
        } finally {
            held.countDown();
        }

        assertEquals(List.of(), rows(chat), "the kill's own reply is the operator's confirmation");
        assertEquals(1, requests.size(), "the child's call, and no woken turn: " + requests);
    }

    @Test
    void aRunThatReportsTwiceWakesTheAgentForEachReportInTurn() {
        var chat = chat("interim");
        long held = hold(chat);

        report(chat, "Scrape job 7: 3 of 6 pages read so far.");
        report(chat, "Scrape job 7 finished: 6 of 6 pages read.");
        assertEquals(List.of(), requests);

        release(chat, held);
        awaitTurns(chat, 2);

        var interim = "user: Scrape job 7: 3 of 6 pages read so far.";
        var last = "user: Scrape job 7 finished: 6 of 6 pages read.";
        assertEquals(List.of(List.of(interim), List.of(interim, "assistant: reply 1", last)), requests);
        assertEquals(List.of(interim, "assistant: reply 1", last, "assistant: reply 2"), rows(chat));
    }

    @Test
    void aReportOnAFreeConversationIsReadAtOnce() {
        var chat = chat("free");

        report(chat, "Task 'digest' (run 4) completed.");

        assertEquals(List.of(List.of("user: Task 'digest' (run 4) completed.")), requests);
        assertEquals(List.of("user: Task 'digest' (run 4) completed.", "assistant: reply 1"), rows(chat));
    }

    @Test
    void aWakeAheadOfTwentyChatSendsInAWebConversationKeepsItsPlaceAndIsReadFirst() {
        var chat = chat("overflow");
        var beta = run(chat, "beta", true);
        long held = hold(chat);
        complete(chat, beta, "beta");
        // A web line drops nothing at the limit (JF-228 D6), and a wake is no request, so it takes none of the twenty.
        queueMessages(chat, 20);
        assertEquals(21, ConversationQueue.getQueueSize(chat.conversationId()), "the wake and twenty messages");

        release(chat, held);
        awaitTurns(chat, 21);

        var notice = "user: " + announce(chat, "beta").content;
        assertEquals(21, requests.size(), "the wake's turn and one for each message");
        assertEquals(List.of(notice), requests.getFirst());
        assertEquals(List.of(notice, "assistant: reply 1", "user: message 1"), requests.get(1));
    }

    @Test
    void aWakeBehindWhichNineteenMessagesQueueKeepsItsPlaceAndIsReadFirst() {
        var chat = chat("nineteen");
        var beta = run(chat, "beta", true);
        long held = hold(chat);
        complete(chat, beta, "beta");
        queueMessages(chat, 19);
        assertEquals(20, ConversationQueue.getQueueSize(chat.conversationId()), "the wake and nineteen messages");

        release(chat, held);
        awaitTurns(chat, 20);

        var notice = "user: " + announce(chat, "beta").content;
        assertEquals(20, requests.size(), "the wake's turn and one for each message");
        assertEquals(List.of(notice), requests.getFirst());
        assertEquals(List.of(notice, "assistant: reply 1", "user: message 1"), requests.get(1));
    }

    @Test
    void aVoiceStopDropsTheWakeAndTheNextTurnReadsTheNoticeWhereItWasSaved() {
        var chat = chat("voice-stop", "voice", "u-voice-stop");
        hold(chat);
        append(chat, MessageRole.USER, "What did the logs say?");
        append(chat, MessageRole.ASSISTANT, "They show one failed migration.");
        wake(chat, post(chat, "Scrape job 7 finished: 6 of 6 pages read."));
        assertEquals(1, ConversationQueue.getQueueSize(chat.conversationId()), "test precondition: the wake waits");

        // Lands once the turn saved its reply: the notice no turn has read is no request left unanswered.
        assertEquals(ConversationQueue.OperatorStop.STOPPED,
                ConversationQueue.stopOperatorTurn(chat.conversationId(), ChannelType.VOICE.value));
        say(chat, "And the deploy?");

        var expected = List.of("user: What did the logs say?", "assistant: They show one failed migration.",
                "user: Scrape job 7 finished: 6 of 6 pages read.", "user: And the deploy?");
        assertEquals(List.of(expected), requests);
        var all = new ArrayList<>(expected);
        all.add("assistant: reply 1");
        assertEquals(all, rows(chat));
        assertEquals(Set.of(), BackgroundCompletion.untaken(chat.conversationId()));
    }

    @Test
    void aNoticeSavedInsideAToolRoundWhoseWakeIsDroppedIsReadAfterTheRoundsResult() {
        var chat = chat("tool-round", "voice", "u-tool-round");
        hold(chat);
        append(chat, MessageRole.USER, "Check the logs.");
        appendToolCall(chat, "call_logs");
        wake(chat, post(chat, "Scrape job 7 finished: 6 of 6 pages read."));
        appendToolResult(chat, "call_logs", "one failed migration");
        append(chat, MessageRole.ASSISTANT, "They show one failed migration.");

        assertEquals(ConversationQueue.OperatorStop.STOPPED,
                ConversationQueue.stopOperatorTurn(chat.conversationId(), ChannelType.VOICE.value));
        say(chat, "And the deploy?");

        assertEquals(List.of(List.of("user: Check the logs.", "assistant: let me check", "tool: one failed migration",
                "user: Scrape job 7 finished: 6 of 6 pages read.", "assistant: They show one failed migration.",
                "user: And the deploy?")), requests);
    }

    @Test
    void withWakingOnAWakeWhoseChatIsDeletedBeforeItsTurnSendsTheResultToTheTelegramChat() throws Exception {
        setWaking("true");
        var token = "wake-gone-tg-" + System.nanoTime();
        var chat = telegramChat("wake-gone-tg", "20603", token);
        var run = run(chat, "alpha", false);

        try (var mock = new MockTelegramServer()) {
            mock.start();
            TelegramChannel.installForTest(token, mock.telegramUrl());
            try {
                long held = hold(chat);
                completeWithChild(chat, run, "alpha");
                var result = announce(chat, "alpha").content;
                assertEquals(1, ConversationQueue.getQueueSize(chat.conversationId()),
                        "test precondition: the wake waits behind the turn");
                Tx.run(() -> ConversationService.deleteByIds(List.of(chat.conversationId())));

                release(chat, held);

                await(() -> !sentTexts(mock).isEmpty(), "the result is sent");
                assertEquals(List.of(result), sentTexts(mock));
                assertEquals(Set.of(), BackgroundCompletion.untaken(chat.conversationId()));
                assertEquals(List.of(), requests, "no turn runs in a chat that is gone");
            } finally {
                TelegramChannel.clearForTest(token);
                ConversationQueue.forgetForTest(chat.conversationId());
            }
        }
    }

    @Test
    void aWakeReadsItsOwnNoticeAndNotAnOlderOneStillWaitingForItsWake() {
        var chat = chat("own-notice");
        long held = hold(chat);
        var first = post(chat, "Task 'alpha' (run 1) completed.");
        var second = post(chat, "Task 'beta' (run 2) completed.");

        wake(chat, second);
        release(chat, held);
        awaitTurns(chat, 1);
        wake(chat, first);
        awaitTurns(chat, 2);

        var alpha = "user: Task 'alpha' (run 1) completed.";
        var beta = "user: Task 'beta' (run 2) completed.";
        assertEquals(List.of(List.of(beta), List.of(beta, "assistant: reply 1", alpha)), requests);
        assertEquals(List.of(beta, "assistant: reply 1", alpha, "assistant: reply 2"), rows(chat));
    }

    @Test
    void aTaskRunsReportLandingWhileATurnRunsIsReadAfterThatTurnsReply() {
        var chat = chat("task-report");
        var runId = taskRun(chat, "digest");
        long held = hold(chat);
        append(chat, MessageRole.USER, "What did the logs say?");

        assertTrue(TaskRunReports.report(runId, BackgroundCompletion::wake));
        assertEquals(List.of(), requests, "the report waits for the running turn");
        append(chat, MessageRole.ASSISTANT, "I am still reading them.");
        release(chat, held);
        awaitTurns(chat, 1);

        var report = "user: [task result] Task 'digest' (run " + runId + ") completed in 1.0 s. The task has no "
                + "delivery set, so its output is only on the Tasks page. Tell the user how the run ended, without "
                + "fetching or repeating its output here.";
        var expected = List.of("user: What did the logs say?", "assistant: I am still reading them.", report);
        assertEquals(List.of(expected), requests);
        assertEquals(List.of("user: What did the logs say?", "assistant: I am still reading them.", report,
                "assistant: reply 1"), rows(chat));
    }

    @Test
    void withWakingOnAWakeTheQueueDropsSendsTheResultToTheTelegramChatAsWakingOffWould() throws Exception {
        setWaking("true");
        var token = "wake-drop-tg-" + System.nanoTime();
        var chat = telegramChat("wake-drop-tg", "20602", token);
        var run = run(chat, "alpha", false);

        try (var mock = new MockTelegramServer()) {
            mock.start();
            TelegramChannel.installForTest(token, mock.telegramUrl());
            try {
                hold(chat);
                completeWithChild(chat, run, "alpha");
                assertEquals(List.of(), sentTexts(mock), "the woken turn's reply is to carry the result");

                overflow(chat);

                await(() -> !sentTexts(mock).isEmpty(), "the dropped wake's result is sent");
                assertEquals(List.of(announce(chat, "alpha").content), sentTexts(mock));
                assertEquals(List.of(), requests, "the dropped wake runs no turn");
            } finally {
                TelegramChannel.clearForTest(token);
                ConversationQueue.forgetForTest(chat.conversationId());
            }
        }
    }

    @Test
    void aNoticeNoTurnHasReadIsLeftOutOfTheContextAnInheritingChildGets() {
        var chat = chat("inherit");
        append(chat, MessageRole.USER, "Check the logs.");
        append(chat, MessageRole.ASSISTANT, "On it.");
        long held = hold(chat);
        var notice = post(chat, "Task 'digest' (run 4) completed.");

        assertEquals(List.of("user: Check the logs.", "assistant: On it."), parentContext(chat));

        wake(chat, notice);
        release(chat, held);
        awaitTurns(chat, 1);
        assertEquals(List.of("user: Check the logs.", "assistant: On it.", "user: Task 'digest' (run 4) completed.",
                "assistant: reply 1"), parentContext(chat));
    }

    // A summary's store moves a held notice onto its floor in its own transaction while the woken turn can take it in
    // another. Reading committed rows only, as the live database does, the store's UPDATE matches the time the notice
    // was saved, waits on the take's row lock, and H2 tests its condition again on the row the take committed
    // (DataChangeStatement.lockAndRecheckCondition in H2 2.5.252). The take joins a transaction the turn holds open only
    // so the store meets its row lock, and its notice stays held until that transaction commits (JF-821).
    @Test
    void aNoticeItsTurnTakesWhileACompactionMovesItOntoTheFloorKeepsTheTimeItsTurnGaveIt() throws Exception {
        var chat = chat("floor-race");
        var notice = post(chat, "Scrape job 7 finished: 6 of 6 pages read.");
        var saved = Tx.run(() -> ((Message) Message.findById(notice)).createdAt);
        var takenAt = saved.plusSeconds(3_600);
        var take = BackgroundCompletion.class.getDeclaredMethod("take", Long.class, Long.class);
        take.setAccessible(true);
        var moved = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var turn = Thread.ofPlatform().start(() -> {
            try {
                AppClock.runWith(Clock.fixed(takenAt, ZoneOffset.UTC), () -> Tx.run(() -> {
                    try {
                        assertEquals(true, take.invoke(null, chat.conversationId(), notice), "the notice was held");
                        moved.countDown();
                        assertTrue(commit.await(30, TimeUnit.SECONDS), "the test lets the take commit");
                    } catch (ReflectiveOperationException | InterruptedException e) {
                        throw new AssertionError(e);
                    }
                }));
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
                moved.countDown();
            }
        });
        var compaction = new AtomicReference<Thread>();
        boolean waited;
        Set<Long> heldWhileUncommitted;
        // A failed wait must still let the take commit: its open transaction holds the notice's row lock, which the
        // next test's database reset would wait on.
        try {
            assertTrue(moved.await(30, TimeUnit.SECONDS), "the take moved the notice");
            heldWhileUncommitted = BackgroundCompletion.untaken(chat.conversationId());
            compaction.set(Thread.ofPlatform().start(() -> {
                try {
                    readingCommittedRowsOnly(() -> BackgroundCompletion.keepAboveFloor(Set.of(notice),
                            saved.plusSeconds(1)));
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }));
            await(() -> blockedSessions() > 0 || !compaction.get().isAlive(), "the store's UPDATE waits or ends");
            waited = compaction.get().isAlive();
        } finally {
            commit.countDown();
            turn.join(30_000);
            if (compaction.get() != null) compaction.get().join(30_000);
        }

        if (failure.get() != null) throw new AssertionError(failure.get());
        assertTrue(waited, "test precondition: the store's UPDATE waited on the take's row lock");
        assertEquals(takenAt, Tx.run(() -> ((Message) Message.findById(notice)).createdAt),
                "the woken turn reads the notice last, where its take moved it");
        assertEquals(Set.of(notice), heldWhileUncommitted, "held while the transaction holding its move is open");
        assertEquals(Set.of(), BackgroundCompletion.untaken(chat.conversationId()), "unheld once that one commits");
    }

    // A notice stays held until its take's move commits, so no compaction summarizes it where it was saved (JF-821), and
    // only its take unholds it: a withdraw then would leave its turn nothing to read, and a release would send it on.
    @Test
    void aNoticeBeingTakenStaysHeldAndNeitherAWithdrawNorAReleaseReachesIt() {
        var chat = chat("taking");
        var notice = post(chat, "Scrape job 8 finished: 2 of 2 pages read.");
        var whileTaking = new ArrayList<Object>();

        var taken = BackgroundCompletion.callWithTakeHookForTest(() -> {
            whileTaking.add(BackgroundCompletion.untaken(chat.conversationId()));
            whileTaking.add(BackgroundCompletion.withdraw(chat.conversationId(), notice));
            BackgroundCompletion.release(chat.conversationId(), notice);
            whileTaking.add(BackgroundCompletion.untaken(chat.conversationId()));
        }, () -> take(chat, notice));

        assertTrue(taken);
        assertEquals(List.of(Set.of(notice), false, Set.of(notice)), whileTaking,
                "held while it is taken, and the withdraw and the release each refused");
        assertEquals(Set.of(), BackgroundCompletion.untaken(chat.conversationId()), "unheld once its move commits");
    }

    // A take whose move fails still ends the hold, or its notice would stay hidden from every turn and summary until a
    // restart, and still counts for a plan reading meanwhile, which may have read the held set after the hold ended.
    @Test
    void aTakeWhoseMoveFailsEndsTheHoldAndItsTurnReadsTheNoticeWhereItWasSaved() {
        var chat = chat("move-fails");
        var notice = post(chat, "Scrape job 9 finished: 1 of 3 pages read.");
        var saved = Tx.run(() -> ((Message) Message.findById(notice)).createdAt);
        var reads = new AtomicInteger();
        var taken = new AtomicReference<Boolean>();

        var events = EventLogger.captureForTest(() -> BackgroundCompletion.readBetweenTakes(chat.conversationId(), () -> {
            if (reads.incrementAndGet() == 1) {
                taken.set(BackgroundCompletion.callWithTakeHookForTest(() -> {
                    throw new IllegalStateException("database unreachable");
                }, () -> take(chat, notice)));
            }
            return reads.get();
        }));

        assertEquals(true, taken.get(), "the woken turn has the notice to read");
        assertEquals(2, reads.get(), "the plan reading while the take ended reads again");
        assertEquals(Set.of(), BackgroundCompletion.untaken(chat.conversationId()), "no longer held");
        assertFalse(BackgroundCompletion.withdraw(chat.conversationId(), notice), "nothing is left to withdraw");
        assertEquals(saved, Tx.run(() -> ((Message) Message.findById(notice)).createdAt), "read where it was saved");
        assertEquals(List.of(new EventLogger.Captured("WARN", "agent", null, null,
                "Notice %d in conversation %d is read where it was saved: database unreachable"
                        .formatted(notice, chat.conversationId()), null)), events);
    }

    // The move's UPDATE went through, and the transaction it joined then fails at its commit: no transaction of the
    // take's own is left to end the hold with, so only the caller's end can.
    @Test
    void aTakeWhoseTransactionFailsAtItsCommitEndsTheHoldAndLeavesTheNoticeWhereItWasSaved() {
        var chat = chat("commit-fails");
        var notice = post(chat, "Scrape job 10 finished: 3 of 3 pages read.");
        var saved = Tx.run(() -> ((Message) Message.findById(notice)).createdAt);
        var beforeTheCommit = new ArrayList<Object>();
        var failure = new AtomicReference<RuntimeException>();

        var events = EventLogger.captureForTest(() -> failure.set(assertThrows(RuntimeException.class,
                () -> Tx.run(() -> {
                    beforeTheCommit.add(BackgroundCompletion.callWithTakeHookForTest(() -> {
                        Conversation conversation = Conversation.findById(chat.conversationId());
                        // Past the column's 255 characters. The move flushes changed messages alone, so the commit is
                        // the first to send this to the database.
                        conversation.peerId = "x".repeat(256);
                        // As save() marks it, or the fork writes no change of it; save() itself would flush at once.
                        conversation.willBeSaved = true;
                    }, () -> take(chat, notice)));
                    beforeTheCommit.add(BackgroundCompletion.untaken(chat.conversationId()));
                }))));

        assertEquals(List.of(true, Set.of(notice)), beforeTheCommit, "taken, and held while the move is uncommitted");
        assertEquals(List.of(), events, "the move itself did not fail");
        assertEquals(RollbackException.class, failure.get().getClass());
        assertEquals("22001", assertInstanceOf(DataException.class, failure.get().getCause()).getSQLState(),
                "the value was too long, as the commit sent it");
        assertEquals(Set.of(), BackgroundCompletion.untaken(chat.conversationId()), "no longer held");
        assertEquals(saved, Tx.run(() -> ((Message) Message.findById(notice)).createdAt), "read where it was saved");
    }

    // Only a take in the plan's own conversation can move a row the plan read, so only one there has it read again.
    @Test
    void aPlanReadsAgainWhenATakeInItsConversationEndsMeanwhileAndNotForOneElsewhere() {
        var planned = chat("planned");
        var elsewhere = chat("elsewhere");
        var plannedNotice = post(planned, "Task 'digest' (run 5) completed.");
        var elsewhereNotice = post(elsewhere, "Task 'digest' (run 6) completed.");
        var reads = new AtomicInteger();

        BackgroundCompletion.readBetweenTakes(planned.conversationId(), () -> {
            if (reads.incrementAndGet() == 1) assertTrue(take(elsewhere, elsewhereNotice), "precondition: held");
            return reads.get();
        });
        var readsBesideATakeElsewhere = reads.getAndSet(0);
        BackgroundCompletion.readBetweenTakes(planned.conversationId(), () -> {
            if (reads.incrementAndGet() == 1) assertTrue(take(planned, plannedNotice), "precondition: held");
            return reads.get();
        });

        assertEquals(1, readsBesideATakeElsewhere, "a take in another conversation leaves the plan as read");
        assertEquals(2, reads.get(), "a take in its own conversation has the plan read again");
    }

    // Two plans of one conversation reading at once: the first to end leaves the other still counting takes.
    @Test
    void aPlanStillReadsAgainForATakeEndingAfterAnotherPlanOfItsConversationEnded() {
        var chat = chat("two-plans");
        var notice = post(chat, "Task 'digest' (run 7) completed.");
        var outerReads = new AtomicInteger();
        var innerReads = new AtomicInteger();

        BackgroundCompletion.readBetweenTakes(chat.conversationId(), () -> {
            if (outerReads.incrementAndGet() == 1) {
                BackgroundCompletion.readBetweenTakes(chat.conversationId(), innerReads::incrementAndGet);
                assertTrue(take(chat, notice), "test precondition: the notice was held");
            }
            return outerReads.get();
        });

        assertEquals(1, innerReads.get(), "the plan that ended first read once");
        assertEquals(2, outerReads.get(), "the plan still reading when the take ended reads again");
    }

    // ==================== helpers ====================

    /** {@code BackgroundCompletion.take}, which the woken turn's prologue calls, on this thread. */
    private static boolean take(Chat chat, Long notice) {
        try {
            var take = BackgroundCompletion.class.getDeclaredMethod("take", Long.class, Long.class);
            take.setAccessible(true);
            return (boolean) take.invoke(null, chat.conversationId(), notice);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** {@code write} in a transaction whose connection reads committed rows only, as every one on the live database does. */
    private static void readingCommittedRowsOnly(Runnable write) {
        Tx.run(() -> {
            var session = JPA.em().unwrap(Session.class);
            var original = new AtomicInteger();
            session.doWork(c -> {
                original.set(c.getTransactionIsolation());
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            });
            try {
                write.run();
            } finally {
                session.doWork(c -> c.setTransactionIsolation(original.get()));
            }
        });
    }

    /** The database sessions waiting on another's lock. */
    private static long blockedSessions() {
        return Tx.run(() -> ((Number) JPA.em().createNativeQuery(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL").getSingleResult())
                .longValue());
    }

    private record Chat(Long agentId, String agentName, Long conversationId, String peer) {}

    private record Run(Long id, Long childConversationId, Long childAgentId) {}

    private Chat chat(String name) {
        return chat(name, "web", "u-" + name);
    }

    private Chat chat(String name, String channel, String peer) {
        return Tx.run(() -> {
            var agent = AgentService.create(name, provider, MODEL);
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, channel, peer);
            return new Chat(agent.id, agent.name, conversation.id, peer);
        });
    }

    private Run run(Chat chat, String label, boolean yielded) {
        return Tx.run(() -> {
            Agent parent = Agent.findById(chat.agentId());
            var child = AgentService.create(chat.agentName() + "-" + label, provider, MODEL);
            child.parentAgent = parent;
            child.save();
            var childConversation = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
            childConversation.parentConversation = Conversation.findById(chat.conversationId());
            childConversation.save();
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = childConversation.parentConversation;
            run.childConversation = childConversation;
            run.status = SubagentRun.Status.RUNNING;
            run.yielded = yielded;
            run.label = label;
            run.save();
            return new Run(run.id, childConversation.id, child.id);
        });
    }

    /** The run ends on this thread, as its async thread ends it, and fails at once: its child agent is gone. */
    private static void complete(Chat chat, Run run, String label) {
        SubagentSpawnTool.runAsyncAndAnnounce(run.id(), MISSING_CHILD, run.childConversationId(),
                chat.conversationId(), chat.agentName(), "session", "fresh", label, 30, "read the logs");
    }

    /** The run ends on this thread, as its async thread ends it, its child answering {@link #CHILD_REPLY}. */
    private static void completeWithChild(Chat chat, Run run, String label) {
        SubagentSpawnTool.runAsyncAndAnnounce(run.id(), run.childAgentId(), run.childConversationId(),
                chat.conversationId(), chat.agentName(), "session", "fresh", label, 30, CHILD_TASK);
    }

    /** A completion that reports through the one path, as a task run's report or a scrape job does. */
    private static void report(Chat chat, String text) {
        wake(chat, post(chat, text));
    }

    private static Long post(Chat chat, String text) {
        return Tx.run(() -> BackgroundCompletion.post(Conversation.findById(chat.conversationId()), text,
                "scrape_job_complete", "{}").id);
    }

    private static void wake(Chat chat, Long notice) {
        var conversation = Tx.run(() -> (Conversation) Conversation.findById(chat.conversationId()));
        BackgroundCompletion.wake(agent(chat), conversation, notice, true);
    }

    private static String yieldIn(Chat chat, String args) {
        return ToolContext.withConversation(chat.conversationId(), () -> new SubagentYieldTool().execute(args,
                agent(chat)));
    }

    /** A completed run of a task {@code chat}'s agent runs, whose report {@code chat} is waiting for. */
    private static Long taskRun(Chat chat, String name) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(chat.agentId());
            task.name = name;
            task.description = name;
            task.type = Task.Type.CRON;
            task.cronExpression = "0 0 9 * * *";
            task.status = Task.Status.ACTIVE;
            task.createdAt = Instant.now();
            task.updatedAt = Instant.now();
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = Instant.now();
            run.status = TaskRun.Status.COMPLETED;
            run.durationMs = 1_000L;
            run.deliveryStatus = TaskRun.DeliveryStatus.NOT_REQUESTED;
            run.reportConversationId = chat.conversationId();
            run.reportOwnerInitiated = true;
            run.save();
            return run.id;
        });
    }

    /** What a child spawned with context "inherit" is given of {@code chat}. */
    private static List<String> parentContext(Chat chat) {
        return Tx.run(() -> SessionCompactor.snapshotParentMessages(Conversation.findById(chat.conversationId()))
                .stream().map(m -> m.role() + ": " + m.content()).toList());
    }

    /** Twenty messages queued behind whatever waits: the queue's cap, so the oldest waiting is dropped. */
    private static void overflow(Chat chat) {
        queueMessages(chat, 20);
    }

    /**
     * {@code count} Chat sends, "message 1" first, queued behind the turn holding {@code chat} as the chat page's send
     * queues them: under the conversation's own channel, which decides what a full line does (JF-228 D6).
     */
    private static void queueMessages(Chat chat, int count) {
        var agent = agent(chat);
        String channel = Tx.run(() -> ((Conversation) Conversation.findById(chat.conversationId())).channelType);
        IntStream.rangeClosed(1, count).forEach(i -> assertEquals(ConversationQueue.NOT_ACQUIRED,
                ConversationQueue.tryAcquireOwnership(chat.conversationId(), channel,
                        new ConversationQueue.QueuedMessage("message " + i, "web", chat.peer(), agent), null, null)));
    }

    /** A turn on {@code text}, run on this thread. */
    private static void say(Chat chat, String text) {
        var conversation = Tx.run(() -> (Conversation) Conversation.findById(chat.conversationId()));
        AgentRunner.run(agent(chat), conversation, text);
    }

    /** An assistant row calling {@code callId}: one call to a row, as a turn saves its calls. */
    private static void appendToolCall(Chat chat, String callId) {
        var call = new ToolCall(callId, "function", new FunctionCall("web_fetch", "{}"));
        Tx.run(() -> ConversationService.appendMessage(Conversation.findById(chat.conversationId()),
                MessageRole.ASSISTANT, "let me check", GsonHolder.GSON.toJson(call), null, null));
    }

    private static void appendToolResult(Chat chat, String callId, String content) {
        Tx.run(() -> ConversationService.appendMessage(Conversation.findById(chat.conversationId()),
                MessageRole.TOOL, content, null, callId, null));
    }

    private Chat telegramChat(String name, String peer, String token) {
        var chat = chat(name, "telegram", peer);
        Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = Agent.findById(chat.agentId());
            binding.botToken = token;
            binding.telegramUserId = peer;
            binding.transport = ChannelTransport.POLLING;
            binding.enabled = true;
            binding.save();
        });
        return chat;
    }

    private static List<String> sentTexts(MockTelegramServer mock) {
        return mock.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                .toList();
    }

    private static boolean storedReadOutsideContent(Chat chat) {
        return Tx.run(() -> JPA.em().createQuery("SELECT c.readOutsideContent FROM Conversation c WHERE c.id = :id",
                Boolean.class).setParameter("id", chat.conversationId()).getSingleResult());
    }

    private static void setWaking(String value) {
        Tx.run(() -> ConfigService.set(BackgroundCompletion.WAKE_KEY, value));
    }

    private static Agent agent(Chat chat) {
        return Tx.run(() -> (Agent) Agent.findById(chat.agentId()));
    }

    /** Takes the conversation as a running turn holds it; {@link #release} hands it to what queued meanwhile. */
    private static long hold(Chat chat) {
        long generation = ConversationQueue.tryAcquireOwnership(chat.conversationId(),
                new ConversationQueue.QueuedMessage("held", "web", chat.peer(), agent(chat)), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, generation, "test precondition: the conversation was free");
        return generation;
    }

    private static void release(Chat chat, long generation) {
        QueueDrainOrchestrator.runOwned(chat.conversationId(), generation,
                ConversationQueue.drain(chat.conversationId(), generation));
    }

    private static void append(Chat chat, MessageRole role, String content) {
        Tx.run(() -> ConversationService.appendMessage(Conversation.findById(chat.conversationId()), role, content,
                null, null, null));
    }

    private void awaitTurns(Chat chat, int turns) {
        await(() -> requests.size() >= turns && !ConversationQueue.isBusy(chat.conversationId())
                && replyCount(chat) >= turns, turns + " turns end");
    }

    private static long replyCount(Chat chat) {
        return Tx.run(() -> Message.count("conversation.id = ?1 AND role = ?2", chat.conversationId(),
                MessageRole.ASSISTANT.value));
    }

    private static Message announce(Chat chat, String label) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND messageKind = ?2", chat.conversationId(),
                    SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE).fetch();
            return rows.stream().filter(m -> m.content.contains("(" + label + ")")).findFirst()
                    .orElseThrow(() -> new AssertionError("no announce for " + label + " in " + rows.size() + " rows"));
        });
    }

    /** The conversation as the model reads it: by time, then by id. */
    private static List<String> rows(Chat chat) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY createdAt ASC, id ASC",
                    chat.conversationId()).fetch();
            return rows.stream().map(m -> m.role + ": " + m.content).toList();
        });
    }

    /** A request's history as {@code role: content}: no system prompt, and no clock line, which every turn adds. */
    private static List<String> transcript(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        var lines = new ArrayList<String>();
        for (int i = 1; i < messages.size(); i++) {
            var message = messages.get(i).getAsJsonObject();
            var content = text(message.get("content"));
            if (content.contains(CurrentTimeInjector.HEADING)) continue;
            lines.add(message.get("role").getAsString() + ": " + content);
        }
        return lines;
    }

    private static String text(JsonElement content) {
        return content == null || content.isJsonNull() ? "" : content.isJsonPrimitive() ? content.getAsString()
                : content.toString();
    }

    private static String completion(String content) {
        return """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(content);
    }

    private static void await(BooleanSupplier condition, String what) {
        AwaitFixture.await().atMost(WAIT).alias(what).until(condition::getAsBoolean);
    }
}
