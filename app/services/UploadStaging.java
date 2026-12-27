package services;

import models.Agent;
import models.MessageAttachment;
import org.apache.tika.io.TikaInputStream;
import org.jspecify.annotations.Nullable;
import play.data.Upload;
import utils.ApiResponses;
import utils.WorkspacePathGuard;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static utils.TikaHolder.TIKA;

/**
 * The single, shared multipart-upload staging path (JCLAW-765). Extracted from
 * {@code ApiChatController} so the chat upload endpoint and the App→Agent invoke
 * endpoint enforce the <em>same</em> size/type limits and containment — one code
 * path, no second staging surface that could drift into a bypass.
 *
 * <p>{@link #stage} validates the batch, sniffs each file's MIME with Tika
 * (authoritative over the browser Content-Type), picks the per-kind size cap from
 * {@link UploadLimits}, and copies the bytes into the agent's
 * {@code attachments/staging/} dir under {@link WorkspacePathGuard} containment. It
 * returns {@link AttachmentService.Input} records — the same shape the agent-run
 * pipeline finalizes into {@code MessageAttachment} rows during the run.
 */
public final class UploadStaging {

    private UploadStaging() {}

    /**
     * Candidate extensions probed against {@link play.libs.MimeTypes} (via
     * {@link MimeExtensions}) when an upload's original filename carried no
     * extension — data lives in Play's bundled {@code mime-types.properties} plus
     * the {@code mimetype.*} overrides in {@code conf/application.conf}.
     */
    private static final String[] EXTENSION_CANDIDATES = {
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg",
            "avif", "heic", "heif",
            "mp3", "m4a", "aac", "wav", "ogg", "oga", "flac", "opus", "weba",
            "pdf", "txt", "md", "csv", "json", "html", "xml",
            "zip", "tar", "gz",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx"
    };

    /** What the bytes of a Matroska or an Ogg file say it is, a video or a recording: which of the two, its name says. */
    private static final Set<String> EITHER_KIND_CONTAINERS = Set.of("application/x-matroska", "application/ogg");

