import jobs.DefaultConfigJob;
import mcp.McpAllowlist;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.EventLogger;
import services.Tx;
import services.WorkspaceFiles;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JF-1216: a create that fails after it wrote the agent's workspace leaves no folder, and a folder the name already had
 * stays as it was. A plain {@link UnitTest}: each create's {@code Tx.run} must open its own transaction, whose
 * rollback is what removes the folder, where a class transaction would be joined and never end inside the test.
 */
class AgentCreateWorkspaceRollbackTest extends UnitTest {

    private static final String WORKSPACE_PATH_KEY = "jclaw.workspace.path";

    private final List<Path> createdFolders = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    @AfterEach
    void putBack() throws IOException {
        McpAllowlist.failNewAgentGrantsForTest(0);
        WorkspaceFiles.failPersonaWritesForTest(0);
        for (var dir : createdFolders) deleteTree(dir);
    }

    @Test
    void anAgentCreateWhoseGrantsFailThrowsTheDatabaseErrorAndLeavesNoFolder() {
        var name = uniqueName("grants-fail");
        var dir = track(AgentService.workspacePath(name));
        var databaseFailure = databaseFailure();

        McpAllowlist.failNewAgentGrantsForTest(1);
        var thrown = assertThrows(RuntimeException.class,
                () -> Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1")));

        assertEquals(databaseFailure, thrown.getMessage());
        assertNull(Tx.run(() -> Agent.findByName(name)));
        assertEquals(false, Files.exists(dir));
    }

    @Test
    void aServiceAgentCreateWhoseGrantsFailThrowsTheDatabaseErrorAndLeavesNoFolder() {
        var name = uniqueName("service-grants-fail");
        var dir = track(AgentService.workspacePath(name));
        var databaseFailure = databaseFailure();

        McpAllowlist.failNewAgentGrantsForTest(1);
        var thrown = assertThrows(RuntimeException.class,
                () -> Tx.run(() -> AgentService.createServiceAgent(name, "openrouter", "gpt-4.1", null, null)));

        assertEquals(databaseFailure, thrown.getMessage());
        assertNull(Tx.run(() -> Agent.findByName(name)));
        assertEquals(false, Files.exists(dir));
    }

    @Test
    void aCreateWhoseOwnWorkspaceWriteFailsThrowsLogsItAndLeavesNoAgentOrFolder() {
        var name = uniqueName("persona-write-fails");
        var dir = track(AgentService.workspacePath(name));
        var expected = "Failed to create workspace for agent %s: Writing %s failed, as a test asked"
                .formatted(name, dir.resolve("SOUL.md"));

        // The first persona file: the folder and its skills/ are written by then.
        WorkspaceFiles.failPersonaWritesForTest(1);
        var events = EventLogger.captureForTest(() -> {
            var thrown = assertThrows(UncheckedIOException.class,
                    () -> Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1")));
            assertEquals(expected, thrown.getMessage());
        });

        assertEquals(List.of(new EventLogger.Captured("ERROR", "agent", null, null, expected, null)),
                events.stream().filter(event -> "ERROR".equals(event.level())).toList());
        assertNull(Tx.run(() -> Agent.findByName(name)));
        assertEquals(false, Files.exists(dir));
    }

    /** A child's workspace is its parent's, so a child created with one finds that folder already there. */
    @Test
    void aFailedChildCreateLeavesTheParentsFolderItWroteIntoAsItWas() throws IOException {
        var parentName = uniqueName("child-parent");
        var parent = Tx.run(() -> AgentService.create(parentName, "openrouter", "gpt-4.1"));
        var parentDir = track(AgentService.workspacePath(parentName));
        var before = contents(parentDir);
        var childName = uniqueName("child");
        var databaseFailure = databaseFailure();

        McpAllowlist.failNewAgentGrantsForTest(1);
        var thrown = assertThrows(RuntimeException.class, () -> Tx.run(() -> AgentService.create(childName,
                "openrouter", "gpt-4.1", null, null, true, Agent.findById(parent.id))));

        assertEquals(databaseFailure, thrown.getMessage());
        assertNull(Tx.run(() -> Agent.findByName(childName)));
        assertEquals(before, contents(parentDir));
        assertEquals(false, Files.exists(track(AgentService.workspaceRoot().resolve(childName))));
    }

    @Test
    void aCreateThatCommitsKeepsItsFolderAndTemplates() throws IOException {
        var name = uniqueName("commits");

        Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));

        var dir = track(AgentService.workspacePath(name));
        assertNotNull(Tx.run(() -> Agent.findByName(name)));
        assertEquals(List.of("", "AGENT.md", "BOOTSTRAP.md", "IDENTITY.md", "SOUL.md", "USER.md", "skills"),
                List.copyOf(contents(dir).keySet()));
        assertEquals("# Identity\n\nName: " + name + "\n", Files.readString(dir.resolve("IDENTITY.md")));
    }

