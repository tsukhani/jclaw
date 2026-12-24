package llm;

import agents.CurrentTimeInjector;
import agents.MessageHydrator;
import agents.SystemPromptAssembler;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import llm.LlmFailureClassifier.CallSite;
import llm.LlmProvider.LlmException;
import llm.LlmTypes.ChatCompletionChunk;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ChatRequest;
import llm.LlmTypes.ChatResponse;
import llm.LlmTypes.Choice;
import llm.LlmTypes.ChunkChoice;
import llm.LlmTypes.ChunkDelta;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ProviderContent;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.ToolCallChunk;
import llm.LlmTypes.ToolDef;
import llm.LlmTypes.Usage;
import models.MessageRole;
import okhttp3.OkHttpClient;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The Anthropic Messages API, {@code POST <baseUrl>/messages}, as a {@link ChatWire} (JF-1464), for every provider of
 * type {@code anthropic-compatible}.
 *
 * <p>JClaw's messages are OpenAI-shaped, so a request is rebuilt in the Messages shape: the system prompt becomes the
 * top-level {@code system} blocks, a tool result a {@code tool_result} block in a user message, a tool call a
 * {@code tool_use} block with its input as an object, and an {@code image_url} data URL an {@code image} block.
 * Consecutive messages of one role are joined into one, as the API itself would join them, with the tool results
 * first, which it requires. Replies come back the other way: the stream's events become the OpenAI-shaped chunks the
 * tool loop and the stream accumulator already read, and the reply's own content blocks travel with the last chunk as
 * {@link ProviderContent}, since the API refuses a tool loop whose thinking blocks come back altered.
 *
 * <p>The wire and its fields follow the Claude API reference as read on 2026-12-25 (API version
 * {@value AnthropicProvider#API_VERSION}).
 */
public final class AnthropicMessagesWire implements ChatWire {

    public static final String NAME = "anthropic-messages";
    public static final String MESSAGES_PATH = "/messages";
    /**
     * The output cap sent when neither the request nor the model names one, the API requiring {@code max_tokens}: at or
     * below the output limit of every model the Models API lists today.
     */
    static final int DEFAULT_MAX_TOKENS = 32_000;

    private static final String TYPE = "type";
    private static final String TEXT = "text";
    private static final String CONTENT = "content";
    private static final String TOOL_USE = "tool_use";
    private static final String TOOL_RESULT = "tool_result";
    private static final String THINKING = "thinking";
    private static final String SIGNATURE = "signature";
    private static final String INPUT = "input";
    private static final String USAGE = "usage";
    private static final String FUNCTION = "function";

    private final AnthropicProvider provider;

    public AnthropicMessagesWire(AnthropicProvider provider) {
        this.provider = provider;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public URI uri() {
        return provider.buildUri(MESSAGES_PATH);
    }

    // ─── Request ─────────────────────────────────────────────────────────

    @Override
    public String serialize(ChatRequest request) {
        var obj = new JsonObject();
        obj.addProperty("model", request.model());
        var maxTokens = provider.maxTokensFor(request);
        obj.addProperty("max_tokens", maxTokens);
        var system = new JsonArray();
        var messages = messagesOf(request.messages(), system);
        if (!system.isEmpty()) obj.add("system", system);
        obj.add("messages", messages);
        if (request.tools() != null && !request.tools().isEmpty() && provider.modelSupportsTools(request.model())) {
            obj.add("tools", toolsOf(request.tools()));
        }
        if (request.stream()) obj.addProperty("stream", true);
        AnthropicThinking.apply(obj, request.model(), provider.thinkingLevel(request),
                provider.modelThinks(request.model()), maxTokens);
        return LlmProvider.gson.toJson(obj);
    }

    private static JsonArray toolsOf(List<ToolDef> tools) {
        var array = new JsonArray();
        for (var tool : tools) {
            var fn = tool.function();
            var def = new JsonObject();
            def.addProperty("name", fn.name());
            if (!fn.description().isBlank()) def.addProperty("description", fn.description());
            var schema = LlmProvider.gson.toJsonTree(fn.parameters());
            // The API requires an object schema; a tool that takes nothing may have been declared without one.
            if (schema.isJsonObject() && !schema.getAsJsonObject().has(TYPE)) {
                schema.getAsJsonObject().addProperty(TYPE, "object");
            }
            def.add("input_schema", schema);
            array.add(def);
        }
        return array;
    }

    /** One request message: the API's role and its content blocks, and the JClaw message an assistant one came from. */
    private record Turn(String role, JsonArray blocks, List<ChatMessage> assistants) {}

    /**
     * The request's messages in the Messages shape, the system prompt moved into {@code system}. The tool loop in
     * progress, every assistant message after the last user message holding no tool result, goes back as its provider
     * returned it when each of them carries that content, and rebuilt otherwise: a loop missing some of its thinking
     * blocks is refused, one missing all of them is not. Earlier turns are always rebuilt.
     */
    private JsonArray messagesOf(List<ChatMessage> messages, JsonArray system) {
        var turns = new ArrayList<Turn>();
        var firstSystem = true;
        for (var msg : messages) {
            var role = msg.role();
            if (MessageRole.SYSTEM.value.equals(role)) {
                var text = MessageHydrator.contentAsString(msg.content());
                if (text.isBlank()) continue;
                if (firstSystem) {
                    system.addAll(CacheBreakpoints.systemBlocks(text));
                    firstSystem = false;
                } else {
                    system.add(CacheBreakpoints.textBlock(scrubbed(text)));
                }
                continue;
            }
            if (MessageRole.ASSISTANT.value.equals(role)) {
                append(turns, MessageRole.ASSISTANT.value, rebuiltAssistant(msg), msg);
            } else if (MessageRole.TOOL.value.equals(role)) {
                append(turns, MessageRole.USER.value, toolResult(msg), null);
            } else {
                append(turns, MessageRole.USER.value, userBlocks(msg.content()), null);
            }
        }
        replayToolLoop(turns);
        placeHistoryBreakpoint(turns);
        var array = new JsonArray();
        for (var turn : turns) {
            if (turn.blocks().isEmpty()) continue;
            var obj = new JsonObject();
            obj.addProperty("role", turn.role());
            obj.add(CONTENT, MessageRole.USER.value.equals(turn.role()) ? resultsFirst(turn.blocks()) : turn.blocks());
            array.add(obj);
        }
        return array;
    }

    private static void append(List<Turn> turns, String role, JsonArray blocks, @Nullable ChatMessage assistant) {
        if (blocks.isEmpty()) return;
        var last = turns.isEmpty() ? null : turns.getLast();
        if (last == null || !last.role().equals(role)) {
            last = new Turn(role, new JsonArray(), new ArrayList<>());
            turns.add(last);
        }
        last.blocks().addAll(blocks);
        if (assistant != null) last.assistants().add(assistant);
    }

    private void replayToolLoop(List<Turn> turns) {
        int start = turns.size();
        for (int i = turns.size() - 1; i >= 0; i--) {
            var turn = turns.get(i);
            if (MessageRole.USER.value.equals(turn.role()) && !holdsToolResult(turn.blocks())) break;
            start = i;
        }
        var loop = turns.subList(start, turns.size()).stream()
                .filter(t -> MessageRole.ASSISTANT.value.equals(t.role())).toList();
        if (loop.isEmpty()) return;
        var replays = new ArrayList<JsonArray>();
        for (var turn : loop) {
            for (var msg : turn.assistants()) {
                var replay = replayOf(msg);
                if (replay == null) return;
                replays.add(replay);
            }
        }
        int next = 0;
        for (var turn : loop) {
            turn.blocks().asList().clear();
            for (int i = 0; i < turn.assistants().size(); i++) turn.blocks().addAll(replays.get(next++));
        }
    }

    /** The content this provider returned for {@code msg}, or null when it carries none of this provider's. */
    private @Nullable JsonArray replayOf(ChatMessage msg) {
        var content = msg.providerContent();
        if (content == null || !content.provider().equals(provider.config().name())) return null;
        try {
            var parsed = JsonParser.parseString(content.blocks());
            return parsed.isJsonArray() && !parsed.getAsJsonArray().isEmpty() ? parsed.getAsJsonArray() : null;
        } catch (JsonParseException _) {
            return null;
        }
    }

    private static boolean holdsToolResult(JsonArray blocks) {
        for (var el : blocks) {
            if (el.isJsonObject() && TOOL_RESULT.equals(stringOrNull(el.getAsJsonObject(), TYPE))) return true;
        }
        return false;
    }

    /** Tool results lead a user message, which the API requires: text placed before one is refused. */
    private static JsonArray resultsFirst(JsonArray blocks) {
        var ordered = new JsonArray();
        for (var el : blocks) if (isToolResult(el)) ordered.add(el);
        for (var el : blocks) if (!isToolResult(el)) ordered.add(el);
        return ordered;
    }

    private static boolean isToolResult(JsonElement el) {
        return el.isJsonObject() && TOOL_RESULT.equals(stringOrNull(el.getAsJsonObject(), TYPE));
    }

    /**
     * The history's breakpoint, on the last block of the last user message, the clock block aside, as
     * {@link OpenRouterProvider} places it (JF-366): a tool result never changes once written, so each tool round reads
     * the history the round before wrote. The clock changes every turn, so it rides past the breakpoint uncached.
     */
    private static void placeHistoryBreakpoint(List<Turn> turns) {
        for (int i = turns.size() - 1; i >= 0; i--) {
            var turn = turns.get(i);
            if (!MessageRole.USER.value.equals(turn.role())) continue;
            var blocks = resultsFirst(turn.blocks());
            for (int b = blocks.size() - 1; b >= 0; b--) {
                var block = blocks.get(b).getAsJsonObject();
                if (isClockBlock(block) || isEmptyText(block)) continue;
                CacheBreakpoints.attachTo(block);
                turn.blocks().asList().clear();
                turn.blocks().addAll(blocks);
                return;
            }
            return;
        }
    }

    private static boolean isClockBlock(JsonObject block) {
        return TEXT.equals(stringOrNull(block, TYPE)) && CurrentTimeInjector.isClockBlock(stringOr(block, TEXT, ""));
    }

    private static boolean isEmptyText(JsonObject block) {
        return TEXT.equals(stringOrNull(block, TYPE)) && stringOr(block, TEXT, "").isEmpty();
    }

    /** An assistant message rebuilt from its text and tool calls, without the thinking it may have had. */
    private static JsonArray rebuiltAssistant(ChatMessage msg) {
        var blocks = new JsonArray();
        var text = scrubbed(MessageHydrator.contentAsString(msg.content()));
        if (!text.isBlank()) blocks.add(CacheBreakpoints.textBlock(text));
        if (msg.toolCalls() != null) {
            for (var call : msg.toolCalls()) {
                var block = new JsonObject();
                block.addProperty(TYPE, TOOL_USE);
                block.addProperty("id", call.id() == null ? "" : call.id());
                block.addProperty("name", call.function().name() == null ? "" : call.function().name());
                block.add(INPUT, inputObject(call.function().arguments()));
                blocks.add(block);
            }
        }
        return blocks;
    }

    /** A tool call's arguments, a JSON string in JClaw, as the object the API takes; arguments that are not one go as none. */
    private static JsonObject inputObject(@Nullable String arguments) {
        if (arguments == null || arguments.isBlank()) return new JsonObject();
        try {
            var parsed = JsonParser.parseString(arguments);
            if (parsed.isJsonObject()) return parsed.getAsJsonObject();
        } catch (JsonParseException _) {
            // a model's malformed arguments; the tool already answered them with an error
        }
        return new JsonObject();
    }

    private static JsonArray toolResult(ChatMessage msg) {
        var block = new JsonObject();
        block.addProperty(TYPE, TOOL_RESULT);
        block.addProperty("tool_use_id", msg.toolCallId() == null ? "" : msg.toolCallId());
        if (msg.content() instanceof String s) {
            if (!s.isEmpty()) block.addProperty(CONTENT, scrubbed(s));
        } else if (msg.content() != null) {
            var parts = userBlocks(msg.content());
            if (!parts.isEmpty()) block.add(CONTENT, parts);
        }
        var blocks = new JsonArray();
        blocks.add(block);
        return blocks;
    }

    /** A user message's content as text and image blocks; a part the API cannot carry is refused, naming it. */
    private static JsonArray userBlocks(@Nullable Object content) {
        var blocks = new JsonArray();
        if (content == null) return blocks;
        if (content instanceof String s) {
            if (!s.isEmpty()) blocks.add(CacheBreakpoints.textBlock(scrubbed(s)));
            return blocks;
        }
        var parts = LlmProvider.gson.toJsonTree(content);
        if (!parts.isJsonArray()) {
            blocks.add(CacheBreakpoints.textBlock(parts.toString()));
            return blocks;
        }
        for (var el : parts.getAsJsonArray()) {
            if (!el.isJsonObject()) continue;
            var part = el.getAsJsonObject();
            var type = stringOrNull(part, TYPE);
            switch (type) {
                case TEXT -> {
                    var text = stringOr(part, TEXT, "");
                    if (!text.isEmpty()) blocks.add(CacheBreakpoints.textBlock(scrubbed(text)));
                }
                case "image_url" -> blocks.add(imageBlock(part.get("image_url")));
                case null -> throw new LlmException.ClientError("a message part with no type cannot be sent to the "
                        + "Anthropic Messages API");
                default -> throw new LlmException.ClientError("the Anthropic Messages API takes text and images, not "
                        + type + " parts");
            }
        }
        return blocks;
    }

    private static JsonObject imageBlock(@Nullable JsonElement imageUrl) {
        String url = null;
        if (imageUrl != null && imageUrl.isJsonObject()) url = stringOrNull(imageUrl.getAsJsonObject(), "url");
        else if (imageUrl != null && imageUrl.isJsonPrimitive()) url = imageUrl.getAsString();
        if (url == null) throw new LlmException.ClientError("an image part with no URL cannot be sent");
        var source = new JsonObject();
        var marker = ";base64,";
        var at = url.indexOf(marker);
        if (url.startsWith("data:") && at > 0) {
            source.addProperty(TYPE, "base64");
            source.addProperty("media_type", url.substring("data:".length(), at));
            source.addProperty("data", url.substring(at + marker.length()));
        } else {
            source.addProperty(TYPE, "url");
            source.addProperty("url", url);
        }
        var block = new JsonObject();
        block.addProperty(TYPE, "image");
        block.add("source", source);
        return block;
    }

    /** The prompt's protocol markers are JClaw's own, so a message that carries one is sent without it (JCLAW-976). */
    private static String scrubbed(String text) {
        return text.replace(SystemPromptAssembler.CORE_MEMORY_BOUNDARY_MARKER, "")
                .replace(SystemPromptAssembler.CACHE_BOUNDARY_MARKER, "");
    }

    // ─── Response ────────────────────────────────────────────────────────

    @Override
    public ChatResponse parseResponse(String body, @Nullable String channel) {
        var obj = JsonParser.parseString(body).getAsJsonObject();
        var content = obj.get(CONTENT);
        if (content == null || !content.isJsonArray()) {
            throw new IllegalStateException("no content in the /messages response");
        }
        var text = new StringBuilder();
        var toolCalls = new ArrayList<ToolCall>();
        for (var el : content.getAsJsonArray()) {
            if (!el.isJsonObject()) continue;
            var block = el.getAsJsonObject();
            var type = stringOrNull(block, TYPE);
            if (TEXT.equals(type)) {
                text.append(stringOr(block, TEXT, ""));
            } else if (TOOL_USE.equals(type)) {
                var input = block.get(INPUT);
                toolCalls.add(new ToolCall(stringOr(block, "id", ""), FUNCTION, new FunctionCall(
                        stringOrNull(block, "name"), input == null ? "{}" : LlmProvider.gson.toJson(input))));
            }
        }
        var message = new ChatMessage(MessageRole.ASSISTANT.value, text.toString(),
                toolCalls.isEmpty() ? null : toolCalls, null, null,
                new ProviderContent(provider.config().name(), LlmProvider.gson.toJson(content)));
        var choice = new Choice(0, message, finishReason(stringOrNull(obj, "stop_reason")));
        var usage = obj.get(USAGE);
        return new ChatResponse(stringOrNull(obj, "id"), stringOrNull(obj, "model"), List.of(choice),
                usageOf(usage != null && usage.isJsonObject() ? usage.getAsJsonObject() : new JsonObject()));
    }

    /** The API's stop reason under the name the OpenAI path gives the same stop, which the tool loop reads. */
    static @Nullable String finishReason(@Nullable String stopReason) {
        if (stopReason == null) return null;
        return switch (stopReason) {
            case "end_turn", "stop_sequence", "pause_turn" -> "stop";
            case "max_tokens", "model_context_window_exceeded" -> "length";
            case TOOL_USE -> "tool_calls";
            case "refusal" -> "content_filter";
            default -> stopReason;
        };
    }

    /**
     * The API counts the uncached input in {@code input_tokens} and the cache reads and writes apart; JClaw's
     * {@link Usage#promptTokens} is the whole input, of which the two cache counts are parts. Thinking is counted in
     * {@code output_tokens}, with no figure of its own.
     */
    static Usage usageOf(JsonObject usage) {
        int uncached = intOf(usage, "input_tokens");
        int written = intOf(usage, "cache_creation_input_tokens");
        int read = intOf(usage, "cache_read_input_tokens");
        int output = intOf(usage, "output_tokens");
        int prompt = uncached + written + read;
        return new Usage(prompt, output, prompt + output, 0, read, written);
    }

    // ─── Streaming ───────────────────────────────────────────────────────

    @Override
    public void stream(OkHttpClient client, String json, CallSite site,
                       Consumer<ChatCompletionChunk> onChunk, Runnable onComplete, Consumer<Throwable> onError,
                       Consumer<Runnable> publishCancel, @Nullable String channel) {
        var reply = new StreamedReply(provider.config().name());
        var warned = new AtomicBoolean();
        OkHttpLlmHttpDriver.streamSse(client, uri(), provider.auth(), json, site,
                data -> {
                    if (data.isBlank()) return;
                    JsonObject event;
                    try {
                        event = JsonParser.parseString(data).getAsJsonObject();
                    } catch (RuntimeException e) {
                        if (warned.compareAndSet(false, true)) provider.warnUnreadableFrame(data, e);
                        return;
                    }
                    var chunk = reply.read(event);
                    if (chunk != null) onChunk.accept(chunk);
                },
                onComplete, onError, publishCancel, channel);
    }

    /**
     * One streamed reply: its blocks as the events build them, so the last chunk can carry the reply as the API returned
     * it, and the usage, which {@code message_start} opens and each {@code message_delta} restates in full.
     */
    static final class StreamedReply {

        private final String providerName;
        private final TreeMap<Integer, JsonObject> blocks = new TreeMap<>();
        private final Map<Integer, StringBuilder> text = new HashMap<>();
        private final Map<Integer, StringBuilder> signatures = new HashMap<>();
        private final Map<Integer, Integer> toolSlots = new HashMap<>();
        private final JsonObject usage = new JsonObject();
        private @Nullable String id;
        private @Nullable String model;
        private @Nullable String stopReason;

        StreamedReply(String providerName) {
            this.providerName = providerName;
        }

        /** The chunk {@code event} gives the stream's readers, or null for one that gives them nothing. */
        @Nullable ChatCompletionChunk read(JsonObject event) {
            var type = stringOrNull(event, TYPE);
            if (type == null) return null;
            return switch (type) {
                case "message_start" -> start(objectOf(event, "message"));
                case "content_block_start" -> blockStart(intOf(event, "index"), objectOf(event, "content_block"));
                case "content_block_delta" -> blockDelta(intOf(event, "index"), objectOf(event, "delta"));
                case "content_block_stop" -> blockStop(intOf(event, "index"));
                case "message_delta" -> messageDelta(event);
                case "message_stop" -> finish();
                // ping, and the event types the API may add later, which it asks clients to pass over.
                default -> null;
            };
        }

        private @Nullable ChatCompletionChunk start(JsonObject message) {
            id = stringOrNull(message, "id");
            model = stringOrNull(message, "model");
            mergeUsage(objectOf(message, USAGE));
            return null;
        }

        private @Nullable ChatCompletionChunk blockStart(int index, JsonObject block) {
            var copy = block.deepCopy();
            blocks.put(index, copy);
            var type = stringOrNull(copy, TYPE);
            if (TEXT.equals(type)) {
                text.put(index, new StringBuilder(stringOr(copy, TEXT, "")));
                return content(stringOr(copy, TEXT, ""));
            }
            if (THINKING.equals(type)) {
                text.put(index, new StringBuilder(stringOr(copy, THINKING, "")));
                signatures.put(index, new StringBuilder(stringOr(copy, SIGNATURE, "")));
                return reasoning(stringOr(copy, THINKING, ""));
            }
            if (TOOL_USE.equals(type)) {
                var slot = toolSlots.size();
                toolSlots.put(index, slot);
                text.put(index, new StringBuilder());
                return toolCall(new ToolCallChunk(slot, stringOrNull(copy, "id"), FUNCTION,
                        new FunctionCall(stringOrNull(copy, "name"), "")));
            }
            return null;
        }

        private @Nullable ChatCompletionChunk blockDelta(int index, JsonObject delta) {
            var builder = text.get(index);
            switch (String.valueOf(stringOrNull(delta, TYPE))) {
                case "text_delta" -> {
                    var piece = stringOr(delta, TEXT, "");
                    if (builder != null) builder.append(piece);
                    return content(piece);
                }
                case "thinking_delta" -> {
                    var piece = stringOr(delta, THINKING, "");
                    if (builder != null) builder.append(piece);
                    return reasoning(piece);
                }
                case "signature_delta" -> {
                    var signature = signatures.get(index);
                    if (signature != null) signature.append(stringOr(delta, SIGNATURE, ""));
                    return null;
                }
                case "input_json_delta" -> {
                    var piece = stringOr(delta, "partial_json", "");
                    if (builder != null) builder.append(piece);
                    var slot = toolSlots.get(index);
                    if (slot == null || piece.isEmpty()) return null;
                    return toolCall(new ToolCallChunk(slot, null, null, new FunctionCall(null, piece)));
                }
                default -> {
                    return null;
                }
            }
        }

        private @Nullable ChatCompletionChunk blockStop(int index) {
            var emptyInput = closeBlock(index);
            return emptyInput == null ? null : toolCall(emptyInput);
        }

        /** Write the block's streamed text into it; for a tool that streamed no input, the call's empty arguments. */
        private @Nullable ToolCallChunk closeBlock(int index) {
            var block = blocks.get(index);
            if (block == null) return null;
            var type = stringOrNull(block, TYPE);
            var builder = text.remove(index);
            if (TEXT.equals(type) && builder != null) {
                block.addProperty(TEXT, builder.toString());
            } else if (THINKING.equals(type) && builder != null) {
                block.addProperty(THINKING, builder.toString());
                var signature = signatures.remove(index);
                block.addProperty(SIGNATURE, signature == null ? "" : signature.toString());
            } else if (TOOL_USE.equals(type) && builder != null) {
                block.add(INPUT, inputObject(builder.toString()));
                // A tool that takes nothing streams no input, and the OpenAI shape still carries an empty object.
                var slot = toolSlots.get(index);
                if (builder.isEmpty() && slot != null) return new ToolCallChunk(slot, null, null, new FunctionCall(null, "{}"));
            }
            return null;
        }

        private @Nullable ChatCompletionChunk messageDelta(JsonObject event) {
            var stop = stringOrNull(objectOf(event, "delta"), "stop_reason");
            if (stop != null) stopReason = stop;
            mergeUsage(objectOf(event, USAGE));
            return null;
        }

        /**
         * The last chunk: the finish reason, the usage and the reply as the API returned it. A block still open, a strict
         * tool's call, which the API may leave without a stop, is closed here first.
         */
        private ChatCompletionChunk finish() {
            var closedCalls = new ArrayList<ToolCallChunk>();
            for (var index : List.copyOf(text.keySet())) {
                var emptyInput = closeBlock(index);
                if (emptyInput != null) closedCalls.add(emptyInput);
            }
            var content = new JsonArray();
            blocks.values().forEach(content::add);
            var delta = new ChunkDelta(null, null, closedCalls.isEmpty() ? null : closedCalls, null, null, null,
                    content.isEmpty() ? null : new ProviderContent(providerName, LlmProvider.gson.toJson(content)));
            return new ChatCompletionChunk(id, model, List.of(new ChunkChoice(0, delta, finishReason(stopReason))),
                    usageOf(usage));
        }

        /** {@code message_delta} restates each count in full, so a count it names replaces the one before. */
        private void mergeUsage(JsonObject counts) {
            for (var entry : counts.entrySet()) {
                if (!entry.getValue().isJsonNull()) usage.add(entry.getKey(), entry.getValue());
            }
        }

        private @Nullable ChatCompletionChunk content(String piece) {
            if (piece.isEmpty()) return null;
            return chunkOf(new ChunkDelta(null, piece, null, null, null, null));
        }

        private @Nullable ChatCompletionChunk reasoning(String piece) {
            if (piece.isEmpty()) return null;
            return chunkOf(new ChunkDelta(null, null, null, piece, null, null));
        }

        private ChatCompletionChunk toolCall(ToolCallChunk call) {
            return chunkOf(new ChunkDelta(null, null, List.of(call), null, null, null));
        }

        private ChatCompletionChunk chunkOf(ChunkDelta delta) {
            return new ChatCompletionChunk(id, model, List.of(new ChunkChoice(0, delta, null)), null);
        }
    }

    // ─── JSON helpers ────────────────────────────────────────────────────

    private static JsonObject objectOf(JsonObject obj, String key) {
        var v = obj.get(key);
        return v != null && v.isJsonObject() ? v.getAsJsonObject() : new JsonObject();
    }

    private static int intOf(JsonObject obj, String key) {
        var v = obj.get(key);
        return v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() ? v.getAsInt() : 0;
    }

    private static @Nullable String stringOrNull(JsonObject obj, String key) {
        var v = obj.get(key);
        return v != null && v.isJsonPrimitive() ? v.getAsString() : null;
    }

    private static String stringOr(JsonObject obj, String key, String fallback) {
        var s = stringOrNull(obj, key);
        return s == null ? fallback : s;
    }
}
