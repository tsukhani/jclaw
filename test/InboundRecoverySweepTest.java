import agents.AgentRunner;
import agents.CurrentTimeInjector;
import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import channels.ChannelTransport;
import channels.TelegramChannel;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import jobs.TelegramStreamingRecoveryJob;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.PendingInbound;
import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.telegram.telegrambots.meta.TelegramUrl;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.InboundRecoverySweep;
import services.RestartService;
import services.RestartWarning;
import services.SystemEventDelivery;
import services.SystemEvents;
import services.Tx;
import slash.Commands;
import slash.Commands.Command;
import tools.ConversationSendTool;
import utils.AotTraining;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * JCLAW-1521: a channel message acknowledged to the platform and queued behind a busy turn survives a
 * restart, and a turn the restart cut off gets the interrupt note on its channel instead of a re-run.
 *
 * <p>Rows are moved to just after the JVM started and the sweep cut off a moment later: no other class
 * has written by then, and the boot job's own cutoff, the start itself, falls before them.
 */
class InboundRecoverySweepTest extends TransactionalUnitTest {

    private static final String QUEUED = "Your message has been queued and will be processed shortly.";
    private static final String STREAM_CANCELED = "Stream canceled by client disconnect";
    private static final String REPLY = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"noted"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""";

    private record UserRow(String content, List<String> attachmentIds) {}

    private record Row(String role, String content) {}

    private record Sent(String chatId, String text) {}

    private static final Instant PREVIOUS_PROCESS =
            Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()).plusMillis(1);

    private final AtomicInteger llmCalls = new AtomicInteger();
    /** Each model call's request body, in the order the calls arrived. */
    private final List<String> llmRequests = new CopyOnWriteArrayList<>();
    /** When set, each model call opens {@link #modelReached} and answers once this opens. */
    private volatile CountDownLatch modelHeld;
    private final CountDownLatch modelReached = new CountDownLatch(1);
    private HttpServer llmServer;
    private String provider;
    private final List<String> agentNames = new ArrayList<>();
    private final List<Long> conversationIds = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        // The notice and drain threads read it off this test's thread, so it commits now.
        SeparateTx.run(() -> ConfigService.set("app.timezone", "UTC"));
        Files.deleteIfExists(SystemEvents.file());
        Files.deleteIfExists(RestartService.statusFile());
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            llmRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            llmCalls.incrementAndGet();
            var held = modelHeld;
            if (held != null) {
                modelReached.countDown();
                try {
                    held.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            LlmReplyFixture.send(exchange, REPLY);
        });
        llmServer.start();
        provider = "jclaw1521-" + UUID.randomUUID();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
    }

    @AfterEach
    void teardown() throws IOException {
        var held = modelHeld;
        if (held != null) held.countDown();
        conversationIds.forEach(ConversationQueue::forgetForTest);
        for (var name : agentNames) ConfigService.delete("agent." + name + ".queue.mode");
        for (var suffix : List.of("baseUrl", "apiKey", "models")) {
            ConfigService.delete("provider." + provider + "." + suffix);
        }
        ProviderRegistry.refresh();
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        llmServer.stop(0);
        for (var name : agentNames) deleteRecursive(AgentService.workspacePath(name));
        SeparateTx.run(() -> ConfigService.delete("app.timezone"));
        SystemEventDelivery.pauseForTest = null;
        SystemEventDelivery.forgetPublishedForTest();
        Files.deleteIfExists(SystemEvents.file());
        Files.deleteIfExists(RestartService.statusFile());
    }

    @Test
    void aMessageQueuedBehindATurnRunsOnceAfterARestart() throws Exception {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        var photo = stage(agent, "photo-notes.txt", "what is in this picture");
        commit();
        hold(agent, convo);
        assertEquals(QUEUED, queueFromChannel(agent, convo, null, "are you still there?", photo));

        // The restart: the held turn and everything queued behind it existed only in memory.
        ConversationQueue.forgetForTest(convo.id);
        backdate(convo);
        var first = TelegramStreamingRecoveryJob.sweep(cutoff());
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of(new UserRow("are you still there?", List.of(photo.attachmentId()))), userRows(convo));
        assertEquals(List.of("noted"), assistantTexts(convo));
        assertEquals(1, llmCalls.get());
        assertEquals(1, first.requeued());
        assertEquals(List.of(), pendingTexts(convo), "the drain consumed the stored message with its USER row");

        var second = TelegramStreamingRecoveryJob.sweep(cutoff());
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(0, second.requeued());
        assertEquals(1, llmCalls.get(), "the second sweep ran no turn");
        assertEquals(List.of(new UserRow("are you still there?", List.of(photo.attachmentId()))), userRows(convo));
    }

    @Test
    void anInterruptedTurnGetsTheNoteOnItsChannelOnceAndNoNewTurn() throws Exception {
        var agent = persistAgent();
        var peer = "1521" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jclaw1521-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        appendUserRow(convo, "summarize my inbox");
        commit();
        backdate(convo);

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            TelegramStreamingRecoveryJob.sweep(cutoff());
            TelegramStreamingRecoveryJob.sweep(cutoff());
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent(peer, TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), sent);
        assertEquals(List.of(new Row("user", "summarize my inbox"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(convo));
        assertEquals(0, llmCalls.get(), "the interrupted turn is not run again");
    }

    @Test
    void aNoteTheChannelCannotDeliverIsLoggedWithItsConversation() {
        var agent = persistAgent();
        var peer = "1521" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jclaw1521-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        appendUserRow(convo, "summarize my inbox");
        commit();
        backdate(convo);

        List<EventLogger.Captured> events;
        try {
            // Nothing listens on port 1, so the send is refused at once.
            TelegramChannel.installForTest(token, TelegramUrl.builder().schema("http").host("127.0.0.1").port(1).build());
            events = EventLogger.captureForTest(() -> TelegramStreamingRecoveryJob.sweep(cutoff()));
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of("WARN Boot recovery: the interrupt note for conversation " + convo.id + " was not delivered"),
                events.stream().filter(e -> e.category().equals("queue") && e.level().equals("WARN"))
                        .map(e -> e.level() + " " + e.message()).toList());
        assertEquals(List.of(new Row("user", "summarize my inbox"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(convo));
    }

    @Test
    void anEditedStreamingPlaceholderCarriesTheNoteAndNoSecondMessageIsSent() throws Exception {
        var agent = persistAgent();
        var peer = "1521" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jclaw1521-" + System.nanoTime();

        long edits;
        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            // JobLifecycleTest's recoverAll edits any placeholder it sees, so the token answers to the mock first.
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            bindTelegram(agent, token, peer);
            appendUserRow(convo, "draft the newsletter");
            Conversation streaming = Conversation.findById(convo.id);
            streaming.activeStreamMessageId = 4242;
            streaming.activeStreamChatId = peer;
            streaming.save();
            commit();
            backdate(convo);

            TelegramStreamingRecoveryJob.sweep(cutoff());
            TelegramStreamingRecoveryJob.sweep(cutoff());
            edits = telegram.countRequests("editMessageText");
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(1, edits, "the placeholder is edited once");
        assertEquals(List.of(), sent, "the edited placeholder already told the user");
        assertEquals(List.of(new Row("user", "draft the newsletter"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(convo));
    }

    // --- JF-354, JF-351: the conversation that asked for the restart is told JClaw is back ---

    private static final String BACK = "JClaw is back after the restart you asked for.";
    private static final String SUCCEEDED = "The restart took 42 seconds in all and succeeded.";
    /** When the boot sweep runs in these tests: after the previous process, before anything this one writes. */
    private static final Instant BACK_AT = PREVIOUS_PROCESS.plusMillis(2);

    @Test
    void theConversationThatAskedForTheRestartIsToldJClawIsBackOnceAndNotToResend() throws Exception {
        var agent = persistAgent();
        var peer = "354" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jf354-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        appendUserRow(convo, "restart JClaw");
        commit();
        backdate(convo);
        var restart = askedFrom(agent, convo.id);
        restartFinished();

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            awaitNotice(sweepAfter(restart));
            awaitNotice(sweepAfter(restart));
            TelegramStreamingRecoveryJob.sweep(cutoff());
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent(peer, notice(SUCCEEDED))), sent,
                "the asker is the owner's own chat, so its notice is the owner's too");
        assertEquals(List.of(new Row("user", "restart JClaw"), new Row("assistant", notice(SUCCEEDED))), rows(convo));
        assertEquals(0, llmCalls.get(), "the restart turn is not run again");
    }

    @Test
    void aWebConversationThatAskedIsToldWhileTheOwnersChatIsToldWhoAskedAndACutOffTurnGetsTheInterruptNote()
            throws Exception {
        var agent = persistAgent();
        var web = persistConversation(agent, "web", "admin");
        appendUserRow(web, "restart JClaw");
        var peer = "354" + (System.nanoTime() % 1_000_000);
        var other = persistConversation(agent, "telegram", peer);
        var token = "jf354-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        appendUserRow(other, "summarize my inbox");
        commit();
        backdate(web);
        backdate(other);
        var restart = askedFrom(agent, web.id);
        restartFinished();
        var cued = new CopyOnWriteArrayList<String>();
        var unsubscribe = ConversationTurnStream.observeCuesForTest((id, json) -> {
            if (web.id.equals(id) && StreamCues.ROWS.equals(StreamCues.type(json))) cued.add(StreamCues.ROWS);
        });

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            // As the boot job does, outside the class's transaction: the stream is told once the notice commits.
            awaitNotice(SeparateTx.run(() -> sweepAfter(restart)));
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
            unsubscribe.run();
        }

        assertEquals(List.of(new Row("user", "restart JClaw"), new Row("assistant", notice(SUCCEEDED))), rows(web));
        assertEquals(List.of(StreamCues.ROWS), cued, "open tabs re-read the conversation");
        assertEquals(List.of(new Sent(peer, TelegramStreamingRecoveryJob.INTERRUPT_NOTE),
                new Sent(peer, ownerNotice(agent, SUCCEEDED))), sent);
        assertEquals(List.of(new Row("user", "summarize my inbox"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(other));
    }

    @Test
    void theAskersWaitingWebPromptsRunAfterTheNoticeInTheOrderTheyWereSent() throws Exception {
        var agent = persistAgent();
        var web = persistConversation(agent, "web", "admin");
        appendUserRow(web, "restart JClaw");
        commit();
        storeBeforeRestart(agent, web, List.of("first", "second"));
        assertEquals(List.of("first", "second"), pendingTexts(web), "web chat's waiting prompts are stored");
        var restart = askedFrom(agent, web.id);
        restartFinished();

        // As the boot job does, outside the class's transaction: the resumed turns write the notice's conversation.
        awaitNotice(SeparateTx.run(() -> sweepAfter(restart)));
        AwaitFixture.awaitIdle(web.id);

        assertEquals(List.of(new Row("user", "restart JClaw"), new Row("assistant", notice(SUCCEEDED)),
                new Row("user", "first"), new Row("assistant", "noted"),
                new Row("user", "second"), new Row("assistant", "noted")), rows(web));
        assertEquals(List.of(), pendingTexts(web));
        assertEquals(List.of(new Row("user", "restart JClaw"), new Row("assistant", notice(SUCCEEDED)),
                new Row("user", "first")), conversationSent(llmRequests.getFirst()),
                "the agent sees the notice before the prompt that waited, so it can confirm the restart");
    }

    @Test
    void aPromptSentWhileTheAskerWaitsForTheResultRunsAfterTheNoticeAndAStopFindsNothingToStop() throws Exception {
        var agent = persistAgent();
        var web = persistConversation(agent, "web", "admin");
        appendUserRow(web, "restart JClaw");
        commit();
        backdate(web);
        var restart = askedFrom(agent, web.id);
        // jclaw.sh records the result only once this JClaw answers, so the boot finds it still running.
        writeRestartStatus("running");

        SeparateTx.run(() -> sweepAfter(restart));
        assertTrue(ConversationQueue.isBusy(web.id), "held for its notice");
        assertFalse(ConversationQueue.tryAcquire(web.id, channelMessage(agent, web, "are you back?")),
                "queued behind the notice");
        commit();
        assertEquals(ConversationQueue.OperatorStop.IDLE, ConversationQueue.stopOperatorTurn(web.id, "web"),
                "no turn runs, so the operator's Stop has nothing to stop");
        assertEquals(List.of(new Row("user", "restart JClaw")), rows(web));

        restartFinished();
        AwaitFixture.awaitIdle(web.id);

        assertEquals(List.of(new Row("user", "restart JClaw"), new Row("assistant", notice(SUCCEEDED)),
                new Row("user", "are you back?"), new Row("assistant", "noted")), rows(web));
        assertEquals(List.of(), pendingTexts(web));
    }

    @Test
    void anAskerATurnAlreadyHoldsIsNotHeldAgainAndItsTurnKeepsIt() {
        var agent = persistAgent();
        var web = persistConversation(agent, "web", "admin");
        hold(agent, web);
        long turnGeneration = ConversationQueue.currentGeneration(web.id);

        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.holdForNotice(web.id));
        var events = EventLogger.captureForTest(
                () -> assertNull(InboundRecoverySweep.holdAsker(web.id, cutoff(), PREVIOUS_PROCESS)));
        assertEquals(List.of("Boot recovery: conversation " + web.id
                        + ", which asked for the restart, is busy, so it gets no restart notice"),
                events.stream().filter(e -> e.category().equals("queue")).map(EventLogger.Captured::message).toList());
        assertEquals(turnGeneration, ConversationQueue.currentGeneration(web.id));
        assertTrue(ConversationQueue.isBusy(web.id));
    }

    @Test
    void theAskingConversationsStreamingPlaceholderIsEditedToTheNoticeAndNoSecondMessageIsSent() throws Exception {
        var agent = persistAgent();
        var peer = "354" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jf354-" + System.nanoTime();

        List<String> edited;
        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            bindTelegram(agent, token, peer);
            appendUserRow(convo, "restart JClaw");
            Conversation streaming = Conversation.findById(convo.id);
            streaming.activeStreamMessageId = 3540;
            streaming.activeStreamChatId = peer;
            streaming.save();
            commit();
            backdate(convo);
            var restart = askedFrom(agent, convo.id);
            restartFinished();

            // As the boot job does, outside the class's transaction: the notice writes the row the sweep clears.
            awaitNotice(SeparateTx.run(() -> sweepAfter(restart)));
            edited = telegram.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("editMessageText"))
                    .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                    .toList();
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(notice(SUCCEEDED)), edited);
        assertEquals(List.of(), sent, "the edited placeholder already told the user");
        assertEquals(List.of(new Row("user", "restart JClaw"), new Row("assistant", notice(SUCCEEDED))), rows(convo));
    }

    @Test
    void aRestartRecordCountsWithinAnHourOfThePreviousRunsLastWriteAndBeforeThisRunStarted() {
        var stoppedAt = Instant.parse("2026-11-12T12:00:00Z");
        var boot = stoppedAt.plus(Duration.ofHours(3));
        var lookback = InboundRecoverySweep.NOTE_LOOKBACK;

        assertEquals(42L, InboundRecoverySweep.restartAsker(event(stoppedAt.minus(lookback)), boot, stoppedAt));
        assertNull(InboundRecoverySweep.restartAsker(event(stoppedAt.minus(lookback).minusMillis(1)), boot, stoppedAt));
        assertEquals(42L, InboundRecoverySweep.restartAsker(event(stoppedAt.plus(lookback)), boot, stoppedAt));
        assertNull(InboundRecoverySweep.restartAsker(event(stoppedAt.plus(lookback).plusMillis(1)), boot, stoppedAt),
                "a record far newer than the database's last write belongs to a database restored since");
        assertEquals(42L, InboundRecoverySweep.restartAsker(event(stoppedAt), stoppedAt.plusMillis(1), stoppedAt));
        assertNull(InboundRecoverySweep.restartAsker(event(stoppedAt), stoppedAt, stoppedAt),
                "a record from this run's own start is not the previous run's");
        assertNull(InboundRecoverySweep.restartAsker(event(stoppedAt), boot, null), "no previous run wrote anything");
        assertNull(InboundRecoverySweep.restartAsker(null, boot, stoppedAt));
        assertNull(InboundRecoverySweep.restartAsker(new SystemEvents.SystemEvent("x", SystemEvents.Kind.RESTART,
                stoppedAt, null, null, null, null, null, List.of(), null, null), boot, stoppedAt),
                "the operator's button names no conversation");
    }

    @Test
    void anAskerThatSentAMessageSinceTheBootGetsNoNotice() throws Exception {
        var agent = persistAgent();
        var convo = persistConversation(agent, "web", "admin");
        appendUserRow(convo, "restart JClaw");
        commit();
        backdate(convo);
        appendUserRow(convo, "are you back?");
        commit();
        var restart = askedFrom(agent, convo.id);
        restartFinished();

        awaitNotice(sweepAfter(restart));

        assertEquals(List.of(new Row("user", "restart JClaw"), new Row("user", "are you back?")), rows(convo));
        assertFalse(ConversationQueue.isBusy(convo.id), "a conversation the notice skips is not held");
    }

    @Test
    void aRestartNoticeTheChannelCannotDeliverIsTriedFourTimesThenLoggedWithItsConversationAndItsQueueRuns()
            throws Exception {
        var agent = persistAgent();
        var peer = "354" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jf354-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        appendUserRow(convo, "restart JClaw");
        commit();
        backdate(convo);
        var restart = askedFrom(agent, convo.id);
        restartFinished();
        SystemEventDelivery.pauseForTest = Duration.ofMillis(1);
        var givenUp = "The notice that JClaw is back was not delivered to conversation " + convo.id
                + ", which asked for it, after 4 attempts";

        List<EventLogger.Captured> events;
        try {
            // Nothing listens on port 1, so each send is refused at once.
            TelegramChannel.installForTest(token, TelegramUrl.builder().schema("http").host("127.0.0.1").port(1).build());
            events = EventLogger.captureMatchingForTest(
                    e -> e.message().contains("conversation " + convo.id + ", which asked for it"),
                    seen -> {
                        sweepAfter(restart);
                        awaitLogged(seen, givenUp);
                    });
            AwaitFixture.awaitIdle(convo.id);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(
                        "INFO The notice that JClaw is back was not delivered to conversation " + convo.id
                                + ", which asked for it; trying again in 10 s",
                        "INFO The notice that JClaw is back was not delivered to conversation " + convo.id
                                + ", which asked for it; trying again in 30 s",
                        "INFO The notice that JClaw is back was not delivered to conversation " + convo.id
                                + ", which asked for it; trying again in 90 s",
                        "WARN " + givenUp),
                events.stream().map(e -> e.level() + " " + e.message()).toList());
        assertEquals(List.of(new Row("user", "restart JClaw"), new Row("assistant", notice(SUCCEEDED))), rows(convo),
                "the notice stays in the conversation, which gets no interrupt note on top of it");
    }

    @Test
    void aRecordNamingAConversationThatIsGoneTellsTheOwnerAndOthersStillGetTheInterruptNote() throws Exception {
        var agent = persistAgent();
        var peer = "354" + (System.nanoTime() % 1_000_000);
        var other = persistConversation(agent, "telegram", peer);
        var token = "jf354-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        appendUserRow(other, "summarize my inbox");
        commit();
        backdate(other);
        var restart = askedFrom(agent, other.id + 1000);
        restartFinished();

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            awaitNotice(sweepAfter(restart));
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent(peer, TelegramStreamingRecoveryJob.INTERRUPT_NOTE),
                new Sent(peer, ownerNotice(agent, SUCCEEDED))), sent);
        assertEquals(List.of(new Row("user", "summarize my inbox"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(other));
    }

    @Test
    void anAskerWhoseEventsDeliveryAnEarlierBootEndedGetsTheInterruptNoteInstead() throws Exception {
        var agent = persistAgent();
        var peer = "351" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jf351-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        appendUserRow(convo, "restart JClaw");
        commit();
        backdate(convo);
        var restart = askedFrom(agent, convo.id);
        restartFinished();
        // Ended by a boot that then died: no later boot delivers it again.
        assertTrue(SystemEvents.markDelivered(restart.id(), PREVIOUS_PROCESS));

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            awaitNotice(sweepAfter(restart));
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent(peer, TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), sent);
        assertEquals(List.of(new Row("user", "restart JClaw"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(convo));
        assertFalse(ConversationQueue.isBusy(convo.id), "the hold ends with the note");
    }

    private static SystemEvents.SystemEvent event(Instant occurredAt) {
        return new SystemEvents.SystemEvent("x", SystemEvents.Kind.RESTART, occurredAt, "main", 42L, null, null, null,
                List.of(), null, null);
    }

    /** The restart {@code agent}'s turn in {@code convo} asked for, as the previous process recorded it. */
    private static SystemEvents.SystemEvent askedFrom(Agent agent, Long conversationId) throws Exception {
        var event = AppClock.callWith(Clock.fixed(PREVIOUS_PROCESS, ZoneOffset.UTC),
                () -> SystemEvents.record(SystemEvents.Kind.RESTART, agent.name, conversationId, null));
        assertNotNull(event);
        return event;
    }

    /** What jclaw.sh records once the restarted JClaw answers. */
    private static void restartFinished() throws IOException {
        writeRestartStatus("done");
    }

    private static void writeRestartStatus(String state) throws IOException {
        Files.createDirectories(RestartService.statusFile().getParent());
        Files.writeString(RestartService.statusFile(), """
                {"startedAt":%d,"state":"%s","finishedAt":%d,"phases":[]}""".formatted(
                PREVIOUS_PROCESS.getEpochSecond(), state, "done".equals(state) ? PREVIOUS_PROCESS.getEpochSecond() + 42 : 0));
    }

    /**
     * The conversation a model request carried, as role and text: without the system prompt, and without the trailing
     * date and time block each request ends with, which changes with every request.
     */
    private static List<Row> conversationSent(String requestBody) {
        var rows = new ArrayList<Row>();
        for (var element : JsonParser.parseString(requestBody).getAsJsonObject().getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            var role = message.get("role").getAsString();
            var content = message.get("content").getAsString();
            if (!"system".equals(role) && !content.strip().startsWith(CurrentTimeInjector.HEADING)) {
                rows.add(new Row(role, content));
            }
        }
        return rows;
    }

    /** The boot sweep after {@code restart}, at {@link #BACK_AT}: returns the thread its notice goes out on. */
    private static @Nullable Thread sweepAfter(SystemEvents.SystemEvent restart) {
        try {
            return AppClock.callWith(Clock.fixed(BACK_AT, ZoneOffset.UTC),
                    () -> TelegramStreamingRecoveryJob.sweep(cutoff(), restart)).notice();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Until the notice's thread has made each destination's first send. */
    private static void awaitNotice(@Nullable Thread notice) throws InterruptedException {
        if (notice != null) assertTrue(notice.join(Duration.ofSeconds(30)), "the notice's thread ended");
    }

    /** The notice the conversation that asked gets, the operator's clock set to UTC. */
    private static String notice(String result) {
        return BACK + " " + downAndBack() + " " + result;
    }

    /** The notice the owner's own chat gets about {@code agent}'s restart. */
    private static String ownerNotice(Agent agent, String result) {
        return "JClaw is back after the restart agent " + agent.name + " asked for. " + downAndBack() + " " + result;
    }

    private static String downAndBack() {
        var down = PREVIOUS_PROCESS.atZone(ZoneOffset.UTC);
        var up = BACK_AT.atZone(ZoneOffset.UTC);
        var format = DateTimeFormatter.ofPattern(
                down.toLocalDate().equals(up.toLocalDate()) ? "HH:mm:ss" : "yyyy-MM-dd HH:mm:ss");
        return "It went down at " + format.format(down) + " and was back at " + format.format(up) + " (UTC).";
    }

    @Test
    void aSubagentChildConversationGetsNoNoteSoTheUserHearsOnce() throws Exception {
        var agent = persistAgent();
        var peer = "1521" + (System.nanoTime() % 1_000_000);
        var parent = persistConversation(agent, "telegram", peer);
        // A session spawn naming its own agent inherits the parent's channel and peer, so it resolves the same bot.
        var child = persistConversation(agent, "telegram", peer);
        child.parentConversation = parent;
        child.save();
        var token = "jclaw1521-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        appendUserRow(parent, "check the deploy logs");
        appendUserRow(child, "read the deploy log and list the errors");
        commit();
        backdate(parent);
        backdate(child);

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            TelegramStreamingRecoveryJob.sweep(cutoff());
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent(peer, TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), sent);
        assertEquals(List.of(new Row("user", "check the deploy logs"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(parent));
        assertEquals(List.of(new Row("user", "read the deploy log and list the errors")), rows(child));
    }

    @Test
    void aChannelConversationWithNoPeerGetsNoNote() {
        var agent = persistAgent();
        // A task-started child takes the fire's channel and no peer: there is no one to tell.
        var convo = persistConversation(agent, "slack", null);
        appendUserRow(convo, "compile the weekly report");
        commit();
        backdate(convo);

        TelegramStreamingRecoveryJob.sweep(cutoff());

        assertEquals(List.of(new Row("user", "compile the weekly report")), rows(convo));
    }

    @Test
    void onlyAJvmRecordingTheAotCacheIsATrainingRun() {
        assertTrue(AotTraining.isTrainingRun(
                List.of("--enable-native-access=ALL-UNNAMED", "-XX:AOTCacheOutput=app.aot.new", "-Xmx2g")));
        assertTrue(AotTraining.isTrainingRun(
                List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=app.aotconf")));
        assertFalse(AotTraining.isTrainingRun(List.of("-XX:AOTCache=app.aot", "-Xmx2g")));
        assertFalse(AotTraining.isTrainingRun(List.of("-XX:AOTMode=off")));
        assertFalse(AotTraining.isTrainingRun(List.of()));
    }

    @Test
    void aWebChatCutOffWithNoWarningGetsTheNoteAsAMessageInItOnceAndNoNewTurn() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "web", "admin");
        appendUserRow(convo, "draft my reply");
        commit();
        backdate(convo);

        TelegramStreamingRecoveryJob.sweep(cutoff());
        TelegramStreamingRecoveryJob.sweep(cutoff());

        assertEquals(List.of(new Row("user", "draft my reply"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(convo));
        assertEquals(0, llmCalls.get());
    }

    /** Its turn failed, and the page showed the error: the stop warned every web chat that was still replying. */
    @Test
    void afterAStopThatWarnedTheWebChatsAnUnansweredOneIsNotCalledInterruptedWhileAChannelStillIs() {
        var agent = persistAgent();
        var web = persistConversation(agent, "web", "admin");
        var telegram = persistConversation(agent, "telegram", "42");
        for (var convo : List.of(web, telegram)) appendUserRow(convo, "draft my reply");
        commit();
        List.of(web, telegram).forEach(InboundRecoverySweepTest::backdate);
        RestartWarning.asJClawStops();

        TelegramStreamingRecoveryJob.sweep(cutoff());

        assertEquals(List.of(new Row("user", "draft my reply")), rows(web));
        assertEquals(List.of(new Row("user", "draft my reply"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(telegram));

        TelegramStreamingRecoveryJob.sweep(cutoff());

        assertEquals(TelegramStreamingRecoveryJob.INTERRUPT_NOTE, rows(web).getLast().content(),
                "the next stop said nothing of the web chats");
    }

    @Test
    void aSideOrAnAppsOrAVoiceConversationCutOffGetsNoNote() {
        var agent = persistAgent();
        var side = persistConversation(agent, "web", "admin");
        side.sideOfId = persistConversation(agent, "web", "admin").id;
        side.save();
        var others = List.of(side, persistConversation(agent, "app", "app-1"),
                persistConversation(agent, "voice", "admin"));
        others.forEach(convo -> appendUserRow(convo, "draft my reply"));
        commit();
        others.forEach(InboundRecoverySweepTest::backdate);

        TelegramStreamingRecoveryJob.sweep(cutoff());

        for (var convo : others) assertEquals(List.of(new Row("user", "draft my reply")), rows(convo), convo.channelType);
    }

    @ParameterizedTest
    @ValueSource(strings = {"web", "telegram"})
    void aChatWarnedAsJClawWentDownGetsNoSecondMessageAfterTheRestart(String channel) {
        var agent = persistAgent();
        var convo = persistConversation(agent, channel, "1766");
        appendUserRow(convo, "draft my reply");
        ConversationService.appendStopMarker(convo.id, ConversationTurnStream.Unsaved.NONE, RestartWarning.RESTARTING);
        commit();
        backdate(convo);

        TelegramStreamingRecoveryJob.sweep(cutoff());

        assertEquals(List.of(new Row("user", "draft my reply"), new Row("assistant", RestartWarning.RESTARTING)),
                rows(convo));
    }

    @Test
    void aTurnFromAfterTheCutoffGetsNoNote() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        appendUserRow(convo, "still thinking about it");
        commit();

        TelegramStreamingRecoveryJob.sweep(cutoff());

        assertEquals(List.of(new Row("user", "still thinking about it")), rows(convo));
    }

    @Test
    void afterALongOutageOnlyARequestFromTheHourBeforeTheStopGetsTheNote() {
        assertEquals(Duration.ofHours(1), InboundRecoverySweep.NOTE_LOOKBACK, "a restart notes only the hour before the stop");
        var agent = persistAgent();
        // An app's chat is never noted, so its row only marks when the previous run last wrote.
        var lastWrite = persistConversation(agent, "app", "admin");
        appendUserRow(lastWrite, "the last thing the previous run saved");
        var recent = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        appendUserRow(recent, "check my calendar");
        var stale = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        appendUserRow(stale, "check my calendar");
        commit();
        var stoppedAt = PREVIOUS_PROCESS.minus(Duration.ofHours(3));
        backdate(lastWrite, stoppedAt);
        backdate(recent, stoppedAt.minus(InboundRecoverySweep.NOTE_LOOKBACK).plusSeconds(60));
        backdate(stale, stoppedAt.minus(InboundRecoverySweep.NOTE_LOOKBACK).minusSeconds(60));

        TelegramStreamingRecoveryJob.sweep(cutoff());

        assertEquals(List.of(new Row("user", "check my calendar"),
                new Row("assistant", TelegramStreamingRecoveryJob.INTERRUPT_NOTE)), rows(recent));
        assertEquals(List.of(new Row("user", "check my calendar")), rows(stale));
        assertEquals(List.of(new Row("user", "the last thing the previous run saved")), rows(lastWrite));
        assertEquals(0, llmCalls.get(), "no turn is run again");
    }

    @Test
    void thePreviousRunStoppedAtItsNewestMessageWhateverRoleHoldsItAndWhateverItsPlace() {
        var convo = persistConversation(persistAgent(), "web", "admin");
        for (var role : MessageRole.values()) {
            ConversationService.appendMessage(convo, role, "a " + role + " row", null, null, null);
        }
        commit();
        var stoppedAt = PREVIOUS_PROCESS.minus(Duration.ofHours(3)).truncatedTo(ChronoUnit.MICROS);
        backdate(convo, stoppedAt.minusSeconds(60));

        for (var role : MessageRole.values()) {
            // The first of these rows has the lowest id, as a row whose time was moved after later ones were saved.
            moveTo(convo, role, stoppedAt);
            assertEquals(stoppedAt, InboundRecoverySweep.previousRunStopped(cutoff()), role + " holds the newest");
            moveTo(convo, role, stoppedAt.minusSeconds(60));
        }
    }

    @Test
    void aMessageSavedFromTheCutoffOnIsNotThePreviousRuns() {
        var convo = persistConversation(persistAgent(), "web", "admin");
        appendUserRow(convo, "the previous run's");
        ConversationService.appendAssistantMessage(convo, "this run's", null);
        commit();
        var cutoff = PREVIOUS_PROCESS.truncatedTo(ChronoUnit.MICROS);
        moveTo(convo, MessageRole.USER, cutoff.minus(1, ChronoUnit.MICROS));
        moveTo(convo, MessageRole.ASSISTANT, cutoff);

        assertEquals(cutoff.minus(1, ChronoUnit.MICROS), InboundRecoverySweep.previousRunStopped(cutoff));
        assertNull(InboundRecoverySweep.previousRunStopped(cutoff.minus(1, ChronoUnit.MICROS)),
                "no message is older than that");
    }

    @Test
    void aDeliveredReportIsNoRequestAndGetsNoNote() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        appendUserRow(convo, "here is what the child found");
        Message delivered = Message.find("conversation.id = ?1", convo.id).first();
        delivered.messageKind = ConversationSendTool.MESSAGE_KIND;
        delivered.save();
        commit();
        backdate(convo);

        TelegramStreamingRecoveryJob.sweep(cutoff());

        assertEquals(List.of(new Row("user", "here is what the child found")), rows(convo));
    }

    @Test
    void aWebLineRunsAfterARestartInTheOrderTheOperatorLeftItAndAPausedRequestStaysPaused() {
        var agent = persistAgent();
        var web = persistConversation(agent, "web", "admin");
        commit();
        hold(agent, web);
        for (var text : List.of("first", "second", "third")) {
            assertFalse(ConversationQueue.tryAcquire(web.id, channelMessage(agent, web, text)));
        }
        ConversationQueue.move(web.id, waitingId(web, "third"), 0, waitingIds(web));
        ConversationQueue.setPaused(web.id, waitingId(web, "first"), true);
        ConversationQueue.forgetForTest(web.id);
        backdate(web);

        assertEquals(3, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());
        AwaitFixture.awaitIdle(web.id);

        assertEquals(List.of(new UserRow("third", List.of()), new UserRow("second", List.of())), userRows(web),
                "the operator's order ran (JF-228 D5)");
        var snapshot = ConversationQueue.snapshot(web.id, "web");
        assertEquals(List.of("first"), snapshot.pending().stream().map(ConversationQueue.PendingView::text).toList());
        assertTrue(snapshot.pending().getFirst().paused(), "the pause outlived the restart");
        assertEquals(List.of("first"), pendingTexts(web), "the paused request is still stored");
    }

    private static long waitingId(Conversation convo, String text) {
        return ConversationQueue.snapshot(convo.id, convo.channelType).pending().stream()
                .filter(p -> p.text().equals(text)).findFirst().orElseThrow().id();
    }

    private static List<Long> waitingIds(Conversation convo) {
        return ConversationQueue.snapshot(convo.id, convo.channelType).pending().stream()
                .map(ConversationQueue.PendingView::id).toList();
    }

    @Test
    void overflowDropsTheOldestMessageAndItsStoredRow() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        commit();
        hold(agent, convo);

        IntStream.rangeClosed(0, 20)
                .forEach(i -> assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, "m" + i))));

        assertEquals(20, ConversationQueue.getQueueSize(convo.id));
        assertEquals(IntStream.rangeClosed(1, 20).mapToObj(i -> "m" + i).toList(), pendingTexts(convo));
    }

    @Test
    void aRestoredMessageNeitherCancelsALiveTurnNorDropsAMessageSentSinceTheRestart() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        commit();
        storeBeforeRestart(agent, convo, List.of("sent before the restart"));
        var liveTurnCancel = holdWithQueued(agent, convo, List.of("sent after the restart"));

        assertEquals(1, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());

        assertFalse(liveTurnCancel.get(), "the restored message did not cancel the live turn");
        assertEquals(2, ConversationQueue.getQueueSize(convo.id));
        assertEquals(List.of("sent before the restart", "sent after the restart"), pendingTexts(convo));
        finishHeldTurn(convo);
        assertEquals(List.of(new UserRow(batch("sent before the restart", "sent after the restart"), List.of())),
                userRows(convo), "one sender's waiting messages run as one turn, the restored one first");
        assertEquals(List.of(), pendingTexts(convo));
        assertEquals(1, llmCalls.get());
    }

    @Test
    void restoredMessagesKeepTheirOrderAheadOfAFreshOneIn() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        commit();
        storeBeforeRestart(agent, convo, List.of("first before", "second before"));
        var liveTurnCancel = holdWithQueued(agent, convo, List.of("after"));

        assertEquals(2, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());

        assertFalse(liveTurnCancel.get(), "no restored message canceled the live turn");
        assertEquals(List.of("first before", "second before", "after"), pendingTexts(convo));
        finishHeldTurn(convo);
        assertEquals(List.of(new UserRow(batch("first before", "second before", "after"), List.of())), userRows(convo));
        assertEquals(List.of(), pendingTexts(convo));
    }

    @Test
    void restoredMessagesRunBeforeOnesThatArrivedSinceTheRestart() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        commit();
        storeBeforeRestart(agent, convo, List.of("first before", "second before"));
        var liveTurnCancel = holdWithQueued(agent, convo, List.of("after"));

        assertEquals(2, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());

        assertFalse(liveTurnCancel.get());
        finishHeldTurn(convo);
        assertEquals(List.of(new UserRow(batch("first before", "second before", "after"), List.of())), userRows(convo));
        assertEquals(List.of(), pendingTexts(convo));
    }

    @Test
    void aRestoredMessageIsTheOldestSoAFullQueueDropsItWithItsRow() {
        var agent = persistAgent();
        var full = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        var roomy = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        commit();
        storeBeforeRestart(agent, full, List.of("sent before the restart"));
        storeBeforeRestart(agent, roomy, List.of("sent before the restart"));
        var twenty = IntStream.range(0, 20).mapToObj(i -> "m" + i).toList();
        holdWithQueued(agent, full, twenty);
        holdWithQueued(agent, roomy, twenty.subList(0, 19));

        assertEquals(2, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());

        assertEquals(20, ConversationQueue.getQueueSize(full.id));
        assertEquals(twenty, pendingTexts(full));
        assertEquals(twenty, drainedTexts(full), "one sender's waiting messages drain together");
        var roomyExpected = new ArrayList<String>();
        roomyExpected.add("sent before the restart");
        roomyExpected.addAll(twenty.subList(0, 19));
        assertEquals(20, ConversationQueue.getQueueSize(roomy.id));
        assertEquals(roomyExpected, pendingTexts(roomy));
        assertEquals(roomyExpected, drainedTexts(roomy));
    }

    @Test
    void aRestoredChatSendInAFullTelegramLineOfChatSendsIsTheOldestSoItIsDroppedWithItsRow() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-228-" + UUID.randomUUID());
        commit();
        hold(agent, convo);
        assertFalse(ConversationQueue.tryAcquire(convo.id, chatSend(agent, "sent from Chat before the restart")));
        ConversationQueue.forgetForTest(convo.id);
        backdate(convo);
        hold(agent, convo);
        var twenty = IntStream.range(0, 20).mapToObj(i -> "m" + i).toList();
        for (var text : twenty) assertFalse(ConversationQueue.tryAcquire(convo.id, chatSend(agent, text)));

        assertEquals(1, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());

        assertEquals(20, ConversationQueue.getQueueSize(convo.id));
        assertEquals(twenty, pendingTexts(convo), "no Queue panel is offered here, so the oldest goes (JF-228 D6)");
    }

    /** The operator's message from Chat, which waits as "web" in whatever conversation it was sent into. */
    private static ConversationQueue.QueuedMessage chatSend(Agent agent, String text) {
        return new ConversationQueue.QueuedMessage(text, "web", "admin", agent);
    }

    @Test
    void noMessageAQueueClearDroppedRunsAfterARestart() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        commit();
        hold(agent, convo);
        assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, "queued one")));
        assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, "queued two")));
        assertEquals(List.of("queued one", "queued two"), pendingTexts(convo), "test precondition: both are stored");

        assertEquals("Dropped 2 waiting messages.", Commands.execute(Command.QUEUE, agent,
                convo.channelType, convo.peerId, convo, "clear", false).responseText());
        commit();
        assertEquals(List.of(), pendingTexts(convo));

        // The restart: the held turn existed only in memory.
        ConversationQueue.forgetForTest(convo.id);
        backdate(convo);
        var sweep = TelegramStreamingRecoveryJob.sweep(cutoff());
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(0, sweep.requeued());
        assertEquals(List.of(), rows(convo), "neither dropped message ran");
        assertEquals(0, llmCalls.get());
    }

    @Test
    void aStopEndsARestoredMessagesTurnAsItEndsADrainedOne() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1521-" + UUID.randomUUID());
        commit();
        storeBeforeRestart(agent, convo, List.of("kept across the restart", "also kept"));
        modelHeld = new CountDownLatch(1);

        EventLogger.captureMatchingForTest(e -> agent.name.equals(e.agentId()), seen -> {
            try {
                assertEquals(2, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());
                assertTrue(modelReached.await(30, TimeUnit.SECONDS), "test precondition: the restored message ran");
                assertTrue(ConversationQueue.stop(convo.id), "the restored message's turn holds a flag of its own");
                // The marker is written in this thread's transaction; until it commits, the run the stop handed the
                // conversation to waits on its lock.
                commit();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                modelHeld.countDown();
            }
            // The stop frees the conversation before the stopped turn ends, so a call it made after the stop would
            // otherwise land after the count below.
            awaitLogged(seen, STREAM_CANCELED);
        });

        AwaitFixture.awaitIdle(convo.id);
        assertEquals(List.of(new Row("user", "kept across the restart"),
                new Row("assistant", ConversationService.STOP_MARKER_CONTENT), new Row("user", "also kept"),
                new Row("assistant", "noted")), rows(convo), "the restored message behind it runs next");
        assertEquals(List.of(), pendingTexts(convo), "its row was consumed with its USER row");
        assertEquals(2, llmCalls.get());
    }

    /** JF-1791: a new message stops its sender's running turn, but one stopped before it saves its message would lose it. */
    @Test
    void aSendersNextMessageLeavesTheirRestoredOneNotSavedYetToBeAnsweredAndRunsNext() throws Exception {
        var agent = persistAgent();
        var convo = persistConversation(agent, "telegram", "tg-1791-" + UUID.randomUUID());
        commit();
        hold(agent, convo);
        assertFalse(ConversationQueue.tryAcquire(convo.id, fromMember(agent, convo, "kept across the restart", "m1")));
        ConversationQueue.forgetForTest(convo.id);
        backdate(convo);
        var starting = new CountDownLatch(1);
        var start = new CountDownLatch(1);
        var unobserve = QueueDrainOrchestrator.observeConversationReadsForTest(id -> {
            if (!id.equals(convo.id)) return;
            starting.countDown();
            try {
                assertTrue(start.await(30, TimeUnit.SECONDS), "the next message was never sent");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });

        try {
            assertEquals(1, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());
            assertTrue(starting.await(30, TimeUnit.SECONDS), "test precondition: the restored message's turn is starting");
            assertEquals("", queueFromChannel(agent, convo, "m1", "sent since the restart"),
                    "it runs next, so its sender is never told it was queued");
        } finally {
            start.countDown();
            unobserve.run();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of(new Row("user", "kept across the restart"), new Row("assistant", "noted"),
                new Row("user", "sent since the restart"), new Row("assistant", "noted")), rows(convo));
        assertEquals(List.of(), pendingTexts(convo));
        assertEquals(2, llmCalls.get());
    }

    // --- JF-197b: the operator's stop of a channel turn keeps the messages queued behind it ---

    @Test
    void anOperatorStopOfARestoredTurnTellsItsSenderAndRunsTheNextMessage() throws Exception {
        var agent = persistAgent();
        var peer = "197" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jf197b-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        commit();
        storeBeforeRestart(agent, convo, List.of("kept across the restart", "also kept"));
        modelHeld = new CountDownLatch(1);

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            try {
                assertEquals(2, TelegramStreamingRecoveryJob.sweep(cutoff()).requeued());
                assertTrue(modelReached.await(30, TimeUnit.SECONDS), "test precondition: the restored message ran");
                assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromChat(convo));
            } finally {
                modelHeld.countDown();
            }
            AwaitFixture.awaitIdle(convo.id);
            sent = awaitSent(telegram, 2);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent(peer, AgentRunner.STOP_NOTICE), new Sent(peer, "noted")),
                sent.stream().sorted(Comparator.comparing(Sent::text)).toList());
        assertEquals(List.of(new Row("user", "kept across the restart"),
                new Row("assistant", ConversationService.STOP_MARKER_CONTENT), new Row("user", "also kept"),
                new Row("assistant", "noted")), rows(convo));
        assertEquals(List.of(), pendingTexts(convo));
    }

    @Test
    void aChannelTurnStoppedBeforeItsMessageIsSavedDropsTheStoredRowAndTellsItsSender() throws Exception {
        var agent = persistAgent();
        var peer = "197" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jf197b-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        commit();

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            try {
                hold(agent, convo);
                // Two senders, so "runs next" is not drawn into the stopped turn's batch.
                assertFalse(ConversationQueue.tryAcquire(convo.id, fromMember(agent, convo, "stopped first", "m1")));
                assertFalse(ConversationQueue.tryAcquire(convo.id, fromMember(agent, convo, "runs next", "m2")));
                long generation = ConversationQueue.currentGeneration(convo.id);
                var handed = ConversationQueue.drain(convo.id, generation);
                assertEquals(List.of("stopped first"), handed.stream().map(ConversationQueue.QueuedMessage::text).toList());

                // The stop lands before the handed message's run reads its flag.
                assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromChat(convo));
                QueueDrainOrchestrator.runOwned(convo.id, generation, handed);
                AwaitFixture.awaitIdle(convo.id);
                sent = awaitSent(telegram, 2);
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }

        assertEquals(List.of(new Sent(peer, AgentRunner.STOP_NOTICE), new Sent(peer, "noted")),
                sent.stream().sorted(Comparator.comparing(Sent::text)).toList());
        assertEquals(List.of(new UserRow("runs next", List.of())), userRows(convo));
        assertEquals(List.of(), pendingTexts(convo), "the stopped message is not run again after a restart");
        assertEquals(1, llmCalls.get());
    }

    @Test
    void stoppingOneSendersBatchBeforeItIsSavedDropsEveryMessageInItAndTellsTheSenderOnce() throws Exception {
        var agent = persistAgent();
        var peer = "245" + (System.nanoTime() % 1_000_000);
        var convo = persistConversation(agent, "telegram", peer);
        var token = "jf245-" + System.nanoTime();
        bindTelegram(agent, token, peer);
        commit();

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            try {
                hold(agent, convo);
                for (var text : List.of("first", "second", "third")) {
                    assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, text)));
                }
                long generation = ConversationQueue.currentGeneration(convo.id);
                var handed = ConversationQueue.drain(convo.id, generation);
                assertEquals(List.of("first", "second", "third"),
                        handed.stream().map(ConversationQueue.QueuedMessage::text).toList());

                assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromChat(convo));
                QueueDrainOrchestrator.runOwned(convo.id, generation, handed);
                AwaitFixture.awaitIdle(convo.id);
                sent = awaitSent(telegram, 1);
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }

        assertEquals(List.of(new Sent(peer, AgentRunner.STOP_NOTICE)), sent);
        assertEquals(List.of(), userRows(convo), "no message of the stopped batch is saved");
        assertEquals(List.of(), pendingTexts(convo), "none of them runs again after a restart");
        assertEquals(0, llmCalls.get());
    }

    /** The chat page's Stop, on a thread with no transaction of the test's, so its marker commits before it returns. */
    private static ConversationQueue.OperatorStop stopFromChat(Conversation convo) throws InterruptedException {
        var outcome = new AtomicReference<ConversationQueue.OperatorStop>();
        var stopper = Thread.ofPlatform().start(() ->
                outcome.set(ConversationQueue.stopOperatorTurn(convo.id, convo.channelType)));
        stopper.join(10_000);
        assertFalse(stopper.isAlive(), "the stop never returned");
        return outcome.get();
    }

    /** The drain threads send after they free the conversation: waits, up to 10 s, for {@code count} sends. */
    private static List<Sent> awaitSent(MockTelegramServer telegram, int count) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(count, sentMessages(telegram).size(), "the drained turns' sends"));
        return sentMessages(telegram);
    }

    @Test
    void aWebMessageQueuedBehindATurnIsStoredSoARestartKeepsIt() {
        var agent = persistAgent();
        var convo = persistConversation(agent, "web", "admin");
        commit();
        hold(agent, convo);

        assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, "web follow-up")));

        assertEquals(List.of("web follow-up"), pendingTexts(convo));
    }

    @Test
    void aVoiceOrAppMessageQueuedBehindATurnIsNotStored() {
        var agent = persistAgent();
        var voice = persistConversation(agent, "voice", "admin");
        var app = persistConversation(agent, "app", "caller");
        commit();
        for (var convo : List.of(voice, app)) {
            hold(agent, convo);
            assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, "follow-up")));
        }

        assertEquals(List.of(), pendingTexts(voice), "a voice reply is never spoken once the call is gone");
        assertEquals(List.of(), pendingTexts(app), "an app's caller waits on its own request");
    }

    @Test
    void deletingTheConversationOrTheAgentDeletesItsStoredMessages() {
        var kept = persistAgent();
        var keptConvo = persistConversation(kept, "telegram", "tg-1521-" + UUID.randomUUID());
        var deletedConvo = persistConversation(kept, "telegram", "tg-1521-" + UUID.randomUUID());
        var deletedAgent = persistAgent();
        var agentConvo = persistConversation(deletedAgent, "telegram", "tg-1521-" + UUID.randomUUID());
        commit();
        for (var convo : List.of(keptConvo, deletedConvo, agentConvo)) {
            var agent = convo == agentConvo ? deletedAgent : kept;
            hold(agent, convo);
            assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, "waiting")));
        }

        ConversationService.deleteByIds(List.of(deletedConvo.id));
        AgentService.delete(Tx.run(() -> (Agent) Agent.findById(deletedAgent.id)));

        assertEquals(List.of("waiting"), pendingTexts(keptConvo));
        assertEquals(List.of(), pendingTexts(deletedConvo));
        assertEquals(List.of(), pendingTexts(agentConvo));
    }

    private Agent persistAgent() {
        var agent = new Agent();
        agent.name = "jclaw1521-" + UUID.randomUUID().toString().substring(0, 8);
        agent.modelProvider = provider;
        agent.modelId = "test-model";
        agent.enabled = true;
        agent.save();
        agentNames.add(agent.name);
        return agent;
    }

    private Conversation persistConversation(Agent agent, String channelType, String peerId) {
        var convo = ConversationService.create(agent, channelType, peerId);
        conversationIds.add(convo.id);
        return convo;
    }

    private static void bindTelegram(Agent agent, String token, String ownerUserId) {
        var binding = new TelegramBinding();
        binding.agent = agent;
        binding.botToken = token;
        binding.telegramUserId = ownerUserId;
        binding.transport = ChannelTransport.POLLING;
        binding.enabled = true;
        binding.save();
    }

    private static void appendUserRow(Conversation convo, String text) {
        ConversationService.appendUserMessage((Conversation) Conversation.findById(convo.id), text);
    }

    private static ConversationQueue.QueuedMessage channelMessage(Agent agent, Conversation convo, String text) {
        return new ConversationQueue.QueuedMessage(text, convo.channelType, convo.peerId, agent);
    }

    private static ConversationQueue.QueuedMessage fromMember(Agent agent, Conversation convo, String text, String sender) {
        return new ConversationQueue.QueuedMessage(text, convo.channelType, convo.peerId, agent, false, List.of(), null,
                false, sender);
    }

    /** The USER row a batch of one sender's waiting messages is saved as. */
    private static String batch(String... texts) {
        var sb = new StringBuilder("[Queued messages while agent was busy]\n");
        IntStream.range(0, texts.length)
                .forEach(i -> sb.append("\n---\nMessage ").append(i + 1).append(":\n").append(texts[i]).append("\n"));
        return sb.toString();
    }

    private static AttachmentService.Input stage(Agent agent, String filename, String body) throws IOException {
        var id = UUID.randomUUID().toString();
        var staging = AgentService.acquireWorkspacePath(agent.name, "attachments/staging");
        Files.createDirectories(staging);
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        Files.write(staging.resolve(id + ".txt"), bytes);
        return new AttachmentService.Input(id, filename, "text/plain", bytes.length, MessageAttachment.KIND_FILE);
    }

    private static void commit() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    private static Instant cutoff() {
        return PREVIOUS_PROCESS.plusMillis(1);
    }

    /** Moves the conversation's rows to before {@link #cutoff()}, as a previous process left them. */
    private static void backdate(Conversation convo) {
        backdate(convo, PREVIOUS_PROCESS);
    }

    private static void backdate(Conversation convo, Instant then) {
        var em = JPA.em();
        em.createNativeQuery("UPDATE message SET created_at = ?1 WHERE conversation_id = ?2")
                .setParameter(1, then).setParameter(2, convo.id).executeUpdate();
        em.createNativeQuery("UPDATE conversation SET updated_at = ?1 WHERE id = ?2")
                .setParameter(1, then).setParameter(2, convo.id).executeUpdate();
        em.createNativeQuery("UPDATE pending_inbound SET created_at = ?1 WHERE conversation_id = ?2")
                .setParameter(1, then).setParameter(2, convo.id).executeUpdate();
        commit();
        em.clear();
    }

    /** Gives the conversation's rows of one role this time, as {@code BackgroundCompletion} moves a notice's. */
    private static void moveTo(Conversation convo, MessageRole role, Instant then) {
        JPA.em().createNativeQuery("UPDATE message SET created_at = ?1 WHERE conversation_id = ?2 AND role = ?3")
                .setParameter(1, then).setParameter(2, convo.id).setParameter(3, role.value).executeUpdate();
        commit();
    }

    /** Stands in for a turn already running on the conversation. */
    private static void hold(Agent agent, Conversation convo) {
        assertTrue(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, "owner turn")));
    }

    /** Stores {@code texts} behind a turn of a process that then stopped, as the boot sweep finds them. */
    private static void storeBeforeRestart(Agent agent, Conversation convo, List<String> texts) {
        hold(agent, convo);
        for (var text : texts) assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, text)));
        ConversationQueue.forgetForTest(convo.id);
        backdate(convo);
    }

    /** Holds the conversation for a live turn with {@code texts} queued behind it, returning the turn's cancel flag. */
    private static AtomicBoolean holdWithQueued(Agent agent, Conversation convo, List<String> texts) {
        hold(agent, convo);
        var turnCancel = ConversationQueue.cancellationFlag(convo.id);
        for (var text : texts) assertFalse(ConversationQueue.tryAcquire(convo.id, channelMessage(agent, convo, text)));
        return turnCancel;
    }

    /** Stands in for the held turn ending: its drain runs what queued behind it. */
    private static void finishHeldTurn(Conversation convo) {
        long generation = ConversationQueue.currentGeneration(convo.id);
        QueueDrainOrchestrator.runOwned(convo.id, generation, ConversationQueue.drain(convo.id, generation));
        AwaitFixture.awaitIdle(convo.id);
    }

    private static List<String> drainedTexts(Conversation convo) {
        return ConversationQueue.drain(convo.id).stream().map(ConversationQueue.QueuedMessage::text).toList();
    }

    /** Sends a message of {@code sender} the way a channel's inbound turn does, returning what the sender is told. */
    private static String queueFromChannel(Agent agent, Conversation convo, @Nullable String sender, String text,
                                           AttachmentService.Input... attachments) throws InterruptedException {
        var completed = new AtomicReference<String>();
        var error = new AtomicReference<Exception>();
        var done = new CountDownLatch(1);
        var cb = new AgentRunner.StreamingCallbacks(
                _ -> {}, _ -> {}, _ -> {}, _ -> {}, _ -> {},
                content -> { completed.set(content); done.countDown(); },
                e -> { error.set(e); done.countDown(); },
                done::countDown);
        DangerousActionGate.withSender(sender, () -> {
            AgentRunner.runStreaming(agent, convo.id, convo.channelType, convo.peerId, text,
                    new AtomicBoolean(false), cb, null, List.of(attachments));
            return null;
        });
        assertTrue(done.await(30, TimeUnit.SECONDS), "the channel turn answers within 30s");
        assertNull(error.get(), "the channel turn did not fail");
        return completed.get();
    }

    private static void awaitLogged(List<EventLogger.Captured> seen, String prefix) {
        AwaitFixture.await().untilAsserted(() ->
                assertTrue(seen.stream().anyMatch(e -> e.message().startsWith(prefix)), "never logged: " + prefix));
    }

    private static List<String> pendingTexts(Conversation convo) {
        JPA.em().clear();
        return Tx.run(() -> {
            List<PendingInbound> pending = PendingInbound.find("conversation.id = ?1 ORDER BY id", convo.id).fetch();
            return pending.stream().map(p -> p.text).toList();
        });
    }

    private static List<Row> rows(Conversation convo) {
        JPA.em().clear();
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", convo.id).fetch();
            return messages.stream().map(m -> new Row(m.role, m.content)).toList();
        });
    }

    private static List<String> assistantTexts(Conversation convo) {
        return rows(convo).stream().filter(r -> MessageRole.ASSISTANT.value.equals(r.role())).map(Row::content).toList();
    }

    private static List<UserRow> userRows(Conversation convo) {
        JPA.em().clear();
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id",
                    convo.id, MessageRole.USER.value).fetch();
            var rows = new ArrayList<UserRow>();
            for (var message : messages) {
                List<MessageAttachment> attachments = MessageAttachment.find("message = ?1 ORDER BY id", message).fetch();
                rows.add(new UserRow(message.content, attachments.stream().map(a -> a.uuid).toList()));
            }
            return rows;
        });
    }

    private static List<Sent> sentMessages(MockTelegramServer telegram) {
        return telegram.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject())
                .map(json -> new Sent(json.get("chat_id").getAsString(), json.get("text").getAsString()))
                .toList();
    }

    private static void deleteRecursive(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
