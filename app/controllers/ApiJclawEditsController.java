package controllers;

import com.google.gson.JsonPrimitive;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.jspecify.annotations.Nullable;
import play.mvc.Controller;
import play.mvc.With;
import tools.JclawEditApprovals;
import utils.ApiResponses;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

/**
 * JF-339: the coding runs waiting for the operator's approval to edit JClaw's own files, and the operator's answer.
 * The chat page lists a conversation's on load and on every bus reconnect, since the bus replays nothing, and hears new
 * ones on {@link JclawEditApprovals#BUS_ASKED}. Each request's transcript record is a message of kind
 * {@link tools.JclawEditRecords#KIND}, read with the conversation's messages and heard on
 * {@link tools.JclawEditRecords#BUS_RECORD}.
 */
@With(AuthCheck.class)
public class ApiJclawEditsController extends Controller {

    private static final String KEY_FIELD = "field";
    private static final String KEY_ACTION = "action";

    /** The operator's answer to a request: {@code approve} or {@code decline}. */
    public record EditAnswer(String action) {}

    /** GET /api/subagents/jclaw-edits — the requests waiting in a web-chat conversation, oldest first. */
    @ApiResponse(responseCode = "200",
            content = @Content(array = @ArraySchema(schema = @Schema(implementation = JclawEditApprovals.Request.class))))
    @Operation(summary = "List the coding runs waiting in a web-chat conversation for approval to edit JClaw's own files")
    @AgentAccess(value = OPERATOR_ONLY, reason = "only the operator approves an edit of JClaw's own files")
    public static void pending(@Nullable Long conversationId) {
        if (conversationId == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'conversationId' is required",
                    KEY_FIELD, "conversationId");
            throw ApiResponses.unreachable();
        }
        renderJSON(GSON.toJson(JclawEditApprovals.pendingFor(conversationId).stream()
                .map(JclawEditApprovals.Request::toMap).toList()));
    }

    /**
     * POST /api/subagents/jclaw-edits/{id} — approve or decline a coding run that would edit JClaw's own files. An
     * action other than those two is a 400 naming the field, and leaves the request waiting; a request no longer
     * waiting is a 404. An approval after the conversation read outside content is a 409: the request closes and
     * nothing starts.
     */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = EditAnswer.class)))
    @Operation(summary = "Approve or decline a coding run that would edit JClaw's own files")
    @AgentAccess(value = OPERATOR_ONLY, reason = "only the operator approves an edit of JClaw's own files")
    public static void answer(String id) {
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var action = body.get(KEY_ACTION) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : null;
        switch (JclawEditApprovals.resolve(id, action)) {
            case JclawEditApprovals.Outcome.Answered(var taken) -> ApiResponses.ok(KEY_ACTION, taken);
            case JclawEditApprovals.Outcome.NotPending _ ->
                    ApiResponses.error(404, ApiResponses.NOT_FOUND, "This request is no longer waiting for an answer.");
            case JclawEditApprovals.Outcome.Refused(var message) ->
                    ApiResponses.error(400, ApiResponses.INVALID_REQUEST, message, KEY_FIELD, KEY_ACTION);
            case JclawEditApprovals.Outcome.Tainted(var message) ->
                    ApiResponses.error(409, ApiResponses.CONFLICT, message);
        }
    }
}
