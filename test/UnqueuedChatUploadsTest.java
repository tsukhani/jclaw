import agents.AgentRunner;
import agents.QueueDrainOrchestrator;
import agents.TurnCancellation;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.Play;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.AttachmentService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.EventLogger;
import services.InterruptedRequests;
import services.Tx;
import slash.Commands;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-891: a Chat message that never reaches the queue, because it is a slash command, its conversation is gone, its
 * picks are refused or its request could not be saved, takes the files the page staged for it out of the agent's
 * {@code attachments/staging} folder; the files of the requests still waiting or running stay where their turn finds
 * them, and a message that runs, at once or once the turn ahead of it ends, moves its files. A request stopped before
 * its turn saves it keeps its files only when the stop listed it as interrupted, whatever channel it came on (JF-950),
 * those a failed save had already moved included (JF-962); a stop that lands once its turn has deleted them, before that
 * turn releases the conversation, lists nothing, and the request a stop handed the conversation to stays the one running
 * (JF-951). A drained request whose read of its conversation fails before its turn starts follows the same rule
 * (JF-1017). A message whose conversation is deleted once its turn found it is answered as one naming a conversation
 * already gone, and an app's invoke answers 404 (JF-1012).
 */
class UnqueuedChatUploadsTest extends FunctionalTest {

    private static final String PEER = "jf950-peer";
    private static final String READ_FAILURE = "the conversation could not be read (test)";

    private final List<Long> conversations = new ArrayList<>();
    private final List<String> agents = new ArrayList<>();
    private final List<Path> uploads = new ArrayList<>();
    private final List<Path> apps = new ArrayList<>();
    private final List<Runnable> observers = new ArrayList<>();

    /** A file staged for a request, under the name the folder holds it by. */
    private record Staged(AttachmentService.Input input, JsonObject sent) {
        String leaf() {
            return input.attachmentId() + ".txt";
        }
    }

    /** A conversation busy with a running request and one waiting behind it, each holding a staged file. */
    private record Busy(Conversation convo, Staged running, Staged waiting) {
        List<String> leaves() {
            return UnqueuedChatUploadsTest.leaves(running, waiting);
        }
    }

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void tearDown() {
        observers.forEach(Runnable::run);
        conversations.forEach(ConversationQueue::forgetForTest);
        agents.forEach(name -> deleteTree(AgentService.workspacePath(name)));
        uploads.forEach(UnqueuedChatUploadsTest::deleteTree);
        apps.forEach(UnqueuedChatUploadsTest::deleteTree);
    }

    // ── A slash command ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/chat/turn", "/api/chat/send", "/api/chat/stream"})
    void aSlashCommandDeletesTheUploadsSentWithItAndKeepsTheRunningAndWaitingRequestsFiles(String route) {
        var busy = busy(agent());
        var first = upload(busy.convo(), "first.txt");
        var second = upload(busy.convo(), "second.txt");

        var response = POST(route, "application/json", send(busy.convo(), "/help", first, second));

        assertIsOk(response);
        assertEquals(busy.leaves(), staged(busy.convo()));
        assertEquals(List.of("waiting"), waitingTexts(busy.convo()));
    }

