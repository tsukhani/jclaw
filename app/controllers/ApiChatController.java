package controllers;

import agents.AgentRunner;
import agents.ConversationNotFoundException;
import agents.SideConversations;
import agents.TurnBroadcast;
import agents.TurnCancellation;
import agents.TurnFrames;
import channels.QuotedReply;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import play.data.Upload;
import play.db.jpa.NoTransaction;
import play.mvc.Controller;
import play.mvc.SseStream;
import play.mvc.Util;
import play.mvc.With;
import services.AgentService;
import services.AttachmentService;
import services.CompactionProgress;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import services.UploadStaging;
import slash.Commands;
import tools.SubagentSpawnTool;
import utils.ApiResponses;
import utils.InactivityTimer;
import utils.JsonArgs;
import utils.LatencyTrace;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Chat dispatch endpoints: sync send, SSE streaming, turn start, and file upload.
 * Conversation management (list, get messages, delete, title gen) lives
 * in {@link ApiConversationsController}.
 */
@With(AuthCheck.class)
public class ApiChatController extends Controller {

    private static final Gson gson = GSON;

    private static final Duration CHAT_STREAM_FLOOR = Duration.ofMinutes(10);
    private static final Duration CHAT_STREAM_MARGIN = Duration.ofMinutes(2);

    /** A token stream re-arms the inactivity timer at most this often. */
    private static final Duration CHAT_STREAM_REARM_MIN = Duration.ofSeconds(5);

    /** {@link #heartbeatChatStreamsEveryForTest}'s interval in milliseconds; 0 outside a test. */
    private static volatile long heartbeatMillisForTest;

    /**
     * Test-only: heartbeat each chat stream opened from now on every {@code interval} in place of 15 s, so a test
     * whose client drops sees the server notice within a few intervals, as a stream notices a drop only when a write
     * fails (JF-1046). Process-global, since the stream opens on the request's thread, which no binding of the test's
     * reaches. Returns the handle that puts back 15 s. {@code @Util} keeps Play from serving it as an action through
     * the routes' {@code /{controller}/{action}} catch-all.
     */
    @Util
    public static Runnable heartbeatChatStreamsEveryForTest(Duration interval) {
        heartbeatMillisForTest = interval.toMillis();
        return () -> heartbeatMillisForTest = 0;
    }

    /**
     * How long one chat stream may go without a frame before it is closed. Derived from the
     * first-chunk budget rather than fixed (JCLAW-1192): the sweep abandons a silent stream
     * just past that budget, and a ceiling that fell first cut the browser off with "client
     * disconnect" a few seconds before the abandonment it was about to receive. Never under
     * ten minutes. An inactivity budget, not a cap on the turn (JCLAW-1204): a 41-round tool
     * loop that keeps emitting frames is never cut by it.
     */
    public static Duration chatStreamTimeout() {
        var derived = LlmResilience.firstChunkBudget().plus(CHAT_STREAM_MARGIN);
        return derived.compareTo(CHAT_STREAM_FLOOR) > 0 ? derived : CHAT_STREAM_FLOOR;
    }

    // JSON body keys (request input + per-attachment metadata) and SSE/response payload keys.
    private static final String KEY_AGENT_ID = "agentId";
    private static final String KEY_CONVERSATION_ID = "conversationId";
    private static final String KEY_STATUS = "status";
    private static final String KEY_QUOTE = "quote";
    private static final String KEY_ATTACHMENTS = "attachments";
    private static final String KEY_ATTACHMENT_ID = "attachmentId";
    private static final String KEY_ORIGINAL_FILENAME = "originalFilename";
    private static final String KEY_MIME_TYPE = "mimeType";
    private static final String KEY_SIZE_BYTES = "sizeBytes";

    private static final byte[] SSE_DATA = "data: ".getBytes(StandardCharsets.UTF_8);

    /**
     * {@code data: <json>\n\n} in one array, one write, so a heartbeat never lands inside a frame. A frame's JSON is one
     * line: Gson escapes a newline in its content.
     */
    private static void sendFrame(SseStream sse, byte[] json) {
        var frame = new byte[SSE_DATA.length + json.length + 2];
        System.arraycopy(SSE_DATA, 0, frame, 0, SSE_DATA.length);
        System.arraycopy(json, 0, frame, SSE_DATA.length, json.length);
        frame[frame.length - 2] = '\n';
        frame[frame.length - 1] = '\n';
        sse.sendRaw(frame);
    }

    /**
     * Validated prologue shared by send(), streamChat() and startTurn().
     *
     * @param stopTurn the turn a {@code /stop} names, the one the page shows, so a {@code /stop} that lands after it
     *                 ended stops nothing (JF-226); null when the body names none
     * @param carriesOutsideText whether {@code message} quotes text from outside the chat's own turns, which marks the
     *                 conversation the turn runs in (JF-717)
     */
    private record ChatContext(Agent agent, String message, @Nullable Long conversationId, String username,
                                List<AttachmentService.Input> attachments, Commands.@Nullable Picks overrides,
                                @Nullable Long stopTurn, boolean carriesOutsideText) {}