    /**
     * Validate + stage every uploaded file, returning the staged inputs. Fails
     * closed (4xx via {@link ApiResponses#error}) on an empty batch, too many
     * files, an invalid file, a bad filename, an oversized file, or a containment
     * escape — reusing {@link UploadLimits} so caps stay identical to chat uploads.
     */
    public static List<AttachmentService.Input> stage(Agent agent, Upload[] files) {
        validate(files);
        var stagingDir = acquireStagingDir(agent);
        var inputs = new ArrayList<AttachmentService.Input>();
        try {
            Files.createDirectories(stagingDir);
            for (var upload : files) {
                inputs.add(stageOne(stagingDir, upload));
            }
        } catch (IOException e) {
            ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "Upload failed: " + e.getMessage());
        }
        return inputs;
    }

    private static void validate(Upload[] files) {
        if (files == null || files.length == 0) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "No files uploaded");
        }
        int maxFiles = UploadLimits.maxFiles();
        if (files.length > maxFiles) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Too many files (max " + maxFiles + ")");
        }
        for (var u : files) {
            if (u == null || u.asFile() == null || !u.asFile().exists()) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid file upload");
            }
        }
    }

    private static Path acquireStagingDir(Agent agent) {
        var workspace = AgentService.workspacePath(agent.name);
        try {
            return WorkspacePathGuard.acquireContained(workspace, "attachments/staging");
        } catch (SecurityException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid upload target");
            throw ApiResponses.unreachable();
        }
    }

    private static AttachmentService.Input stageOne(Path stagingDir, Upload upload) throws IOException {
        var f = upload.asFile();
        var safeName = sanitizeFilename(upload.getFileName() != null ? upload.getFileName() : f.getName());
        if (safeName.isEmpty()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid filename: " + upload.getFileName());
        }
        var sniffedMime = sniffMime(f, upload.getContentType());
        var kind = MessageAttachment.kindForMime(sniffedMime);
        enforceCap(f, kind, upload.getFileName());

        var uuid = UUID.randomUUID().toString();
        var ext = extensionFromFilename(safeName);
        if (ext.isEmpty()) ext = canonicalExtensionForMime(sniffedMime);
        var onDiskName = uuid + (ext.isEmpty() ? "" : "." + ext);

        var target = acquireContainedOr400(stagingDir, onDiskName, upload.getFileName());
        Files.copy(f.toPath(), target, StandardCopyOption.REPLACE_EXISTING);

        return new AttachmentService.Input(uuid, safeName, sniffedMime, Files.size(target), kind);
    }

    /**
     * What {@link #stageMedia} did: the copy it staged, or why it staged none.
     *
     * @param refusal what is wrong with the file, to follow a colon; null when it was staged
     */
    public record StagedMedia(AttachmentService.@Nullable Input copy, @Nullable String refusal) {}

    /**
     * Stages a copy of {@code file}, a regular file the caller has resolved inside a workspace, as an upload named
     * {@code name} for {@code agentName}, whose turn no browser sent it (JF-1006). Only an image, audio or video within
     * the upload limit of its kind, and its bytes must say so: {@link #sniffMime} takes the name's word for bytes it does
     * not recognize, and a model given those would see nothing.
     *
     * @throws IOException when the file cannot be read or copied; no partial copy is left
     */
    public static StagedMedia stageMedia(String agentName, Path file, String name) throws IOException {
        var size = Files.size(file);
        if (size == 0) return new StagedMedia(null, "the file is empty");
        var content = contentMime(file);
        if (!EITHER_KIND_CONTAINERS.contains(content) && isNoMedia(content)) return noMedia(content);
        var mime = sniffMime(file.toFile(), null);
        if (isNoMedia(mime)) return noMedia(mime);
        var kind = MessageAttachment.kindForMime(mime);
        var cap = UploadLimits.forKind(kind);
        if (size > cap) {
            return new StagedMedia(null, "it is %d bytes, over the limit of %d for %s"
                    .formatted(size, cap, kind.toLowerCase(Locale.ROOT)));
        }
        var safeName = sanitizeFilename(name);
        var ext = extensionFromFilename(safeName);
        if (ext.isEmpty()) ext = canonicalExtensionForMime(mime);
        var uuid = UUID.randomUUID().toString();
        var stagingDir = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
        Files.createDirectories(stagingDir);
        var target = WorkspacePathGuard.acquireContained(stagingDir, uuid + (ext.isEmpty() ? "" : "." + ext));
        // O_NOFOLLOW: a link put at the name since the caller resolved it is refused rather than followed.
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            Files.copy(in, target);
        } catch (IOException e) {
            Files.deleteIfExists(target);
            throw e;
        }
        return new StagedMedia(new AttachmentService.Input(uuid, safeName.isEmpty() ? null : safeName, mime,
                Files.size(target), kind), null);
    }

    private static boolean isNoMedia(String mime) {
        return MessageAttachment.KIND_FILE.equals(MessageAttachment.kindForMime(mime));
    }

    private static StagedMedia noMedia(String mime) {
        return new StagedMedia(null, "its content is " + mime + ", and only an image, audio or video can be attached");
    }

    /** The type of {@code file} by its bytes alone, its name unseen. */
    private static String contentMime(Path file) throws IOException {
        try (var in = TikaInputStream.get(file)) {
            return TIKA.detect(in);
        }
    }

    /**
     * Tika reads file magic bytes, and the file's name where those say nothing or too
     * little — authoritative over the browser-declared Content-Type. The one exception
     * is WebM/Matroska audio-vs-video, resolved by {@link MatroskaTracks#disambiguate}.
     */
    private static String sniffMime(File f, @Nullable String browserMime) throws IOException {
        var sniffedMime = TIKA.detect(f);
        return MatroskaTracks.disambiguate(sniffedMime, browserMime, f.toPath());
    }

    private static void enforceCap(File f, String kind, String originalName) {
        var cap = UploadLimits.forKind(kind);
        if (f.length() > cap) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "%s too large: %s (max %d MB for %s)"
                    .formatted(UploadLimits.displayName(kind), originalName, cap / (1024 * 1024),
                            UploadLimits.displayName(kind)));
        }
    }

    private static @Nullable Path acquireContainedOr400(Path stagingDir, String leaf, String originalName) {
        try {
            return WorkspacePathGuard.acquireContained(stagingDir, leaf);
        } catch (SecurityException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid filename: " + originalName);
            return null; // unreachable — ApiResponses.error() throws
        }
    }

    private static String extensionFromFilename(String safeName) {
        var dot = safeName.lastIndexOf('.');
        if (dot < 0 || dot == safeName.length() - 1) return "";
        return safeName.substring(dot + 1).toLowerCase();
    }

    private static String canonicalExtensionForMime(String mime) {
        return MimeExtensions.forMime(mime, EXTENSION_CANDIDATES);
    }

    private static String sanitizeFilename(String name) {
        if (name == null) return "";
        var base = name.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        base = base.strip();
        while (base.startsWith(".")) base = base.substring(1);
        var cleaned = base.replaceAll("[^A-Za-z0-9._\\- ]", "_");
        if (cleaned.length() > 120) cleaned = cleaned.substring(0, 120);
        return cleaned;
    }
}
