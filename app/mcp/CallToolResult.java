package mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Result of a single MCP {@code tools/call} (JCLAW-31).
 *
 * <p>The MCP spec returns a {@code content} array of typed parts (text, image,
 * audio, resource link). Text flattens to a plain string — JClaw's tool loop
 * receives strings from native tools too — and image parts are left to
 * {@link #imageParts()}, which the adapter saves and sends the model as images
 * (JF-828). {@code isError} is the spec's
 * separate "tool ran but failed" signal, distinct from the JSON-RPC error
 * channel which means "tool didn't run at all".
 *
 * @param content flattened result body — concatenation of the spec's typed
 *                content parts (text inlined, a resource or an audio clip
 *                rendered as a bracketed placeholder, an image left out), or the
 *                {@code structuredContent} JSON when there is no image part and
 *                the rest flattens to nothing but whitespace
 * @param isError true when the tool ran but reported an error condition
 *                (distinct from a JSON-RPC error that means the tool never
 *                ran); only a JSON {@code true} counts, as the schema types it
 * @param raw     the result object as the server sent it
 * @param note    JClaw's own lines on how the call went, for the agent after the server's result; empty for none
 */
public record CallToolResult(String content, boolean isError, JsonObject raw, String note) {

    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_RESOURCE = "resource";
    private static final String FIELD_STRUCTURED = "structuredContent";
    private static final String FIELD_META = "_meta";
    private static final String FIELD_IS_ERROR = "isError";
    /** The most of a view tool's {@code structuredContent} the model reads: about 4K tokens of typical JSON, under the default first-view bound. */
    public static final int VIEW_DATA_MAX_CHARS = 16_000;
    /** Longer text is taken to carry the data itself, so the view's data is not added beside it. */
    public static final int VIEW_SHORT_TEXT_MAX_CHARS = 500;

    public CallToolResult(String content, boolean isError, JsonObject raw) {
        this(content, isError, raw, "");
    }

    public CallToolResult(String content, boolean isError) {
        this(content, isError, new JsonObject());
    }

    /** This result with JClaw's {@code line} after any note it already carries. */
    public CallToolResult withNote(String line) {
        return new CallToolResult(content, isError, raw, note.isEmpty() ? line : note + "\n" + line);
    }

    /** {@code body}, the model's text for this result, with JClaw's note after it. */
    public String noted(String body) {
        if (note.isEmpty()) return body;
        return body.isEmpty() ? note : body + "\n\n" + note;
    }

    /**
     * The model's text for a tool that links a view: its text, then the {@code structuredContent} its view draws,
     * since such a tool may send only a placeholder as text (SerpAPI sends {@code [Rendered Prefab UI]}). Added only
     * beside short text that is not already that JSON, which the MCP tools spec asks a tool to send as text too.
     */
    public String contentWithViewData() {
        if (!(raw.get(FIELD_STRUCTURED) instanceof JsonElement structured) || structured.isJsonNull()) return content;
        if (content.length() > VIEW_SHORT_TEXT_MAX_CHARS || isJson(content, structured)) return content;
        var json = structured.toString();
        var label = "\n\nStructured content (the data the tool's view draws):\n";
        if (json.length() <= VIEW_DATA_MAX_CHARS) return content + label + json;
        var cut = Character.isHighSurrogate(json.charAt(VIEW_DATA_MAX_CHARS - 1)) ? VIEW_DATA_MAX_CHARS - 1 : VIEW_DATA_MAX_CHARS;
        return content + label + json.substring(0, cut) + String.format(Locale.ROOT,
                "\n[structuredContent truncated: showed the first %,d of %,d characters]", cut, json.length());
    }

    private static boolean isJson(String text, JsonElement expected) {
        try {
            return expected.equals(JsonParser.parseString(text));
        } catch (JsonParseException _) {
            return false;
        }
    }

    public static CallToolResult fromResultObject(JsonObject obj) {
        boolean isError = obj.get(FIELD_IS_ERROR) instanceof JsonPrimitive p && p.isBoolean() && p.getAsBoolean();
        var sb = new StringBuilder();
        var images = false;
        if (obj.has(FIELD_CONTENT) && obj.get(FIELD_CONTENT).isJsonArray()) {
            JsonArray parts = obj.getAsJsonArray(FIELD_CONTENT);
            for (var part : parts) {
                if (!part.isJsonObject()) continue;
                if (isImage(part.getAsJsonObject())) images = true;
                else appendPart(sb, part.getAsJsonObject());
            }
        }
        // A view-first tool may leave content empty; the declaration that invites one reaches every channel.
        var structured = obj.get(FIELD_STRUCTURED);
        var text = sb.toString().isBlank() && !images && structured != null && !structured.isJsonNull()
                ? structured.toString() : sb.toString();
        return new CallToolResult(text, isError, obj);
    }

    /**
     * One {@code image} part of a result.
     *
     * @param mimeType the type the server declared, {@code unknown} when it declared none
     * @param data     the part's base64 data as sent
     */
    public record ImagePart(String mimeType, String data) {

        private static final Pattern WHITESPACE = Pattern.compile("\\s+");

        /** The image's bytes, or null when its data is not valid base64. */
        public byte @Nullable [] decoded() {
            try {
                var bytes = Base64.getDecoder().decode(WHITESPACE.matcher(data).replaceAll(""));
                return bytes.length == 0 ? null : bytes;
            } catch (IllegalArgumentException _) {
                return null;
            }
        }

        /** Never the data: a logged part must not carry an image. */
        @Override
        public String toString() {
            return "ImagePart[" + mimeType + ", " + McpResources.decodedSize(data) + " bytes]";
        }
    }

    /** One {@code audio} part of a result, which JClaw does not pass on: the model reads only that it came back. */
    private record AudioPart(String mimeType, String data) {

        /** {@code [audio: audio/wav, 3 bytes]}, never the data: the model's text, the tool row and the log all read this. */
        @Override
        public String toString() {
            return "[audio: " + mimeType + ", " + McpResources.decodedSize(data) + " bytes]";
        }
    }

    /** The result's image parts, in order. */
    public List<ImagePart> imageParts() {
        if (!(raw.get(FIELD_CONTENT) instanceof JsonArray parts)) return List.of();
        var images = new ArrayList<ImagePart>();
        for (var part : parts) {
            if (part instanceof JsonObject p && isImage(p)) {
                images.add(new ImagePart(stringOr(p, "mimeType", "unknown"), stringOr(p, "data", "")));
            }
        }
        return images;
    }

    private static boolean isImage(JsonObject part) {
        return "image".equals(stringOr(part, "type", ""));
    }

    /**
     * The result an MCP Apps view receives: {@code content}, {@code structuredContent}, {@code _meta} and
     * {@code isError}. In {@code content}, image and audio data and an embedded resource's blob become a
     * {@code [type, size]} placeholder, since the payload is stored with the message.
     */
    public JsonObject forView() {
        var out = new JsonObject();
        var content = new JsonArray();
        if (raw.get(FIELD_CONTENT) instanceof JsonArray parts) {
            for (var part : parts) content.add(part instanceof JsonObject p ? withoutBinary(p) : part.deepCopy());
        }
        out.add(FIELD_CONTENT, content);
        copyIfPresent(FIELD_STRUCTURED, out);
        copyIfPresent(FIELD_META, out);
        out.addProperty(FIELD_IS_ERROR, isError);
        return out;
    }

    private static JsonObject withoutBinary(JsonObject part) {
        var copy = part.deepCopy();
        var type = copy.get("type") instanceof JsonPrimitive t ? t.getAsString() : "";
        if (("image".equals(type) || "audio".equals(type)) && copy.get("data") instanceof JsonPrimitive data) {
            copy.addProperty("data", placeholder(copy, type, data));
        }
        if (FIELD_RESOURCE.equals(type) && copy.get(FIELD_RESOURCE) instanceof JsonObject res
                && res.get("blob") instanceof JsonPrimitive blob) {
            res.addProperty("blob", placeholder(res, "binary", blob));
        }
        return copy;
    }

    /** {@code [image/png, 8 bytes]}: the part's type and its decoded size. */
    private static String placeholder(JsonObject holder, String fallbackType, JsonPrimitive base64) {
        var mimeType = holder.get("mimeType") instanceof JsonPrimitive m ? m.getAsString() : fallbackType;
        return "[" + mimeType + ", " + McpResources.decodedSize(base64.getAsString()) + " bytes]";
    }

    private void copyIfPresent(String key, JsonObject out) {
        if (raw.get(key) instanceof JsonElement el && !el.isJsonNull()) out.add(key, el.deepCopy());
    }

    private static void appendPart(StringBuilder sb, JsonObject p) {
        switch (stringOr(p, "type", "")) {
            case "text" -> sb.append(stringOr(p, "text", ""));
            case FIELD_RESOURCE -> appendResource(sb, p);
            case "audio" -> sb.append(new AudioPart(stringOr(p, "mimeType", "unknown"), stringOr(p, "data", "")));
            default -> sb.append(p.toString());
        }
    }

    private static void appendResource(StringBuilder sb, JsonObject p) {
        var res = p.has(FIELD_RESOURCE) && p.get(FIELD_RESOURCE).isJsonObject()
                ? p.getAsJsonObject(FIELD_RESOURCE) : null;
        sb.append("[resource: ")
                .append(res != null ? stringOr(res, "uri", "?") : "?")
                .append("]");
    }

    /** A null or non-string field is the server's malformed part, never a reason to fail a call that ran. */
    private static String stringOr(JsonObject holder, String key, String fallback) {
        return holder.get(key) instanceof JsonPrimitive v ? v.getAsString() : fallback;
    }
}
