package services;

import mcp.LoosenedServerPrograms;
import models.Agent;
import models.Message;
import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.db.jpa.JPA;
import services.transcription.LlmAudio;
import services.video.FrameSampler;
import utils.AppClock;
import utils.NoFollowWrite;
import utils.TikaHolder;
import utils.ToolErrorTemplates;
import utils.WorkspacePathGuard;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Vision/multimodal attachment lifecycle (JCLAW-25). Staged uploads land in
 * {@code workspace/{agent.name}/attachments/staging/{uuid}.{ext}} via
 * {@code ApiChatController.uploadChatFiles}; this service moves them to the
 * conversation-keyed final directory and writes the accompanying
 * {@link MessageAttachment} row when the send lands.
 */
public final class AttachmentService {

    /** Workspace-relative prefix for a conversation's attachment directory ({@code attachments/{conversationId}}). */
    private static final String ATTACHMENTS_DIR = "attachments/";
    private static final String STAGING_DIR = "attachments/staging";

    private AttachmentService() {}

    /**
     * Everything {@code ApiChatController.uploadChatFiles} returned to the
     * frontend, roundtripped verbatim on the send call. The last three
     * fields are client-supplied metadata we re-sniff on finalize to keep
     * authority on the server.
     *
     * @param attachmentId     server-issued id for the upload
     * @param originalFilename filename the user picked
     * @param mimeType         client-reported content type (re-sniffed on
     *                         finalize)
     * @param sizeBytes        client-reported size (re-verified on finalize)
     * @param kind             discriminator for special-rendered kinds
     *                         ({@code image}, {@code audio}, generic file);
     *                         re-sniffed on finalize
     */
    public record Input(
            String attachmentId,
            @Nullable String originalFilename,
            @Nullable String mimeType,
            long sizeBytes,
            String kind) {}

    /**
     * JCLAW-153: entity-lookup accessor for a single {@link MessageAttachment}
     * so controllers route through the service layer instead of calling
     * {@code MessageAttachment.findById(...)} raw. Thin passthrough relying on
     * the caller's ambient JPA transaction.
     */
    public static @Nullable MessageAttachment findById(Long id) {
        return MessageAttachment.findById(id);
    }