    @Test
    void aCommandTypedInAnEmptyNewConversationDeletesItsUploads() {
        var agent = agent();
        var busy = busy(agent);
        var sent = upload(busy.convo(), "sent.txt");
        var body = newChat(agent, "/help", sent);

        var response = POST("/api/chat/turn", "application/json", body);

        var expected = new JsonObject();
        expected.addProperty("status", "command");
        expected.add("conversationId", JsonNull.INSTANCE);
        expected.addProperty("content", Commands.HELP_TEXT);
        expected.addProperty("saved", false);
        assertBody(expected, response);
        assertEquals(busy.leaves(), staged(busy.convo()));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/chat/turn", "/api/chat/send", "/api/chat/stream"})
    void aSlashCommandNamingAGoneConversationAnswers404AndDeletesItsUploads(String route) {
        var agent = agent();
        var busy = busy(agent);
        var gone = gone(agent);
        var sent = upload(busy.convo(), "sent.txt");

        var response = POST(route, "application/json", send(gone, "/reset", sent));

        assertStatus(404, response);
        assertEquals(busy.leaves(), staged(busy.convo()));
    }

    @Test
    void aSlashCommandWhoseUploadCannotBeDeletedStillAnswersAndDeletesTheOthers() {
        var busy = busy(agent());
        var stuck = stuck(busy.convo());
        var loose = upload(busy.convo(), "loose.txt");
        var response = new AtomicReference<Http.Response>();

        var warnings = warningsFor(busy.convo(), () -> response.set(POST("/api/chat/send", "application/json",
                send(busy.convo(), "/help", stuck, loose))));

        assertIsOk(response.get());
        assertEquals(Commands.HELP_TEXT, JsonParser.parseString(getContent(response.get())).getAsJsonObject()
                .get("response").getAsString());
        var expectedLeaves = new ArrayList<>(busy.leaves());
        expectedLeaves.add(stuck.leaf());
        assertEquals(expectedLeaves.stream().sorted().toList(), staged(busy.convo()));
        assertEquals(List.of(new EventLogger.Captured("WARN", "queue", busy.convo().agent.name, "web",
                "Could not delete the staged files of a message that will not run: " + stuck.leaf()
                        + " (DirectoryNotEmptyException)", null)), warnings);
    }

    // ── A conversation that is gone ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/chat/turn", "/api/chat/send", "/api/chat/stream"})
    void aMessageNamingAGoneConversationDeletesItsUploads(String route) {
        var agent = agent();
        var busy = busy(agent);
        var gone = gone(agent);
        var first = upload(busy.convo(), "first.txt");
        var second = upload(busy.convo(), "second.txt");

        var answer = postAsJsonCaller(route, send(gone, "hello", first, second));

        assertEquals(notFoundAnswer(route), answer);
        assertEquals(busy.leaves(), staged(busy.convo()));
    }

    // ── A conversation deleted once its turn found it ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/chat/turn", "/api/chat/send", "/api/chat/stream"})
    void aMessageWhoseConversationIsDeletedBeforeItsTurnSavesItAnswersAsWhenItWasAlreadyGoneAndDeletesItsUploads(
            String route) {
        var agent = agent();
        var busy = busy(agent);
        var doomed = conversation(agent);
        var first = upload(doomed, "first.txt");
        var second = upload(doomed, "second.txt");
        var deleted = deletedBeforeItsRequestIsSaved(doomed);

        var answer = postAsJsonCaller(route, send(doomed, "hello", first, second));

        assertTrue(deleted.get(), "test precondition: the turn found the conversation before it was deleted");
        assertEquals(notFoundAnswer(route), answer);
        assertEquals(postAsJsonCaller(route, send(gone(agent), "hello")), answer);
        assertEquals(busy.leaves(), staged(busy.convo()));
        assertEquals(List.of(), files(AgentService.acquireWorkspacePath(agent.name, "attachments/" + doomed.id)));
        awaitIdle(doomed);
    }

    @Test
    void aSyncSendOverHttpWhoseConversationIsDeletedBeforeItsTurnSavesItAnswers404AsWhenItWasAlreadyGone()
            throws Exception {
        var agent = agent();
        var busy = busy(agent);
        var doomed = conversation(agent);
        var first = upload(doomed, "first.txt");
        var second = upload(doomed, "second.txt");
        var deleted = deletedBeforeItsRequestIsSaved(doomed);

        var answer = postOverHttp("/api/chat/send", send(doomed, "hello", first, second));

        assertTrue(deleted.get(), "test precondition: the turn found the conversation before it was deleted");
        assertEquals(notFoundAnswer("/api/chat/send"), answer);
        assertEquals(postOverHttp("/api/chat/send", send(gone(agent), "hello")), answer);
        assertEquals(busy.leaves(), staged(busy.convo()));
        assertEquals(List.of(), files(AgentService.acquireWorkspacePath(agent.name, "attachments/" + doomed.id)));
        awaitIdle(doomed);
    }

    @Test
    void anAppInvokeWhoseConversationIsDeletedBeforeItsTurnSavesItAnswers404AndDeletesItsUpload() throws IOException {
        var agent = agent();
        var busy = busy(agent);
        var slug = app(agent);
        var deleted = appConversationDeletedBeforeItsRequestIsSaved(slug);

        var response = invoke(slug, "hello", file("sent.txt"));

        var doomed = deleted.get();
        assertNotNull(doomed, "test precondition: the turn found its conversation before it was deleted");
        conversations.add(doomed);
        var template = new JsonObject();
        template.addProperty("whatBroke", "The message was not answered: its conversation was deleted first.");
        template.addProperty("whatToCheck", "Nothing on the app's side. The conversation this invoke started was "
                + "deleted, as from the Conversations page, before the message was saved.");
        template.addProperty("howToRetry", "Invoke again: each invoke runs in a new conversation.");
        var expected = new JsonObject();
        expected.addProperty("type", "error");
        expected.addProperty("code", "not_found");
        expected.addProperty("message", "This invoke's conversation was deleted before its message was saved.");
        expected.add("template", template);
        assertEquals(new Answer(404, "application/json; charset=utf-8", expected),
                answer(response, JsonParser.parseString(getContent(response))));
        assertEquals(busy.leaves(), staged(agent));
        assertEquals(List.of(), files(AgentService.acquireWorkspacePath(agent.name, "attachments/" + doomed)));
        AwaitFixture.awaitIdle(doomed);
    }

    @Test
    void aStopAfterTheTurnFoundItsConversationDeletedStillDeletesTheRequestsUploads() throws InterruptedException {
        var agent = agent();
        var busy = busy(agent);
        var doomed = conversation(agent);
        var sent = upload(doomed, "sent.txt");
        var deleted = deletedBeforeItsRequestIsSaved(doomed);
        var hold = new Hold();
        observers.add(AgentRunner.observeRequestCommitsForTest(id -> {
            if (id.equals(doomed.id)) hold.hold();
        }));
        var ends = new CopyOnWriteArrayList<String>();
        var ended = new CountDownLatch(1);
        var callbacks = new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                reply -> {
                    ends.add("complete: " + reply);
                    ended.countDown();
                }, e -> {
                    ends.add("error: " + e.getMessage());
                    ended.countDown();
                }, () -> {
                    ends.add("cancel");
                    ended.countDown();
                });

        AgentRunner.runStreaming(agent, doomed.id, "web", "admin", "A", new AtomicBoolean(), callbacks, null,
                List.of(sent.input()));
        hold.awaitReached();
        // As the stop route calls it once its lookup found the conversation: after the delete, the route answers 404.
        var stop = ConversationQueue.stopOperatorTurn(doomed.id, "web");
        hold.release();

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop);
        assertTrue(ended.await(10, TimeUnit.SECONDS), "the stopped turn ends");
        awaitIdle(doomed);
        assertTrue(deleted.get(), "test precondition: the turn found the conversation before it was deleted");
        assertEquals(List.of("error: Conversation not found"), ends);
        assertEquals(busy.leaves(), staged(doomed));
        assertEquals(List.of(), files(AgentService.acquireWorkspacePath(agent.name, "attachments/" + doomed.id)));
        assertEquals(0L, (long) Tx.run(() -> Message.count("conversation.id = ?1", doomed.id)));
        assertEquals(0L, (long) Tx.run(() -> MessageAttachment.count("uuid = ?1", sent.input().attachmentId())));
        assertEquals(List.of(), Tx.run(() -> InterruptedRequests.list(doomed.id)));
    }

    @Test
    void aDrainedRequestWhoseConversationIsDeletedBeforeItsTurnSavesItDeletesItsUploads() {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var drained = upload(convo, "drained.txt");
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "A", running.input()),
                new AtomicBoolean());
        var ended = new CountDownLatch(1);
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", "web", "admin", agent, false,
                List.of(drained.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { },
                ended::countDown))));
        var handed = ConversationQueue.drain(convo.id, generation);
        var deleted = deletedBeforeItsRequestIsSaved(convo);

        var errors = EventLogger.captureMatchingForTest(
                e -> "ERROR".equals(e.level()) && agent.name.equals(e.agentId()), _ -> {
                    QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
                    awaitQuietly(ended);
                });

        assertEquals(0, ended.getCount(), "B's sender learns its turn ended");
        assertTrue(deleted.get(), "test precondition: the turn found the conversation before it was deleted");
        assertEquals(List.of(new EventLogger.Captured("ERROR", "queue", agent.name, "web",
                "Failed to process queued message: Conversation not found", null)), errors);
        assertEquals(leaves(running), staged(convo));
        awaitIdle(convo);
    }

    // ── Picks refused before the message is sent on ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/chat/turn", "/api/chat/send", "/api/chat/stream"})
    void aNewChatWhosePicksAreRefusedAnswers400AndDeletesItsUploads(String route) {
        var agent = agent();
        var busy = busy(agent);
        var sent = upload(busy.convo(), "sent.txt");
        var body = JsonParser.parseString(newChat(agent, "hello", sent)).getAsJsonObject();
        body.addProperty("modelProvider", "jf891-unconfigured");
        body.addProperty("modelId", "any");

        var response = POST(route, "application/json", body.toString());

        assertStatus(400, response);
        assertEquals("Provider 'jf891-unconfigured' is not configured.",
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("message").getAsString());
        assertEquals(busy.leaves(), staged(busy.convo()));
    }

    // ── A request its turn could not save ──

    /** The save moves the files one by one, so it fails on the missing one before it moves the other, or after. */
    @ParameterizedTest(name = "{0}, the other moved first: {1}")
    @CsvSource({"/api/chat/turn, false", "/api/chat/turn, true", "/api/chat/send, false", "/api/chat/send, true",
            "/api/chat/stream, false", "/api/chat/stream, true"})
    void aRequestWhoseSaveFailsDeletesItsOtherUploads(String route, boolean movedFirst) {
        var agent = agent();
        var busy = busy(agent);
        var free = conversation(agent);
        var missing = UUID.randomUUID().toString();
        var present = upload(free, "present.txt");

        var body = movedFirst ? send(free, "hello", present, unstaged(missing))
                : send(free, "hello", unstaged(missing), present);

        switch (route) {
            case "/api/chat/turn" -> assertStatus(500, POST(route, "application/json", body));
            // The chat stream has already answered 200 when its turn fails, and ends on an error.
            case "/api/chat/stream" -> assertIsOk(POST(route, "application/json", body));
            // The sync send lets the save's failure propagate, which a test request receives rather than a 500.
            default -> assertEquals("No staged attachment found for id " + missing + " under "
                            + AgentService.acquireWorkspacePath(agent.name, "attachments/staging"),
                    assertThrows(IllegalStateException.class, () -> POST(route, "application/json", body))
                            .getMessage());
        }
        assertEquals(busy.leaves(), staged(busy.convo()));
        assertEquals(List.of(), moved(free));
        awaitIdle(free);
    }

    @Test
    void aNewChatWhoseConversationCannotBeCreatedFailsToStartAndDeletesItsUploads() throws Exception {
        var agent = agent();
        var sent = upload(agent, "sent.txt");
        var unsent = upload(agent, "unsent.txt");
        // Its agent deleted while the message was on its way: the new conversation's row cannot reference it.
        Tx.run(() -> JPA.em().createQuery("DELETE FROM Agent a WHERE a.id = :id").setParameter("id", agent.id)
                .executeUpdate());
        var callbacks = new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                _ -> { }, () -> { });

        var start = AgentRunner.startStreaming(agent, null, "admin", "hello", callbacks, null, List.of(sent.input()));

        assertEquals(AgentRunner.TurnStart.Outcome.FAILED, start.get(10, TimeUnit.SECONDS).outcome());
        assertEquals(leaves(unsent), staged(agent));
    }

    @Test
    void aTurnCanceledBeforeItsRequestIsSavedDeletesItsUploads() throws InterruptedException {
        var agent = agent();
        var busy = busy(agent);
        var free = conversation(agent);
        var sent = upload(free, "sent.txt");
        var ended = new CountDownLatch(1);
        var callbacks = new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                _ -> ended.countDown(), _ -> ended.countDown(), ended::countDown);

        AgentRunner.runStreaming(agent, free.id, "web", "admin", "hello", new AtomicBoolean(true), callbacks, null,
                List.of(sent.input()));

        assertTrue(ended.await(10, TimeUnit.SECONDS), "the canceled turn ends");
        assertEquals(busy.leaves(), staged(busy.convo()));
        assertEquals(0L, (long) Tx.run(() -> MessageAttachment.count("uuid = ?1", sent.input().attachmentId())));
        awaitIdle(free);
    }

    @Test
    void aDrainedRequestWhoseSaveFailsDeletesItsUploads() throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var present = upload(convo, "present.txt");
        var missing = unstaged(UUID.randomUUID().toString());
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "A", running.input()),
                new AtomicBoolean());
        var ended = new CountDownLatch(1);
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", "web", "admin", agent, false,
                List.of(missing.input(), present.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { },
                ended::countDown))));
        var handed = ConversationQueue.drain(convo.id, generation);

        QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);

        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        assertEquals(leaves(running), staged(convo));
        awaitIdle(convo);
    }

    @Test
    void aRequestAStopListedAsInterruptedKeepsItsUploadsThoughItsTurnNeverSavedIt() throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "A", running.input()),
                new AtomicBoolean());
        var ended = new CountDownLatch(1);
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", "web", "admin", agent, false,
                List.of(b.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { }, ended::countDown))));
        var handed = ConversationQueue.drain(convo.id, generation);
        var handedGeneration = ConversationQueue.currentGeneration(convo.id);
        assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "web"));

        QueueDrainOrchestrator.runOwned(convo.id, handedGeneration, handed);

        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        assertEquals(leaves(running, b), staged(convo));
        assertEquals(List.of("B"), Tx.run(() -> InterruptedRequests.list(convo.id)).stream()
                .map(InterruptedRequests.View::text).toList());
        awaitIdle(convo);
        assertFalse(ConversationQueue.stopListedRequest(convo.id, handedGeneration),
                "the stopped turn's end forgot what its stop listed");
    }

    @Test
    void aWebRequestTheStopCannotListAsInterruptedDeletesItsUploads() {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var failure = "Stopped request of conversation " + convo.id + " not listed as interrupted: ";

        var warnings = EventLogger.captureMatchingForTest(e -> e.message().startsWith(failure), _ -> {
            try {
                // Past peer_id's 255 characters, so the stop's insert of B's row fails.
                stopTheHandedRequestBeforeItsSave(convo, message(convo, "A", running.input()), "web", "x".repeat(256),
                        b);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(leaves(running), staged(convo));
        assertEquals(List.of(), Tx.run(() -> InterruptedRequests.list(convo.id)));
        assertEquals(List.of("WARN queue null null " + failure), warnings.stream()
                .map(e -> String.join(" ", e.level(), e.category(), e.agentId(), e.channel(),
                        e.message().substring(0, failure.length())))
                .toList());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"telegram", "slack", "whatsapp", "voice"})
    void aChannelRequestTheOperatorStopsBeforeItsTurnSavesItIsNotListedAndDeletesItsDownloads(String channel)
            throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent, channel, PEER);
        var running = downloaded(agent, "running.txt");
        var b = downloaded(agent, "b.txt");

        stopTheHandedRequestBeforeItsSave(convo, new QueuedMessage("A", channel, PEER, agent, false,
                List.of(running.input())), channel, PEER, b);

        assertEquals(leaves(running), staged(convo));
        assertEquals(List.of(), Tx.run(() -> InterruptedRequests.list(convo.id)));
    }

    @Test
    void aChatRequestInAChannelConversationStoppedBeforeItsTurnSavesItIsNotListedAndDeletesItsUploads()
            throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent, "telegram", PEER);
        var running = downloaded(agent, "running.txt");
        var b = upload(convo, "b.txt");

        stopTheHandedRequestBeforeItsSave(convo, new QueuedMessage("A", "telegram", PEER, agent, false,
                List.of(running.input())), "web", "admin", b);

        assertEquals(leaves(running), staged(convo));
        assertEquals(List.of(), Tx.run(() -> InterruptedRequests.list(convo.id)));
    }

    // ── What a stop listed ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"drain", "releaseOwnership"})
    void eachStopsListingLastsUntilTheTurnItStoppedReleasesTheConversation(String release) {
        var convo = conversation(agent());
        var first = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "A"), new AtomicBoolean());
        var unstopped = listed(convo, first);
        assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "web"));
        var second = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "B"), new AtomicBoolean());
        assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "web"));
        var stopped = listed(convo, first, second);

        if ("drain".equals(release)) assertEquals(List.of(), ConversationQueue.drain(convo.id, first));
        else ConversationQueue.releaseOwnership(convo.id, first);

        assertEquals(List.of(false), unstopped);
        assertEquals(List.of(true, true), stopped);
        assertEquals(List.of(false, true), listed(convo, first, second));
    }

    // ── A stop that lands once the turn has dropped its request ──

    @Test
    void aStopAfterADisconnectedTurnDeletedItsUploadsListsNothing() throws InterruptedException {
        var agent = agent();
        var busy = busy(agent);
        var convo = conversation(agent);
        var sent = upload(convo, "sent.txt");
        var disconnect = new AtomicBoolean();
        observers.add(AgentRunner.observeRequestSavesForTest(id -> {
            if (id.equals(convo.id)) TurnCancellation.cancel(disconnect);
        }));
        var hold = heldOnceItsRequestIsLeftUnsaved(convo);
        var ended = new CountDownLatch(1);

        AgentRunner.runStreaming(agent, convo.id, "web", "admin", "A", disconnect, endingOn(ended), null,
                List.of(sent.input()));
        hold.awaitReached();
        var stop = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        hold.release();

        assertBody(stopped(), stop);
        assertTrue(ended.await(10, TimeUnit.SECONDS), "the stopped turn ends");
        awaitIdle(convo);
        assertEquals(List.of(), Tx.run(() -> InterruptedRequests.list(convo.id)));
        assertEquals(busy.leaves(), staged(convo));
    }

    @Test
    void aStopAfterADrainedTurnWhoseSaveFailedDeletedItsUploadsListsNothing() throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var present = upload(convo, "present.txt");
        var missing = unstaged(UUID.randomUUID().toString());
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "A", running.input()),
                new AtomicBoolean());
        var ended = new CountDownLatch(1);
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", "web", "admin", agent, false,
                List.of(missing.input(), present.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { },
                ended::countDown))));
        var handed = ConversationQueue.drain(convo.id, generation);
        var hold = heldOnceItsRequestIsLeftUnsaved(convo);

        QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
        hold.awaitReached();
        var stop = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        hold.release();

        assertBody(stopped(), stop);
        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        awaitIdle(convo);
        assertEquals(List.of(), Tx.run(() -> InterruptedRequests.list(convo.id)));
        assertEquals(leaves(running), staged(convo));
    }

    @Test
    void aStaleTurnDroppingItsUnsavedRequestLeavesTheRequestItsStopHandedOnRunningAndListable()
            throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var a = upload(convo, "a.txt");
        var b = upload(convo, "b.txt");
        var placeholder = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "P"), new AtomicBoolean());
        var aEnded = new CountDownLatch(1);
        var bEnded = new CountDownLatch(1);
        // Past peer_id's 255 characters, so the stop's insert of A's row fails: A's stop lists nothing.
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("A", "web", "x".repeat(256), agent, false,
                List.of(a.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { }, aEnded::countDown))));
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", "web", "admin", agent, false,
                List.of(b.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { }, bEnded::countDown))));
        var aHold = new Hold();
        var bHold = new Hold();
        var saves = new AtomicInteger();
        observers.add(AgentRunner.observeRequestSavesForTest(id -> {
            if (id.equals(convo.id)) (saves.getAndIncrement() == 0 ? aHold : bHold).hold();
        }));
        var handed = ConversationQueue.drain(convo.id, placeholder);

        QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
        aHold.awaitReached();
        var stopA = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        bHold.awaitReached();
        aHold.release();
        assertTrue(aEnded.await(10, TimeUnit.SECONDS), "A's sender learns its turn ended");
        var running = runningRow(convo);
        var stopB = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        bHold.release();

        assertBody(stopped(), stopA);
        assertBody(stopped(), stopB);
        assertTrue(bEnded.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        awaitIdle(convo);
        assertEquals(List.of("B", "b.txt"), running);
        assertEquals(List.of("B"), Tx.run(() -> InterruptedRequests.list(convo.id)).stream()
                .map(InterruptedRequests.View::text).toList());
        assertEquals(leaves(b), staged(convo));
    }

    @Test
    void aStopBetweenTheDisconnectAndTheSaveListsTheRequestAndQueueAgainSendsItWithItsUploads()
            throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var sent = upload(convo, "sent.txt");
        var disconnect = new AtomicBoolean();
        var hold = new Hold();
        observers.add(AgentRunner.observeRequestSavesForTest(id -> {
            if (!id.equals(convo.id)) return;
            TurnCancellation.cancel(disconnect);
            hold.hold();
        }));
        var ended = new CountDownLatch(1);

        AgentRunner.runStreaming(agent, convo.id, "web", "admin", "A", disconnect, endingOn(ended), null,
                List.of(sent.input()));
        hold.awaitReached();
        var stop = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        hold.release();

        assertBody(stopped(), stop);
        assertTrue(ended.await(10, TimeUnit.SECONDS), "the stopped turn ends");
        awaitIdle(convo);
        assertEquals(leaves(sent), staged(convo));
        var listed = Tx.run(() -> InterruptedRequests.list(convo.id));
        assertEquals(List.of("A"), listed.stream().map(InterruptedRequests.View::text).toList());

        var requeue = POST("/api/conversations/" + convo.id + "/queue/interrupted/" + listed.getFirst().id()
                + "/requeue", "application/json", "{}");

        var started = new JsonObject();
        started.addProperty("result", "started");
        assertBody(started, requeue);
        awaitIdle(convo);
        assertEquals(List.of(), staged(convo));
        assertEquals(List.of(sent.leaf()), files(AgentService.acquireWorkspacePath(agent.name,
                "attachments/" + convo.id)));
        assertEquals(1L, (long) Tx.run(() -> MessageAttachment.count("uuid = ?1", sent.input().attachmentId())));
    }

    /**
     * The save holds the lock a stop takes, so a stop sent meanwhile lands once the save has failed at the earliest: before
     * the turn drops the request, as here, or after it, as in the tests above.
     */
    @ParameterizedTest(name = "the good file moved first: {0}")
    @ValueSource(booleans = {false, true})
    void aStopThatLandsBetweenTheRequestsFailedSaveAndItsDropListsItAndKeepsItsUploads(boolean movedFirst) {
        var convo = conversation(agent());
        var missing = unstaged(UUID.randomUUID().toString());
        var present = upload(convo, "present.txt");

        var errors = stopOnceTheSaveHasFailed(convo, movedFirst ? List.of(present, missing) : List.of(missing, present));

        assertEquals(List.of("Streaming error: No staged attachment found for id " + missing.input().attachmentId()
                + " under " + AgentService.acquireWorkspacePath(convo.agent.name, "attachments/staging")), errors,
                "test precondition: the save failed, and no stop refused it first");
        assertEquals(leaves(present), staged(convo));
        assertEquals(List.of(), moved(convo));
        var listed = movedFirst ? List.of("A", "present.txt", "file.txt") : List.of("A", "file.txt", "present.txt");
        assertEquals(List.of(listed), interrupted(convo));
    }

    @Test
    void aStopAfterTheDatabaseRefusedTheRequestsRowsListsItAndKeepsEveryUploadTheSaveHadMoved() {
        var convo = conversation(agent());
        var first = upload(convo, "first.txt");
        var last = upload(convo, "last.txt");
        // Past original_filename's 255 characters, so its row is refused once both files have moved.
        var name = "x".repeat(256);
        var refused = new Staged(new AttachmentService.Input(last.input().attachmentId(), name, "text/plain",
                last.input().sizeBytes(), MessageAttachment.KIND_FILE), last.sent());

        var errors = stopOnceTheSaveHasFailed(convo, List.of(first, refused));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().startsWith("Streaming error: could not execute statement [Value too long for column"
                + " \"ORIGINAL_FILENAME CHARACTER VARYING(255)\""), errors::toString);
        assertEquals(leaves(first, last), staged(convo));
        assertEquals(List.of(), moved(convo));
        assertEquals(0L, (long) Tx.run(() -> MessageAttachment.count("message.conversation.id = ?1", convo.id)));
        assertEquals(List.of(List.of("A", "first.txt", name)), interrupted(convo));
    }

    // ── A drained request whose read of its conversation fails ──

    @Test
    void aDrainedRequestWhoseConversationReadFailsDeletesItsUploads() {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var ended = new CountDownLatch(1);
        var handed = handB(convo, running, b, ended);
        heldThenFailingItsConversationRead(convo).release();

        var errors = EventLogger.captureMatchingForTest(
                e -> "ERROR".equals(e.level()) && agent.name.equals(e.agentId()), _ -> {
                    QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
                    awaitQuietly(ended);
                });

        assertEquals(0, ended.getCount(), "B's sender learns its turn ended");
        assertEquals(List.of(new EventLogger.Captured("ERROR", "queue", agent.name, "web",
                "Failed to process queued message: " + READ_FAILURE, null)), errors);
        awaitIdle(convo);
        assertEquals(leaves(running), staged(convo));
        assertEquals(List.of(), Tx.run(() -> InterruptedRequests.list(convo.id)));
    }

    @Test
    void aStopBeforeADrainedRequestsConversationReadFailsListsItAndQueueAgainSendsItWithItsUploads()
            throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var ended = new CountDownLatch(1);
        var handed = handB(convo, running, b, ended);
        var read = heldThenFailingItsConversationRead(convo);

        QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
        read.awaitReached();
        var stop = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        read.release();

        assertBody(stopped(), stop);
        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        awaitIdle(convo);
        assertEquals(leaves(running, b), staged(convo));
        var listed = Tx.run(() -> InterruptedRequests.list(convo.id));
        assertEquals(List.of(List.of("B", "b.txt")), listed.stream()
                .map(v -> concat(v.text(), v.attachmentNames())).toList());

        var requeue = POST("/api/conversations/" + convo.id + "/queue/interrupted/" + listed.getFirst().id()
                + "/requeue", "application/json", "{}");

        var started = new JsonObject();
        started.addProperty("result", "started");
        assertBody(started, requeue);
        awaitIdle(convo);
        assertEquals(leaves(running), staged(convo));
        assertEquals(List.of(b.leaf()), files(AgentService.acquireWorkspacePath(agent.name,
                "attachments/" + convo.id)));
        assertEquals(1L, (long) Tx.run(() -> MessageAttachment.count("uuid = ?1", b.input().attachmentId())));
    }

    @Test
    void aDrainedRequestWhoseConversationIsDeletedBeforeTheDrainReadsItDeletesItsUploads() throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var ended = new CountDownLatch(1);
        var handed = handB(convo, running, b, ended);
        var read = heldAtItsConversationRead(convo, () -> { });

        QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
        read.awaitReached();
        var delete = DELETE("/api/conversations/" + convo.id);
        read.release();

        assertIsOk(delete);
        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        awaitIdle(convo);
        assertEquals(leaves(running), staged(convo));
    }

    @Test
    void aStopAfterADrainedRequestsFailedConversationReadDeletedItsUploadsListsNothing() throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var ended = new CountDownLatch(1);
        var handed = handB(convo, running, b, ended);
        heldThenFailingItsConversationRead(convo).release();
        var hold = heldOnceItsRequestIsLeftUnsaved(convo);

        QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
        hold.awaitReached();
        var stop = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        hold.release();

        assertBody(stopped(), stop);
        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        awaitIdle(convo);
        assertEquals(List.of(), Tx.run(() -> InterruptedRequests.list(convo.id)));
        assertEquals(leaves(running), staged(convo));
    }

    @ParameterizedTest(name = "a stop listed it: {0}")
    @ValueSource(booleans = {false, true})
    void aDrainedRequestWhoseConversationReadThrowsAnErrorKeepsItsUploadsOnlyWhenAStopListedIt(boolean listed)
            throws InterruptedException {
        var agent = agent();
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var ended = new CountDownLatch(1);
        var handed = handB(convo, running, b, ended);
        var read = heldAtItsConversationRead(convo, () -> {
            throw new AssertionError(READ_FAILURE);
        });

        QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
        read.awaitReached();
        if (listed) assertBody(stopped(), POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}"));
        read.release();

        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        assertEquals(listed ? leaves(running, b) : leaves(running), staged(convo));
        assertEquals(listed ? List.of("B") : List.of(), Tx.run(() -> InterruptedRequests.list(convo.id)).stream()
                .map(InterruptedRequests.View::text).toList());
    }

    // ── A message that runs ──

    @Test
    void aMessageThatRunsMovesItsUploadsIntoItsConversationsFolder() {
        var agent = agent();
        var busy = busy(agent);
        var free = conversation(agent);
        var sent = upload(free, "sent.txt");

        var response = POST("/api/chat/turn", "application/json", send(free, "hello", sent));

        var expected = new JsonObject();
        expected.addProperty("conversationId", free.id);
        expected.addProperty("status", "started");
        assertBody(expected, response);
        awaitIdle(free);
        assertEquals(busy.leaves(), staged(busy.convo()));
        assertEquals(List.of(sent.leaf()), moved(free));
        assertEquals(1L, (long) Tx.run(() -> MessageAttachment.count("uuid = ?1", sent.input().attachmentId())));
    }

    /** JF-680: the send answers its caller at once, and its files wait in staging for the turn that runs it. */
    @Test
    void aChatSendQueuedBehindARunningTurnMovesItsUploadOnceItsOwnTurnRuns() {
        var agent = agent();
        var convo = conversation(agent);
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "running"), new AtomicBoolean());
        var sent = upload(convo, "sent.txt");

        var response = POST("/api/chat/send", "application/json", send(convo, "read this", sent));

        var expected = new JsonObject();
        expected.addProperty("conversationId", convo.id);
        expected.addProperty("response", "Your message has been queued and will be processed shortly.");
        expected.addProperty("agentId", agent.id);
        expected.addProperty("agentName", agent.name);
        assertBody(expected, response);
        assertEquals(List.of("read this"), waitingTexts(convo));
        assertEquals(leaves(sent), staged(convo));
        assertEquals(List.of(), moved(convo));

        var handed = ConversationQueue.drain(convo.id, generation);
        QueueDrainOrchestrator.runOwned(convo.id, ConversationQueue.currentGeneration(convo.id), handed);
        awaitIdle(convo);

        assertEquals(List.of(), staged(convo));
        assertEquals(List.of(sent.leaf()), moved(convo));
        assertEquals(List.of(List.of("read this", sent.input().attachmentId())), requestRows(convo));
    }

    // ── helpers ──

    /** Holds the turn's thread at a seam, the first time it gets there, until the test lets it go. */
    private final class Hold {
        private final AtomicBoolean taken = new AtomicBoolean();
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        Hold() {
            // A failed test still frees the turn's thread, so it writes nothing once the test has ended.
            observers.add(released::countDown);
        }

        void hold() {
            if (!taken.compareAndSet(false, true)) return;
            reached.countDown();
            awaitQuietly(released);
        }

        void awaitReached() {
            awaitQuietly(reached);
            assertEquals(0, reached.getCount(), "the turn reached the seam");
        }

        void release() {
            released.countDown();
        }
    }

    /** Holds {@code convo}'s turn once it has settled the files of a request it did not save, before it releases. */
    private Hold heldOnceItsRequestIsLeftUnsaved(Conversation convo) {
        var hold = new Hold();
        observers.add(AgentRunner.observeUnsavedRequestsForTest(id -> {
            if (id.equals(convo.id)) hold.hold();
        }));
        return hold;
    }

    /**
     * Holds the first drain of {@code convo} as it comes to read the conversation it was handed, until the test lets it
     * go, then fails that read, as a database that cannot be read does.
     */
    private Hold heldThenFailingItsConversationRead(Conversation convo) {
        return heldAtItsConversationRead(convo, () -> {
            throw new IllegalStateException(READ_FAILURE);
        });
    }

    /** {@link #heldThenFailingItsConversationRead}, whose read, once let go, goes ahead unless {@code letGo} throws. */
    private Hold heldAtItsConversationRead(Conversation convo, Runnable letGo) {
        var hold = new Hold();
        var reached = new AtomicBoolean();
        observers.add(QueueDrainOrchestrator.observeConversationReadsForTest(id -> {
            if (!id.equals(convo.id) || !reached.compareAndSet(false, true)) return;
            hold.hold();
            letGo.run();
        }));
        return hold;
    }

    /**
     * Has "A", with {@code running}'s file, take {@code convo}, queues "B" with {@code b}'s file behind it, whose sender
     * learns through {@code ended} that its turn ended, and hands B the conversation, as A's end does.
     */
    private static List<QueuedMessage> handB(Conversation convo, Staged running, Staged b, CountDownLatch ended) {
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "A", running.input()),
                new AtomicBoolean());
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", "web", "admin", convo.agent, false,
                List.of(b.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { }, ended::countDown))));
        return ConversationQueue.drain(convo.id, generation);
    }

    private static List<String> concat(String first, List<String> rest) {
        var all = new ArrayList<String>();
        all.add(first);
        all.addAll(rest);
        return all;
    }

    /** Callbacks that count {@code ended} down however the turn ends: complete, failed or canceled. */
    private static AgentRunner.StreamingCallbacks endingOn(CountDownLatch ended) {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                _ -> ended.countDown(), _ -> ended.countDown(), ended::countDown);
    }

    /** The text, then the file names, of the request {@code convo}'s Queue panel shows running; empty when none runs. */
    private List<String> runningRow(Conversation convo) {
        var response = GET("/api/conversations/" + convo.id + "/queue");
        assertIsOk(response);
        var running = JsonParser.parseString(getContent(response)).getAsJsonObject().get("running");
        if (running == null || running.isJsonNull()) return List.of();
        var row = new ArrayList<String>();
        row.add(running.getAsJsonObject().get("text").getAsString());
        running.getAsJsonObject().getAsJsonArray("attachmentNames").forEach(name -> row.add(name.getAsString()));
        return row;
    }

    /**
     * Sends "A" with {@code files}, whose save fails, and has the operator's Stop land once it has, before the turn drops
     * the request; the messages of the errors logged for its agent by the time that turn has ended.
     */
    private List<String> stopOnceTheSaveHasFailed(Conversation convo, List<Staged> files) {
        var hold = new Hold();
        observers.add(AgentRunner.observeRequestCommitsForTest(id -> {
            if (id.equals(convo.id)) hold.hold();
        }));
        var ended = new CountDownLatch(1);
        var stop = new AtomicReference<Http.Response>();
        var errors = EventLogger.captureMatchingForTest(
                e -> "ERROR".equals(e.level()) && convo.agent.name.equals(e.agentId()), _ -> {
                    AgentRunner.runStreaming(convo.agent, convo.id, "web", "admin", "A", new AtomicBoolean(),
                            endingOn(ended), null, files.stream().map(Staged::input).toList());
                    hold.awaitReached();
                    stop.set(POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}"));
                    hold.release();
                    awaitQuietly(ended);
                    awaitIdle(convo);
                });
        assertBody(stopped(), stop.get());
        assertEquals(0, ended.getCount(), "the stopped turn ends");
        return errors.stream().map(EventLogger.Captured::message).toList();
    }

    /** The text, then the file names, of each request the Queue panel lists as interrupted. */
    private static List<List<String>> interrupted(Conversation convo) {
        return Tx.run(() -> InterruptedRequests.list(convo.id)).stream()
                .map(v -> concat(v.text(), v.attachmentNames())).toList();
    }

    /** The text, then the attachments' ids, of each request saved in {@code convo}, oldest first. */
    private static List<List<String>> requestRows(Conversation convo) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id", convo.id,
                    MessageRole.USER.value).fetch();
            return rows.stream().map(row -> {
                List<MessageAttachment> files = MessageAttachment.find("message = ?1 ORDER BY id", row).fetch();
                return concat(row.content, files.stream().map(a -> a.uuid).toList());
            }).toList();
        });
    }

    private static JsonObject stopped() {
        var stopped = new JsonObject();
        stopped.addProperty("stopped", true);
        return stopped;
    }

    /** {@code modelProvider} names no configured provider: a turn that runs fails before reaching any model. */
    private Agent agent() {
        var name = "jf891-" + UUID.randomUUID().toString().substring(0, 8);
        agents.add(name);
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "jf891-no-provider";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            return agent;
        });
    }

    private Conversation conversation(Agent agent) {
        return conversation(agent, "web", "admin");
    }

    private Conversation conversation(Agent agent, String channelType, String peerId) {
        var convo = Tx.run(() -> {
            var c = new Conversation();
            c.agent = Agent.findById(agent.id);
            c.channelType = channelType;
            c.peerId = peerId;
            c.save();
            return c;
        });
        conversations.add(convo.id);
        return convo;
    }

    /**
     * Queues "B", on {@code channelType} from {@code peerId} with {@code file}, behind {@code running}, hands it the
     * conversation, has the operator's Stop take the conversation from it before its turn starts, then runs that turn,
     * whose save the stop refuses, to its end.
     */
    private void stopTheHandedRequestBeforeItsSave(Conversation convo, QueuedMessage running, String channelType,
                                                   String peerId, Staged file) throws InterruptedException {
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, running, new AtomicBoolean());
        var ended = new CountDownLatch(1);
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", channelType, peerId, convo.agent,
                false, List.of(file.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { },
                ended::countDown))));
        var handed = ConversationQueue.drain(convo.id, generation);
        var handedGeneration = ConversationQueue.currentGeneration(convo.id);
        assertBody(stopped(), POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}"));

        QueueDrainOrchestrator.runOwned(convo.id, handedGeneration, handed);

        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        awaitIdle(convo);
    }

    /** A file a channel's downloader staged for a message, written straight into the agent's staging folder. */
    private static Staged downloaded(Agent agent, String filename) {
        var id = UUID.randomUUID().toString();
        var contents = "contents of " + filename;
        try {
            var dir = AgentService.acquireWorkspacePath(agent.name, "attachments/staging");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(id + ".txt"), contents);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Staged(new AttachmentService.Input(id, filename, "text/plain", contents.length(),
                MessageAttachment.KIND_FILE), sentOf(id));
    }

    /** A conversation of {@code agent}'s that was deleted. */
    private Conversation gone(Agent agent) {
        var convo = conversation(agent);
        assertIsOk(DELETE("/api/conversations/" + convo.id));
        return convo;
    }

    /** One of {@code agent}'s conversations, running a request and holding one waiting, each with a staged file. */
    private Busy busy(Agent agent) {
        var convo = conversation(agent);
        var running = upload(convo, "running.txt");
        var waiting = upload(convo, "waiting.txt");
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "running", running.input()),
                new AtomicBoolean()) >= 0);
        assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, "waiting", waiting.input())));
        return new Busy(convo, running, waiting);
    }

    private Staged upload(Conversation convo, String filename) {
        return upload(convo.agent, filename);
    }

    /** A file staged through Chat's upload route, as the page stages one ahead of its send. */
    private Staged upload(Agent agent, String filename) {
        var params = new HashMap<String, String>();
        params.put("agentId", String.valueOf(agent.id));
        var files = new HashMap<String, File>();
        files.put("files", file(filename));
        var response = POST("/api/chat/upload", params, files);
        assertIsOk(response);
        var sent = JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("files")
                .get(0).getAsJsonObject();
        return new Staged(new AttachmentService.Input(sent.get("attachmentId").getAsString(),
                sent.get("originalFilename").getAsString(), sent.get("mimeType").getAsString(),
                sent.get("sizeBytes").getAsLong(), sent.get("kind").getAsString()), sent);
    }

    /** A file on disk, outside any workspace, for a request to upload. */
    private File file(String filename) {
        try {
            var dir = Files.createTempDirectory("jf891-upload");
            uploads.add(dir);
            var file = dir.resolve(filename);
            Files.writeString(file, "contents of " + filename);
            return file.toFile();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** An app whose manifest designates {@code agent}. */
    private String app(Agent agent) throws IOException {
        var slug = "jf1012-" + UUID.randomUUID().toString().substring(0, 8);
        var dir = Play.getFile("public/apps").toPath().resolve(slug);
        Files.createDirectories(dir);
        apps.add(dir);
        Files.writeString(dir.resolve("app.json"),
                "{\"name\": \"JF-1012\", \"version\": \"1.0.0\", \"agent\": \"" + agent.id + "\"}");
        return slug;
    }

    /** {@code message} and {@code file} sent to the app {@code slug}'s invoke from the app's own page. */
    private static Http.Response invoke(String slug, String message, File file) {
        var request = newRequest();
        request.headers.put("referer", new Http.Header("referer", "http://localhost/apps/" + slug + "/"));
        request.headers.put("sec-fetch-site", new Http.Header("sec-fetch-site", "same-origin"));
        return POST(request, "/api/apps/" + slug + "/invoke", Map.of("message", message), Map.of("files", file));
    }

    /** A staged entry no delete can take: a directory holding a file, under the name a staged file would have. */
    private static Staged stuck(Conversation convo) {
        var id = UUID.randomUUID().toString();
        try {
            var dir = AgentService.acquireWorkspacePath(convo.agent.name, "attachments/staging").resolve(id + ".txt");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("inside.txt"), "keeps the directory from being deleted");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Staged(new AttachmentService.Input(id, "stuck.txt", "text/plain", 1, MessageAttachment.KIND_FILE),
                sentOf(id));
    }

    /** An upload the request names that is not in the folder: the save of the request's row throws on it. */
    private static Staged unstaged(String id) {
        return new Staged(new AttachmentService.Input(id, "file.txt", "text/plain", 3, MessageAttachment.KIND_FILE),
                sentOf(id));
    }

    private static JsonObject sentOf(String attachmentId) {
        var sent = new JsonObject();
        sent.addProperty("attachmentId", attachmentId);
        sent.addProperty("originalFilename", "file.txt");
        sent.addProperty("mimeType", "text/plain");
        sent.addProperty("sizeBytes", 3);
        sent.addProperty("kind", MessageAttachment.KIND_FILE);
        return sent;
    }

    private static List<EventLogger.Captured> warningsFor(Conversation convo, Runnable body) {
        return EventLogger.captureMatchingForTest(
                e -> "WARN".equals(e.level()) && convo.agent.name.equals(e.agentId()), _ -> body.run());
    }

    /**
     * Whether {@code convo} was deleted, as the operator deletes one, by the first of its turns to come to save its
     * request, once that turn has found it and holds its queue.
     */
    private AtomicBoolean deletedBeforeItsRequestIsSaved(Conversation convo) {
        var deleted = new AtomicBoolean();
        observers.add(AgentRunner.observeRequestSavesForTest(id -> {
            if (id.equals(convo.id) && deleted.compareAndSet(false, true)) {
                Tx.run(() -> ConversationService.deleteByIds(List.of(id)));
            }
        }));
        return deleted;
    }

    /**
     * The id of the conversation an invoke of the app {@code slug} ran in, once {@link #deletedBeforeItsRequestIsSaved}'s
     * point deleted it; null until then.
     */
    private AtomicReference<@Nullable Long> appConversationDeletedBeforeItsRequestIsSaved(String slug) {
        var deleted = new AtomicReference<@Nullable Long>();
        observers.add(AgentRunner.observeRequestSavesForTest(id -> {
            boolean ours = Tx.run(() -> {
                Conversation convo = Conversation.findById(id);
                return convo != null && "app".equals(convo.channelType) && slug.equals(convo.peerId);
            });
            if (ours && deleted.compareAndSet(null, id)) Tx.run(() -> ConversationService.deleteByIds(List.of(id)));
        }));
        return deleted;
    }

    /**
     * {@code body} POSTed to {@code path} over a real connection to this JVM's test server by a JSON caller signed in as
     * the operator: a test request receives what the action throws, where this caller gets what Play answers it with.
     */
    private static Answer postOverHttp(String path, String body) throws IOException, InterruptedException {
        var base = "http://127.0.0.1:" + Play.configuration.getProperty("http.port");
        try (var client = HttpClient.newHttpClient()) {
            var login = client.send(jsonPost(base + "/api/auth/login",
                    "{\"username\": \"admin\", \"password\": \"changeme\"}", null), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, login.statusCode(), login.body());
            // The session cookie is Secure, which the JDK's cookie store withholds from a plain http connection.
            var session = login.headers().allValues("Set-Cookie").stream()
                    .flatMap(header -> HttpCookie.parse(header).stream())
                    .filter(cookie -> "PLAY_SESSION".equals(cookie.getName()))
                    .findFirst().orElseThrow();
            var response = client.send(jsonPost(base + path, body, session), HttpResponse.BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.headers().firstValue("Content-Type").orElseThrow(),
                    JsonParser.parseString(response.body()));
        }
    }

    private static HttpRequest jsonPost(String url, String body, @Nullable HttpCookie session) {
        var request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (session != null) request.header("Cookie", session.getName() + "=" + session.getValue());
        return request.build();
    }

    /** What a caller of a route reads: the status, the content type and the body, a chat stream's as its frames. */
    private record Answer(int status, String contentType, Object body) {}

    /** {@code body} POSTed to {@code route} by a caller that asks for JSON, as the chat page's requests do. */
    private static Answer postAsJsonCaller(String route, String body) {
        var request = newRequest();
        request.headers.put("accept", new Http.Header("accept", "application/json"));
        // Play reads the format from the Accept header only as it creates the request.
        request.format = "json";
        var response = POST(request, route, "application/json", body);
        var content = getContent(response);
        return answer(response, "/api/chat/stream".equals(route) ? frames(content) : JsonParser.parseString(content));
    }

    private static Answer answer(Http.Response response, Object body) {
        return new Answer(response.status, response.contentType, body);
    }

    /** What {@code route} answers a JSON caller whose message names a conversation that does not exist. */
    private static Answer notFoundAnswer(String route) {
        // The chat stream has answered 200 by the time its turn finds the conversation gone.
        if ("/api/chat/stream".equals(route)) return new Answer(200, "text/event-stream", List.of(notFoundFrame()));
        var body = new JsonObject();
        body.addProperty("type", "NotFound");
        body.addProperty("message", "");
        return new Answer(404, "application/json", body);
    }

    /** The frame a chat stream ends on when its message's conversation does not exist. */
    private static JsonElement notFoundFrame() {
        var frame = new JsonObject();
        frame.addProperty("type", "error");
        frame.addProperty("content", """
                **What broke** — The message was not sent: its conversation was deleted.

                **What to check** — Nothing on your side. The conversation was deleted before the message was saved, \
                so the message and any files sent with it were not kept.

                **How to retry** — Send it again in another conversation.""");
        return frame;
    }

    /** Each {@code data:} frame of a chat stream's body, parsed. */
    private static List<JsonElement> frames(String body) {
        var frames = new ArrayList<JsonElement>();
        for (var event : body.split("\n\n")) {
            if (!event.isBlank()) frames.add(JsonParser.parseString(event.substring("data: ".length())));
        }
        return frames;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static QueuedMessage message(Conversation convo, String text, AttachmentService.Input... files) {
        return new QueuedMessage(text, "web", "admin", convo.agent, false, List.of(files));
    }

    private static String send(Conversation convo, String text, Staged... files) {
        var body = new JsonObject();
        body.addProperty("agentId", convo.agent.id);
        body.addProperty("conversationId", convo.id);
        body.addProperty("message", text);
        body.add("attachments", attachments(files));
        return body.toString();
    }

    /** A message sent from the chat page's empty New conversation, which names none. */
    private static String newChat(Agent agent, String text, Staged... files) {
        var body = new JsonObject();
        body.addProperty("agentId", agent.id);
        body.addProperty("message", text);
        body.add("attachments", attachments(files));
        return body.toString();
    }

    private static JsonArray attachments(Staged... files) {
        var attachments = new JsonArray();
        for (var file : files) attachments.add(file.sent());
        return attachments;
    }

    private static List<String> staged(Conversation convo) {
        return staged(convo.agent);
    }

    /** What the agent's staging folder holds, by name. */
    private static List<String> staged(Agent agent) {
        return files(AgentService.acquireWorkspacePath(agent.name, "attachments/staging"));
    }

    /** What {@code convo}'s own folder holds, by name: the files of the requests saved in it. */
    private static List<String> moved(Conversation convo) {
        return files(AgentService.acquireWorkspacePath(convo.agent.name, "attachments/" + convo.id));
    }

    private static List<String> files(Path dir) {
        if (!Files.isDirectory(dir)) return List.of();
        try (var files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> leaves(Staged... files) {
        return leaves(List.of(files));
    }

    private static List<String> leaves(Collection<Staged> files) {
        return files.stream().map(Staged::leaf).sorted().toList();
    }

    /** {@link ConversationQueue#stopListedRequest} for each of {@code generations}, in order. */
    private static List<Boolean> listed(Conversation convo, long... generations) {
        var out = new ArrayList<Boolean>();
        for (var generation : generations) out.add(ConversationQueue.stopListedRequest(convo.id, generation));
        return out;
    }

    private static List<String> waitingTexts(Conversation convo) {
        return QueueSnapshots.waiting(convo.id).stream().map(QueuedMessage::text).toList();
    }

    /** Until the turn on {@code convo} has released it, so its thread writes nothing once the test has ended. */
    private static void awaitIdle(Conversation convo) {
        AwaitFixture.awaitIdle(convo.id);
    }

    private static void assertBody(JsonObject expected, Http.Response response) {
        assertIsOk(response);
        assertEquals(expected, JsonParser.parseString(getContent(response)));
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
