import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.MessageAttachment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.AttachmentService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationQueue.Restored;
import services.EventLogger;
import services.Tx;
import slash.Commands;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * JF-792: a request that leaves the queue without running takes the files staged for it out of the agent's
 * {@code attachments/staging} folder, whichever way it was dropped; the files of the requests still waiting or running
 * stay where their turn finds them.
 */
class DroppedRequestUploadsTest extends FunctionalTest {

    private static final String QUEUE_FULL = "Not queued: 20 messages are waiting. Cancel or run one first.";

    private final List<Long> conversations = new ArrayList<>();
    private final List<String> agents = new ArrayList<>();
    private final List<Path> uploads = new ArrayList<>();

    /** A file staged for a request, under the name the folder holds it by. */
    private record Staged(AttachmentService.Input input, JsonObject sent) {
        String leaf() {
            return input.attachmentId() + ".txt";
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
        conversations.forEach(ConversationQueue::forgetForTest);
        agents.forEach(name -> deleteTree(AgentService.workspacePath(name)));
        uploads.forEach(DroppedRequestUploadsTest::deleteTree);
    }

    // ── Chat's Queue panel ──

    @Test
    void cancellingAWaitingRequestDeletesItsUploadsAndNoOtherRequestsFiles() {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        var b1 = upload(convo, "b1.txt");
        var b2 = upload(convo, "b2.txt");
        var c = upload(convo, "c.txt");
        busy(convo, "A", running);
        waits(convo, "B", b1, b2);
        waits(convo, "C", c);
        assertEquals(leaves(running, b1, b2, c), staged(convo));

        assertBody("{\"result\":\"done\"}", DELETE(queuePath(convo) + "/" + itemId(convo, "B")));

        assertEquals(leaves(running, c), staged(convo));
        assertEquals(List.of("C"), waitingTexts(convo));
    }

    @Test
    void clearAllDeletesTheUploadsOfEveryWaitingRequestAPausedOneIncludedAndKeepsTheRunningOnes() {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var c = upload(convo, "c.txt");
        busy(convo, "A", running);
        waits(convo, "B", b);
        waits(convo, "C", c);
        ConversationQueue.setPaused(convo.id, itemId(convo, "C"), true);

        assertBody("{\"changed\":2}", DELETE(queuePath(convo)));

        assertEquals(leaves(running), staged(convo));
        assertEquals(List.of(), waitingTexts(convo));
    }