    /**
     * Move a staged upload to its conversation-keyed final path and persist
     * the {@link MessageAttachment} row. Re-sniffs MIME on finalize so
     * client-declared metadata never outranks filesystem truth. Caller must
     * be inside a JPA transaction, which commits the row; when it rolls back
     * instead, the file goes back to staging (JF-962), where the end of an
     * unsaved request deletes it, or keeps it for Queue again.
     */
    public static MessageAttachment finalizeAttachment(Agent agent, Message message, Input input) {
        if (input.attachmentId() == null || input.attachmentId().isBlank()) {
            throw new IllegalArgumentException("attachmentId is required");
        }
        var stagingDir = AgentService.acquireWorkspacePath(agent.name, STAGING_DIR);
        var stagedFile = findStagedFile(stagingDir, input.attachmentId())
                .orElseThrow(() -> new IllegalStateException(
                        "No staged attachment found for id " + input.attachmentId()
                                + " under " + stagingDir));

        String sniffedMime;
        long sizeBytes;
        try {
            sniffedMime = TikaHolder.TIKA.detect(stagedFile);
            sizeBytes = Files.size(stagedFile);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to inspect staged attachment: " + e.getMessage(), e);
        }
        // WebM/Matroska disambiguation, shared with UploadStaging.sniffMime
        // (JCLAW-165 follow-up + JCLAW-560): Tika sniffs every such container
        // as video/* regardless of track content. The upload's classification
        // (carried in input.mimeType) is the fast-path hint; without it the
        // container's track codecs decide, so an audio-only .webm re-sniffed
        // here keeps (or gains) its KIND_AUDIO classification either way.
        sniffedMime = MatroskaTracks.disambiguate(sniffedMime, input.mimeType(), stagedFile);
        var kind = MessageAttachment.kindForMime(sniffedMime);

        var leaf = stagedFile.getFileName().toString();
        var conversationDir = AgentService.acquireWorkspacePath(
                agent.name, ATTACHMENTS_DIR + message.conversation.id);
        try {
            Files.createDirectories(conversationDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create attachments directory: " + e.getMessage(), e);
        }
        var finalPath = WorkspacePathGuard.acquireContained(conversationDir, leaf);
        try {
            Files.move(stagedFile, finalPath, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to finalize staged attachment: " + e.getMessage(), e);
        }
        moveBackOnRollback(agent.name, finalPath, stagedFile);

        var att = new MessageAttachment();
        att.message = message;
        att.uuid = input.attachmentId();
        // Original filename is sanitized at upload time and passed through the
        // frontend unchanged; re-sanitizing here would be defensive but empty
        // (uploadChatFiles already rejects unsafe leaves).
        att.originalFilename = input.originalFilename() != null ? input.originalFilename() : leaf;
        att.storagePath = toStoragePath(agent.name, message.conversation.id, leaf);
        att.mimeType = sniffedMime;
        att.sizeBytes = sizeBytes;
        att.kind = kind;
        att.save();
        return att;
    }

    /** Takes both paths resolved: finding a workspace reads its agent's row, which a transaction's completion cannot. */
    private static void moveBackOnRollback(String agentName, Path finalPath, Path stagedFile) {
        Tx.afterCompletion(committed -> {
            if (Boolean.TRUE.equals(committed)) return;
            try {
                Files.move(finalPath, stagedFile);
            } catch (IOException e) {
                EventLogger.warn("queue", agentName, null, "Could not stage %s again after its message was not saved: %s"
                        .formatted(stagedFile.getFileName(), e.getClass().getSimpleName()));
            }
        });
    }

    private static final DateTimeFormatter GENERATED_TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /**
     * Persist a tool-generated image (JCLAW-227). Unlike {@link #finalizeAttachment}, the bytes come
     * straight from {@code services.imagegen.ImageGenerationService} (not a staged upload), so they're
     * written directly to the conversation-keyed final directory and the {@link MessageAttachment} row
     * is flagged {@code generated = true} with the supplied {@code generationMetadata} JSON (prompt,
     * model, provider). Caller must be inside a JPA transaction — this only calls {@code save()}.
     */
    public static MessageAttachment persistGeneratedImage(Agent agent, Message message, byte[] bytes,
            String mimeType, String generationMetadata) {
        return persistGeneratedAttachment(agent, message, bytes, mimeType, generationMetadata, null);
    }

    /**
     * As {@link #persistGeneratedImage} for any tool-produced content
     * (JCLAW-562). {@code displayFilename} overrides the default
     * {@code generated-<timestamp>} chip name when a tool wants stable,
     * meaningful attachment names.
     */
    public static MessageAttachment persistGeneratedAttachment(Agent agent, Message message, byte[] bytes,
            String mimeType, @Nullable String generationMetadata, @Nullable String displayFilename) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("generated attachment bytes are required");
        }
        var mime = (mimeType == null || mimeType.isBlank()) ? "image/png" : mimeType;
        var uuid = UUID.randomUUID().toString();
        var ext = extensionForMime(mime);
        var leaf = uuid + "." + ext;
        var conversationDir = AgentService.acquireWorkspacePath(
                agent.name, ATTACHMENTS_DIR + message.conversation.id);
        try {
            Files.createDirectories(conversationDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create attachments directory: " + e.getMessage(), e);
        }
        var finalPath = WorkspacePathGuard.acquireContained(conversationDir, leaf);
        try {
            Files.write(finalPath, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write generated image: " + e.getMessage(), e);
        }

        var att = new MessageAttachment();
        att.message = message;
        att.uuid = uuid;
        att.originalFilename = displayFilename != null && !displayFilename.isBlank()
                ? displayFilename
                : "generated-" + GENERATED_TS.format(AppClock.now().atZone(ZoneId.systemDefault())) + "." + ext;
        att.storagePath = toStoragePath(agent.name, message.conversation.id, leaf);
        att.mimeType = mime;
        att.sizeBytes = bytes.length;
        att.kind = MessageAttachment.kindForMime(mime);
        att.generated = true;
        att.generationMetadata = generationMetadata;
        att.save();
        return att;
    }

    /**
     * JCLAW-234: create a zero-length placeholder row for an async video generation. The
     * {@code generate_video} tool (JCLAW-235) calls this at submit time so the chat can show a
     * "generating" card immediately; {@link #fillGeneratedVideo} writes the real bytes once the job
     * succeeds. No file is written yet — the {@code storagePath} is reserved and the byte file appears on
     * fill. Caller must be inside a JPA transaction.
     */
    public static MessageAttachment createGeneratedVideoPlaceholder(Agent agent, Message message,
            Long generationJobId, @Nullable String generationMetadata) {
        var uuid = UUID.randomUUID().toString();
        var leaf = uuid + ".mp4";
        var att = new MessageAttachment();
        att.message = message;
        att.uuid = uuid;
        att.originalFilename =
                "generated-" + GENERATED_TS.format(AppClock.now().atZone(ZoneId.systemDefault())) + ".mp4";
        att.storagePath = toStoragePath(agent.name, message.conversation.id, leaf);
        att.mimeType = "video/mp4";
        att.sizeBytes = 0; // filled on job success
        att.kind = MessageAttachment.KIND_VIDEO;
        att.generated = true;
        att.generationMetadata = generationMetadata;
        att.generationJobId = generationJobId;
        att.save();
        return att;
    }

    /**
     * JCLAW-234: write the produced video bytes into a placeholder created by
     * {@link #createGeneratedVideoPlaceholder} and update its size / MIME. Called by the job runner on
     * success. Caller must be inside a JPA transaction.
     */
    public static void fillGeneratedVideo(MessageAttachment att, byte[] bytes, String mimeType) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("generated video bytes are required");
        }
        var path = resolveOnDisk(att);
        // The name was made minutes ago, time enough for a command to put a link there, which the guard resolves.
        if (LoosenedServerPrograms.refusesWrite(path)) {
            var agentName = att.message.conversation.agent.name;
            throw new IllegalArgumentException(ToolErrorTemplates.fsServerProgram(
                    att.storagePath.substring(agentName.length() + 1)).whatBroke());
        }
        try {
            Files.createDirectories(path.getParent());
            NoFollowWrite.write(path, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write generated video: " + e.getMessage(), e);
        }
        att.sizeBytes = bytes.length;
        if (mimeType != null && !mimeType.isBlank()) att.mimeType = mimeType;
        att.save();
    }

    private static String extensionForMime(String mime) {
        return switch (mime) {
            case "image/jpeg" -> "jpg";
            case "image/webp" -> "webp";
            case "image/gif" -> "gif";
            // JCLAW-765: the documents tool can now produce a downloadable attachment,
            // so a generated file's on-disk leaf must carry an honest extension.
            case "application/pdf" -> "pdf";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx";
            case "text/html" -> "html";
            default -> "png";
        };
    }

    /**
     * Read a finalized attachment's bytes and encode them as a
     * {@code data:<mime>;base64,<bytes>} URL suitable for the OpenAI
     * {@code image_url.url} content part. Used by {@code VisionAudioAssembler} when
     * assembling the LLM request for a vision-capable model.
     */
    public static String readAsDataUrl(MessageAttachment att) {
        return "data:" + att.mimeType + ";base64," + readAsBase64(att);
    }

    /**
     * Read a finalized attachment's bytes and encode them as bare base64.
     * Used by {@link #readAsDataUrl}.
     */
    public static String readAsBase64(MessageAttachment att) {
        return Base64.getEncoder().encodeToString(readBytes(att));
    }

    /**
     * Read a finalized attachment's raw bytes from disk. Used by
     * {@code GenerateImageTool} to send a source image.
     */
    public static byte[] readBytes(MessageAttachment att) {
        var path = resolveOnDisk(att);
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read attachment bytes: " + e.getMessage(), e);
        }
    }

