package agents;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.gson.Gson;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolCall;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import services.ConversationService;
import services.CutOffSteps;
import services.SessionCompactor;
import services.UnansweredMessages;
import tools.JclawEditRecords;
import tools.SubagentSpawnTool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static utils.GsonHolder.GSON;

/**
 * History → {@link ChatMessage} list hydration: walks the persisted
 * {@code Message} rows for a conversation, normalizes tool-call IDs, and emits
 * a system-prompt-prefixed {@code ChatMessage} list ready for the LLM.
 *
 * <h2>What this class owns</h2>
 * <ul>
 *   <li>{@link #buildMessages} — the central history walker; returns a
 *   {@link Hydration} carrying the message list plus the audio / image /
 *   video attachment-bearer side-maps (JCLAW-165 / JCLAW-224).</li>
 *   <li>{@link #sanitizeToolCallId} — the JCLAW-119 ID normalizer used
 *   on both sides of an assistant-tool_calls / tool-result pair.</li>
 *   <li>{@link #parseToolCalls} — single-call JSON unpack with
 *   JCLAW-119 ID-normalization applied.</li>
 *   <li>{@link #contentAsString} — flatten a multipart vision content
 *   array back to a string (text-parts only).</li>
 * </ul>
 *
 * <h2>What this class does NOT own</h2>
 * The per-user-message content-part shaping (image_url, input_audio,
 * file-reference assembly) lives in {@link VisionAudioAssembler}; this
 * class composes its output via {@link VisionAudioAssembler#userMessageFor}.
 * Splitting them keeps the JCLAW-25 / JCLAW-132 / JCLAW-165 attachment
 * logic separable from the history-walk loop.
 */
public final class MessageHydrator {

    private static final Gson gson = GSON;

    /** {@link #cutOffResults} of each list built without some, by the instance of its system prompt. */
    private static final Cache<ChatMessage, Integer> CUT_OFF_RESULTS = Caffeine.newBuilder().weakKeys().build();

    private MessageHydrator() {}

    /**
     * How many rows the list {@code messages} began as left out for being results whose call the row limit cut off:
     * {@link ToolResultPruner} counts messages to tell a load that reached the limit, and these count toward it.
     */
    static int cutOffResults(List<ChatMessage> messages) {
        var leftOut = CUT_OFF_RESULTS.getIfPresent(messages.getFirst());
        return leftOut == null ? 0 : leftOut;
    }

    /**
     * Result of {@link #buildMessages}: the hydrated {@link ChatMessage} list
     * plus the three attachment-bearer side-maps (audio / image / video) that
     * the post-Tx capability rewrites re-target.
     *
     * @param notes {@link UnansweredMessages#note} and {@link CutOffSteps#note} of the rows read, for the turn's trailing
     *              message: a rebuild of the list drops them, so the prologue takes them from the first
     */
    public record Hydration(
            List<ChatMessage> messages,
            List<VisionAudioAssembler.AudioBearer> audioBearers,
            List<VisionAudioAssembler.ImageBearer> imageBearers,
            List<VisionAudioAssembler.VideoBearer> videoBearers,
            String notes) {

        public Hydration(List<ChatMessage> messages, List<VisionAudioAssembler.AudioBearer> audioBearers,
                         List<VisionAudioAssembler.ImageBearer> imageBearers,
                         List<VisionAudioAssembler.VideoBearer> videoBearers) {
            this(messages, audioBearers, imageBearers, videoBearers, "");
        }

        /**
         * Re-point this hydration at {@code trimmed}, the same list with {@code droppedOldest}
         * messages removed from the head (position 0, the system prompt, always survives).
         * Bearer positions shift down by that many; a bearer whose own message was dropped is
         * discarded, since its media has no slot left to rewrite (JCLAW-1232).
         */
        public Hydration afterDroppingOldest(List<ChatMessage> trimmed, int droppedOldest) {
            if (droppedOldest <= 0) {
                return trimmed == messages
                        ? this
                        : new Hydration(trimmed, audioBearers, imageBearers, videoBearers);
            }
            return new Hydration(trimmed,
                    audioBearers.stream().filter(b -> b.chatMessageIndex() > droppedOldest)
                            .map(b -> b.shiftedBy(-droppedOldest)).toList(),
                    imageBearers.stream().filter(b -> b.chatMessageIndex() > droppedOldest)
                            .map(b -> b.shiftedBy(-droppedOldest)).toList(),
                    videoBearers.stream().filter(b -> b.chatMessageIndex() > droppedOldest)
                            .map(b -> b.shiftedBy(-droppedOldest)).toList());
        }
    }