    // ── A Chat send at the limit (D6) ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/chat/turn", "/api/chat/send"})
    void aChatSendRefusedWithTwentyWaitingDeletesItsOwnUploadsOnly(String route) {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        var first = upload(convo, "first.txt");
        busy(convo, "A", running);
        waits(convo, "Msg 1", first);
        for (int i = 2; i <= 20; i++) waits(convo, "Msg " + i);
        var refused1 = upload(convo, "refused-1.txt");
        var refused2 = upload(convo, "refused-2.txt");

        var response = POST(route, "application/json", send(convo, "one more", refused1, refused2));

        assertError(409, "queue_full", QUEUE_FULL, response);
        assertEquals(leaves(running, first), staged(convo));
        assertEquals(20, waitingTexts(convo).size());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/chat/turn", "/api/chat/send"})
    void aChatSendWithNineteenWaitingQueuesAndKeepsItsUploadsForItsTurn(String route) {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        busy(convo, "A", running);
        for (int i = 1; i <= 19; i++) waits(convo, "Msg " + i);
        var sent = upload(convo, "sent.txt");

        var response = POST(route, "application/json", send(convo, "the twentieth", sent));

        assertBody(queuedAnswer(route, convo, 20), response);
        assertEquals(leaves(running, sent), staged(convo));
        var last = QueueSnapshots.waiting(convo.id).getLast();
        assertEquals("the twentieth", last.text());
        assertEquals(List.of(sent.input()), last.attachments());
    }

    // ── /queue clear ──

    @Test
    void queueClearInChatDeletesTheUploadsOfEveryRequestItDrops() {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var c = upload(convo, "c.txt");
        busy(convo, "A", running);
        waits(convo, "B", b);
        waits(convo, "C", c);

        var response = POST("/api/chat/send", "application/json", send(convo, "/queue clear"));

        assertIsOk(response);
        assertEquals("Dropped 2 waiting messages.",
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("response").getAsString());
        assertEquals(leaves(running), staged(convo));
    }

    @Test
    void aGroupMembersQueueClearDeletesTheUploadsOfTheirOwnMessagesOnly() {
        var group = "-1001234567";
        var convo = seed("telegram", group);
        var running = stageAsChannel(convo);
        var adaOne = stageAsChannel(convo);
        var beaTwo = stageAsChannel(convo);
        var adaThree = stageAsChannel(convo);
        as("B", () -> busy(convo, "bea running", running));
        as("A", () -> waits(convo, "ada one", adaOne));
        as("B", () -> waits(convo, "bea two", beaTwo));
        as("A", () -> waits(convo, "ada three", adaThree));

        var reply = DangerousActionGate.withSender("A", () -> Commands.execute(Commands.Command.QUEUE, convo.agent,
                "telegram", group, convo, "clear", false).responseText());

        assertEquals("Dropped 2 waiting messages.", reply);
        assertEquals(leaves(running, beaTwo), staged(convo));
        assertEquals(List.of("bea two"), waitingTexts(convo));
    }

    // ── A full Telegram, Slack or WhatsApp line (JF-245) ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"telegram", "slack", "whatsapp"})
    void aFullChannelLineDropsItsOldestMessageWithItsUploads(String channel) {
        var convo = seed(channel, "peer-792");
        var running = stageAsChannel(convo);
        busy(convo, "running", running);
        var waiting = new ArrayList<Staged>();
        for (int i = 1; i <= 20; i++) {
            var file = stageAsChannel(convo);
            waiting.add(file);
            waits(convo, "Msg " + i, file);
        }
        assertEquals(leaves(running, waiting), staged(convo), "twenty may wait: nothing is dropped yet");

        var newest = stageAsChannel(convo);
        waits(convo, "Msg 21", newest);

        var kept = new ArrayList<>(waiting.subList(1, 20));
        kept.add(running);
        kept.add(newest);
        assertEquals(leaves(kept), staged(convo));
        assertEquals("Msg 2", waitingTexts(convo).getFirst());
    }

    @Test
    void aRestartAtAChannelLinesLimitKeepsEveryRestoredMessageWithItsUploads() {
        var convo = seed("telegram", "peer-792");
        var restored = new ArrayList<Restored>();
        var files = new ArrayList<Staged>();
        for (int i = 1; i <= 21; i++) {
            var file = stageAsChannel(convo);
            files.add(file);
            restored.add(new Restored(message(convo, "R" + i, file), false, Instant.parse("2026-12-07T09:38:26Z")));
        }

        var started = ConversationQueue.tryAcquireRestoredLine(convo.id, "telegram", restored);

        assertEquals("R1", started.message().text(), "the first runs");
        assertEquals(leaves(files), staged(convo), "twenty may wait: nothing is dropped");
        assertEquals(IntStream.rangeClosed(2, 21).mapToObj(i -> "R" + i).toList(), waitingTexts(convo));
    }

    @Test
    void aRestartOverAChannelLinesLimitDropsTheOldestRestoredMessageWithItsUploads() {
        var convo = seed("telegram", "peer-792");
        var restored = new ArrayList<Restored>();
        var files = new ArrayList<Staged>();
        for (int i = 1; i <= 22; i++) {
            var file = stageAsChannel(convo);
            files.add(file);
            restored.add(new Restored(message(convo, "R" + i, file), false, Instant.parse("2026-12-07T09:38:26Z")));
        }

        var started = ConversationQueue.tryAcquireRestoredLine(convo.id, "telegram", restored);

        assertEquals("R1", started.message().text(), "the first runs");
        var kept = new ArrayList<>(files);
        kept.remove(1);
        assertEquals(leaves(kept), staged(convo), "R2, the oldest waiting past the limit, goes with its file");
        assertEquals("R3", waitingTexts(convo).getFirst());
    }

    // ── Voice, and a deleted conversation ──

    @Test
    void aVoiceStopDropsTheWaitingUtterancesWithTheirAudio() {
        var convo = seed("voice", "admin");
        var running = stageAsChannel(convo);
        var next = stageAsChannel(convo);
        busy(convo, "A", running);
        waits(convo, "B", next);

        assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "voice"));

