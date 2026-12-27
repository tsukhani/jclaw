import agents.ToolContext;
import agents.ToolImages;
import jobs.VoiceConversationSweepJob;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import play.mvc.Http.Cookie;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.AppClock;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * JF-848: an image a tool saved goes when the conversation whose turn saved it is deleted, by every route that deletes
 * one, and at no other time. JF-865: one saved after its conversation was deleted is not kept. JF-944: nor are the
 * folders it made, a deleted agent's workspace among them.
 */
class ToolImageConversationDeletionTest extends FunctionalTest {

    /** A distinct millisecond for each screenshot, so two never share a name. */
    private static final AtomicLong SHOT_TIME = new AtomicLong(1_700_000_000_000L);

    private static final int RACED_IMAGES = 300;
    private static final int RACED_DELETES = 40;
    private static final int RACED_DELETE_FILES = 300;
    private static final Duration SHORT_WAIT = Duration.ofMillis(50);

    private final List<String> agentNames = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @AfterEach
    void deleteWorkspaces() throws IOException {
        ToolImages.failNameChecksForTest(false);
        for (var name : agentNames) deleteTree(AgentService.workspacePath(name));
    }

    @Test
    void deletingAConversationDeletesItsImagesAndNothingElse() throws IOException {
        var agent = agent();
        var deleted = conversation(agent, "web");
        var kept = conversation(agent, "web");
        savedImage(agent, deleted);
        screenshot(agent, deleted);
        var keptImage = savedImage(agent, kept);
        var keptShot = screenshot(agent, kept);
        var noConversation = savedImage(agent, null);
        var workspace = AgentService.workspacePath(agent.name);
        Files.writeString(workspace.resolve(ToolImages.FOLDER).resolve("notes.txt"), "the agent's own");
        Files.writeString(workspace.resolve("screenshot-1700000000000.png"), "a file at the workspace's top");

        assertIsOk(DELETE("/api/conversations/" + deleted));

        assertEquals(sorted(List.of(keptImage, keptShot, noConversation, ToolImages.FOLDER + "/notes.txt")),
                filesIn(agent));
        assertEquals("a file at the workspace's top",
                Files.readString(workspace.resolve("screenshot-1700000000000.png")));
    }

    @Test
    void aBulkDeleteDeletesTheImagesOfEveryConversationItDeletes() throws IOException {
        var first = agent();
        var second = agent();
        var one = conversation(first, "web");
        var two = conversation(second, "telegram");
        var kept = conversation(first, "web");
        savedImage(first, one);
        screenshot(second, two);
        var keptImage = savedImage(first, kept);

        var response = deleteWithJsonBody("/api/conversations", "{\"ids\": [%d, %d]}".formatted(one, two));

        assertIsOk(response);
        assertEquals("{\"deleted\":2}", getContent(response));
        assertEquals(List.of(keptImage), filesIn(first));
        assertEquals(List.of(), filesIn(second));
    }

    @Test
    void deletingAConversationDeletesTheImagesOfTheSubagentConversationsUnderIt() throws IOException {
        var root = agent();
        var subagent = subagentOf(root);
        var parent = conversation(root, "web");
        var child = childConversation(subagent, parent);
        var kept = conversation(root, "web");
        savedImage(root, parent);
        savedImage(subagent, child);
        var keptImage = savedImage(root, kept);
        assertEquals(3, filesIn(root).size(), "a subagent saves in its root agent's workspace");

        assertIsOk(DELETE("/api/conversations/" + parent));

        assertEquals(List.of(keptImage), filesIn(root));
    }

    @Test
    void deletingAnAgentDeletesTheImagesOfAnotherAgentsConversationItTakesAndKeepsThatAgentsOwn() throws IOException {
        var deleted = agent();
        var other = agent();
        var parent = conversation(deleted, "web");
        var handOff = childConversation(other, parent);
        var othersOwn = conversation(other, "web");
        savedImage(deleted, parent);
        savedImage(other, handOff);
        var keptImage = savedImage(other, othersOwn);

        assertIsOk(DELETE("/api/agents/" + deleted.id));

        assertFalse(Files.exists(AgentService.workspacePath(deleted.name)));
        assertEquals(0L, (long) Tx.run(() -> Conversation.count("id = ?1", handOff)),
                "the hand-off's conversation goes with the one above it");
        assertEquals(List.of(keptImage), filesIn(other));
    }