    /**
     * Build the LLM message list and capture the audio-, image-, and
     * video-bearer side-maps in one pass. Appends one bearer entry per user
     * message that has audio / image / video attachments so the post-Tx
     * capability rewrites ({@link VisionAudioAssembler#applyTranscriptsForCapability},
     * {@link VisionAudioAssembler#applyCaptionsForCapability},
     * {@link VisionAudioAssembler#applyVideoForCapability}) can re-target the
     * exact slots. Inside-Tx use only — reads conversation history via
     * {@link ConversationService#loadRecentMessages} which touches lazy collections.
     */
    public static Hydration buildMessages(String systemPrompt, Conversation conversation) {
        return buildMessages(systemPrompt, conversation, MediaAccess.ALL);
    }

    /**
     * {@link #buildMessages(String, Conversation)} for a turn that takes media as {@code turnAccess} says, which sets
     * whether an attached file reaches the model as its path or as a note that the turn cannot open it.
     */
    public static Hydration buildMessages(String systemPrompt, Conversation conversation, MediaAccess turnAccess) {
        var messages = new ArrayList<ChatMessage>();
        var audioBearers = new ArrayList<VisionAudioAssembler.AudioBearer>();
        var imageBearers = new ArrayList<VisionAudioAssembler.ImageBearer>();
        var videoBearers = new ArrayList<VisionAudioAssembler.VideoBearer>();
        messages.add(ChatMessage.system(systemPrompt));

        // JCLAW-193: tool-row history doesn't store the function name, but
        // Ollama Cloud's Gemini bridge requires it on the tool-result message.
        // Recover it from the immediately-preceding ASSISTANT row's tool_calls
        // by registering id->name as we iterate; the loop is in chronological
        // order, so the assistant row containing the matching call is always
        // visited before its TOOL row, unless the history window opens between the two.
        var toolNamesById = new HashMap<@Nullable String, @Nullable String>();

        // JCLAW-1602: an announce reaches the model as its own reply, as the user saw it arrive. Saved from another
        // thread, it can sort inside a tool round, as can a background notice no turn took (JF-206), so each waits for
        // the round's results: a provider refuses a tool call whose result does not follow it.
        var afterRound = new ArrayList<ChatMessage>();

        // The media notes are left to the capability rewrites after this transaction, as for a turn with no agent.
        var access = MediaAccess.ALL.withFilesOpenable(turnAccess.filesOpenable());
        var history = ConversationService.loadRecentMessages(conversation);
        var untaken = BackgroundCompletion.untaken(conversation.id);
        if (conversation.compactionSince != null && opensOnNoUser(history, untaken)) {
            messages.add(ChatMessage.user(SessionCompactor.LEADING_USER_NOTE));
        }
        int cutOffResults = 0;
        for (var msg : history) {
            if (untaken.contains(msg.id)) continue;
            var role = MessageRole.fromValue(msg.role);
            // JF-339: the chat page's record of a self-edit request; the spawn's own result tells the model.
            if (role == MessageRole.SYSTEM && JclawEditRecords.KIND.equals(msg.messageKind)) continue;
            if (role == MessageRole.SYSTEM && SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE.equals(msg.messageKind)) {
                afterRound.add(ChatMessage.assistant(msg.content));
                if (!insideToolRound(messages.getLast())) releaseHeld(messages, afterRound);
                continue;
            }
            // A notice carries no attachment, so no bearer has to follow it to its later place.
            if (BackgroundCompletion.isNotice(msg) && insideToolRound(messages.getLast())) {
                afterRound.add(VisionAudioAssembler.userMessageFor(msg));
                continue;
            }
            // JF-41: the row limit can fall between a call and its result, and by their documented contracts providers
            // refuse a request holding a result whose call it does not.
            if (role == MessageRole.TOOL && !toolNamesById.containsKey(sanitizeToolCallId(msg.toolResults))) {
                cutOffResults++;
                continue;
            }
            if (role != MessageRole.TOOL) releaseHeld(messages, afterRound);
            messages.add(switch (role != null ? role : MessageRole.USER) {
                case USER -> hydrateUserMessage(msg, messages.size(), audioBearers, imageBearers, videoBearers, access);
                case ASSISTANT -> hydrateAssistantMessage(msg, toolNamesById);
                // JCLAW-119: sanitize the tool_call_id on the TOOL-role row so
                // it matches the normalized id on the assistant-row tool_calls.
                // Paired normalization is deterministic — same input string
                // produces the same output on both sides of the pair — so this
                // does not break pairing.
                case TOOL -> {
                    var sanitizedId = sanitizeToolCallId(msg.toolResults);
                    yield ChatMessage.toolResult(sanitizedId, toolNamesById.get(sanitizedId), msg.content);
                }
                case SYSTEM -> ChatMessage.system(msg.content);
            });
        }
        releaseHeld(messages, afterRound);
        if (cutOffResults > 0) CUT_OFF_RESULTS.put(messages.getFirst(), cutOffResults);

        return new Hydration(messages, audioBearers, imageBearers, videoBearers,
                UnansweredMessages.note(history) + CutOffSteps.note(history));
    }