    /**
     * Flags {@code att}'s row deleted, which keeps its prompt and provenance (JCLAW-209), and once that commits frees
     * its bytes ({@link #deleteFilesAfterCommit}, and a generated image's copy for the model) and tells every view of
     * its conversation ({@link NotificationBus#BUS_ATTACHMENT_DELETED}); false, with nothing done or told, when it
     * already was.
     */
    public static boolean markDeleted(MessageAttachment att) {
        if (att.deleted) return false;
        att.deleted = true;
        att.save();
        deleteFilesAfterCommit(List.of(att));
        ToolImageDeletion.deleteCopiesForModelAfterCommit(List.of(att));
        NotificationBus.publishDetachedAfterCommit(NotificationBus.BUS_ATTACHMENT_DELETED,
                Map.of("conversationId", att.message.conversation.id, "uuid", att.uuid));
        return true;
    }

    /** The uuids of {@code conversationId}'s attachments deleted from the workspace, oldest first. */
    public static List<String> deletedUuids(Long conversationId) {
        return JPA.em().createQuery("SELECT a.uuid FROM MessageAttachment a WHERE a.message.conversation.id = :c"
                        + " AND a.deleted = true ORDER BY a.id", String.class)
                .setParameter("c", conversationId)
                .getResultList();
    }