    /**
     * Parse and validate the common fields from a chat request body.
     * Calls {@code badRequest()} / {@code notFound()} (which throw) on invalid input,
     * so the return value is always non-null when control returns to the caller.
     *
     * <p>JCLAW-25: also parses the optional {@code attachments} array — each
     * entry is the per-file metadata the frontend roundtripped from a prior
     * {@code /api/chat/upload} response.
     *
     * <p>JCLAW-215: images are universally accepted now (mirroring the JCLAW-165
     * audio change). A vision-capable model receives the image as a native
     * {@code image_url} part; a non-vision model receives a generated caption as
     * a text part (via the captioning pipeline + capability routing in
     * {@code AgentRunner} / {@code VisionAudioAssembler.userMessageFor}). No
     * model-side gate; the rest of the pipeline handles the downgrade.
     */
    @SuppressWarnings("java:S2259")
    private static ChatContext resolveChatContext(@Nullable JsonObject body) {
        if (body == null || !body.has("message") || !body.has(KEY_AGENT_ID)) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        var agentId = body.get(KEY_AGENT_ID).getAsLong();
        // JCLAW-199: the chat turn routes are @NoTransaction so Play does not wrap the
        // request in a JPA tx; explicit short Tx.run for the lookup. Agent has
        // no lazy fields used downstream, so reading String columns on the
        // detached entity after the tx closes is safe.
        Agent agent = Tx.run(() -> AgentService.findById(agentId));
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }

        Long conversationId = (body.has(KEY_CONVERSATION_ID) && !body.get(KEY_CONVERSATION_ID).isJsonNull())
                ? body.get(KEY_CONVERSATION_ID).getAsLong() : null;
        var turn = parseTurn(body, conversationId);
        if (conversationId != null) {
            refuseAnotherAgentsConversation(agent, conversationId);
            if (agent.serviceAgent) refuseReadOnlySide(conversationId);
        }

        var overrides = conversationId == null ? parseOverrides(body) : null;
        var attachments = parseAttachments(body);