    /**
     * Whether the first row the model gets is not the user's. A cut at a tool round leaves the floor's history opening
     * on an assistant row (JF-236), behind any notice the compaction moved onto the floor and no turn has read yet
     * (JF-732) and any result the window cut from its call, both of which the model does not get.
     */
    private static boolean opensOnNoUser(List<Message> history, Set<Long> untaken) {
        return history.stream()
                .filter(m -> !untaken.contains(m.id) && !MessageRole.TOOL.value.equals(m.role))
                .findFirst().filter(m -> !MessageRole.USER.value.equals(m.role)).isPresent();
    }

    private static boolean insideToolRound(ChatMessage last) {
        return MessageRole.TOOL.value.equals(last.role())
                || (last.toolCalls() != null && !last.toolCalls().isEmpty());
    }

    private static void releaseHeld(List<ChatMessage> messages, List<ChatMessage> held) {
        messages.addAll(held);
        held.clear();
    }

    /**
     * Build the USER {@link ChatMessage} and (when audio attachments are
     * present) record an {@link VisionAudioAssembler.AudioBearer} entry
     * into {@code audioBearersOut} so the post-Tx rewrite path can
     * re-target the exact slot in the messages list.
     */
    private static ChatMessage hydrateUserMessage(Message msg, int chatMessageIndex,
                                                  List<VisionAudioAssembler.AudioBearer> audioBearersOut,
                                                  List<VisionAudioAssembler.ImageBearer> imageBearersOut,
                                                  List<VisionAudioAssembler.VideoBearer> videoBearersOut,
                                                  MediaAccess access) {
        var atts = msg.attachments;
        if (atts == null) atts = MessageAttachment.findByMessage(msg);
        var audioIds = new ArrayList<Long>();
        var imageIds = new ArrayList<Long>();
        var videoIds = new ArrayList<Long>();
        for (var a : atts) {
            if (a.isAudio() && a.id != null) audioIds.add(a.id);
            if (a.isImage() && a.id != null) imageIds.add(a.id);
            if (a.isVideo() && a.id != null) videoIds.add(a.id);
        }
        if (!audioIds.isEmpty()) {
            audioBearersOut.add(new VisionAudioAssembler.AudioBearer(chatMessageIndex, msg.id, audioIds));
        }
        if (!imageIds.isEmpty()) {
            imageBearersOut.add(new VisionAudioAssembler.ImageBearer(chatMessageIndex, msg.id, imageIds));
        }
        if (!videoIds.isEmpty()) {
            videoBearersOut.add(new VisionAudioAssembler.VideoBearer(chatMessageIndex, msg.id, videoIds));
        }
        return VisionAudioAssembler.userMessageFor(msg, true, true, access);
    }