    /**
     * Deletes the files of {@code attachments}, rows the caller's transaction deletes or flags deleted, once it commits,
     * so a delete that rolls back keeps them. Call it while the rows still resolve: each path is found now. Best-effort:
     * a file already gone is no failure, and one that cannot be deleted is logged. A row whose path lies outside its
     * agent's prefix is skipped: its agent was renamed since (JCLAW-1476), its folder moved with the workspace, and
     * resolving the old path would name another file.
     */
    public static void deleteFilesAfterCommit(Collection<MessageAttachment> attachments) {
        var files = new ArrayList<Path>();
        for (var att : attachments) {
            if (!att.storagePath.startsWith(att.message.conversation.agent.name + "/")) continue;
            try {
                files.add(ownName(att));
            } catch (SecurityException e) {
                Logger.warn("Failed to delete attachment file %s: %s", att.uuid, e.getMessage());
            }
        }
        if (files.isEmpty()) return;
        Tx.afterCommit(() -> files.forEach(file -> {
            try {
                deleteFiles(file);
            } catch (IOException | UncheckedIOException e) {
                Logger.warn("Failed to delete attachment file %s: %s", file.getFileName(), e.getMessage());
            }
        }));
    }

    /**
     * The attachment's own name in its folder, the folder resolved through the workspace guard. Unlike
     * {@link #resolveOnDisk}, a name that is a link stays the link, so a delete removes the link, not what it names.
     */
    private static Path ownName(MessageAttachment att) {
        var agentName = att.message.conversation.agent.name;
        var relative = att.storagePath.substring(agentName.length() + 1);
        var slash = relative.lastIndexOf('/');
        var folder = AgentService.acquireWorkspacePath(agentName, slash < 0 ? "" : relative.substring(0, slash));
        return folder.resolve(relative.substring(slash + 1));
    }

    /**
     * {@code file}, an attachment's own name, and what was made from it beside it, kind-agnostic: audio leaves a
     * transcoded sibling (JCLAW-654), and freeing only the original left a playable copy; a video leaves its sampled
     * frames. Each goes by name: a link is deleted as a link.
     */
    private static void deleteFiles(Path file) throws IOException {
        Files.deleteIfExists(file);
        Files.deleteIfExists(LlmAudio.cachePath(file));
        var frames = FrameSampler.framesFolder(file);
        if (Files.isDirectory(frames, LinkOption.NOFOLLOW_LINKS)) AtomicDirSwap.deleteRecursive(frames);
        else Files.deleteIfExists(frames);
    }

    /**
     * JCLAW-209: reclaim a conversation's attachment bytes from the workspace. Every attachment in a
     * conversation is stored under one directory ({@code {agent}/attachments/{conversationId}/}), so a
     * recursive sweep of that directory frees them all at once. Called by {@code ConversationDeletionCascade}
     * before the row cascade so deleting a conversation doesn't orphan its files on disk. Best-effort —
     * a missing directory (no attachments were ever written) is a quiet no-op.
     */
    public static void deleteConversationAttachments(String agentName, long conversationId) {
        var dir = conversationFolder(agentName, conversationId);
        if (dir != null) deleteConversationFolder(dir, conversationId);
    }

    /**
     * {@link #deleteConversationAttachments} once the caller's transaction commits. The folder is found now, so call it
     * while the agent's row still leads to the workspace its files are in, a subagent's to its root's.
     */
    static void deleteConversationAttachmentsAfterCommit(String agentName, long conversationId) {
        var dir = conversationFolder(agentName, conversationId);
        if (dir != null) Tx.afterCommit(() -> deleteConversationFolder(dir, conversationId));
    }

    private static @Nullable Path conversationFolder(@Nullable String agentName, long conversationId) {
        if (agentName == null) return null;
        try {
            return AgentService.acquireWorkspacePath(agentName, ATTACHMENTS_DIR + conversationId);
        } catch (SecurityException e) {
            Logger.warn("Refused attachment-dir resolution for conversation %d: %s", conversationId, e.getMessage());
            return null;
        }
    }