    @Test
    void aRolledBackCreateWhoseFolderCannotBeRemovedLogsAWarningAndKeepsTheCallersError() throws IOException {
        var name = uniqueName("stuck-folder");
        var dir = track(AgentService.workspacePath(name));
        var chmodTookEffect = new AtomicBoolean();
        try {
            var events = EventLogger.captureForTest(() -> {
                var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
                    AgentService.create(name, "openrouter", "gpt-4.1");
                    // Its entries cannot be unlinked now, so the rollback's removal fails on the first of them.
                    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-xr-xr-x"));
                    chmodTookEffect.set(!Files.isWritable(dir));
                    throw new IllegalStateException("the caller's later write failed");
                }));
                assertEquals("the caller's later write failed", thrown.getMessage());
            });
            // chmod is a no-op for root, where the removal succeeds and logs nothing.
            Assumptions.assumeTrue(chmodTookEffect.get(), "chmod r-x not effective; skipping");

            assertEquals(List.of(new EventLogger.Captured("WARN", "agent", null, null,
                            "Failed to remove what the rolled-back create of agent %s wrote to its workspace: %s"
                                    .formatted(name, dir.resolve("skills")), null)),
                    events.stream().filter(event -> "WARN".equals(event.level())).toList());
            assertNull(Tx.run(() -> Agent.findByName(name)));
        } finally {
            if (Files.exists(dir)) Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /**
     * Boot's write of main's workspace, and a fresh install's create of main, log a disk error and go on. The JVM's
     * workspace root already holds main's folder from boot, where the write would find every file in place, so a fresh
     * read-only root stands in for it and main's own folder is never touched.
     */
    @Test
    void mainsWorkspaceWriteAndBootsCreateOfMainLogADiskErrorAndReturn()
            throws IOException, ReflectiveOperationException {
        var savedRoot = Play.configuration.getProperty(WORKSPACE_PATH_KEY);
        var root = Files.createTempDirectory("jf1216-readonly-root");
        try {
            Play.configuration.setProperty(WORKSPACE_PATH_KEY, root.toString());
            var dir = AgentService.workspacePath(Agent.MAIN_AGENT_NAME);
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-xr-xr-x"));
            Assumptions.assumeTrue(!Files.isWritable(root), "chmod r-x not effective; skipping");

            var events = EventLogger.captureForTest(() -> AgentService.createWorkspace(Agent.MAIN_AGENT_NAME));

            var logged = new EventLogger.Captured("ERROR", "agent", null, null,
                    "Failed to create workspace for agent main: " + dir, null);
            assertEquals(List.of(logged), events);
            assertEquals(false, Files.exists(dir));

            // Fixtures.deleteDatabase left no main row, so boot's step creates main, as on a fresh install, and then
            // fills its workspace in: two writes, each logging the same error.
            assertNull(Tx.run(() -> Agent.findByName(Agent.MAIN_AGENT_NAME)));
            var seedDefaultAgent = DefaultConfigJob.class.getDeclaredMethod("seedDefaultAgent");
            seedDefaultAgent.setAccessible(true);
            var bootEvents = EventLogger.captureForTest(
                    () -> Tx.run(() -> seedDefaultAgent.invoke(new DefaultConfigJob())));

            assertNotNull(Tx.run(() -> Agent.findByName(Agent.MAIN_AGENT_NAME)));
            assertEquals(List.of(logged, logged),
                    bootEvents.stream().filter(event -> "ERROR".equals(event.level())).toList());
            assertEquals(false, Files.exists(dir));
        } finally {
            Play.configuration.setProperty(WORKSPACE_PATH_KEY, savedRoot);
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
            deleteTree(root);
        }
    }

    private static String uniqueName(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private Path track(Path dir) {
        createdFolders.add(dir);
        return dir;
    }

    /** What {@code mcp_grant_unwritable_in_test}, the table the grants seam reads, draws from the database. */
    private static String databaseFailure() {
        return assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM mcp_grant_unwritable_in_test").getResultList())).getMessage();
    }

    /** Every entry under {@code dir} by its relative path, a folder as {@code "/"} and a file as its text. */
    private static Map<String, String> contents(Path dir) throws IOException {
        var contents = new TreeMap<String, String>();
        try (var walk = Files.walk(dir)) {
            for (var path : walk.toList()) {
                contents.put(dir.relativize(path).toString(), Files.isDirectory(path) ? "/" : Files.readString(path));
            }
        }
        return contents;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