    @Test
    void anImageOfAConversationThatStillExistsIsKeptHoweverOld() throws IOException {
        var agent = agent();
        var deleted = conversation(agent, "web");
        var live = conversation(agent, "web");
        savedImage(agent, deleted);
        var old = savedImage(agent, live);
        var oldFile = AgentService.workspacePath(agent.name).resolve(old);
        Files.setLastModifiedTime(oldFile, FileTime.from(Instant.parse("2000-01-01T00:00:00Z")));

        assertIsOk(DELETE("/api/conversations/" + deleted));

        assertEquals(List.of(old), filesIn(agent));
        assertEquals(FileTime.from(Instant.parse("2000-01-01T00:00:00Z")), Files.getLastModifiedTime(oldFile));
    }

    @Test
    void aDeleteThatRollsBackKeepsTheImages() throws IOException {
        var agent = agent();
        var conversation = conversation(agent, "web");
        var image = savedImage(agent, conversation);

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            ConversationService.deleteByIds(List.of(conversation));
            throw new IllegalStateException("rolled back");
        }));

        assertEquals("rolled back", thrown.getMessage());
        assertEquals(1L, (long) Tx.run(() -> Conversation.count("id = ?1", conversation)));
        assertEquals(List.of(image), filesIn(agent));
    }

    @Test
    void theVoiceSweepDeletesTheImagesOfTheConversationsItDeletes() throws IOException {
        var agent = agent();
        var voice = conversation(agent, ChannelType.VOICE.value);
        var web = conversation(agent, "web");
        savedImage(agent, voice);
        var keptImage = savedImage(agent, web);

        new VoiceConversationSweepJob().doJob();

        assertEquals(0L, (long) Tx.run(() -> Conversation.count("id = ?1", voice)));
        assertEquals(List.of(keptImage), filesIn(agent));
    }

    @Test
    void aLinkAtTheFolderKeepsTheDeleteOutOfWhereItLeadsAndIsLogged() throws IOException {
        var agent = agent();
        var conversation = conversation(agent, "web");
        var workspace = Files.createDirectories(AgentService.workspacePath(agent.name));
        var elsewhere = Files.createTempDirectory("jf848-");
        try {
            var outside = Files.writeString(elsewhere.resolve("shots-snap-1700000000000-1-c" + conversation + ".png"),
                    "outside");
            Files.createSymbolicLink(workspace.resolve(ToolImages.FOLDER), elsewhere);

            var events = EventLogger.captureForTest(() -> Tx.run(() -> ConversationService.deleteByIds(
                    List.of(conversation))));

            assertEquals(0L, (long) Tx.run(() -> Conversation.count("id = ?1", conversation)));
            assertEquals("outside", Files.readString(outside));
            assertEquals(1, events.stream().filter(e -> "WARN".equals(e.level()) && e.message().startsWith(
                    "The images of the deleted conversations were not deleted from " + agent.name + "/tool-images: "))
                    .count(), events.toString());
        } finally {
            Files.deleteIfExists(workspace.resolve(ToolImages.FOLDER));
            deleteTree(elsewhere);
        }
    }

    @Test
    void aFifoAtTheFolderLetsTheDeleteCompleteAtOnceAndIsLogged() throws Exception {
        var agent = agent();
        var conversation = conversation(agent, "web");
        var workspace = Files.createDirectories(AgentService.workspacePath(agent.name));
        var fifo = FifoFixture.make(workspace.resolve(ToolImages.FOLDER));

        var events = FifoFixture.withoutWaitingOn(fifo, () -> EventLogger.captureForTest(
                () -> Tx.run(() -> ConversationService.deleteByIds(List.of(conversation)))));

        assertEquals(0L, (long) Tx.run(() -> Conversation.count("id = ?1", conversation)));
        assertEquals(List.of("The images of the deleted conversations were not deleted from " + agent.name
                + "/tool-images: tool-images is not a folder"), events.stream()
                .filter(e -> "WARN".equals(e.level()) && e.message().startsWith("The images of the deleted"))
                .map(EventLogger.Captured::message).toList());
        assertTrue(FifoFixture.isFifo(fifo));
    }

    @Test
    void anImageSavedForAConversationAlreadyDeletedIsNotKeptWhileOneForAConversationStillThereIs()
            throws IOException {
        var agent = agent();
        var gone = conversation(agent, "web");
        var live = conversation(agent, "web");
        assertIsOk(DELETE("/api/conversations/" + gone));
        var png = ToolImagesTest.png(4, 3);

        var received = new AtomicReference<ToolImages.Received>();
        var events = EventLogger.captureForTest(() -> received.set(ToolContext.withConversation(gone,
                () -> ToolImages.save(agent, "shots-snap", png, "image/png"))));
        var kept = savedImage(agent, live);

        assertEquals(new ToolImages.Received(
                List.of("[Tool image could not be read: it could not be saved in your workspace]"), List.of()),
                received.get());
        assertEquals(List.of(kept), filesIn(agent));
        var warnings = events.stream().filter(e -> "WARN".equals(e.level())).map(EventLogger.Captured::message)
                .toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(Pattern.matches(Pattern.quote("A tool image could not be saved as " + ToolImages.FOLDER
                + "/shots-snap-") + "\\d{13}-\\d+" + Pattern.quote("-c" + gone + ".png: its conversation was deleted"),
                warnings.getFirst()), warnings.getFirst());
    }

    @Test
    void aScreenshotWrittenForAConversationAlreadyDeletedIsRefusedAndNotKept() throws IOException {
        var agent = agent();
        var gone = conversation(agent, "web");
        var file = ToolContext.withConversation(gone, ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/conversations/" + gone));
        var png = ToolImagesTest.png(4, 3);

        var refused = assertThrows(IOException.class, () -> ToolImages.write(agent.name, file, png));

        assertEquals("its conversation was deleted", refused.getMessage());
        var workspace = AgentService.workspacePath(agent.name);
        assertFalse(Files.exists(workspace.resolve(ToolImages.FOLDER)), "the refused write left the folder it made");
        assertTrue(Files.exists(workspace.resolve("AGENT.md")), "the agent is still there, and so is its workspace");
    }

    @Test
    void aRefusedScreenshotKeepsTheFolderItFoundInALiveAgentsWorkspace() throws IOException {
        var agent = agent();
        var folder = Files.createDirectory(AgentService.workspacePath(agent.name).resolve(ToolImages.FOLDER));
        var file = fileOfADeletedConversation(agent);

        assertRefused(agent.name, file);

        assertEquals(List.of(), filesIn(agent));
        assertTrue(Files.isDirectory(folder), "the write did not make this folder");
    }

    @Test
    void aRefusedScreenshotTakesBackTheWholeWorkspaceItMadeForALiveAgent() throws IOException {
        var agent = agent();
        var file = fileOfADeletedConversation(agent);
        deleteTree(folderNamed(agent.name));

        assertRefused(agent.name, file);

        assertFalse(Files.exists(folderNamed(agent.name)), "the refused write left the workspace it made");
    }

    @Test
    void aRefusedScreenshotKeepsTheEmptyWorkspaceItFoundOfALiveAgent() throws IOException {
        var agent = agent();
        var file = fileOfADeletedConversation(agent);
        var workspace = folderNamed(agent.name);
        deleteTree(workspace);
        Files.createDirectory(workspace);

        assertRefused(agent.name, file);

        assertTrue(Files.isDirectory(workspace), "the write did not make this workspace");
        try (var entries = Files.list(workspace)) {
            assertEquals(List.of(), entries.toList(), "the refused write left the folder it made");
        }
    }

    @Test
    void aRefusalWhoseFoldersCannotBeRemovedStillSaysWhyAndLogsOneWarning() throws IOException {
        var agent = agent();
        var file = ToolContext.withConversation(conversation(agent, "web"), ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/agents/" + agent.id));
        var workspace = folderNamed(agent.name);
        Files.createDirectories(workspace.resolve(ToolImages.FOLDER));
        try {
            Files.setPosixFilePermissions(workspace, PosixFilePermissions.fromString("r-xr-xr-x"));
            // chmod is a no-op for root, whose removal would succeed.
            Assumptions.assumeTrue(!Files.isWritable(workspace), "chmod r-x not effective; skipping");

            var events = EventLogger.captureForTest(() -> {
                try {
                    assertRefused(agent.name, file);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            assertEquals(List.of(), filesIn(agent));
            assertEquals(List.of(new EventLogger.Captured("WARN", "tool", agent.name, null,
                    "The folders of an image not kept were not all removed from " + agent.name + ": " + ToolImages.FOLDER,
                    null)), events);
        } finally {
            Files.setPosixFilePermissions(workspace, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void aRefusalWhoseAgentsNameCannotBeReadStillSaysWhyLogsOneWarningAndKeepsTheFoldersItFound() throws IOException {
        var agent = agent();
        var file = fileOfADeletedAgent(agent);
        var folder = Files.createDirectories(folderNamed(agent.name).resolve(ToolImages.FOLDER));

        var events = refusedWithTheNameUnread(agent.name, file);

        assertEquals(List.of(foldersKept(agent)), events);
        assertTrue(Files.isDirectory(folder), "the write did not make this folder, and nothing said it may go");
        assertEquals(List.of(), filesIn(agent));
    }

    @Test
    void aRefusalWhoseAgentsNameCannotBeReadTakesBackTheFolderItMadeAndKeepsTheWorkspaceItFound() throws IOException {
        var agent = agent();
        var file = fileOfADeletedAgent(agent);
        var workspace = Files.createDirectory(folderNamed(agent.name));

        var events = refusedWithTheNameUnread(agent.name, file);

        assertEquals(List.of(foldersKept(agent)), events);
        assertTrue(Files.isDirectory(workspace), "the write did not make this workspace, and nothing said it may go");
        try (var entries = Files.list(workspace)) {
            assertEquals(List.of(), entries.toList(), "the refused write left the folder it made");
        }
    }

    @Test
    void aRefusalTakesBackTheWholeWorkspaceItMadeWithoutReadingItsAgentsName() {
        var agent = agent();
        var file = fileOfADeletedAgent(agent);

        var events = refusedWithTheNameUnread(agent.name, file);

        assertEquals(List.of(), events);
        assertFalse(Files.exists(folderNamed(agent.name)), "the refused write left the workspace it made");
    }

    @Test
    void aScreenshotOfADeletedAgentIsRefusedAndMakesNoFolder() throws IOException {
        var agent = agent();
        var file = ToolContext.withConversation(conversation(agent, "web"), ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/agents/" + agent.id));

        assertRefused(agent.name, file);

        assertFalse(Files.exists(folderNamed(agent.name)), "the deleted agent's workspace was made again");
    }

    @Test
    void aScreenshotOfASubagentDeletedWithItsParentMakesNoFolderOfTheSubagentsName() throws IOException {
        var root = agent();
        var subagent = subagentOf(root);
        var file = ToolContext.withConversation(conversation(subagent, "subagent"), ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/agents/" + root.id));

        assertRefused(subagent.name, file);

        assertFalse(Files.exists(folderNamed(subagent.name)), "a workspace was made for the deleted subagent");
        assertFalse(Files.exists(folderNamed(root.name)), "the deleted root's workspace was made again");
    }

    /** What stays when the delete, done waiting for this write, removes the workspace with the write's file in it. */
    @Test
    void aRefusedScreenshotOfADeletedAgentTakesTheEmptyFoldersItFound() throws IOException {
        var agent = agent();
        var file = ToolContext.withConversation(conversation(agent, "web"), ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/agents/" + agent.id));
        Files.createDirectories(folderNamed(agent.name).resolve(ToolImages.FOLDER));

        assertRefused(agent.name, file);

        assertFalse(Files.exists(folderNamed(agent.name)), "the deleted agent's empty workspace stayed");
    }

    @Test
    void aRefusedScreenshotOfADeletedAgentLeavesAFolderThatStillHoldsAnotherFile() throws IOException {
        var agent = agent();
        var file = ToolContext.withConversation(conversation(agent, "web"), ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/agents/" + agent.id));
        var folder = Files.createDirectories(folderNamed(agent.name).resolve(ToolImages.FOLDER));
        Files.writeString(folder.resolve("other.png"), "another write's");

        assertRefused(agent.name, file);

        assertEquals(List.of(ToolImages.FOLDER + "/other.png"), filesIn(agent));
    }

    /** A refused write removes the folder it made, which must not be the one a write beside it is about to use. */
    @Test
    void imagesOfALiveConversationAreAllSavedBesideRefusedOnesInTheSameWorkspace() throws Exception {
        var agent = agent();
        var live = conversation(agent, "web");
        var refusedFile = fileOfADeletedConversation(agent);
        var workspace = AgentService.workspacePath(agent.name);
        var png = ToolImagesTest.png(4, 3);
        var stop = new AtomicBoolean();
        var refusals = new AtomicInteger();
        var refusing = Thread.ofPlatform().start(() -> {
            while (!stop.get()) {
                try {
                    ToolImages.write(agent.name, refusedFile, png);
                } catch (IOException _) {
                    refusals.incrementAndGet();
                }
            }
        });
        try {
            for (var i = 0; i < RACED_IMAGES; i++) {
                Files.delete(workspace.resolve(savedImage(agent, live)));
                try {
                    Files.delete(workspace.resolve(ToolImages.FOLDER));
                } catch (DirectoryNotEmptyException | NoSuchFileException _) {
                    // The other thread's file is in it, or that thread took it back.
                }
            }
        } finally {
            stop.set(true);
            refusing.join();
        }
        assertTrue(refusals.get() > 0, "no refused write ran beside the others");
    }

    /** A refused write takes its file and folders back while the delete is listing the same workspace to remove it. */
    @Test
    void anAgentDeleteRemovesTheWholeWorkspaceWhileAToolKeepsSavingImagesThere() throws Exception {
        var png = ToolImagesTest.png(4, 3);
        var left = new ArrayList<String>();
        var warnings = new ArrayList<String>();
        var refusals = new AtomicInteger();
        for (var round = 0; round < RACED_DELETES; round++) {
            var agent = agent();
            var conversation = conversation(agent, "web");
            var workspace = AgentService.workspacePath(agent.name);
            for (var i = 0; i < RACED_DELETE_FILES; i++) Files.writeString(workspace.resolve(i + ".txt"), "x");
            var stop = new AtomicBoolean();
            var tool = Thread.ofPlatform().start(() -> {
                while (!stop.get()) {
                    try {
                        screenshot(agent, conversation, png);
                    } catch (IOException _) {
                        refusals.incrementAndGet();
                    }
                }
            });
            try {
                EventLogger.captureForTest(() -> Tx.run(() -> AgentService.delete(Agent.findById(agent.id)))).stream()
                        .filter(event -> "WARN".equals(event.level()))
                        .forEach(event -> warnings.add(event.message()));
            } finally {
                stop.set(true);
                tool.join();
            }
            if (Files.exists(workspace)) left.add(agent.name);
        }
        assertEquals(List.of(), left, "deleted agents whose workspace stayed");
        assertEquals(List.of(), warnings);
        assertTrue(refusals.get() > 0, "no refused write ran beside a delete");
    }

    @Test
    void anAgentDeleteRemovesTheWorkspaceOnlyOnceAnImageWriteUnderWayThereEnds() throws Exception {
        var agent = agent();
        var workspace = AgentService.workspacePath(agent.name);
        var deleting = Thread.ofPlatform().unstarted(() -> Tx.run(() -> AgentService.delete(Agent.findById(agent.id))));

        whileAnImageWriteHolds(workspace, () -> {
            deleting.start();
            AwaitFixture.await().untilAsserted(() -> assertNull(Tx.run(() -> Agent.findById(agent.id))));
            AwaitFixture.await().untilAsserted(() -> assertEquals(Thread.State.TIMED_WAITING, deleting.getState()));
            assertTrue(Files.exists(workspace.resolve("AGENT.md")), "the workspace went from under the write");
        });
        deleting.join();

        assertFalse(Files.exists(workspace));
    }

    /** A write can be held for good, as by a FIFO swapped in at its folder, which must not hold the delete with it. */
    @Test
    void anAgentDeleteRemovesTheWorkspaceOfAnImageWriteThatNeverEnds() throws Exception {
        var agent = agent();
        var workspace = AgentService.workspacePath(agent.name);

        whileAnImageWriteHolds(workspace, () -> {
            var events = EventLogger.captureForTest(() -> ToolImages.callWithLockWaitForTest(SHORT_WAIT, () -> {
                Tx.run(() -> AgentService.delete(Agent.findById(agent.id)));
                return null;
            }));

            // Of its own category alone: the JVM's first agent delete also logs that it starts the memory store.
            assertEquals(List.of("INFO Agent deleted"), events.stream().filter(e -> "agent".equals(e.category()))
                    .map(e -> e.level() + " " + e.message()).toList());
            assertFalse(Files.exists(workspace));
        });
    }

    @Test
    void aScreenshotIsRefusedWhileAnotherImageWriteNeverEndsAndSavedOnceItHas() throws Exception {
        var agent = agent();
        var conversation = conversation(agent, "web");

        whileAnImageWriteHolds(AgentService.workspacePath(agent.name), () -> {
            var refused = assertThrows(IOException.class, () -> ToolImages.callWithLockWaitForTest(SHORT_WAIT,
                    () -> screenshot(agent, conversation)));

            assertEquals("the workspace stayed busy for too long", refused.getMessage());
            assertEquals(List.of(), filesIn(agent));
        });

        assertEquals(List.of(screenshot(agent, conversation)), filesIn(agent));
    }

    /** The check reads committed rows alone: it never joins a transaction the write's caller holds open. */
    @Test
    void aScreenshotOfAConversationItsCallerHasNotCommittedIsRefusedAndMakesNoFolder() {
        var agent = agent();

        Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(agent.id), "web", "peer").id;
            assertRefused(agent.name, ToolContext.withConversation(conversation, ToolImages::screenshotFile));
            return null;
        });

        assertFalse(Files.exists(AgentService.workspacePath(agent.name).resolve(ToolImages.FOLDER)));
    }

    @Test
    void anImageSavedBeforeItsAgentsDeleteCommitsGoesWithTheWorkspaceOnceItDoes() {
        var agent = agent();
        var conversation = conversation(agent, "web");
        var workspace = AgentService.workspacePath(agent.name);

        var saved = Tx.run(() -> {
            AgentService.delete(Agent.findById(agent.id));
            // On a thread of its own, as a tool saves one: it still reads the conversation the delete has not committed.
            var save = new FutureTask<>(() -> savedImage(agent, conversation));
            Thread.ofVirtual().start(save);
            var file = save.get(30, TimeUnit.SECONDS);
            assertTrue(Files.exists(workspace.resolve(file)), "the delete can still roll back, so the image is kept");
            return file;
        });

        assertFalse(Files.exists(workspace.resolve(saved)), "the image outlived its agent");
        assertFalse(Files.exists(workspace), "the image's write left the deleted agent's workspace");
    }

    // --- helpers ---

    private Agent agent() {
        var agent = Tx.run(() -> AgentService.create("jf848-" + suffix(), "openrouter", "gpt-4.1"));
        agentNames.add(agent.name);
        return agent;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private Agent subagentOf(Agent root) {
        var subagent = Tx.run(() -> AgentService.create("jf848-sub-" + suffix(), "openrouter", "gpt-4.1", null, null,
                false, Agent.findById(root.id)));
        agentNames.add(subagent.name);
        return subagent;
    }

    /**
     * Runs {@code body} while another thread holds {@code workspace} as an image write under way there does. It lets go
     * after 30 s, so a wait that lost its bound fails its test rather than hang the run.
     */
    private static void whileAnImageWriteHolds(Path workspace, Executable body) throws Exception {
        var holding = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var write = new FutureTask<>(() -> ToolImages.removeBetweenWrites(workspace, () -> {
            holding.countDown();
            try {
                var _ = ended.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }), null);
        Thread.ofPlatform().start(write);
        try {
            assertTrue(holding.await(30, TimeUnit.SECONDS));
            body.execute();
            assertFalse(write.isDone(), "the test waited for the write to end");
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        } finally {
            ended.countDown();
        }
        write.get(30, TimeUnit.SECONDS);
    }

    /** The name a screenshot took in a turn of {@code agent}'s whose conversation has been deleted since. */
    private static String fileOfADeletedConversation(Agent agent) {
        var gone = conversation(agent, "web");
        var file = ToolContext.withConversation(gone, ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/conversations/" + gone));
        return file;
    }

    /** The name a screenshot took in a turn of {@code agent}'s, which has been deleted since with its workspace. */
    private static String fileOfADeletedAgent(Agent agent) {
        var file = ToolContext.withConversation(conversation(agent, "web"), ToolImages::screenshotFile);
        assertIsOk(DELETE("/api/agents/" + agent.id));
        return file;
    }

    /** What is logged as {@code file}'s write is refused while no agent's name can be read from the database. */
    private static List<EventLogger.Captured> refusedWithTheNameUnread(String agentName, String file) {
        ToolImages.failNameChecksForTest(true);
        return EventLogger.captureForTest(() -> {
            try {
                assertRefused(agentName, file);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static EventLogger.Captured foldersKept(Agent agent) {
        return new EventLogger.Captured("WARN", "tool", agent.name, null,
                "The folders of an image not kept were not all removed from " + agent.name
                        + ": the name was not looked up (test)", null);
    }

    private static void assertRefused(String agentName, String file) throws IOException {
        var png = ToolImagesTest.png(4, 3);
        var refused = assertThrows(IOException.class, () -> ToolImages.write(agentName, file, png));
        assertEquals("its conversation was deleted", refused.getMessage());
    }

    /** The folder {@code name} in the workspace root, whichever agent {@code AgentService.workspacePath} leads to. */
    private static Path folderNamed(String name) {
        return AgentService.workspaceRoot().resolve(name);
    }

    private static Long conversation(Agent agent, String channel) {
        return Tx.run(() -> ConversationService.create(Agent.findById(agent.id), channel, "peer").id);
    }

    /** A conversation of {@code agent}'s under {@code parentId}, as a subagent run or an agent_spawn hand-off makes. */
    private static Long childConversation(Agent agent, Long parentId) {
        return Tx.run(() -> {
            var child = new Conversation();
            child.agent = Agent.findById(agent.id);
            child.channelType = "subagent";
            child.peerId = "peer";
            child.parentConversation = Conversation.findById(parentId);
            child.save();
            return child.id;
        });
    }

    /** An MCP image saved in a turn of {@code conversationId}, or of no conversation; its path in the workspace. */
    private static String savedImage(Agent agent, @Nullable Long conversationId) throws IOException {
        var png = ToolImagesTest.png(4, 3);
        var received = ToolContext.withConversation(conversationId,
                () -> ToolImages.save(agent, "shots-snap", png, "image/png"));
        assertEquals(1, received.images().size(), received.lines().toString());
        return received.images().getFirst().file();
    }

    /** A browser screenshot saved in a turn of {@code conversationId}, as the screenshot tools save one. */
    private static String screenshot(Agent agent, Long conversationId) throws IOException {
        return screenshot(agent, conversationId, ToolImagesTest.png(4, 3));
    }

    private static String screenshot(Agent agent, Long conversationId, byte[] png) throws IOException {
        var clock = Clock.fixed(Instant.ofEpochMilli(SHOT_TIME.getAndIncrement()), ZoneOffset.UTC);
        var file = AppClock.callWith(clock, () -> ToolContext.withConversation(conversationId,
                ToolImages::screenshotFile));
        ToolImages.write(agent.name, file, png);
        return file;
    }

    /** What is in the agent's tool-images folder, as paths in its workspace, sorted. */
    private static List<String> filesIn(Agent agent) throws IOException {
        var folder = AgentService.workspacePath(agent.name).resolve(ToolImages.FOLDER);
        if (!Files.isDirectory(folder)) return List.of();
        try (var files = Files.list(folder)) {
            return sorted(files.map(f -> ToolImages.FOLDER + "/" + f.getFileName()).toList());
        }
    }

    private static List<String> sorted(List<String> names) {
        return names.stream().sorted().toList();
    }

    /** Play's {@code DELETE} helper drops the body; {@code ApiConversationsControllerTest} has the full rationale. */
    private static Response deleteWithJsonBody(String url, String json) {
        var req = newRequest();
        req.method = "DELETE";
        req.contentType = "application/json";
        req.url = url;
        req.path = url;
        req.querystring = "";
        req.body = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        try {
            var f = FunctionalTest.class.getDeclaredField("savedCookies");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            var cookies = (Map<String, Cookie>) f.get(null);
            if (cookies != null) req.cookies = cookies;
        } catch (ReflectiveOperationException _) {
            // Surfaces as a 401 on the assertion above.
        }
        return makeRequest(req);
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
