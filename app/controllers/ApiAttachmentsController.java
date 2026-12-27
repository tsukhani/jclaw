package controllers;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import models.MessageAttachment;
import play.mvc.Controller;
import play.mvc.With;
import services.AgentService;
import services.AttachmentService;
import services.ConversationService;
import utils.ApiResponses;
import utils.HttpKeys;
import utils.ServedFiles;
import utils.WorkspacePathGuard;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Download endpoint for persisted chat-message attachments (JCLAW-279).
 * Resolves the storage path via the same workspace-bounded resolver used
 * for agent workspace files, sets a content-disposition appropriate for
 * the attachment kind (inline for raster image/audio so the browser previews,
 * attachment for everything else so the browser downloads), and streams
 * the bytes.
 */
@With(AuthCheck.class)
public class ApiAttachmentsController extends Controller {

    /**
     * GET /api/attachments/{uuid} — Serve the raw bytes for a persisted
     * attachment.
     *
     * @param uuid the attachment's client-facing key
     */
    @SuppressWarnings("java:S2259")
    @Operation(summary = "Stream the raw bytes of a persisted chat-message attachment (inline for media, attachment otherwise)")
    @AgentAccess(value = OWN_ONLY, reason = "an attachment in another agent's conversation is refused with agent_scope (JF-284)")
    public static void download(String uuid) {
        var att = MessageAttachment.findByUuid(uuid);
        // JCLAW-209: a deleted attachment's bytes are gone from the workspace; the
        // row is retained only as a record, so there is nothing to stream.
        if (att == null || att.deleted) notFound();
        if (!RequestPrincipal.mayReachAgentScopedRow(att.message.conversation.agent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE, "Attachment " + uuid + " belongs to another agent.");
        }

        // storagePath is workspace-relative and looks like
        // "<agentName>/attachments/<conversationId>/<uuid>.<ext>". Strip the
        // agent-name prefix so acquireWorkspacePath can do its lexical +
        // canonical check inside the workspace root.
        var agentName = att.message.conversation.agent.name;
        var prefix = agentName + "/";
        if (!att.storagePath.startsWith(prefix)) notFound();
        var relPath = att.storagePath.substring(prefix.length());

        var workspace = AgentService.workspacePath(agentName);
        Path path;
        try {
            path = WorkspacePathGuard.acquireContained(workspace, relPath);
        } catch (SecurityException _) {
            forbidden();
            return;  // javac definite-assignment: path is unassigned on this catch path
        }
        var file = path.toFile();
        if (!file.exists() || !file.isFile()) notFound();

        // Inline only for media a browser renders without executing, so the bytes of an SVG an agent
        // wrote never run on the app's origin. The chat's <img> and <audio> tags ignore the disposition.
        var inline = att.isAudio() || (att.isImage() && ServedFiles.isRasterImage(att.mimeType));
        var disposition = inline ? "inline" : "attachment";
        response.setHeader(HttpKeys.CONTENT_TYPE, att.mimeType);
        response.setHeader("Content-Disposition",
                disposition + "; filename=\"" + asciiSafeFilename(att.originalFilename) + "\""
                + "; filename*=UTF-8''" + percentEncodeFilename(att.originalFilename));
        response.setHeader("Cache-Control", "private, max-age=300");
        response.setHeader("Content-Security-Policy", ServedFiles.SANDBOX_CSP);
        renderBinary(file);
    }

    /**
     * DELETE /api/attachments/{uuid} — Free an attachment's bytes from the
     * workspace while retaining its record. The on-disk file is removed but the
     * row is kept (with {@code deleted=true}) so the chat UI can show a "deleted
     * from workspace" marker on reload, preserving the prompt/provenance as a
     * permanent record. Idempotent: deleting an already-deleted attachment is a
     * no-op success. Every view open on its conversation hears of a delete on the
     * {@code attachment.deleted} bus event, and of a no-op nothing.
     *
     * @param uuid the attachment's client-facing key
     */
    @SuppressWarnings("java:S2259")
    @Operation(summary = "Delete an attachment's bytes from the workspace, retaining its record")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "deletes attachment bytes out of any agent's workspace (JCLAW-1058)")
    public static void deleteAttachment(String uuid) {
        var att = MessageAttachment.findByUuid(uuid);
        if (att == null) notFound();
        AttachmentService.markDeleted(att);
        ok();
    }

    /**
     * GET /api/conversations/{id}/deleted-attachments — the uuids of the conversation's deleted attachments, oldest
     * first, which a view reads when its event bus reconnects: the bus replays none of the deletes it missed.
     *
     * @param id the conversation's id
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = String.class))))
    @Operation(summary = "List the uuids of a conversation's attachments deleted from the workspace, oldest first")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "the chat's views catching up on deletes; an agent reads each attachment's state from /messages")
    public static void deletedInConversation(Long id) {
        if (ConversationService.findById(id) == null) notFound();
        renderJSON(GSON.toJson(AttachmentService.deletedUuids(id)));
    }

    /**
     * Strip non-ASCII characters from a filename for the legacy {@code filename="..."}
     * directive — RFC 6266 requires this to be a pure ASCII fallback. The
     * companion {@code filename*=UTF-8''...} directive carries the full
     * UTF-8 name; modern browsers prefer the latter.
     */
    private static String asciiSafeFilename(String name) {
        if (name == null) return "file";
        var sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            sb.append((c >= 0x20 && c < 0x7F && c != '"' && c != '\\') ? c : '_');
        }
        var safe = sb.toString();
        return safe.isEmpty() ? "file" : safe;
    }

    /** Percent-encode for the RFC 6266 {@code filename*=UTF-8''...} directive. */
    private static String percentEncodeFilename(String name) {
        if (name == null) return "file";
        // URLEncoder encodes spaces as '+', which is wrong for RFC 5987 token
        // syntax (must be %20). Post-process to fix.
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