    private static void deleteConversationFolder(Path dir, long conversationId) {
        if (!Files.isDirectory(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException _) { /* best-effort per-entry */ }
                    });
        } catch (IOException e) {
            Logger.warn("Failed to delete attachment dir for conversation %d: %s", conversationId, e.getMessage());
        }
    }

    /**
     * Canonical {@code storagePath} layout for a finalized attachment:
     * {@code {agentName}/attachments/{conversationId}/{leaf}}. The
     * {@code agentName} prefix is what {@link #resolveOnDisk} strips back off
     * to recover the workspace-relative path — defining the format here once
     * keeps the writer and reader from drifting apart on the prefix shape.
     */
    static String toStoragePath(String agentName, long conversationId, String leaf) {
        return agentName + "/attachments/" + conversationId + "/" + leaf;
    }

    /**
     * Resolve a finalized attachment's {@code storagePath} to its on-disk
     * location. The {@code storagePath} is {@code {agentName}/...}; strip the
     * agent-name prefix (the workspace root already keys on the agent) and
     * re-validate the remainder through the workspace path guard.
     */
    public static Path resolveOnDisk(MessageAttachment att) {
        var agentName = att.message.conversation.agent.name;
        return AgentService.acquireWorkspacePath(
                agentName, att.storagePath.substring(agentName.length() + 1));
    }

    /**
     * Where a finalized attachment's file is, by its {@code storagePath} alone, unguarded. The path names the agent whose
     * conversation holds it, and a subagent's files are in its root agent's workspace, so that name is no folder of its
     * own.
     */
    public static Path storedFile(MessageAttachment att) {
        var slash = att.storagePath.indexOf('/');
        return AgentService.workspacePath(att.storagePath.substring(0, slash)).resolve(att.storagePath.substring(slash + 1));
    }

    /**
     * The attachment's path <b>relative to the agent's workspace root</b> — exactly the form the
     * documents / filesystem tools expect (they resolve via
     * {@code AgentService.acquireWorkspacePath(agent.name, path)}). Strips the {@code {agentName}/}
     * prefix from {@link #toStoragePath storagePath}, mirroring {@link #resolveOnDisk}'s prefix
     * handling. Surfaced into the caption block (JCLAW-215 follow-up) so a non-vision agent can
     * move / copy / forward the image file with the tools even though it can't read the bytes.
     */
    public static String workspaceRelativePath(MessageAttachment att) {
        var agentName = att.message.conversation.agent.name;
        return att.storagePath.substring(agentName.length() + 1);
    }

    /** A generated attachment resolved to a sendable on-disk file + the display name a
     *  channel should title the upload with. */
    public record ResolvedGeneratedFile(File file, String displayName) {}

    /**
     * Resolve a persisted generated attachment to a sendable on-disk file for
     * out-of-band channel delivery (the Telegram / Slack upload paths), or
     * {@code null} to skip: no such row, not a generated attachment, or its bytes
     * were never written — e.g. a reserved {@code generate_video} placeholder whose
     * job is still running. Caller must be inside a JPA transaction, since this walks
     * {@code message.conversation.agent} to locate the workspace.
     */
    public static @Nullable ResolvedGeneratedFile resolveGeneratedForSend(String uuid) {
        var att = MessageAttachment.findByUuid(uuid);
        if (att == null || !att.generated) return null;
        var file = resolveOnDisk(att).toFile();
        if (!file.exists() || !file.isFile() || file.length() == 0) return null;
        return new ResolvedGeneratedFile(file, att.originalFilename);
    }

    /**
     * Locate the staged file for a given uuid: the entry named {@code uuid}, or {@code uuid + "." + ext}, the layout every
     * stager writes ({@code UploadStaging} and the channel downloaders take {@code ext} from after a name's last dot).
     */
    private static Optional<Path> findStagedFile(Path stagingDir, String uuid) {
        if (!Files.isDirectory(stagingDir)) return Optional.empty();
        try (var stream = Files.list(stagingDir)) {
            return stream.filter(p -> isStagedAs(p, uuid)).findFirst();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list staging dir: " + e.getMessage(), e);
        }
    }

    private static boolean isStagedAs(Path file, String uuid) {
        var name = file.getFileName().toString();
        if (name.equals(uuid)) return true;
        // A dot past the extension's names what was made beside the file, its <file>.llm.mp3 or <file>.frames.
        return name.startsWith(uuid + ".") && name.indexOf('.', uuid.length() + 1) < 0;
    }

    /**
     * Delete the staged files of a request that will never run, which nothing else would clear (JF-792). An id names one
     * request's files only: every stager mints a fresh UUID per file, and the chat page uploads afresh for each send.
     *
     * @throws IOException once every file has been tried, naming each one that could not be deleted
     */
    public static void discardStaged(String agentName, List<Input> inputs) throws IOException {
        // A blank id would match every dotfile in the folder, and a null one every file named "null.*".
        var ids = inputs.stream().map(Input::attachmentId).filter(id -> id != null && !id.isBlank()).toList();
        if (ids.isEmpty()) return;
        var stagingDir = AgentService.acquireWorkspacePath(agentName, STAGING_DIR);
        if (!Files.isDirectory(stagingDir)) return;
        List<Path> staged;
        try (var stream = Files.list(stagingDir)) {
            staged = stream.filter(p -> ids.stream().anyMatch(id -> isStagedAs(p, id))).toList();
        }
        var failed = new ArrayList<String>();
        for (var file : staged) {
            // Each file on its own, so one that cannot be deleted does not keep the others.
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                failed.add(file.getFileName() + " (" + e.getClass().getSimpleName() + ")");
            }
        }
        if (!failed.isEmpty()) throw new IOException(String.join(", ", failed));
    }

    /**
     * What {@link #restage} staged: every file of the request, or, once one could not go, none and that one's name.
     *
     * @param missing the name of the file found in neither place, or found as a link; null when every file was staged
     */
    public record Restaged(List<Input> files, @Nullable String missing) {}

    /**
     * The files of a stopped request, staged for it to be sent again (JF-689). One still staged is kept as it is; one its
     * turn already moved into the conversation's folder is copied back under a fresh id, since the stopped request's row
     * keeps its own. All or none: once one is found in neither place, or as a link, the copies made for the others are
     * deleted, so the request never runs without a file it was sent with.
     *
     * @throws IOException when a copy fails, once the copies made before it, that one's included, are deleted
     */
    public static Restaged restage(String agentName, long conversationId, List<Input> inputs) throws IOException {
        if (inputs.isEmpty()) return new Restaged(List.of(), null);
        var stagingDir = AgentService.acquireWorkspacePath(agentName, STAGING_DIR);
        var conversationDir = AgentService.acquireWorkspacePath(agentName, ATTACHMENTS_DIR + conversationId);
        var out = new ArrayList<Input>();
        var made = new ArrayList<Input>();
        try {
            for (var input : inputs) {
                var id = input.attachmentId();
                var name = input.originalFilename() != null ? input.originalFilename() : input.kind();
                if (id == null || id.isBlank()) return dropCopies(agentName, made, name);
                if (findStagedFile(stagingDir, id).isPresent()) {
                    out.add(input);
                    continue;
                }
                var moved = findStagedFile(conversationDir, id);
                if (moved.isEmpty()) return dropCopies(agentName, made, name);
                var leaf = moved.get().getFileName().toString();
                var source = ownFile(conversationDir, leaf);
                if (source == null) {
                    EventLogger.warn("queue", agentName, null,
                            "Did not queue a request again: its file %s is a link, not a file of its own".formatted(leaf));
                    return dropCopies(agentName, made, name);
                }
                var fresh = new Input(UUID.randomUUID().toString(), input.originalFilename(), input.mimeType(),
                        input.sizeBytes(), input.kind());
                made.add(fresh);
                Files.createDirectories(stagingDir);
                var copy = WorkspacePathGuard.acquireContained(stagingDir, fresh.attachmentId() + leaf.substring(id.length()));
                // O_NOFOLLOW: a link put at the name since ownFile looked is refused rather than followed.
                try (var in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                    Files.copy(in, copy);
                }
                out.add(fresh);
            }
        } catch (IOException | RuntimeException e) {
            try {
                discardStaged(agentName, made);
            } catch (IOException left) {
                e.addSuppressed(left);
            }
            throw e;
        }
        return new Restaged(out, null);
    }

    /**
     * A copy of {@code source} for {@code into}, a row of another conversation of the same agent (JF-233), with a uuid
     * and a path in {@code into}'s folder of its own. A file in {@code source}'s conversation folder is copied there, so
     * deleting either conversation leaves the other's; one that is gone, or no file of its own there, leaves the copy
     * marked deleted, so it never shares {@code source}'s file. Not saved; the caller's transaction holds both rows.
     */
    public static MessageAttachment copyInto(MessageAttachment source, Message into) throws IOException {
        var agentName = into.conversation.agent.name;
        var copy = new MessageAttachment();
        copy.message = into;
        copy.uuid = UUID.randomUUID().toString();
        copy.originalFilename = source.originalFilename;
        copy.mimeType = source.mimeType;
        copy.sizeBytes = source.sizeBytes;
        copy.kind = source.kind;
        copy.transcript = source.transcript;
        copy.caption = source.caption;
        copy.videoSummary = source.videoSummary;
        copy.videoInterpretation = source.videoInterpretation;
        copy.videoInterpretationModel = source.videoInterpretationModel;
        copy.generated = source.generated;
        copy.generationMetadata = source.generationMetadata;
        // A job still running finds its row by this id and fills that one only, so the copy keeps none.
        copy.generationJobId = null;
        var name = source.storagePath.substring(source.storagePath.lastIndexOf('/') + 1);
        var rest = name.startsWith(source.uuid) ? name.substring(source.uuid.length()) : "-" + name;
        copy.storagePath = toStoragePath(agentName, into.conversation.id, copy.uuid + rest);
        // A path under another prefix is no file of the source's own: an agent rename leaves the old name's prefix.
        var folderPrefix = toStoragePath(agentName, source.message.conversation.id, "");
        var file = source.deleted || !source.storagePath.startsWith(folderPrefix) ? null
                : ownFile(AgentService.acquireWorkspacePath(agentName, ATTACHMENTS_DIR + source.message.conversation.id),
                        source.storagePath.substring(folderPrefix.length()));
        if (file == null) {
            copy.deleted = true;
            return copy;
        }
        var targetDir = AgentService.acquireWorkspacePath(agentName, ATTACHMENTS_DIR + into.conversation.id);
        Files.createDirectories(targetDir);
        var target = WorkspacePathGuard.acquireContained(targetDir, copy.uuid + rest);
        // O_NOFOLLOW: a link put at the name since ownFile looked is refused rather than followed.
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            Files.copy(in, target);
        }
        return copy;
    }

    private static Restaged dropCopies(String agentName, List<Input> made, String missing) throws IOException {
        discardStaged(agentName, made);
        return new Restaged(List.of(), missing);
    }

    /**
     * {@code leaf} of {@code folder} when it is a file of its own; null for a link, whose target may lie outside the
     * workspace, and for a hard link, which shares another file's bytes: either would carry that file into the request.
     */
    private static @Nullable Path ownFile(Path folder, String leaf) {
        if (!Files.isRegularFile(folder.resolve(leaf), LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            return WorkspacePathGuard.acquireContained(folder, leaf);
        } catch (SecurityException _) {
            return null;
        }
    }

    /**
     * JCLAW-1231: the per-attachment JSON the chat UI reads, shared by the conversation-reload
     * response and the live SSE {@code tool_call} frame so the two cannot drift apart.
     */
    public static Map<String, Object> toView(MessageAttachment a) {
        var view = new LinkedHashMap<String, Object>();
        view.put("uuid", a.uuid);
        view.put("originalFilename", a.originalFilename);
        view.put("mimeType", a.mimeType);
        view.put("sizeBytes", a.sizeBytes);
        view.put("kind", a.kind);
        view.put("generated", a.generated); // JCLAW-227: chat UI badges tool-generated images
        view.put("deleted", a.deleted); // JCLAW-209: chip shows a "deleted from workspace" marker
        if (a.generationMetadata != null) view.put("generationMetadata", a.generationMetadata);
        if (a.generationJobId != null) view.put("generationJobId", a.generationJobId); // JCLAW-234: chat polls this job
        return view;
    }

    public static List<Map<String, Object>> toViews(List<MessageAttachment> attachments) {
        return attachments.stream().map(AttachmentService::toView).toList();
    }
}
