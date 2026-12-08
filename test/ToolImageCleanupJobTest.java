import agents.ToolImages;
import jobs.ToolImageCleanupJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * JF-837: {@link ToolImageCleanupJob} deletes the images tools saved in an agent's workspace once past
 * {@code toolImages.retentionDays}, and nothing else.
 */
class ToolImageCleanupJobTest extends UnitTest {

    private static final String KEY = "toolImages.retentionDays";
    private static final Instant CUTOFF = Instant.parse("2026-11-08T12:00:00Z");
    private static final String SHOT = "screenshot-1700000000000.png";
    private static final String MCP_IMAGE = "computer-use-screenshot-1700000000000-7.png";

    private final List<Path> made = new ArrayList<>();

    @BeforeEach
    @AfterEach
    void clearRetention() {
        ConfigService.delete(KEY);
    }

    @AfterEach
    void deleteMade() throws IOException {
        for (var dir : made) deleteTree(dir);
    }

    // --- which files go ---

    @Test
    void anImageLastWrittenBeforeTheCutoffIsDeletedAndOneWrittenAtOrAfterItIsKept() throws IOException {
        var root = tempDir();
        var folder = root.resolve("agent-a").resolve(ToolImages.FOLDER);
        var older = writeAt(folder.resolve("screenshot-1700000000001.png"), CUTOFF.minusSeconds(1));
        var olderMcp = writeAt(folder.resolve(MCP_IMAGE), CUTOFF.minusSeconds(1));
        var atCutoff = writeAt(folder.resolve("screenshot-1700000000002.png"), CUTOFF);
        var newer = writeAt(folder.resolve("screenshot-1700000000003.png"), CUTOFF.plusSeconds(1));

        assertEquals(2, ToolImageCleanupJob.deleteOlderThan(root, CUTOFF));

        assertEquals(List.of(false, false, true, true),
                List.of(Files.exists(older), Files.exists(olderMcp), Files.exists(atCutoff), Files.exists(newer)));
    }

    @Test
    void everyWorkspaceUnderTheRootIsSwept() throws IOException {
        var root = tempDir();
        var first = writeAt(root.resolve("agent-a").resolve(ToolImages.FOLDER).resolve(SHOT), CUTOFF.minusSeconds(60));
        var second = writeAt(root.resolve("agent-b").resolve(ToolImages.FOLDER).resolve(MCP_IMAGE),
                CUTOFF.minusSeconds(60));

        assertEquals(2, ToolImageCleanupJob.deleteOlderThan(root, CUTOFF));

        assertEquals(List.of(false, false), List.of(Files.exists(first), Files.exists(second)));
    }

    @Test
    void aFileNotNamedAsAToolNamesItsImagesIsNeverDeleted() throws IOException {
        var root = tempDir();
        var workspace = root.resolve("agent-a");
        var folder = workspace.resolve(ToolImages.FOLDER);
        var old = CUTOFF.minus(400, ChronoUnit.DAYS);
        var kept = List.of(
                writeAt(folder.resolve("notes.txt"), old),
                writeAt(folder.resolve("photo.png"), old),
                writeAt(folder.resolve("screenshot-170000000000.png"), old),
                writeAt(folder.resolve("screenshot-17000000000000.png"), old),
                writeAt(folder.resolve("screenshot-1700000000000.jpg"), old),
                writeAt(folder.resolve("report-2024-1.pdf"), old),
                writeAt(folder.resolve("kept").resolve(SHOT), old),
                writeAt(workspace.resolve(SHOT), old),
                writeAt(workspace.resolve("images").resolve(MCP_IMAGE), old));

        assertEquals(0, ToolImageCleanupJob.deleteOlderThan(root, CUTOFF));

        assertEquals(List.of(), kept.stream().filter(p -> !Files.exists(p)).toList());
        assertTrue(Files.isDirectory(folder.resolve("kept")));
    }

    @Test
    void aFolderOfJClawsOwnAtTheRootIsNoWorkspace() throws IOException {
        var root = tempDir();
        var image = writeAt(root.resolve(".mcp-runner-files").resolve(ToolImages.FOLDER).resolve(SHOT),
                CUTOFF.minusSeconds(60));

        assertEquals(0, ToolImageCleanupJob.deleteOlderThan(root, CUTOFF));

        assertTrue(Files.exists(image));
    }

    // --- links ---

    @Test
    void aLinkAtTheFoldersNameIsNotFollowedAndTheWorkspaceIsNamedInAWarning() throws IOException {
        var root = tempDir();
        var elsewhere = tempDir();
        var outside = writeAt(elsewhere.resolve(SHOT), CUTOFF.minusSeconds(60));
        Files.createDirectories(root.resolve("agent-a"));
        Files.createSymbolicLink(root.resolve("agent-a").resolve(ToolImages.FOLDER), elsewhere);

        var events = EventLogger.captureForTest(() ->
                assertEquals(0, ToolImageCleanupJob.deleteOlderThan(root, CUTOFF)));

        assertTrue(Files.exists(outside));
        assertEquals(1, events.size(), events.toString());
        assertEquals(List.of("WARN", "TOOL_IMAGE_CLEANUP", "agent-a"),
                List.of(events.getFirst().level(), events.getFirst().category(), events.getFirst().agentId()));
        assertTrue(events.getFirst().message().startsWith("Tool images in agent-a/tool-images were not cleaned up: "),
                events.getFirst().message());
    }

    @Test
    void aLinkAtAWorkspacesNameIsNoWorkspace() throws IOException {
        var root = tempDir();
        var elsewhere = tempDir();
        var outside = writeAt(elsewhere.resolve(ToolImages.FOLDER).resolve(SHOT), CUTOFF.minusSeconds(60));
        Files.createSymbolicLink(root.resolve("agent-a"), elsewhere);

        var events = EventLogger.captureForTest(() ->
                assertEquals(0, ToolImageCleanupJob.deleteOlderThan(root, CUTOFF)));

        assertTrue(Files.exists(outside));
        assertEquals(List.of(), events);
    }

