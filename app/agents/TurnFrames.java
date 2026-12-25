package agents;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import llm.LlmTypes.ToolCall;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.ModelOverrideResolver;
import utils.AppClock;
import utils.ChannelErrorTemplates;
import utils.ErrorRendering;
import utils.GsonHolder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static utils.GsonHolder.GSON;

/**
 * The frames a turn streams, one builder each: the chat stream sends them, and {@link services.ConversationTurnStream}
 * publishes the same JSON, so a page reads a watched turn with the parser it reads its own with.
 */
public final class TurnFrames {

    private TurnFrames() {}

    private static final String TYPE = "type";
    private static final String CONTENT = "content";

    /** The two frames that carry a delta: one per callback, so the chat stream builds them without a map. */
    public enum Chunk {
        TOKEN("token"),
        REASONING("reasoning");

        private final byte[] open;

        Chunk(String type) {
            this.open = ("{\"type\":\"" + type + "\",\"content\":").getBytes(StandardCharsets.UTF_8);
        }

        /** The bytes a frame of this kind adds to its escaped content: its opening, the content's quotes, its closing brace. */
        public int overhead() {
            return open.length + 3;
        }
    }

    /** {@code init}: the conversation, and the thinking mode the turn's model runs with. */
    public static Map<String, Object> init(Agent agent, Conversation conversation) {
        var initData = new HashMap<String, Object>(Map.of(TYPE, "init", "conversationId", conversation.id));
        // The same resolution AgentRunner applies — conversation override, then agent default,
        // gated by the effective model's capability — so the UI reflects what the LLM receives.
        var providerName = ModelOverrideResolver.provider(conversation, agent);
        var provider = providerName != null ? ProviderRegistry.get(providerName) : null;
        if (provider != null) {
            var mode = ModelResolver.resolveThinkingMode(agent, conversation, provider);
            if (mode != null) initData.put("thinkingMode", mode);
        }
        return initData;
    }

    /**
     * {@code init} as a conversation's watchers get it, carrying when the turn started, for a view that joins it late;
     * the turn's id, which the page's Stop names ({@link services.ConversationQueue#ownerTurn}, JF-226), and which a
     * turn that owned no conversation as it began lacks; and the id of the message the turn saved as its request, which
     * the page's reply bubble pairs by, since rows saved after it can sort above the bubble (JF-942), and which a turn
     * that saved none lacks. A turn that saved none, as a notice's woken turn, names instead {@code after}, the newest row
     * saved before it began, which its own rows all follow: its notice may have been saved before the reply of the turn
     * ahead of it, so the notice cannot say where its rows start (JF-1472).
     */
    public static Map<String, Object> init(Agent agent, Conversation conversation, Instant startedAt,
                                           @Nullable Long turn, @Nullable Long messageId, @Nullable Long after) {
        var initData = new HashMap<>(init(agent, conversation));
        initData.put("startedAt", startedAt.toString());
        if (turn != null) initData.put("turn", turn);
        if (messageId != null) initData.put("messageId", messageId);
        else if (after != null) initData.put("after", after);
        return initData;
    }

    /** {@code init} for a slash command's answer: the conversation it ran in, no model. */
    public static Map<String, Object> init(Long conversationId) {
        return Map.of(TYPE, "init", "conversationId", conversationId);
    }

    /** A turn's first {@code token}, stamped for the chat's time-to-first-token display. */
    public static Map<String, Object> firstToken(String token) {
        return Map.of(TYPE, "token", CONTENT, token, "timestamp", AppClock.now().toString());
    }

    /**
     * The {@code kind} frame's JSON for {@code content}: a turn streams 50–200 of these a second, and a shared prefix
     * keeps each to one escaped string and one copy.
     */
    public static byte[] chunk(Chunk kind, String content) {
        var json = GSON.toJson(content).getBytes(StandardCharsets.UTF_8);
        var frame = new byte[kind.open.length + json.length + 1];
        System.arraycopy(kind.open, 0, frame, 0, kind.open.length);
        System.arraycopy(json, 0, frame, kind.open.length, json.length);
        frame[frame.length - 1] = '}';
        return frame;
    }

    /**
     * {@code status}: content may itself be a JSON string carrying {@code usage}, {@code contextTokens}, {@code route},
     * {@code steered}, {@code toolStart} or {@code toolEnd}.
     */
    public static Map<String, Object> status(String content) {
        return Map.of(TYPE, "status", CONTENT, content);
    }

    /**
     * The {@code status} content a tool call sends as it starts, {@code {"toolStart":{id, name, icon, arguments}}}. A
     * round's {@code tool_call} frames come only once its last call has ended, so this and {@link #toolEnded} tell a
     * page which calls are still unfinished, and which of them waits on the operator (JF-713).
     */
    public static String toolStarted(String id, ToolCall call) {
        var started = new LinkedHashMap<String, Object>();
        started.put("id", id);
        started.put("name", call.function().name());
        started.put("icon", ToolRegistry.iconFor(call.function().name()));
        started.put("arguments", call.function().arguments());
        return GSON.toJson(Map.of("toolStart", started));
    }