        return new ChatContext(agent, turn.text(), conversationId, session.get("username"), attachments, overrides,
                JsonArgs.optLong(body, "stopTurn"), turn.carriesOutsideText());
    }

    /**
     * Renders a 400 and throws when the conversation is another agent's: the turn or command would run as
     * {@code agent} inside it, and every route runs its own lookup by id alone. A missing conversation passes, to the
     * not-found answer each route already gives.
     */
    private static void refuseAnotherAgentsConversation(Agent agent, Long conversationId) {
        var owner = Tx.run(() -> ConversationService.agentIdOf(conversationId));
        if (owner != null && !owner.equals(agent.id)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Conversation %d does not belong to agent %d".formatted(conversationId, agent.id));
            throw ApiResponses.unreachable();
        }
    }

    /** Renders a 409 and throws when the conversation is a service agent's side conversation (JF-1168). */
    private static void refuseReadOnlySide(Long conversationId) {
        boolean readOnly = Tx.run(() -> {
            var conversation = ConversationService.findById(conversationId);
            return conversation != null && SideConversations.readOnly(conversation);
        });
        if (readOnly) {
            ApiResponses.error(409, ApiResponses.SIDES_READ_ONLY, SideConversations.SERVICE_AGENT);
            throw ApiResponses.unreachable();
        }
    }

    /**
     * JCLAW-1299: the user turn the body's message becomes, with the block for any reply it quotes ahead of it. The
     * quote's own {@code conversationId} names the conversation it was taken in; a fresh chat's turn, with no
     * {@code conversationId}, runs in none it can name.
     */
    private static QuotedReply.Turn parseTurn(JsonObject body, @Nullable Long conversationId) {
        var message = body.get("message").getAsString();
        if (!body.has(KEY_QUOTE) || body.get(KEY_QUOTE).isJsonNull()) return new QuotedReply.Turn(message, false);
        QuotedReply.Turn turn = null;
        if (body.get(KEY_QUOTE).isJsonObject()) {
            var quote = body.getAsJsonObject(KEY_QUOTE);
            var text = optionalString(quote, "text");
            boolean takenHere = conversationId != null
                    && conversationId.equals(JsonArgs.optLong(quote, KEY_CONVERSATION_ID));
            if (text != null) turn = QuotedReply.webTurn(message, optionalString(quote, "kind"), text, takenHere);
        }
        if (turn == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "'quote' needs a non-blank 'text' and a 'kind' of assistant, user, delivered, reminder or side_answer");
            throw ApiResponses.unreachable();
        }
        return turn;
    }

    private static @Nullable String optionalString(JsonObject body, String key) {
        if (!body.has(key) || body.get(key).isJsonNull()) return null;
        var v = body.get(key).getAsString();
        return v == null || v.isBlank() ? null : v;
    }

    /**
     * Model and thinking picks made on a fresh web chat before its first message (JCLAW-1196), applied as overrides on
     * the conversation that message creates; null when it carries none.
     */
    private static Commands.@Nullable Picks parseOverrides(JsonObject body) {
        var provider = optionalString(body, "modelProvider");
        var modelId = optionalString(body, "modelId");
        var thinking = optionalString(body, "thinkingMode");
        if (provider == null && modelId == null && thinking == null) return null;
        if ((provider == null) != (modelId == null)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "'modelProvider' and 'modelId' go together: send both or neither");
            throw ApiResponses.unreachable();
        }
        return new Commands.Picks(provider, modelId, thinking);
    }

    /**
     * Create the conversation a fresh web chat's first message starts, carrying the picks the
     * operator made before sending as conversation overrides. Validated first so a bad pick is
     * a 400 with nothing created; the agent row is never touched.
     */
    private static Conversation createWithOverrides(Agent agent, String username, Commands.Picks o) {
        rejectInvalidOverrides(agent, o);
        return Tx.run(() -> o.create(agent, username));
    }

    /** Renders a 400 and throws for a pick the provider or model cannot honor; returns for a good one. */
    private static void rejectInvalidOverrides(Agent agent, Commands.Picks o) {
        if (o.modelProvider() != null) {
            if (!ModelRouter.PROVIDER.equals(o.modelProvider()) && ProviderRegistry.get(o.modelProvider()) == null) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                        "Provider '" + o.modelProvider() + "' is not configured.");
                throw ApiResponses.unreachable();
            }
            if (ModelRouter.findModel(o.modelProvider(), o.modelId()).isEmpty()) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                        "Provider '" + o.modelProvider() + "' has no model with id '" + o.modelId() + "'.");
                throw ApiResponses.unreachable();
            }
        }
        if (o.thinkingMode() != null) {
            var effProvider = o.modelProvider() != null ? o.modelProvider() : agent.modelProvider;
            var effModel = o.modelId() != null ? o.modelId() : agent.modelId;
            var rejection = ConversationService.thinkingOverrideRejection(effProvider, effModel, o.thinkingMode());
            if (rejection != null) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, rejection);
                throw ApiResponses.unreachable();
            }
        }
    }

    private static List<AttachmentService.Input> parseAttachments(JsonObject body) {
        if (body == null || !body.has(KEY_ATTACHMENTS) || body.get(KEY_ATTACHMENTS).isJsonNull()) {
            return List.of();
        }
        var arr = body.getAsJsonArray(KEY_ATTACHMENTS);
        var out = new ArrayList<AttachmentService.Input>(arr.size());
        for (var el : arr) {
            out.add(parseAttachment(el.getAsJsonObject()));
        }
        return out;
    }

    @SuppressWarnings("java:S2259")
    private static AttachmentService.Input parseAttachment(JsonObject o) {
        var id = o.has(KEY_ATTACHMENT_ID) ? o.get(KEY_ATTACHMENT_ID).getAsString() : null;
        if (id == null || id.isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "attachment missing attachmentId");
            throw ApiResponses.unreachable();
        }
        var originalFilename = o.has(KEY_ORIGINAL_FILENAME) ? o.get(KEY_ORIGINAL_FILENAME).getAsString() : null;
        var mimeType = o.has(KEY_MIME_TYPE) ? o.get(KEY_MIME_TYPE).getAsString() : null;
        var sizeBytes = o.has(KEY_SIZE_BYTES) ? o.get(KEY_SIZE_BYTES).getAsLong() : 0L;
        var kind = o.has("kind") ? o.get("kind").getAsString() : MessageAttachment.KIND_FILE;
        return new AttachmentService.Input(id, originalFilename, mimeType, sizeBytes, kind);
    }

    /**
     * POST /api/chat/send — Send a message and get a synchronous response. A send refused at the queue's limit answers
     * 409 {@code queue_full}, as {@code /api/chat/turn} does (JF-228 D6). One whose conversation does not exist answers
     * 404, whether it was gone before the send or deleted before the turn saved the message (JF-1012).
     *
     * <p>A turn the operator stops answers {@link ConversationService#STOP_MARKER_CONTENT} even when it stopped
     * mid-reply: this caller was sent none of the tokens its watchers saw, though the saved row keeps them, followed by
     * {@link ConversationService#STOPPED_REPLY_NOTE} (JF-680).
     *
     * <p>{@code @NoTransaction}, as {@link #streamChat}: the turn's rows commit as it writes them, so a
     * subagent it starts on another thread can read its own run (JF-163).
     */
    @SuppressWarnings("java:S2259")
    @NoTransaction
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "an agent calling chat drives another turn -- unbounded recursion")
    public static void send() {
        var ctx = resolveChatContext(JsonBodyReader.readJsonBody());
        boolean handedOn = false;
        Conversation conversation;
        try {
            var slashResult = runSlashCommand(ctx.agent(), ctx.message(), ctx.conversationId(), ctx.username(),
                    ctx.stopTurn());
            if (slashResult != null) {
                var slashResp = new HashMap<String, Object>();
                slashResp.put(KEY_CONVERSATION_ID,
                        slashResult.conversation() != null ? slashResult.conversation().id : null);
                slashResp.put("response", slashResult.responseText());
                slashResp.put(KEY_AGENT_ID, ctx.agent().id);
                slashResp.put("agentName", ctx.agent().name);
                renderJSON(gson.toJson(slashResp));
            }

            final Long requestedConversationId = ctx.conversationId();
            if (requestedConversationId != null) {
                conversation = Tx.run(() -> ConversationService.findById(requestedConversationId));
                if (conversation == null) {
                    notFound();
                    throw ApiResponses.unreachable();
                }
            } else if (ctx.overrides() != null) {
                conversation = createWithOverrides(ctx.agent(), ctx.username(), ctx.overrides());
            } else {
                conversation = Tx.run(() -> ConversationService.findOrCreate(ctx.agent(), "web", ctx.username()));
            }
            if (ctx.carriesOutsideText()) ConversationService.markReadOutsideContent(conversation.id);
            handedOn = true;
        } finally {
            if (!handedOn) discardUploads(ctx);
        }

        AgentRunner.RunResult result;
        try {
            result = AgentRunner.runForReply(ctx.agent(), conversation, ctx.message(), ctx.attachments());
        } catch (ConversationNotFoundException _) {
            notFound();
            throw ApiResponses.unreachable();
        }
        if (result.queueFull()) {
            ApiResponses.error(409, ApiResponses.QUEUE_FULL, AgentRunner.QUEUE_FULL_RESPONSE);
            throw ApiResponses.unreachable();
        }

        var resp = new HashMap<String, Object>();
        resp.put(KEY_CONVERSATION_ID, conversation.id);
        TurnReply.put(resp, result);
        resp.put(KEY_AGENT_ID, ctx.agent().id);
        resp.put("agentName", ctx.agent().name);
        renderJSON(gson.toJson(resp));
    }

    /**
     * POST /api/chat/upload — Multipart upload for chat attachments. JCLAW-25:
     * files stage under {@code workspace/{agent.name}/attachments/staging/{uuid}.{ext}}
     * and the response returns a per-file {@code attachmentId} the client
     * roundtrips on the matching send. Finalization (move to the
     * conversation-keyed directory and {@code chat_message_attachment} row
     * insertion) happens in {@link AgentRunner} when the send lands.
     */
    @SuppressWarnings("java:S2259")
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "stages arbitrary bytes into an agent workspace as a chat attachment")
    public static void uploadChatFiles(Long agentId, Upload[] files) {
        if (agentId == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        Agent agent = AgentService.findById(agentId);
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }

        // JCLAW-765: chat and the App->Agent invoke endpoint share ONE staging path
        // (utils/services.UploadStaging) so the same size/type limits + containment
        // apply to both — no second upload surface to drift into a bypass.
        var results = new ArrayList<Map<String, Object>>();
        for (var in : UploadStaging.stage(agent, files)) {
            var entry = new HashMap<String, Object>();
            entry.put(KEY_ATTACHMENT_ID, in.attachmentId());
            entry.put(KEY_ORIGINAL_FILENAME, in.originalFilename());
            entry.put(KEY_MIME_TYPE, in.mimeType());
            entry.put(KEY_SIZE_BYTES, in.sizeBytes());
            entry.put("kind", in.kind());
            results.add(entry);
        }

        var resp = new HashMap<String, Object>();
        resp.put("files", results);
        renderJSON(gson.toJson(resp));
    }

    /**
     * POST /api/chat/stream — Send a message and stream the response as SSE.
     * SSE plumbing — chunked headers, framing, heartbeats, and disconnect
     * detection — lives in the play1 fork's {@link SseStream} (PF-16). The
     * {@code cancelled} flag is bridged from {@code sse.onClose} so SSE
     * disconnect and {@code POST /api/conversations/{id}/stop} (which flips the same
     * flag via {@link services.ConversationQueue#stopOperatorTurn}) reach AgentRunner through one signal.
     * The turn is tied to this request; {@link #startTurn} starts one that is not (JF-202).
     * Its callers are the harness benchmark's JClaw adapter ({@code bench/harness-compare}) and the load test's
     * {@code stream} path, the run with no subscriber that the chat page's path is measured against (JF-211).
     * A send that queues behind the running turn ends on a {@code complete} frame whose content is "Your message has
     * been queued and will be processed shortly."; one refused because {@link services.ConversationQueue#MAX_QUEUE_SIZE}
     * requests already wait ends on a {@code complete} frame whose content is {@link AgentRunner#QUEUE_FULL_RESPONSE},
     * where {@link #startTurn} answers 409 {@code queue_full} (JF-228 D6). One whose conversation does not exist, gone
     * before the send or deleted before its turn saved the message, ends on the {@code error} frame of
     * {@link utils.ChannelErrorTemplates#forConversationGone}, where {@link #startTurn} answers 404 (JF-1012).
     *
     * <p>JCLAW-199: {@code @NoTransaction} opts out of Play 1.x's per-request
     * JPA transaction wrapper. Without this, the framework's TransactionalFilter
     * holds a HikariCP connection for the entire SSE duration (typically 2–30 s
     * for a real LLM), capping concurrent chats at the pool size (38% errors at
     * c=50 against the default 30-connection pool, profiled 2026-05-03). Every
     * DB touch on the chat path already goes through {@link services.Tx#run},
     * which opens its own short transaction when none is in scope, so the outer
     * Play tx was pure overhead. {@link AuthCheck} reads {@link services.ConfigService},
     * which also wraps its DB hit in {@code Tx.run}, so the auth interceptor
     * still works without an outer tx.
     */
    @SuppressWarnings("java:S2259")
    @NoTransaction
    @AgentAccess(value = OPERATOR_ONLY, reason = "the same recursion as send, over SSE")
    public static void streamChat() {
        // Grab the Netty-set queue-accept stamp on the invocation thread so we can
        // forward it across the virtual-thread hop inside AgentRunner. The trace
        // itself is now constructed inside runStreaming — that's what lets every
        // channel (not just web) populate the performance histograms.
        var acceptedAtNs = LatencyTrace.acceptedAtNsFromCurrentRequest();
        var ctx = resolveChatContext(JsonBodyReader.readJsonBody());
        SseStream sse = null;
        try {
            sse = startStream(ctx, acceptedAtNs);
        } finally {
            if (sse == null) discardUploads(ctx);
        }
        if (sse == null) return;

        // Suspend this invocation until the SSE stream closes (terminal frame,
        // disconnect, or the inactivity timeout). The Play worker thread returns to
        // the pool immediately; all real work happens on the agent's virtual
        // thread via sse.send() / sse.close() calls.
        await(sse.completion());
    }

    /**
     * {@link #streamChat}'s stream, once the runner has its message; null when a slash command answered the message on
     * a stream of its own, already closed.
     */
    private static @Nullable SseStream startStream(ChatContext ctx, @Nullable Long acceptedAtNs) {
        var agent = ctx.agent();
        var messageText = ctx.message();
        var username = ctx.username();
        var conversationId = conversationFor(ctx);

        // Heartbeat well inside the fork's 30 s QUIC idle window, so an HTTP/3 connection
        // survives a silent tool call (JCLAW-1204).
        long forTest = heartbeatMillisForTest;
        SseStream sse = openSSE().heartbeat(forTest > 0 ? Duration.ofMillis(forTest) : Duration.ofSeconds(15));
        var close = new StreamCloseState(new AtomicBoolean(false), new AtomicBoolean(false));
        var idle = InactivityTimer.start(chatStreamTimeout(), CHAT_STREAM_REARM_MIN, () -> {
            close.idleTimedOut().set(true);
            EventLogger.warn("llm", agent.name, "web",
                    "Chat stream saw no frame for %s — closing it and canceling the turn".formatted(chatStreamTimeout()));
            sse.close();
        });

        // Bridge SSE close (heartbeat-write fail, explicit close, or the inactivity
        // timeout) into the AgentRunner cancellation flag. POST /api/conversations/{id}/stop
        // also flips this flag via ConversationQueue.stopOperatorTurn, so AgentRunner sees one unified
        // signal regardless of source; the log line here is what tells the sources apart.
        var cancelled = new AtomicBoolean(false);
        sse.onClose(() -> {
            idle.cancel();
            TurnCancellation.cancel(cancelled);
            if (!close.finished().get() && !close.idleTimedOut().get()) {
                EventLogger.info("llm", agent.name, "web",
                        "Chat stream closed by the client before the turn finished — canceling the turn");
            }
        });

        close.finished().set(true); // a slash command answers and closes inside the call below
        if (handleStreamingSlashCommand(sse, agent, messageText, conversationId, username, ctx.stopTurn())) {
            return null;
        }
        close.finished().set(false);

        var tab = new TurnBroadcast.Tab(json -> sendFrame(sse, json));
        var callbacks = buildStreamingCallbacks(sse, agent, idle, close, tab);
        AgentRunner.runStreamingToTab(agent, conversationId, username, messageText, cancelled, callbacks, tab,
                acceptedAtNs, ctx.attachments());
        return sse;
    }

    /**
     * POST /api/chat/turn — start a turn and answer once it has started or queued, before the model is called
     * (JF-202). The body is {@link #streamChat}'s. The turn's frames go only to its conversation's stream
     * ({@code GET /api/conversations/{id}/stream}), and it runs until it ends or an operator stops it
     * ({@code POST /api/conversations/{id}/stop}): no request holds it, so a closed tab does not cancel it and no idle
     * timer cuts it. A queued send publishes nothing until it drains; one Always interrupt put at the front answers
     * {@code interrupting}, its turn starting once the running one is stopped (JF-689). A slash command answers its
     * reply here, with the conversation it ran in, as the chat stream's {@code init} and {@code complete} carry them;
     * one typed in an empty New conversation runs in none ({@link #commandInNewChat}), and answers a model or thinking
     * pick as {@code pick}.
     * A {@code /btw} adds the exchange it answered as {@code btw}, without the label its {@code content} carries, or,
     * when its model call failed, the template {@code content} was rendered from as {@code btwFailure}; it starts no
     * turn (JF-213). A {@code /side} adds the side conversation it started as {@code side}, whose turn runs there,
     * not here (JF-233).
     *
     * <p>{@code @NoTransaction}, as {@link #streamChat}: the turn's own thread reads the conversation this request may
     * create, so nothing may wait on a request transaction's commit.
     */
    @SuppressWarnings("java:S2259")
    @NoTransaction
    @AgentAccess(value = OPERATOR_ONLY, reason = "the same recursion as send, started without a stream")
    public static void startTurn() {
        var acceptedAtNs = LatencyTrace.acceptedAtNsFromCurrentRequest();
        var ctx = resolveChatContext(JsonBodyReader.readJsonBody());
        boolean handedOn = false;
        @Nullable Long conversationId;
        try {
            var slashResult = commandInNewChat(ctx);
            conversationId = slashResult != null ? null : conversationFor(ctx);

            if (slashResult == null) {
                slashResult = runSlashCommand(ctx.agent(), ctx.message(), conversationId, ctx.username(),
                        ctx.stopTurn());
            }
            if (slashResult != null) {
                var answer = new HashMap<String, Object>();
                answer.put(KEY_STATUS, "command");
                answer.put(KEY_CONVERSATION_ID,
                        slashResult.conversation() != null ? slashResult.conversation().id : null);
                answer.put("content", slashResult.responseText());
                // Whether the reply is a saved row the page may pair its copy with (JF-202).
                answer.put("saved", slashResult.saved());
                if (slashResult.pick() != null) answer.put("pick", slashResult.pick());
                if (slashResult.compaction() != null) answer.put("compaction", slashResult.compaction());
                if (slashResult.sideAnswer() != null) answer.put("btw", slashResult.sideAnswer());
                if (slashResult.sideFailure() != null) answer.put("btwFailure", slashResult.sideFailure());
                if (slashResult.side() != null) answer.put("side", slashResult.side());
                renderJSON(gson.toJson(answer));
            }
            handedOn = true;
        } finally {
            if (!handedOn) discardUploads(ctx);
        }

        var start = await(AgentRunner.startStreaming(ctx.agent(), conversationId, ctx.username(), ctx.message(),
                startedTurnCallbacks(ctx.agent()), acceptedAtNs, ctx.attachments()));
        var answer = new HashMap<String, Object>();
        answer.put(KEY_CONVERSATION_ID, start.conversationId());
        switch (start.outcome()) {
            case STARTED -> answer.put(KEY_STATUS, "started");
            case QUEUED -> {
                answer.put(KEY_STATUS, "queued");
                answer.put("position", start.position());
            }
            case INTERRUPTING -> answer.put(KEY_STATUS, "interrupting");
            case QUEUE_FULL -> {
                ApiResponses.error(409, ApiResponses.QUEUE_FULL, AgentRunner.QUEUE_FULL_RESPONSE);
                throw ApiResponses.unreachable();
            }
            case NOT_FOUND -> {
                notFound();
                throw ApiResponses.unreachable();
            }
            case FAILED -> {
                ApiResponses.error(500, ApiResponses.INTERNAL_ERROR, "The turn could not start.");
                throw ApiResponses.unreachable();
            }
        }
        renderJSON(gson.toJson(answer));
    }

    /**
     * Deletes the files the page staged for a message this request answered or refused itself: only the turn that runs
     * a message moves them, and the page uploads afresh for each send (JF-891). From the hand-on to the runner, the turn
     * moves or deletes them.
     */
    private static void discardUploads(ChatContext ctx) {
        ConversationQueue.discardStaged(ctx.agent().name, ChannelType.WEB.value, ctx.attachments());
    }

    /**
     * A started turn's own callbacks. Its frames reach its watchers through the runner, so they send nothing; a
     * failure is logged as the chat stream logs one.
     */
    private static AgentRunner.StreamingCallbacks startedTurnCallbacks(Agent agent) {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                error -> EventLogger.error("channel", agent.name, "web",
                        "Chat turn error: %s".formatted(error.getMessage())),
                () -> { });
    }

    /**
     * The conversation a chat request runs in: the one it names, else none yet (the runner creates one), else, for a
     * fresh chat with model or thinking picks, one created now carrying them, so a bad pick is an ordinary 400. A turn
     * quoting outside text marks it (JF-717) before the turn starts, so a fresh chat's is created now too.
     */
    private static @Nullable Long conversationFor(ChatContext ctx) {
        var overrides = ctx.overrides();
        var id = overrides != null && ctx.conversationId() == null
                ? createWithOverrides(ctx.agent(), ctx.username(), overrides).id
                : ctx.conversationId();
        if (!ctx.carriesOutsideText()) return id;
        var marked = id != null ? id : Tx.run(() -> ConversationService.create(ctx.agent(), "web", ctx.username())).id;
        ConversationService.markReadOutsideContent(marked);
        return marked;
    }

    /**
     * A command typed in the chat page's empty New conversation, which names no conversation (JF-202): it acts on that
     * conversation ({@link Commands#executeInNewChat}), so it runs with none and creates none, reading the picks held
     * there; {@code /new} starts its conversation with them, as a first message would. Resolved as
     * {@link #runSlashCommand} resolves a missing id, it would act on the agent's newest web conversation:
     * {@code /reset} would clear that one's context, {@code /model} change its model and {@code /stop} end its turn.
     * Null for a message that is no command, or one naming a conversation.
     */
    private static Commands.@Nullable Result commandInNewChat(ChatContext ctx) {
        if (ctx.conversationId() != null) return null;
        var command = Commands.parse(ctx.message());
        if (command.isEmpty()) return null;
        var picked = ctx.overrides();
        if (command.get() == Commands.Command.NEW && picked != null) {
            rejectInvalidOverrides(ctx.agent(), picked);
            return Commands.executeNewWith(ctx.agent(), ctx.username(), picked);
        }
        // JCLAW-1228: web chat sits behind AuthCheck, so the sender is the operator.
        return Commands.executeInNewChat(command.get(), ctx.agent(), ctx.username(), Commands.extractArgs(ctx.message()),
                picked == null ? Commands.Picks.NONE : picked, true);
    }

    /**
     * JCLAW-26: run {@code messageText} as a slash command, or return null when it is none, so it runs as normal
     * text. A missing {@code conversationId} addresses the agent's web conversation with {@code username}, created if
     * there is none, except for /new, which creates a fresh one; the others mutate or query that conversation. No turn
     * starts in it: only {@code /compact}, for its summary, and {@code /btw}, for its side answer, call a model, and
     * {@code /side} starts its turn in the side conversation it creates. A
     * {@code /stop} stops only the turn {@code stopTurn} names, when it does (JF-226).
     */
    private static Commands.@Nullable Result runSlashCommand(Agent agent, String messageText,
                                                             @Nullable Long conversationId, String username,
                                                             @Nullable Long stopTurn) {
        var slashCmd = Commands.parse(messageText);
        if (slashCmd.isEmpty()) return null;
        var slashConv = resolveSlashConversation(slashCmd.get(), agent, conversationId, username);
        // JCLAW-111: the typed arguments go through the args-aware execute overload, so /model status, /model reset
        // and /model NAME don't fall through to the no-args summary branch on web, as JCLAW-109 fixed for Telegram.
        // JCLAW-1228: web chat sits behind AuthCheck, so the sender is the operator.
        ScopedValue.CallableOp<Commands.Result, RuntimeException> execute = () -> Commands.execute(slashCmd.get(),
                agent, "web", username, slashConv, Commands.extractArgs(messageText), true, stopTurn);
        if (slashConv == null) return execute.call();
        // No stream carries a command's frames, so a /compact's card follows them on the bus (JF-429).
        return ScopedValue.where(CompactionProgress.SINK, CompactionProgress.onBus(slashConv.id)).call(execute);
    }

    /**
     * JCLAW-26: slash-command intercept on the chat stream: the init frame carries the conversation the command ran
     * in (a fresh one for /new, so the frontend switches), and the complete frame its reply. Never calls
     * runStreaming, so no turn starts; {@code /compact} and {@code /btw} call a model outside one.
     *
     * @return true when the command was handled (caller must return); false
     *         when the message is not a slash command and normal streaming
     *         should proceed.
     */
    private static boolean handleStreamingSlashCommand(SseStream sse, Agent agent, String messageText,
                                                       @Nullable Long conversationId, String username,
                                                       @Nullable Long stopTurn) {
        var slashResult = runSlashCommand(agent, messageText, conversationId, username, stopTurn);
        if (slashResult == null) return false;
        var slashConversation = slashResult.conversation();
        if (slashConversation != null) {
            sse.send(TurnFrames.init(slashConversation.id));
        }
        sse.send(TurnFrames.complete(slashResult.responseText()));
        sse.close();
        // Slash commands are synthetic turns with no prologue, and /compact's and /btw's model calls are no
        // turn's: intentionally not instrumented, so they don't skew the Chat Performance histograms.
        await(sse.completion());
        return true;
    }

    @SuppressWarnings("java:S2259")
    private static @Nullable Conversation resolveSlashConversation(Commands.Command cmd, Agent agent,
                                                          @Nullable Long conversationId, String username) {
        if (cmd == Commands.Command.NEW) return null;
        if (conversationId != null) {
            // JCLAW-199: the chat turn routes are @NoTransaction; explicit Tx.run for
            // the lookup since ConversationService.findById assumes its
            // caller owns the tx.
            final Long capturedConvId = conversationId;
            var conv = Tx.run(() -> ConversationService.findById(capturedConvId));
            if (conv == null) {
                notFound();
                throw ApiResponses.unreachable();
            }
            return conv;
        }
        return Tx.run(() -> ConversationService.findOrCreate(agent, "web", username));
    }

    /** Why a stream closed: the turn finished normally, or the inactivity timer closed it. Anything else is the client. */
    private record StreamCloseState(AtomicBoolean finished, AtomicBoolean idleTimedOut) {}

    /** The turn's callbacks for its stream; its frames reach the stream through {@code tab}, built once (JF-209). */
    private static AgentRunner.StreamingCallbacks buildStreamingCallbacks(SseStream sse, Agent agent,
                                                                          InactivityTimer idle, StreamCloseState close,
                                                                          TurnBroadcast.Tab tab) {
        // JCLAW-661: bridge this SSE to any acp coding run spawned during the turn.
        // Register the callbacks under the resolved conversation id (known only once
        // onInit fires) so SubagentSpawnTool can promote them onto the run's id, and
        // unregister on completion/error. convIdRef also gates the unregister; cbRef
        // threads the record's self-reference into its own onInit handler. What reaches
        // the tab through that registration bypasses the turn's own callbacks, so the
        // registered set publishes it to the turn's watchers and sends it to the tab (JF-200).
        var convIdRef = new AtomicReference<Long>();
        var cbRef = new AtomicReference<AgentRunner.StreamingCallbacks>();
        var bridgeRef = new AtomicReference<AgentRunner.StreamingCallbacks>();
        var callbacks = new AgentRunner.StreamingCallbacks(
                conversation -> {
                    idle.touch();
                    convIdRef.set(conversation.id);
                    var bridge = TurnBroadcast.alsoPublishing(conversation.id, Objects.requireNonNull(cbRef.get()), tab);
                    bridgeRef.set(bridge);
                    SubagentSpawnTool.registerChatCallbacks(conversation.id, bridge);
                },
                _ -> idle.touch(),
                _ -> idle.touch(),
                _ -> idle.touch(),
                _ -> idle.touch(),
                _ -> {
                    SubagentSpawnTool.unregisterChatCallbacks(convIdRef.get(), bridgeRef.get());
                    close.finished().set(true);
                    tab.sendTerminal();
                    sse.close();
                },
                error -> {
                    SubagentSpawnTool.unregisterChatCallbacks(convIdRef.get(), bridgeRef.get());
                    close.finished().set(true);
                    // JCLAW-1133: the raw throwable text goes only to the EventLogger line below.
                    tab.sendTerminal();
                    sse.close();
                    EventLogger.error("channel", agent.name, "web",
                            "SSE stream error: %s".formatted(error.getMessage()));
                },
                // onCancel: web cancellation is signaled via SSE close, not via
                // ConversationQueue.cancellationFlag, so the runner-level onCancel
                // hook has no transport frame to send.
                // It still fires on the SSE-close path (where onComplete/onError do
                // not), so JCLAW-661 uses it to drop the coding-run bridge for a
                // tab that closed mid-turn.
                () -> SubagentSpawnTool.unregisterChatCallbacks(convIdRef.get(), bridgeRef.get())
        );
        cbRef.set(callbacks);
        return callbacks;
    }
}