    /**
     * Build the ASSISTANT {@link ChatMessage}, registering each tool_call
     * id → function name pair into {@code toolNamesById} so the matching
     * TOOL-row hydration can recover the function name (JCLAW-193). A call
     * without an id or a name is registered too, since a TOOL row whose id
     * is missing there is skipped.
     */
    private static ChatMessage hydrateAssistantMessage(Message msg,
                                                       HashMap<@Nullable String, @Nullable String> toolNamesById) {
        if (msg.toolCalls == null || msg.toolCalls.isBlank()) {
            return ChatMessage.assistant(msg.content != null ? msg.content : "");
        }
        var toolCalls = parseToolCalls(msg.toolCalls);
        for (var tc : toolCalls) {
            toolNamesById.put(tc.id(), tc.function() != null ? tc.function().name() : null);
        }
        return ChatMessage.assistant(msg.content, toolCalls);
    }

    /**
     * Replace every character outside {@code [a-zA-Z0-9_-]} with
     * {@code '_'} (JCLAW-119). Historical tool_call IDs sometimes
     * carry provider-specific shapes — Gemini and some open-weight
     * model servers emit forms like {@code "functions.web_search:7"} —
     * that stricter providers (Ollama Cloud on kimi-k2.6, for example)
     * reject with HTTP 400 {@code "invalid tool call arguments"}.
     * Normalizing at read time lets a {@code /model} switch across
     * provider families keep working without mutating the DB or losing
     * context. Returns {@code null} unchanged so callers can detect
     * missing IDs.
     */
    public static @Nullable String sanitizeToolCallId(@Nullable String id) {
        if (id == null) return null;
        return id.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    /**
     * Safely extract string content from a {@link ChatMessage#content()}
     * which may be a {@code String} or a multipart content array
     * (vision). Returns empty string if content is null or a non-string
     * type that can't be converted.
     */
    public static String contentAsString(@Nullable Object content) {
        if (content instanceof String s) return s;
        if (content == null) return "";
        // Multi-part content (e.g. vision blocks): extract text parts
        if (content instanceof List<?> parts) {
            var sb = new StringBuilder();
            for (var part : parts) {
                if (part instanceof Map<?,?> m && m.get("text") instanceof String t) {
                    sb.append(t);
                }
            }
            return sb.toString();
        }
        return content.toString();
    }

    public static List<ToolCall> parseToolCalls(String json) {
        try {
            var tc = gson.fromJson(json, ToolCall.class);
            if (tc == null) return List.of();
            // JCLAW-119: normalize historical IDs so cross-provider /model
            // switches don't re-ship IDs the new provider rejects. Same
            // transformation as the TOOL-role sanitizer in buildMessages so
            // assistant-tool_calls and tool-row tool_call_id still pair.
            var safeId = sanitizeToolCallId(tc.id());
            if (!Objects.equals(safeId, tc.id())) {
                tc = new ToolCall(safeId, tc.type(), tc.function());
            }
            return List.of(tc);
        } catch (Exception _) {
            return List.of();
        }
    }
}
