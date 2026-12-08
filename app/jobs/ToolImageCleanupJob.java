package jobs;

import agents.ToolImages;
import org.jspecify.annotations.Nullable;
import play.jobs.Every;
import play.jobs.OnApplicationStart;
import services.AgentService;
import services.EventLogger;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Deletes the images tools saved in each agent's workspace once older than {@code toolImages.retentionDays} (JF-837):
 * a computer-use agent saves one on most steps. Only a regular file directly in {@link ToolImages#FOLDER} whose name
 * {@link ToolImages#isSavedName} is a tool's goes, judged by when it was last written.
 *
 * <p>Each folder is opened relative to the one above it and never through a link, so a link an agent puts at a
 * workspace's or the folder's name, even between the check and the delete, leads the job nowhere outside it.
 */
// JCLAW-1067: @Every alone first fires a full interval after boot, so a 24h period
// never elapses on an instance restarted more often than daily.
@OnApplicationStart(async = true)
@Every("24h")
public class ToolImageCleanupJob extends PeriodicJob {

    public static final String CONFIG_KEY = "toolImages.retentionDays";

    /** The operator's window (JF-837, 2026-12-08). */
    public static final int DEFAULT_RETENTION_DAYS = 30;

    public static final int MAX_RETENTION_DAYS = 3650;

    private static final String EVENT_CATEGORY = "TOOL_IMAGE_CLEANUP";

    private static final LinkOption[] NO_FOLLOW = {LinkOption.NOFOLLOW_LINKS};

    @Override
    public void doJob() {
        var retentionDays = resolveRetentionDays();
        if (retentionDays == RetentionDays.DISABLED) return;

        var cutoff = AppClock.now().minus(retentionDays, ChronoUnit.DAYS);
        var deleted = deleteOlderThan(AgentService.workspaceRoot(), cutoff);
        if (deleted > 0) {
            EventLogger.info(EVENT_CATEGORY, null, null,
                    "Deleted %d tool image(s) older than %d day(s) (cutoff=%s)"
                            .formatted(deleted, retentionDays, cutoff));
        }
    }

    public static int resolveRetentionDays() {
        return RetentionDays.fromConfig(CONFIG_KEY, DEFAULT_RETENTION_DAYS, MAX_RETENTION_DAYS, EVENT_CATEGORY);
    }

    /**
     * Deletes the tool images last written before {@code cutoff} in every workspace directly under
     * {@code workspaceRoot}, and returns how many went.
     */
    public static int deleteOlderThan(Path workspaceRoot, Instant cutoff) {
        if (!Files.isDirectory(workspaceRoot)) return 0;
        try (var root = Files.newDirectoryStream(workspaceRoot)) {
            if (!(root instanceof SecureDirectoryStream<Path> secureRoot)) {
                EventLogger.warn(EVENT_CATEGORY, "Tool images were not cleaned up: this file system cannot open a "
                        + "folder without following a link at its name");
                return 0;
            }
            var deleted = 0;
            for (var entry : secureRoot) {
                var name = entry.getFileName();
                // No agent's name starts with a dot: those folders are JClaw's own (WorkspaceFiles).
                if (name.toString().startsWith(".") || !isDirectory(secureRoot, name)) continue;
                deleted += deleteInWorkspace(secureRoot, name, cutoff);
            }
            return deleted;
        } catch (IOException e) {
            EventLogger.warn(EVENT_CATEGORY, "Tool images were not cleaned up: %s".formatted(e.getMessage()));
            return 0;
        }
    }

    private static int deleteInWorkspace(SecureDirectoryStream<Path> root, Path workspace, Instant cutoff) {
        try (var agentDir = root.newDirectoryStream(workspace, NO_FOLLOW);
             var folder = agentDir.newDirectoryStream(Path.of(ToolImages.FOLDER), NO_FOLLOW)) {
            var deleted = 0;
            for (var entry : folder) {
                var name = entry.getFileName();
                if (!ToolImages.isSavedName(name.toString())) continue;
                var attributes = attributes(folder, name);
                if (attributes == null || !attributes.isRegularFile()
                        || !attributes.lastModifiedTime().toInstant().isBefore(cutoff)) {
                    continue;
                }
                try {
                    folder.deleteFile(name);
                    deleted++;
                } catch (NoSuchFileException _) {
                    // Gone since it was listed.
                }
            }
            return deleted;
        } catch (NoSuchFileException _) {
            return 0;
        } catch (IOException e) {
            // A link or a file at the folder's name refuses to open as one, which keeps the job out of it.
            EventLogger.warn(EVENT_CATEGORY, workspace.toString(), null,
                    "Tool images in %s/%s were not cleaned up: %s"
                            .formatted(workspace, ToolImages.FOLDER, e.getMessage()));
            return 0;
        }
    }

    private static boolean isDirectory(SecureDirectoryStream<Path> dir, Path name) {
        var attributes = attributes(dir, name);
        return attributes != null && attributes.isDirectory();
    }

    private static @Nullable BasicFileAttributes attributes(SecureDirectoryStream<Path> dir, Path name) {
        try {
            return dir.getFileAttributeView(name, BasicFileAttributeView.class, NO_FOLLOW).readAttributes();
        } catch (IOException _) {
            return null;
        }
    }
}