        assertEquals(leaves(running), staged(convo));
    }

    @Test
    void aBargeInDropsTheReplacedUtteranceWithItsAudio() {
        var convo = seed("voice", "admin");
        var running = stageAsChannel(convo);
        var replaced = stageAsChannel(convo);
        var other = stageAsChannel(convo);
        busy(convo, "A", running);
        var flag = new AtomicBoolean();
        var waiter = new ConversationQueue.Waiter(flag, _ -> { }, () -> { });
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", "voice", "admin", convo.agent, false,
                List.of(replaced.input()), waiter)));
        waits(convo, "C", other);

        assertTrue(ConversationQueue.dropWaiting(convo.id, flag));

        assertEquals(leaves(running, other), staged(convo));
    }

    @Test
    void deletingTheConversationDeletesTheUploadsOfItsWaitingRequests() {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var c = upload(convo, "c.txt");
        busy(convo, "A", running);
        waits(convo, "B", b);
        waits(convo, "C", c);
        ConversationQueue.setPaused(convo.id, itemId(convo, "C"), true);

        assertIsOk(DELETE("/api/conversations/" + convo.id));

        assertEquals(leaves(running), stagedOnceItHolds(convo, leaves(running)));
    }

    // ── A request that runs ──

    @Test
    void aRequestHandedOnToRunKeepsItsUploadsForItsTurn() {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var c = upload(convo, "c.txt");
        busy(convo, "A", running);
        waits(convo, "B", b);
        waits(convo, "C", c);

        var handed = ConversationQueue.drain(convo.id);

        assertEquals(List.of("B"), handed.stream().map(QueuedMessage::text).toList());
        assertEquals(List.of(b.input()), handed.getFirst().attachments());
        assertEquals(leaves(running, b, c), staged(convo));
    }

    @Test
    void droppingARequestWhoseUploadIsAlreadyGoneLeavesTheOtherFilesAlone() {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        busy(convo, "A", running);
        waits(convo, "B");
        var gone = new AttachmentService.Input(UUID.randomUUID().toString(), "gone.txt", "text/plain", 3,
                MessageAttachment.KIND_FILE);
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("C", "web", "admin", convo.agent,
                List.of(gone))));

        assertBody("{\"changed\":2}", DELETE(queuePath(convo)));

        assertEquals(leaves(running), staged(convo));
    }

    @Test
    void aRequestHandedOnWhoseConversationIsGoneBeforeItRunsDeletesItsUploads() throws InterruptedException {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        var b = upload(convo, "b.txt");
        var generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, "A", running),
                new AtomicBoolean());
        var ended = new CountDownLatch(1);
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("B", "web", "admin", convo.agent, false,
                List.of(b.input()), new ConversationQueue.Waiter(new AtomicBoolean(), _ -> { }, ended::countDown))));
        var handed = ConversationQueue.drain(convo.id, generation);
        Tx.run(() -> JPA.em().createQuery("DELETE FROM Conversation c WHERE c.id = :id")
                .setParameter("id", convo.id).executeUpdate());

        QueueDrainOrchestrator.runOwned(convo.id, generation, handed);

        assertTrue(ended.await(10, TimeUnit.SECONDS), "B's sender learns its turn ended");
        assertEquals(leaves(running), staged(convo));
    }

    // ── A file that cannot be deleted ──

    @Test
    void aStagedFileThatCannotBeDeletedIsReportedAndTheClearStillTakesEveryOtherFileAndEndsEveryWaiter() {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        var stuck = stuck(convo);
        var c = upload(convo, "c.txt");
        busy(convo, "A", running);
        // The folder lists in hash order: with nine beside it, a delete loop that stops at the stuck one leaves some of
        // them nine times in ten.
        var bFiles = new ArrayList<Staged>();
        for (int i = 0; i < 9; i++) bFiles.add(stageAsChannel(convo));
        bFiles.add(4, stuck);
        waits(convo, "B", bFiles.toArray(Staged[]::new));
        var cCancel = new AtomicBoolean();
        var cEnded = new AtomicInteger();
        assertFalse(ConversationQueue.tryAcquire(convo.id, new QueuedMessage("C", "web", "admin", convo.agent, false,
                List.of(c.input()), new ConversationQueue.Waiter(cCancel, _ -> { }, cEnded::incrementAndGet))));

        var warnings = warningsFor(convo, () -> assertBody("{\"changed\":2}", DELETE(queuePath(convo))));

        assertEquals(leaves(running, stuck), staged(convo));
        assertEquals(List.of(couldNotDelete(convo, stuck)), warnings);
        assertTrue(cCancel.get(), "C's sender learns it was dropped");
        assertEquals(1, cEnded.get());
    }

    @Test
    void aRefusedChatSendWhoseFileCannotBeDeletedStillAnswersQueueFull() {
        var convo = seed("web", "admin");
        var running = upload(convo, "running.txt");
        busy(convo, "A", running);
        for (int i = 1; i <= 20; i++) waits(convo, "Msg " + i);
        var stuck = stuck(convo);
        var loose = upload(convo, "loose.txt");
        var response = new AtomicReference<Http.Response>();

        var warnings = warningsFor(convo,
                () -> response.set(POST("/api/chat/turn", "application/json", send(convo, "one more", stuck, loose))));

        assertError(409, "queue_full", QUEUE_FULL, response.get());
        assertEquals(leaves(running, stuck), staged(convo));
        assertEquals(List.of(couldNotDelete(convo, stuck)), warnings);
    }

    // ── helpers ──

    /** {@code modelProvider} names no configured provider: a request handed on fails before reaching any model. */
    private Conversation seed(String channelType, String peerId) {
        var name = "jf792-" + UUID.randomUUID().toString().substring(0, 8);
        agents.add(name);
        var convo = Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "jf792-no-provider";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var c = new Conversation();
            c.agent = agent;
            c.channelType = channelType;
            c.peerId = peerId;
            c.save();
            return c;
        });
        conversations.add(convo.id);
        return convo;
    }

    /** A file staged through Chat's upload route, as the page stages one ahead of its send. */
    private Staged upload(Conversation convo, String filename) {
        try {
            var dir = Files.createTempDirectory("jf792-upload");
            uploads.add(dir);
            var file = dir.resolve(filename);
            Files.writeString(file, "contents of " + filename);
            var params = new HashMap<String, String>();
            params.put("agentId", String.valueOf(convo.agent.id));
            var files = new HashMap<String, File>();
            files.put("files", file.toFile());
            var response = POST("/api/chat/upload", params, files);
            assertIsOk(response);
            var sent = JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("files")
                    .get(0).getAsJsonObject();
            return new Staged(new AttachmentService.Input(sent.get("attachmentId").getAsString(),
                    sent.get("originalFilename").getAsString(), sent.get("mimeType").getAsString(),
                    sent.get("sizeBytes").getAsLong(), sent.get("kind").getAsString()), sent);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A file staged as the Telegram, Slack and WhatsApp downloaders and the voice overlay stage one. */
    private static Staged stageAsChannel(Conversation convo) {
        var id = UUID.randomUUID().toString();
        var bytes = ("inbound " + id).getBytes(StandardCharsets.UTF_8);
        try {
            var dir = AgentService.acquireWorkspacePath(convo.agent.name, "attachments/staging");
            Files.createDirectories(dir);
            Files.write(dir.resolve(id + ".txt"), bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Staged(new AttachmentService.Input(id, "inbound.txt", "text/plain", bytes.length,
                MessageAttachment.KIND_FILE), new JsonObject());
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
        var input = new AttachmentService.Input(id, "stuck.txt", "text/plain", 1, MessageAttachment.KIND_FILE);
        var sent = new JsonObject();
        sent.addProperty("attachmentId", input.attachmentId());
        sent.addProperty("originalFilename", input.originalFilename());
        sent.addProperty("mimeType", input.mimeType());
        sent.addProperty("sizeBytes", input.sizeBytes());
        sent.addProperty("kind", input.kind());
        return new Staged(input, sent);
    }

    /** The warnings logged for the conversation's agent while {@code body} runs, on whichever thread logs them. */
    private static List<EventLogger.Captured> warningsFor(Conversation convo, Runnable body) {
        return EventLogger.captureMatchingForTest(
                e -> "WARN".equals(e.level()) && convo.agent.name.equals(e.agentId()), _ -> body.run());
    }

    private static EventLogger.Captured couldNotDelete(Conversation convo, Staged stuck) {
        return new EventLogger.Captured("WARN", "queue", convo.agent.name, convo.channelType,
                "Could not delete the staged files of a message that will not run: " + stuck.leaf()
                        + " (DirectoryNotEmptyException)", null);
    }

    private static QueuedMessage message(Conversation convo, String text, Staged... files) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent, false,
                Stream.of(files).map(Staged::input).toList());
    }

    /** {@code text} takes the conversation as a running turn does, on a flag the test holds. */
    private static void busy(Conversation convo, String text, Staged... files) {
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, message(convo, text, files), new AtomicBoolean()) >= 0);
    }

    private static void waits(Conversation convo, String text, Staged... files) {
        assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, text, files)), text + " waits");
    }

    private static void as(String sender, Runnable body) {
        DangerousActionGate.withSender(sender, () -> {
            body.run();
            return null;
        });
    }

    private static String send(Conversation convo, String text, Staged... files) {
        var body = new JsonObject();
        body.addProperty("agentId", convo.agent.id);
        body.addProperty("conversationId", convo.id);
        body.addProperty("message", text);
        var attachments = new JsonArray();
        for (var file : files) attachments.add(file.sent());
        if (files.length > 0) body.add("attachments", attachments);
        return body.toString();
    }

    /** What the agent's staging folder holds, by name. */
    private static List<String> staged(Conversation convo) {
        var dir = AgentService.acquireWorkspacePath(convo.agent.name, "attachments/staging");
        if (!Files.isDirectory(dir)) return List.of();
        try (var files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * {@link #staged} once it equals {@code expected}, or as it stands after ten seconds, for files deleted off the
     * caller's thread.
     */
    private static List<String> stagedOnceItHolds(Conversation convo, List<String> expected) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var now = staged(convo);
        while (!now.equals(expected) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                break;
            }
            now = staged(convo);
        }
        return now;
    }

    private static List<String> leaves(Staged... files) {
        return leaves(List.of(files));
    }

    private static List<String> leaves(Staged running, Collection<Staged> others) {
        var all = new ArrayList<>(others);
        all.add(running);
        return leaves(all);
    }

    private static List<String> leaves(Collection<Staged> files) {
        return files.stream().map(Staged::leaf).sorted().toList();
    }

    private static List<String> waitingTexts(Conversation convo) {
        return QueueSnapshots.waiting(convo.id).stream().map(QueuedMessage::text).toList();
    }

    private static long itemId(Conversation convo, String text) {
        return ConversationQueue.snapshot(convo.id, convo.channelType).pending().stream()
                .filter(p -> p.text().equals(text)).findFirst().orElseThrow().id();
    }

    private static String queuePath(Conversation convo) {
        return "/api/conversations/" + convo.id + "/queue";
    }

    /** What {@code route} answers a send that waits at {@code position} behind the running turn. */
    private static String queuedAnswer(String route, Conversation convo, int position) {
        var answer = new JsonObject();
        answer.addProperty("conversationId", convo.id);
        switch (route) {
            case "/api/chat/turn" -> {
                answer.addProperty("status", "queued");
                answer.addProperty("position", position);
            }
            case "/api/chat/send" -> {
                answer.addProperty("response", "Your message has been queued and will be processed shortly.");
                answer.addProperty("agentId", convo.agent.id);
                answer.addProperty("agentName", convo.agent.name);
            }
            default -> throw new IllegalArgumentException(route);
        }
        return answer.toString();
    }

    private static void assertBody(String expected, Http.Response response) {
        assertIsOk(response);
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(getContent(response)));
    }

    private static void assertError(int status, String code, String message, Http.Response response) {
        assertStatus(status, response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(code, body.get("code").getAsString());
        assertEquals(message, body.get("message").getAsString());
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
