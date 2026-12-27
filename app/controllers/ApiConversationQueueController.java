package controllers;

import agents.SideConversations;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import models.ChannelType;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import play.db.jpa.NoTransaction;
import play.mvc.Controller;
import play.mvc.With;
import services.ConversationQueue;
import services.ConversationService;
import services.InterruptedRequests;
import services.Tx;
import utils.ApiResponses;
import utils.JsonArgs;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Chat's Queue panel (JF-228): what the operator does to the requests waiting in a web conversation's line, and to the
 * side conversations its Side subpanel lists (JF-692): include one's answer in the line, or reorder the list. Each write
 * changes the server's line, so every tab open on the conversation reads the same one (the conversation stream's
 * {@code queue} cue starts their reads). A request a write names by its id that no longer waits answers 409
 * {@link ApiResponses#QUEUE_ITEM_GONE} and changes nothing. Another channel's conversation answers 400: its waiting
 * messages are its senders', not the operator's, bar a message the operator sent there from Chat, which Cancel takes.
 *
 * <p>{@code @NoTransaction}: a write that runs the next request must not wait on a request transaction's commit, and
 * each stores the line's order and pauses in a transaction of its own.
 */
@With(AuthCheck.class)
public class ApiConversationQueueController extends Controller {

    /**
     * @param result what the write did: {@code done}; Run now {@code stopped}, {@code promoted} or {@code started};
     *               Steer {@code steered} or {@code missed}; Queue again {@code queued} or {@code started}
     */
    public record ResultResponse(String result) {}

    /** @param changed how many requests the write changed */
    public record ChangedResponse(int changed) {}

    /** @param turn the id of the turn the page shows running, which Run now stops; omitted, nothing is stopped */
    public record RunNowRequest(@Nullable Long turn) {}

    /**
     * @param form {@code redirect} or {@code ask}
     * @param turn the id of the turn the page shows running; omitted, the request joins whatever runs
     */
    public record SteerRequest(String form, @Nullable Long turn) {}

    /**
     * @param to    the place to move it to, 0 first, among the requests {@code order} lists
     * @param order the waiting requests' ids in the order the page shows them; another line than the one waiting now
     *              refuses the move
     */
    public record MoveRequest(int to, List<Long> order) {}

    /**
     * @param to    the place to move it to, 0 first, among the sides {@code order} lists
     * @param order the side conversations' ids in the order the page lists them
     */
    public record SideMoveRequest(int to, List<Long> order) {}

    private static final String ALWAYS_INTERRUPT_WEB_ONLY = "Always interrupt is offered only on web conversations.";
    private static final String HISTORY_WEB_ONLY = "Only a web conversation keeps answered and interrupted requests.";

    public record AlwaysInterruptRequest(boolean on) {}

    public record AlwaysInterruptResponse(boolean alwaysInterrupt) {}

    /**
     * POST /api/conversations/{id}/queue/{itemId}/run — Run now: the request runs next, and the turn the body names
     * stops as the Stop button stops it (JF-228 Decided 3). A paused request runs too (D7).
     */
    @RequestBody(content = @Content(schema = @Schema(implementation = RunNowRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Run a waiting request now, stopping the reply that runs")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void runNow(Long id, @Nullable Long itemId) {
        requireWebConversation(id);
        long item = requireItemId(itemId);
        var body = JsonBodyReader.readJsonBody();
        var turn = body != null ? JsonArgs.optLong(body, "turn") : null;
        var result = ConversationQueue.runNow(id, ChannelType.WEB.value, item, turn);
        if (result == ConversationQueue.RunNow.GONE) gone();
        renderJSON(GSON.toJson(new ResultResponse(result.name().toLowerCase(Locale.ROOT))));
    }

    /**
     * POST /api/conversations/{id}/queue/{itemId}/steer — Steer (JF-205): the request joins the reply the body's
     * {@code turn} names after that reply's current tool round, before its next model call, as a Redirect, written as
     * sent, or an Ask, framed to be answered before the reply carries on. {@code missed} when the reply has already made
     * its last model call: the request keeps its place in line and runs as its own turn when its turn comes, and Steer
     * is offered again while any reply ahead of it runs (D17). A request with attachments, or a reply that did not start
     * from the operator, is refused, and the request runs as its own turn.
     */
    @RequestBody(content = @Content(schema = @Schema(implementation = SteerRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Steer a waiting request into the running reply, before its next model call")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void steer(Long id, @Nullable Long itemId) {
        requireWebConversation(id);
        long item = requireItemId(itemId);
        var body = JsonBodyReader.readJsonBody();
        var form = ConversationQueue.SteerForm.of(body != null ? JsonArgs.optString(body, "form") : null);
        if (form == null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "form must be redirect or ask.");
        var turn = body != null ? JsonArgs.optLong(body, "turn") : null;
        switch (ConversationQueue.steer(id, item, Objects.requireNonNull(form), turn)) {
            case MARKED -> renderJSON(GSON.toJson(new ResultResponse("steered")));
            case MISSED -> renderJSON(GSON.toJson(new ResultResponse("missed")));
            case GONE -> gone();
            case NO_TURN -> ApiResponses.error(409, ApiResponses.STEER_NO_TURN,
                    "No reply is running, or another one runs now: nothing was steered.");
            case ATTACHMENTS -> ApiResponses.error(422, ApiResponses.STEER_ATTACHMENTS,
                    "A message with attachments can't join a running reply.");
            case NOT_YOURS -> ApiResponses.error(409, ApiResponses.STEER_NOT_YOURS,
                    "The running reply didn't start from you, so it can't take your message. It runs as its own turn.");
        }
    }

    /** POST /api/conversations/{id}/queue/{itemId}/pause — it keeps its place and is skipped until resumed. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Pause a waiting request")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void pause(Long id, @Nullable Long itemId) {
        setPaused(id, itemId, true);
    }

    /** POST /api/conversations/{id}/queue/{itemId}/resume — it runs from its place, at once when nothing runs. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Resume a paused request")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void resume(Long id, @Nullable Long itemId) {
        setPaused(id, itemId, false);
    }

    /** POST /api/conversations/{id}/queue/pause — Pause all. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ChangedResponse.class)))
    @Operation(summary = "Pause every waiting request")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void pauseAll(Long id) {
        requireWebConversation(id);
        renderJSON(GSON.toJson(new ChangedResponse(ConversationQueue.setAllPaused(id, true))));
    }

    /** POST /api/conversations/{id}/queue/resume — Resume all. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ChangedResponse.class)))
    @Operation(summary = "Resume every paused request")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void resumeAll(Long id) {
        requireWebConversation(id);
        renderJSON(GSON.toJson(new ChangedResponse(ConversationQueue.setAllPaused(id, false))));
    }

    /** POST /api/conversations/{id}/queue/{itemId}/move — drag-and-drop, the Move menu and Alt+arrows. */
    @RequestBody(content = @Content(schema = @Schema(implementation = MoveRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Move a waiting request to another place in line")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void move(Long id, @Nullable Long itemId) {
        requireWebConversation(id);
        long item = requireItemId(itemId);
        var move = readMove(JsonBodyReader.readJsonBody(), "request");
        ConversationQueue.ItemChange change;
        try {
            change = ConversationQueue.move(id, item, move.to(), move.order());
        } catch (IllegalArgumentException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, Objects.toString(e.getMessage()));
            throw ApiResponses.unreachable();
        }
        if (change == ConversationQueue.ItemChange.GONE) gone();
        if (change == ConversationQueue.ItemChange.LINE_CHANGED) {
            ApiResponses.error(409, ApiResponses.QUEUE_LINE_CHANGED, "The waiting messages are no longer in the order the move named.");
        }
        done();
    }

    /**
     * DELETE /api/conversations/{id}/queue/{itemId} — Cancel: it never runs, and the reply that runs carries on. On a
     * Telegram, Slack or WhatsApp conversation only a message the operator sent from Chat (JF-690, M1 D11).
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Cancel a waiting request")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void cancel(Long id, @Nullable Long itemId) {
        var channel = conversationChannel(id);
        ConversationQueue.ItemChange change;
        if (ChannelType.WEB.value.equals(channel)) {
            change = ConversationQueue.cancel(id, requireItemId(itemId));
        } else if (ConversationQueue.EXTERNAL_CHANNELS.contains(channel)) {
            change = ConversationQueue.cancelFromChat(id, requireItemId(itemId));
        } else {
            throw sendersOnly(channel);
        }
        if (change == ConversationQueue.ItemChange.NOT_FROM_CHAT) throw sendersOnly(channel);
        if (change == ConversationQueue.ItemChange.GONE) gone();
        done();
    }

    /** DELETE /api/conversations/{id}/queue — Clear all: every waiting request, paused ones too, never runs. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ChangedResponse.class)))
    @Operation(summary = "Cancel every waiting request")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void clearAll(Long id) {
        requireWebConversation(id);
        renderJSON(GSON.toJson(new ChangedResponse(ConversationQueue.clearWaiting(id, null, null))));
    }

    /**
     * POST /api/conversations/{id}/queue/always-interrupt — Always interrupt (JF-689 D9): while it is on, each Chat send
     * stops the running reply and runs next. Stored with the conversation, so every tab and a restart keep it.
     */
    @RequestBody(content = @Content(schema = @Schema(implementation = AlwaysInterruptRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = AlwaysInterruptResponse.class)))
    @Operation(summary = "Turn the conversation's Always interrupt on or off")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void alwaysInterrupt(Long id) {
        requireWebConversation(id, ALWAYS_INTERRUPT_WEB_ONLY);
        var body = JsonBodyReader.readJsonBody();
        var on = body != null ? JsonArgs.optBoolean(body, "on") : null;
        if (on == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "on must be true or false.");
            throw ApiResponses.unreachable();
        }
        ConversationService.setAlwaysInterrupt(id, on);
        ConversationQueue.cueReread(id);
        renderJSON(GSON.toJson(new AlwaysInterruptResponse(on)));
    }

    /** DELETE /api/conversations/{id}/queue/answered — Remove answered (D4, D8): the answered requests go at once. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ChangedResponse.class)))
    @Operation(summary = "Remove the answered requests from the Queue panel")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void removeAnswered(Long id) {
        requireWebConversation(id, HISTORY_WEB_ONLY);
        renderJSON(GSON.toJson(new ChangedResponse(ConversationQueue.removeAnswered(id))));
    }

    /**
     * POST /api/conversations/{id}/queue/interrupted/{entryId}/requeue — Queue again (D1): the interrupted request goes
     * to the end of the line, unpaused, and runs at once when nothing runs. 409 {@code queue_full} at the limit (D6),
     * and 422 {@code queue_file_missing} when a file it was sent with is gone, since it would run without it.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Queue an interrupted request again")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void requeueInterrupted(Long id, @Nullable Long entryId) {
        requireWebConversation(id, HISTORY_WEB_ONLY);
        if (SideConversations.readOnly(conversation(id))) readOnlySides();
        var requeued = InterruptedRequests.requeue(id, requireItemId(entryId));
        switch (requeued.result()) {
            case GONE -> interruptedGone();
            case FULL -> ApiResponses.error(409, ApiResponses.QUEUE_FULL,
                    "%d messages are waiting.".formatted(ConversationQueue.MAX_QUEUE_SIZE));
            case FILE_MISSING -> ApiResponses.error(422, ApiResponses.QUEUE_FILE_MISSING,
                    "Its file \u201c%s\u201d can no longer be found.".formatted(requeued.missingFile()));
            case FILES_NOT_COPIED -> ApiResponses.error(500, ApiResponses.INTERNAL_ERROR,
                    "Its files could not be copied to send it again.");
            case NOT_TAKEN -> ApiResponses.error(500, ApiResponses.INTERNAL_ERROR,
                    "It could not be taken off the Interrupted list, so it was not queued again.");
            case QUEUED, STARTED -> renderJSON(GSON.toJson(
                    new ResultResponse(requeued.result().name().toLowerCase(Locale.ROOT))));
        }
    }

    /** DELETE /api/conversations/{id}/queue/interrupted/{entryId} — Dismiss: it is never run. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Dismiss an interrupted request")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void dismissInterrupted(Long id, @Nullable Long entryId) {
        requireWebConversation(id, HISTORY_WEB_ONLY);
        if (!InterruptedRequests.dismiss(id, requireItemId(entryId))) interruptedGone();
        ConversationQueue.cueReread(id);
        done();
    }

    /** DELETE /api/conversations/{id}/queue/interrupted — Clear: every interrupted request is dismissed. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ChangedResponse.class)))
    @Operation(summary = "Dismiss every interrupted request")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Queue panel")
    @NoTransaction
    public static void clearInterrupted(Long id) {
        requireWebConversation(id, HISTORY_WEB_ONLY);
        int cleared = InterruptedRequests.clear(id);
        if (cleared > 0) ConversationQueue.cueReread(id);
        renderJSON(GSON.toJson(new ChangedResponse(cleared)));
    }

    /**
     * POST /api/conversations/{id}/sides/{sideId}/include — Include (JF-692, M1 D22): the side's latest answer goes to
     * the end of this conversation's line as the operator's request, under a line naming the side, and runs at once when
     * nothing runs. 404 when it is no side of this conversation, 409 {@code side_not_answered} while it runs, once it
     * failed or before it answered, 409 {@code side_already_included} for an answer already included, and 409
     * {@code queue_full} at the limit, which an included answer counts toward (D6).
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Queue a side conversation's latest answer in the conversation it was started from")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Side list on the chat page; /side itself is the operator's alone")
    @NoTransaction
    public static void includeSide(Long id, @Nullable Long sideId) {
        refuseServiceAgents(id);
        switch (SideConversations.include(id, requireSideId(sideId))) {
            case QUEUED -> renderJSON(GSON.toJson(new ResultResponse("queued")));
            case STARTED -> renderJSON(GSON.toJson(new ResultResponse("started")));
            case FULL -> ApiResponses.error(409, ApiResponses.QUEUE_FULL,
                    "%d messages are waiting.".formatted(ConversationQueue.MAX_QUEUE_SIZE));
            case NOT_A_SIDE -> sideGone();
            case NO_ANSWER -> ApiResponses.error(409, ApiResponses.SIDE_NOT_ANSWERED,
                    "It has no answer to include: it is still running, it failed, or it has not answered yet.");
            case ALREADY_INCLUDED -> ApiResponses.error(409, ApiResponses.SIDE_ALREADY_INCLUDED,
                    "Its latest answer is already included.");
            case NOT_MARKED -> ApiResponses.error(500, ApiResponses.INTERNAL_ERROR,
                    "Its answer could not be marked included, so it was not queued.");
        }
    }

    /**
     * POST /api/conversations/{id}/messages/{mid}/requeue — Regenerate on the reply to an included side answer (JF-692,
     * D22): the answer's row and every row after it leave the transcript, and the same request, framed and of the same
     * kind, goes to the end of the line, so the transcript shows it under its label again. 404 when no message of this
     * conversation has that id, 400 when it is no included answer, 409 {@code reply_running} while a turn runs here,
     * whose rows the delete would take, 409 {@code queue_full} at the limit, 500 when its rows could not be deleted; a
     * refusal or a failure deletes none of them.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Send an included side conversation answer again, as Regenerate on its reply does")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Regenerate on the chat page; Include itself is the operator's alone")
    @NoTransaction
    public static void requeueMessage(Long id, @Nullable Long mid) {
        refuseServiceAgents(id);
        if (mid == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "The message id is not a number.");
            throw ApiResponses.unreachable();
        }
        switch (SideConversations.includeAgain(id, mid)) {
            case QUEUED -> renderJSON(GSON.toJson(new ResultResponse("queued")));
            case STARTED -> renderJSON(GSON.toJson(new ResultResponse("started")));
            case FULL -> ApiResponses.error(409, ApiResponses.QUEUE_FULL,
                    "%d messages are waiting.".formatted(ConversationQueue.MAX_QUEUE_SIZE));
            case NOT_FOUND -> ApiResponses.error(404, ApiResponses.NOT_FOUND,
                    "No message of this conversation has that id: it was sent again or deleted.");
            case NOT_INCLUDED -> ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "It is no side conversation's included answer.");
            case BUSY -> ApiResponses.error(409, ApiResponses.REPLY_RUNNING,
                    "A reply is running in this conversation: send it again once it ends.");
            case NOT_TAKEN -> ApiResponses.error(500, ApiResponses.INTERNAL_ERROR,
                    "It could not be taken out of the transcript, so it was not queued again.");
        }
    }

    /**
     * POST /api/conversations/{id}/sides/{sideId}/move — the Side list's drag-and-drop, Move menu and Alt+arrows (M1
     * D19): only the list's order changes, in every tab, and every side runs as it did.
     */
    @RequestBody(content = @Content(schema = @Schema(implementation = SideMoveRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResultResponse.class)))
    @Operation(summary = "Move a side conversation to another place in its parent's Side list")
    @AgentAccess(value = OPERATOR_ONLY, reason = "the operator's Side list on the chat page; /side itself is the operator's alone")
    @NoTransaction
    public static void moveSide(Long id, @Nullable Long sideId) {
        refuseServiceAgents(id);
        long side = requireSideId(sideId);
        var move = readMove(JsonBodyReader.readJsonBody(), "side conversation");
        boolean moved;
        try {
            moved = SideConversations.move(id, side, move.to(), move.order());
        } catch (IllegalArgumentException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, Objects.toString(e.getMessage()));
            throw ApiResponses.unreachable();
        }
        if (!moved) sideGone();
        done();
    }

    private static void sideGone() {
        ApiResponses.error(404, ApiResponses.NOT_FOUND, "It's no side conversation of this one: it may have been deleted.");
    }

    private static long requireSideId(@Nullable Long sideId) {
        if (sideId == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "The side conversation id is not a number.");
            throw ApiResponses.unreachable();
        }
        return sideId;
    }

    private static void interruptedGone() {
        ApiResponses.error(409, ApiResponses.QUEUE_ITEM_GONE,
                "It's no longer listed: it was queued again or dismissed.");
    }

    private static void setPaused(Long id, @Nullable Long itemId, boolean paused) {
        requireWebConversation(id);
        if (ConversationQueue.setPaused(id, requireItemId(itemId), paused) == ConversationQueue.ItemChange.GONE) gone();
        done();
    }

    /** @param what the noun the order's ids name, which a refusal says */
    private static MoveRequest readMove(@Nullable JsonObject body, String what) {
        var to = body != null ? JsonArgs.optInteger(body, "to") : null;
        JsonElement order = body != null ? body.get("order") : null;
        if (to == null || order == null || !order.isJsonArray()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "A move needs to and order.");
            throw ApiResponses.unreachable();
        }
        var ids = new ArrayList<Long>();
        for (JsonElement e : (JsonArray) order) {
            if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "order lists " + what + " ids.");
                throw ApiResponses.unreachable();
            }
            ids.add(e.getAsLong());
        }
        return new MoveRequest(to, ids);
    }

    private static void requireWebConversation(Long id) {
        requireWebConversation(id, null);
    }

    /** @param refusal why another channel's conversation is refused; null says its waiting messages are its senders' */
    private static void requireWebConversation(Long id, @Nullable String refusal) {
        var channel = conversationChannel(id);
        if (ChannelType.WEB.value.equals(channel)) return;
        if (refusal == null) throw sendersOnly(channel);
        ApiResponses.error(400, ApiResponses.INVALID_REQUEST, refusal);
        throw ApiResponses.unreachable();
    }

    private static String conversationChannel(Long id) {
        return conversation(id).channelType;
    }

    private static Conversation conversation(Long id) {
        Conversation conversation = Tx.run(() -> ConversationService.findById(id));
        if (conversation == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        return conversation;
    }

    /** 404s a missing conversation, and 409s a service agent's: its side conversations take nothing new (JF-1168). */
    private static void refuseServiceAgents(Long id) {
        if (conversation(id).agent.serviceAgent) readOnlySides();
    }

    private static void readOnlySides() {
        ApiResponses.error(409, ApiResponses.SIDES_READ_ONLY, SideConversations.SERVICE_AGENT);
        throw ApiResponses.unreachable();
    }

    private static AssertionError sendersOnly(String channel) {
        ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                "A " + channel + " conversation's waiting messages are its senders'.");
        return ApiResponses.unreachable();
    }

    /** Play binds a path segment that is no number, as in {@code /queue/abc/pause}, to null. */
    private static long requireItemId(@Nullable Long itemId) {
        if (itemId == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "The request id is not a number.");
            throw ApiResponses.unreachable();
        }
        return itemId;
    }

    private static void gone() {
        ApiResponses.error(409, ApiResponses.QUEUE_ITEM_GONE,
                "It's no longer waiting: it already ran or was canceled.");
    }

    private static void done() {
        renderJSON(GSON.toJson(new ResultResponse("done")));
    }
}
