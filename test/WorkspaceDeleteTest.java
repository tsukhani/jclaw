import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.EventLogger;
import services.Tx;
import services.WorkspaceFiles;
import services.WorkspaceFiles.DeleteOutcome;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

/**
 * JCLAW-1249: {@link WorkspaceFiles#deleteWorkspaceEntry}. Runs against its own uniquely named
 * agent directory under {@code workspace-test}, which earlier classes in the JVM fill too.
 */
class WorkspaceDeleteTest extends UnitTest {

    private static final int RACED_DELETES = 20;

    private String agentName;
    private Path root;

    @BeforeEach
    void materialize() throws IOException {
        agentName = "jclaw1249-delete-" + System.nanoTime();
        root = WorkspaceFiles.workspacePath(agentName);
        Files.createDirectories(root);
    }

    @AfterEach
    void cleanUp() throws IOException {
        WorkspaceFiles.failNameChecksForTest(false);
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException _) { /* best-effort */ }
            });
        }
    }

    @Test
    void removesAFileAndLeavesItsSiblings() throws IOException {
        Files.writeString(root.resolve("stray.txt"), "junk");
        Files.writeString(root.resolve("keep.txt"), "keep");

        assertEquals(DeleteOutcome.DELETED, WorkspaceFiles.deleteWorkspaceEntry(agentName, "stray.txt"));

        assertFalse(Files.exists(root.resolve("stray.txt")));
        assertTrue(Files.exists(root.resolve("keep.txt")), "a sibling is untouched");
    }

    @Test
    void removesAFolderWithItsWholeSubtree() throws IOException {
        Files.createDirectories(root.resolve("downloads/nested"));
        Files.writeString(root.resolve("downloads/report.pdf"), "pdf");
        Files.writeString(root.resolve("downloads/nested/deep.bin"), "deep");

        assertEquals(DeleteOutcome.DELETED, WorkspaceFiles.deleteWorkspaceEntry(agentName, "downloads"));

        assertFalse(Files.exists(root.resolve("downloads")), "the folder and everything under it is gone");
        assertTrue(Files.isDirectory(root), "the workspace root survives its subtree");
    }

    @Test
    void unlinksASymlinkWithoutTouchingItsTarget() throws IOException {
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.createSymbolicLink(root.resolve("inner"), root.resolve("data"));

        assertEquals(DeleteOutcome.DELETED, WorkspaceFiles.deleteWorkspaceEntry(agentName, "inner"));

        assertFalse(Files.exists(root.resolve("inner"), LinkOption.NOFOLLOW_LINKS), "the link is gone");
        assertTrue(Files.exists(root.resolve("data/b.txt")), "the directory it pointed at is untouched");
    }

    @Test
    void aSymlinkInsideADeletedFolderIsUnlinkedNotFollowed() throws IOException {
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/b.txt"), "hello");
        Files.createDirectories(root.resolve("downloads"));
        Files.createSymbolicLink(root.resolve("downloads/link"), root.resolve("data"));

        assertEquals(DeleteOutcome.DELETED, WorkspaceFiles.deleteWorkspaceEntry(agentName, "downloads"));

        assertFalse(Files.exists(root.resolve("downloads")));
        assertTrue(Files.exists(root.resolve("data/b.txt")), "the linked directory survives");
    }

    @Test
    void refusesEveryStandingOrdersFileAtTheRoot() throws IOException {
        for (var name : WorkspaceFiles.PROTECTED_ROOT_FILES) {
            Files.writeString(root.resolve(name), "persona");

            assertEquals(DeleteOutcome.PROTECTED, WorkspaceFiles.deleteWorkspaceEntry(agentName, name),
                    name + " is a Standing Orders file");
            assertTrue(Files.exists(root.resolve(name)), name + " is still on disk");
        }
    }

    @Test
    void aNestedNamesakeOfAStandingOrdersFileIsAnOrdinaryFile() throws IOException {
        Files.createDirectories(root.resolve("notes"));
        Files.writeString(root.resolve("notes/AGENT.md"), "not the persona");

        assertEquals(DeleteOutcome.DELETED, WorkspaceFiles.deleteWorkspaceEntry(agentName, "notes/AGENT.md"));

        assertFalse(Files.exists(root.resolve("notes/AGENT.md")), "Standing Orders live only at the root");
    }

    @Test
    void refusesTheWorkspaceRootItself() throws IOException {
        Files.writeString(root.resolve("keep.txt"), "keep");

        assertEquals(DeleteOutcome.PROTECTED, WorkspaceFiles.deleteWorkspaceEntry(agentName, ""));
        assertEquals(DeleteOutcome.PROTECTED, WorkspaceFiles.deleteWorkspaceEntry(agentName, "."));

        assertTrue(Files.exists(root.resolve("keep.txt")), "the workspace is intact");
    }

    @Test
    void refusesAPathThatEscapesTheWorkspace() {
        assertThrows(SecurityException.class,
                () -> WorkspaceFiles.deleteWorkspaceEntry(agentName, "../../etc/passwd"));
    }

    /** The delete goes on past an entry it cannot remove, so the rest of what the operator asked to delete goes. */
    @Test
    void aStuckEntryKeepsOnlyItselfAndTheFailureNamesIt() throws IOException {
        var locked = Files.createDirectories(root.resolve("downloads/locked"));
        Files.writeString(root.resolve("downloads/sibling.txt"), "goes");
        Files.writeString(locked.resolve("stuck.txt"), "stays");
        try {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
            // chmod is a no-op for root, where everything would go.
            Assumptions.assumeTrue(!Files.isWritable(locked), "chmod r-x not effective; skipping");

            var thrown = assertThrows(IOException.class,
                    () -> WorkspaceFiles.deleteWorkspaceEntry(agentName, "downloads"));

            assertEquals(locked.resolve("stuck.txt").toString(), thrown.getMessage());
            assertFalse(Files.exists(root.resolve("downloads/sibling.txt")));
            assertEquals("stays", Files.readString(locked.resolve("stuck.txt")));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void anAgentDeleteWhoseWorkspaceCannotBeReadDeletesTheAgentAndLogsOneWarning() throws IOException {
        var agent = Tx.run(() -> AgentService.create(agentName, "openrouter", "gpt-4.1"));
        var locked = Files.createDirectories(root.resolve("locked"));
        try {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
            // chmod is a no-op for root, where the walk would read the folder and the delete would log nothing.
            Assumptions.assumeTrue(!Files.isReadable(locked), "chmod 000 not effective; skipping");

            var events = EventLogger.captureForTest(
                    () -> Tx.run(() -> AgentService.delete(Agent.findById(agent.id))));

            assertNull(Tx.run(() -> Agent.findById(agent.id)));
            assertEquals(List.of(new EventLogger.Captured("WARN", "agent", null, null,
                            "Failed to remove workspace for deleted agent %s: java.nio.file.AccessDeniedException: %s"
                                    .formatted(agentName, locked), null)),
                    events.stream().filter(event -> "WARN".equals(event.level())).toList());
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /** Until the commit a tool still running for the agent can write there, and the delete can still roll back. */
    @Test
    void anAgentDeleteRemovesTheWorkspaceOnlyOnceItCommits() {
        var agent = Tx.run(() -> AgentService.create(agentName, "openrouter", "gpt-4.1"));

        Tx.run(() -> {
            AgentService.delete(Agent.findById(agent.id));
            assertTrue(Files.exists(root.resolve("AGENT.md")), "the workspace went before the delete committed");
        });

        assertFalse(Files.exists(root));
    }

    @Test
    void anAgentDeleteThatRollsBackKeepsTheWorkspaceAndLogsNoDelete() {
        var agent = Tx.run(() -> AgentService.create(agentName, "openrouter", "gpt-4.1"));

        var logged = agentEvents(() -> {
            var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                throw new IllegalStateException("rolled back");
            }));
            assertEquals("rolled back", thrown.getMessage());
        });

        assertEquals(agentName, Tx.run(() -> Agent.<Agent>findById(agent.id).name));
        assertTrue(Files.exists(root.resolve("AGENT.md")), "the agent is still there without its workspace");
        assertEquals(List.of(), logged);
    }

    /** A tool still at work for the agent deletes files of its own, some between the removal's listing and its delete. */
    @Test
    void anAgentDeleteRemovesAWorkspaceSomethingElseIsDeletingFilesFrom() throws Exception {
        for (var round = 0; round < RACED_DELETES; round++) {
            var agent = Tx.run(() -> AgentService.create(agentName, "openrouter", "gpt-4.1"));
            var files = new ArrayList<Path>();
            for (var i = 0; i < 300; i++) files.add(Files.writeString(root.resolve(i + ".txt"), "x"));
            var rowsDeleted = new CountDownLatch(1);
            var alsoDeleting = Thread.ofPlatform().start(() -> {
                try {
                    rowsDeleted.await();
                    for (var file : files) Files.deleteIfExists(file);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });

            var logged = agentEvents(() -> Tx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                rowsDeleted.countDown();
            }));
            alsoDeleting.join();

            assertEquals(List.of("INFO Agent deleted"), logged);
            assertFalse(Files.exists(root), "the deleted agent's workspace stayed");
        }
    }

    /** The commit frees the name, so a create can take it, and its folder, before the delete's removal runs. */
    @Test
    void aNewAgentThatTookTheDeletedOnesNameBeforeTheRemovalKeepsItsWorkspace() {
        var agent = Tx.run(() -> AgentService.create(agentName, "openrouter", "gpt-4.1"));

        var logged = agentEvents(() -> Tx.run(() -> {
            // Registered first, so it runs between the delete's commit and the removal.
            Tx.afterCommit(() -> Tx.inOwnTransaction(() -> AgentService.create(agentName, "openrouter", "gpt-4.1")));
            AgentService.delete(Agent.findById(agent.id));
        }));

        assertNotEquals(agent.id, Tx.run(() -> Agent.findByName(agentName).id));
        assertTrue(Files.exists(root.resolve("AGENT.md")), "the new agent lost its workspace");
        assertEquals(List.of("INFO Kept the workspace of deleted agent " + agentName + ": a new agent has its name",
                "INFO Agent deleted"), logged);
    }

    /** The folder could be a new agent's by then, so a removal that cannot tell leaves it. */
    @Test
    void anAgentDeleteThatCannotTellWhetherItsNameWasTakenAgainKeepsTheWorkspaceAndLogsOneWarning() {
        var agent = Tx.run(() -> AgentService.create(agentName, "openrouter", "gpt-4.1"));
        WorkspaceFiles.failNameChecksForTest(true);

        var logged = agentEvents(() -> Tx.run(() -> AgentService.delete(Agent.findById(agent.id))));

        assertNull(Tx.run(() -> Agent.findById(agent.id)));
        assertTrue(Files.exists(root.resolve("AGENT.md")), "a workspace that could be a new agent's went");
        assertEquals(List.of("WARN Failed to remove workspace for deleted agent " + agentName
                + ": the name was not looked up (test)", "INFO Agent deleted"), logged);
    }

    @Test
    void reportsAMissingTargetRatherThanFailing() throws IOException {
        assertEquals(DeleteOutcome.MISSING, WorkspaceFiles.deleteWorkspaceEntry(agentName, "never-existed.txt"));
    }

    /** What {@code body} logs of agents, not all it logs: the JVM's first agent delete also starts the memory store. */
    private static List<String> agentEvents(Runnable body) {
        return EventLogger.captureForTest(body).stream().filter(event -> "agent".equals(event.category()))
                .map(event -> event.level() + " " + event.message()).toList();
    }
}