    /**
     * The {@code status} content a tool call sends as it ends, before its round's results are saved:
     * {@code {"toolEnd":{id, resultText, resultStructured}}}, the result the round then saves, an error's included. A
     * result the round drops, as on a stop, is never saved, so a page keeps it only once the call's {@code tool_call}
     * frame comes.
     */
    public static String toolEnded(String id, ToolRegistry.ToolResult result) {
        var ended = new LinkedHashMap<String, Object>();
        ended.put("id", id);
        ended.put("resultText", result.text());
        var structured = result.structuredJson();
        if (structured != null) ended.put("resultStructured", JsonParser.parseString(structured));
        return GSON.toJson(Map.of("toolEnd", ended));
    }

    /**
     * JCLAW-170: tool-call frame. structuredJson rides as a raw
     * JsonElement (not a nested string) so the frontend can parse
     * it as an object tree — search-style tools embed a
     * {provider, results:[...]} payload that the UI turns into
     * clickable result chips.
     */
    public static Map<String, Object> toolCall(AgentRunner.ToolCallEvent ev) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put(TYPE, "tool_call");
        payload.put("id", ev.id());
        payload.put("name", ev.name());
        payload.put("icon", ev.icon());
        payload.put("arguments", ev.arguments());
        payload.put("resultText", ev.resultText() == null ? "" : ev.resultText());
        if (ev.resultStructuredJson() != null) {
            payload.put("resultStructured", JsonParser.parseString(ev.resultStructuredJson()));
        }
        // JCLAW-228/562: the tool produced inline attachments (image / voice clips); ship their
        // metadata so the chat UI renders them live on the streaming bubble rather than only
        // after a reload.
        if (ev.generatedAttachmentsJson() != null) {
            payload.put("generatedAttachments", JsonParser.parseString(ev.generatedAttachmentsJson()));
        }
        return payload;
    }

    /** {@code complete}: the turn's reply. */
    public static Map<String, Object> complete(String content) {
        return Map.of(TYPE, "complete", CONTENT, content);
    }

    /**
     * {@code error}: the 3-part template (JCLAW-1133), rich because the chat renders Markdown. Never the throwable's
     * own message, which goes to event_log alongside. A turn whose conversation does not exist gets
     * {@link ChannelErrorTemplates#forConversationGone}: the generic template's advice to send again there cannot help.
     */
    public static Map<String, Object> error(Throwable error) {
        var template = error instanceof ConversationNotFoundException ? ChannelErrorTemplates.forConversationGone()
                : ChannelErrorTemplates.forTurnFailure(error);
        return Map.of(TYPE, "error", CONTENT, ErrorRendering.RICH.render(template));
    }

    /** {@code stopped}: the turn was canceled; whatever it had not committed is gone. */
    public static Map<String, Object> stopped() {
        return Map.of(TYPE, "stopped");
    }

    /**
     * {@code resync}: frames the client cannot have are gone where it stands, dropped from the replay or merged into a
     * later frame, so it reloads the conversation's rows and rebuilds the turn from its {@code init} and the frames
     * after the resync.
     */
    public static Map<String, Object> resync() {
        return Map.of(TYPE, "resync");
    }

    /**
     * {@code caught_up}: what the conversation stream kept of the turn in progress has all been sent, and every frame
     * after this one happens live. Sent only to a subscriber that asks for it.
     */
    public static Map<String, Object> caughtUp() {
        return Map.of(TYPE, "caught_up");
    }

    /**
     * {@code rows}: rows were saved in the conversation outside every turn's frames, a background completion's notice or
     * a stop's marker, so a view with no turn open reads the rows it does not have; one with a turn open reads them
     * when that turn ends. A cue ({@link services.ConversationTurnStream#rowsSaved}).
     */
    public static Map<String, Object> rows() {
        return Map.of(TYPE, "rows");
    }

    /**
     * {@code queue}: the conversation's queue changed, taken, given up, or a message joined, left or moved in its line,
     * so a view reads it again. A cue ({@link services.ConversationTurnStream#queueChanged}).
     */
    public static Map<String, Object> queue() {
        return Map.of(TYPE, "queue");
    }

    /**
     * {@code checklist}: the conversation's list was closed after its turn ended, carrying the list as stored, so a view
     * shows the items the reply finished as done. A cue ({@link services.ConversationTurnStream#checklistClosed}).
     */
    public static Map<String, Object> checklist(JsonArray items) {
        return Map.of(TYPE, "checklist", "items", items);
    }

    /**
     * A frame's JSON as the chat stream writes it: {@code SseStream.send} serializes with a default {@link
     * com.google.gson.Gson}, which {@link GsonHolder#SCRIPT_SAFE} is.
     */
    public static byte[] json(Map<String, Object> frame) {
        return GsonHolder.SCRIPT_SAFE.toJson(frame).getBytes(StandardCharsets.UTF_8);
    }
}
