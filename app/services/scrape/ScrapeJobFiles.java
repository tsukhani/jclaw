package services.scrape;

import mcp.LoosenedServerPrograms;
import models.ScrapeJob;
import models.ScrapeJobPage;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.EventLogger;
import services.WorkspaceFiles;
import tools.WebScrapeTool;
import tools.scrape.ScrapeOutput;
import utils.GsonHolder;
import utils.NoFollowWrite;
import utils.ToolErrorTemplates;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Where a scrape keeps its pages in its agent's workspace, and the file that combines them (JCLAW-1272). Each run has
 * {@code scrapes/JOBID/vN/} to itself (JF-1829). A run from before versions has its files in {@code scrapes/JOBID/}
 * itself, beside the folders of the runs after it, and one an upgrade took from another scrape of the same address in
 * that scrape's folder.
 */
public final class ScrapeJobFiles {

    private static final String ROOT = "scrapes";

    private ScrapeJobFiles() {}

    public static String folder(Long jobId) {
        return ROOT + "/" + jobId;
    }

    static String runFolder(Long jobId, int runNumber) {
        return folder(jobId) + "/v" + runNumber;
    }

    public static String pageFile(String runFolder, int pageIndex, ScrapeOutput.Format format) {
        return "%s/%04d.%s".formatted(runFolder, pageIndex, switch (format) {
            case JSON -> "json";
            case TEXT -> "txt";
            case MARKDOWN, HTML -> "md";
        });
    }

    public static String combinedFile(String runFolder, ScrapeOutput.Format format) {
        return runFolder + "/combined." + switch (format) {
            case JSON -> "jsonl";
            case TEXT -> "txt";
            case MARKDOWN, HTML -> "md";
        };
    }

    static void writePage(String agentName, String path, String content) {
        AgentService.writeAgentFile(agentName, path, content);
    }

    /**
     * The file's absolute path when it exists; null when it does not or would leave the workspace.
     *
     * @throws WorkspaceFiles.WorkspaceRefusedException for a workspace JClaw refuses
     */
    public static @Nullable Path existing(String agentName, String path) {
        var resolved = AgentService.resolveWorkspacePath(agentName, path);
        return resolved != null && Files.isRegularFile(resolved) ? resolved : null;
    }

    /**
     * The path of the file combining a run's pages while it is there. Null too where JClaw refuses the workspace, so a
     * list of scrapes still shows that agent's.
     */
    public static @Nullable String combinedIfThere(String agentName, String runFolder, ScrapeOutput.Format format) {
        var path = combinedFile(runFolder, format);
        try {
            return existing(agentName, path) == null ? null : path;
        } catch (WorkspaceFiles.WorkspaceRefusedException _) {
            return null;
        }
    }

    /**
     * Whether a run's folder holds no file of its own: someone deleted them, or the whole folder. False where JClaw
     * refuses the workspace, since it did not look.
     */
    public static boolean missing(String agentName, String runFolder) {
        try {
            var dir = AgentService.resolveWorkspacePath(agentName, runFolder);
            return dir == null || !Files.isDirectory(dir) || !holdsAFile(dir);
        } catch (WorkspaceFiles.WorkspaceRefusedException _) {
            return false;
        } catch (IOException _) {
            return true;
        }
    }

    private static boolean holdsAFile(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            return entries.anyMatch(entry -> !isFolder(entry));
        }
    }

    private static boolean isFolder(Path entry) {
        return Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Write the file that combines every page of the job's run, in the shape {@code web_scrape} with {@code save}
     * writes: the summary, then each page under its URL, or one JSON record per line.
     *
     * <p>Streamed a page at a time, so a large job is never held in memory.
     */
    static void writeCombined(ScrapeJob job, List<ScrapeJobPage> pages, ScrapeOutput.Format format,
                              String header) throws IOException {
        var agentName = job.agent.name;
        var combined = combinedFile(job.runFolder(), format);
        var target = AgentService.acquireWorkspacePath(agentName, combined);
        if (LoosenedServerPrograms.refusesWrite(target)) {
            throw new IOException(ToolErrorTemplates.fsServerProgram(combined).whatBroke());
        }
        Files.createDirectories(target.getParent());
        try (var out = new BufferedWriter(new OutputStreamWriter(NoFollowWrite.newOutputStream(target),
                StandardCharsets.UTF_8))) {
            if (format != ScrapeOutput.Format.JSON) out.write(header);
            for (var page : pages) {
                var content = page.file == null ? null : read(agentName, page.file);
                if (format == ScrapeOutput.Format.JSON) {
                    out.write(content != null ? content.strip()
                            : GsonHolder.GSON.toJson(ScrapeOutput.failedRecord(page.url, page.servedBy,
                                    Objects.toString(page.reason))));
                    out.write('\n');
                } else {
                    out.write(WebScrapeTool.sectionHeading(format, page.url, page.servedBy));
                    out.write("\n\n");
                    out.write(content != null ? content : "[Not retrieved — %s]".formatted(page.reason));
                }
            }
        }
    }

    /** The text of a page's file; null when it is gone. */
    static @Nullable String read(String agentName, String path) throws IOException {
        var file = existing(agentName, path);
        return file == null ? null : Files.readString(file);
    }

    /** Best-effort: the rows are already gone, and a folder left behind is only disk. */
    static void deleteFolder(String agentName, String folder) {
        delete(agentName, folder, dir -> {
            try (var walk = Files.walk(dir)) {
                for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        });
    }

    /** Best-effort, as {@link #deleteFolder}: one run's files, and its folder unless other runs' folders are in it. */
    static void deleteRun(String agentName, String runFolder) {
        delete(agentName, runFolder, dir -> {
            List<Path> entries;
            try (var listed = Files.list(dir)) {
                entries = listed.toList();
            }
            boolean others = false;
            for (var entry : entries) {
                if (isFolder(entry)) others = true;
                else Files.delete(entry);
            }
            if (!others) Files.delete(dir);
        });
    }

    @FunctionalInterface
    private interface Deletion {
        void of(Path dir) throws IOException;
    }

    private static void delete(String agentName, String folder, Deletion deletion) {
        try {
            var dir = AgentService.resolveWorkspacePath(agentName, folder);
            if (dir != null && Files.isDirectory(dir)) deletion.of(dir);
        } catch (WorkspaceFiles.WorkspaceRefusedException | IOException e) {
            EventLogger.warn("scrape", agentName, null, "Could not delete the scrape folder %s: %s"
                    .formatted(folder, e.getMessage()));
        }
    }
}
