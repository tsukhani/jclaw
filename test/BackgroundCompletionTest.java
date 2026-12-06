import agents.BackgroundCompletion;
import agents.CurrentTimeInjector;
import agents.QueueDrainOrchestrator;
import agents.ToolContext;
import channels.ChannelTransport;
import channels.TelegramChannel;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import models.TelegramBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.SessionCompactor;
import services.SubagentRegistry;
import services.TaskRunReports;
import services.Tx;
import tools.SubagentSpawnTool;
import tools.SubagentYieldTool;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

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
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) {
            ProviderRegistry.refresh();
            if (ProviderRegistry.get(provider) == null) Thread.sleep(20);
        }
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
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
        awaitIdle(chat);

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
        await(() -> ConversationQueue.getQueueSize(chat.conversationId()) == 1, "the run's wake waits behind the turn");

        var answer = yieldIn(chat, "{\"all\":true}");
        release(chat, held);
        awaitIdle(chat);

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
        awaitIdle(chat);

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
            await(() -> requests.size() == 1, "the child calls its model");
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
    void aWakeDroppedFromAFullQueueLeavesItsNoticeForTheNextTurnWhereItWasSaved() {
        var chat = chat("overflow");
        var beta = run(chat, "beta", true);
        long held = hold(chat);
        complete(chat, beta, "beta");
        var agent = agent(chat);
        // Twenty waiting, the wake first: the twentieth message pushes the wake out.
        for (int i = 1; i <= 20; i++) {
            assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(chat.conversationId(),
                    new ConversationQueue.QueuedMessage("message " + i, "web", chat.peer(), agent), null));
        }

        release(chat, held);
        awaitTurns(chat, 20);

        var notice = "user: " + announce(chat, "beta").content;
        assertEquals(20, requests.size(), "a turn for each message, and none for the dropped wake");
        assertEquals(List.of(notice, "user: message 1"), requests.getFirst());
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

    // ==================== helpers ====================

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
        var agent = agent(chat);
        for (int i = 1; i <= 20; i++) {
            assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(chat.conversationId(),
                    new ConversationQueue.QueuedMessage("message " + i, "web", chat.peer(), agent), null));
        }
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

    private static void awaitIdle(Chat chat) {
        await(() -> !ConversationQueue.isBusy(chat.conversationId()), "the conversation is free");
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
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting until " + what);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