    @Test
    void aLinkNamedAsAToolImageIsLeftAndSoIsWhatItLeadsTo() throws IOException {
        var root = tempDir();
        var elsewhere = tempDir();
        var target = writeAt(elsewhere.resolve("operator.png"), CUTOFF.minusSeconds(60));
        var folder = Files.createDirectories(root.resolve("agent-a").resolve(ToolImages.FOLDER));
        var link = Files.createSymbolicLink(folder.resolve(SHOT), target);

        assertEquals(0, ToolImageCleanupJob.deleteOlderThan(root, CUTOFF));

        assertEquals(List.of(true, true), List.of(Files.isSymbolicLink(link), Files.exists(target)));
    }

    // --- nothing to sweep ---

    @Test
    void aMissingRootOrAWorkspaceWithNoImagesDeletesNothingAndWarnsOfNothing() throws IOException {
        var root = tempDir();
        Files.createDirectories(root.resolve("agent-a"));
        Files.writeString(root.resolve("stray.txt"), "a file at the root");

        var events = EventLogger.captureForTest(() -> {
            assertEquals(0, ToolImageCleanupJob.deleteOlderThan(root.resolve("missing"), CUTOFF));
            assertEquals(0, ToolImageCleanupJob.deleteOlderThan(root, CUTOFF));
        });

        assertEquals(List.of(), events);
    }

    // --- the job, through its setting ---

    @Test
    void theDefaultWindowIsThirtyDaysAndTheJobLogsWhatItDeleted() throws IOException {
        var now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var folder = workspaceInTheRoot().resolve(ToolImages.FOLDER);
        var older = writeAt(folder.resolve("screenshot-1700000000001.png"), now.minus(Duration.ofDays(30)).minusSeconds(60));
        var younger = writeAt(folder.resolve("screenshot-1700000000002.png"), now.minus(Duration.ofDays(30)).plusSeconds(60));

        var events = EventLogger.captureForTest(() -> runJobAt(now));

        assertEquals(List.of(false, true), List.of(Files.exists(older), Files.exists(younger)));
        assertEquals(List.of("Deleted 1 tool image(s) older than 30 day(s) (cutoff=" + now.minus(Duration.ofDays(30))
                + ")"), events.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void aConfiguredWindowMovesTheCutoff() throws IOException {
        ConfigService.set(KEY, "1");
        var now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var folder = workspaceInTheRoot().resolve(ToolImages.FOLDER);
        var older = writeAt(folder.resolve(SHOT), now.minus(Duration.ofDays(1)).minusSeconds(60));
        var younger = writeAt(folder.resolve(MCP_IMAGE), now.minus(Duration.ofDays(1)).plusSeconds(60));

        runJobAt(now);

        assertEquals(List.of(false, true), List.of(Files.exists(older), Files.exists(younger)));
    }

    @Test
    void aWindowOfZeroDeletesNothing() throws IOException {
        ConfigService.set(KEY, "0");
        var now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var ancient = writeAt(workspaceInTheRoot().resolve(ToolImages.FOLDER).resolve(SHOT),
                now.minus(Duration.ofDays(400)));

        var events = EventLogger.captureForTest(() -> runJobAt(now));

        assertTrue(Files.exists(ancient));
        assertEquals(List.of(), events);
    }

    // --- the window's value ---

    private static List<String> warnedWhileResolving(int expectedDays) {
        return EventLogger.captureForTest(() -> assertEquals(expectedDays, ToolImageCleanupJob.resolveRetentionDays()))
                .stream().map(EventLogger.Captured::message).toList();
    }

    @Test
    void theWindowIsResolvedByRetentionDays() {
        assertEquals(List.of(), warnedWhileResolving(30));
        ConfigService.set(KEY, "0");
        assertEquals(List.of(), warnedWhileResolving(0));
        ConfigService.set(KEY, "-1");
        assertEquals(List.of(KEY + " is negative (-1); treating it as 0 (cleanup disabled)"), warnedWhileResolving(0));
        ConfigService.set(KEY, "1");
        assertEquals(List.of(), warnedWhileResolving(1));
        ConfigService.set(KEY, "3650");
        assertEquals(List.of(), warnedWhileResolving(3650));
        ConfigService.set(KEY, "3651");
        assertEquals(List.of(KEY + " out of range (3651); using default 30. Allowed: 0 (disabled) or 1..3650."),
                warnedWhileResolving(30));
        ConfigService.set(KEY, "thirty");
        assertEquals(List.of(KEY + " is not numeric ('thirty'); using default 30"), warnedWhileResolving(30));
    }

    // --- helpers ---

    private static void runJobAt(Instant now) {
        AppClock.runWith(Clock.fixed(now, ZoneOffset.UTC), () -> new ToolImageCleanupJob().doJob());
    }

    private Path tempDir() throws IOException {
        var dir = Files.createTempDirectory("jf837-");
        made.add(dir);
        return dir;
    }

    /** A workspace of this test's own in the JVM's workspace root, which the job sweeps. */
    private Path workspaceInTheRoot() throws IOException {
        var workspace = AgentService.workspaceRoot().resolve("jf837-" + UUID.randomUUID().toString().substring(0, 8));
        made.add(workspace);
        return Files.createDirectories(workspace);
    }

    private static Path writeAt(Path file, Instant lastWritten) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[] {1, 2, 3});
        Files.setLastModifiedTime(file, FileTime.from(lastWritten));
        return file;
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
