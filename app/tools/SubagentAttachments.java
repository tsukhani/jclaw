package tools;

import agents.DangerousActionGate;
import agents.MediaAccess;
import agents.ToolContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import models.Agent;
import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.AttachmentService;
import services.Tx;
import services.UploadLimits;
import services.UploadStaging;
import services.WorkspaceFiles;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * JF-1006: the files a {@code subagent_spawn} call names for its child. Every one is copied into the staging folder an
 * upload lands in before any of the child's rows is written, so a file that cannot be delivered starts no child, and one
 * that can becomes an attachment of the child's first message, which each model is shown as it is shown an upload.
 */
final class SubagentAttachments {

    static final String ARG_ATTACHMENTS = "attachments";

    private static final String NOT_STARTED = " No subagent was started.";

    private static final String ID = "(\\p{XDigit}{8}(?:-\\p{XDigit}{4}){3}-\\p{XDigit}{12})";

    /** An attachment's id, alone or as the leaf of the path a turn shows its model the file by. */
    private static final Pattern ATTACHMENT = Pattern.compile(
            ID + "|(?:\\./)?attachments/(\\d{1,18})/" + ID + "(?:\\.[^/.]+)?");

    private SubagentAttachments() {}

    /** The files a call names, none when it names no list; {@code error} non-null when the list is malformed. */
    record Named(List<String> files, @Nullable String error) {
        static final Named NONE = new Named(List.of(), null);
    }

    /** The list {@code obj}, a call's arguments or one of its {@code tasks[]} objects, names. */
    static Named named(JsonObject obj) {
        var value = obj.get(ARG_ATTACHMENTS);
        if (value == null || value.isJsonNull()) return Named.NONE;
        if (!(value instanceof JsonArray list)) return malformed();
        var files = new ArrayList<String>();
        for (var item : list) {
            if (!(item instanceof JsonPrimitive p) || !p.isString() || p.getAsString().isBlank()) return malformed();
            files.add(p.getAsString().strip());
        }
        return new Named(files, null);
    }

    private static Named malformed() {
        return new Named(List.of(), "Error: '" + ARG_ATTACHMENTS + "' must be a list of strings, each the id or the path "
                + "of an attachment in this conversation, or the path of a file in your workspace." + NOT_STARTED);
    }

    /**
     * Why this spawn takes none of {@code files}, whatever they are; null when it may. Only a child in a conversation of
     * its own on JClaw's own runtime has a first message to carry them.
     */
    static @Nullable String refusal(List<String> files, String mode, boolean acp) {
        if (files.isEmpty()) return null;
        if (acp) return takesNone("runtime=\"acp\"", "a coding harness is given only the task's text");
        if (SubagentSpawnTool.MODE_INLINE.equals(mode)) {
            return takesNone("mode=\"inline\"", "only a child in its own conversation is given files; use mode=\"session\"");
        }
        var most = UploadLimits.maxFiles();
        if (files.size() > most) {
            return "Error: a subagent takes at most %d attachments, and %d were named.".formatted(most, files.size())
                    + NOT_STARTED;
        }
        if (DangerousActionGate.guestTurn(ToolContext.conversationId())) {
            return "Error: this turn is not the owner's, and only the owner's turn can give a subagent files. Spawning "
                    + "again with '" + ARG_ATTACHMENTS + "' will be refused too." + NOT_STARTED;
        }
        return null;
    }

    private static String takesNone(String mode, String why) {
        return "Error: " + mode + " takes no '" + ARG_ATTACHMENTS + "': " + why + "." + NOT_STARTED;
    }

    /** The child's message with its files staged, or why one of them cannot be delivered, with none left staged. */
    record Staged(ChildMessage message, @Nullable String error) {}

    /** {@code task} with a copy of its own of each of {@code files}, which {@link #refusal} let through. */
    static Staged stage(Agent spawner, String task, List<String> files) {
        var copies = new ArrayList<AttachmentService.Input>();
        var message = new ChildMessage(task, spawner.name, copies);
        for (var file : files) {
            String refusal;
            try {
                var source = source(spawner, file);
                var staged = source.file() == null ? null
                        : UploadStaging.stageMedia(spawner.name, source.file(), source.name());
                if (staged != null && staged.copy() != null) {
                    copies.add(staged.copy());
                    continue;
                }
                refusal = String.valueOf(staged != null ? staged.refusal() : source.refusal());
            } catch (IOException | RuntimeException e) {
                refusal = "reading it failed: " + e.getMessage();
            }
            message.discardFiles();
            return new Staged(ChildMessage.of(task),
                    "Error: attachment '" + file + "' cannot be delivered: " + refusal
                            + (refusal.endsWith(".") ? "" : ".") + NOT_STARTED);
        }
        return new Staged(files.isEmpty() ? ChildMessage.of(task) : message, null);
    }

    /** The file a name stands for and the name its copy keeps, or why it stands for none. */
    private record Source(@Nullable Path file, String name, @Nullable String refusal) {
        static Source none(String refusal) { return new Source(null, "", refusal); }
    }

    private static Source source(Agent spawner, String file) {
        var conversationId = ToolContext.conversationId();
        var match = ATTACHMENT.matcher(file);
        if (match.matches()) {
            if (match.group(1) != null) return ofConversation(spawner, conversationId, match.group(1));
            // Another conversation's folder is a workspace path like any other, for a turn that can open files.
            if (Long.valueOf(match.group(2)).equals(conversationId)) {
                return ofConversation(spawner, conversationId, match.group(3));
            }
        }
        return ofWorkspace(spawner, file);
    }

    private static Source ofConversation(Agent spawner, @Nullable Long conversationId, String uuid) {
        if (conversationId == null) return Source.none("this turn has no conversation to take an attachment from");
        return Tx.run(() -> {
            MessageAttachment att = MessageAttachment.find(
                    "uuid = ?1 and message.conversation.id = ?2 and deleted = false",
                    uuid.toLowerCase(Locale.ROOT), conversationId).first();
            if (att == null) return Source.none("this conversation has no such attachment");
            return file(spawner, AttachmentService.resolveOnDisk(att), att.originalFilename,
                    "its file is no longer in the workspace");
        });
    }

    private static Source ofWorkspace(Agent spawner, String path) {
        if (!ToolContext.offersAnyOf(MediaAccess.FILE_TOOLS)) {
            return Source.none("this turn has no tool that opens workspace files, so only an attachment of this "
                    + "conversation can be passed on");
        }
        var workspace = AgentService.workspacePath(spawner.name);
        try {
            var file = WorkspaceFiles.acquireInWorkspace(workspace, path);
            return file(spawner, file, String.valueOf(file.getFileName()), "there is no such file in your workspace");
        } catch (SecurityException | InvalidPathException _) {
            return Source.none("it is not a path of a file of its own inside your workspace");
        }
    }

    private static Source file(Agent spawner, Path file, String name, String missing) {
        if (WorkspacePathGuard.isInSkillCredentials(AgentService.workspacePath(spawner.name), file)) {
            return Source.none("it is in a skill's credentials folder");
        }
        return Files.isRegularFile(file) ? new Source(file, name, null) : Source.none(missing);
    }
}
