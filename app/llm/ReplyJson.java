package llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The JSON in a model reply: its last complete top-level object or array, whether the model sent
 * it bare, fenced, after leaked reasoning ({@code …</think>{…}}) or before trailing prose.
 *
 * <p>Ask for the shape the caller can use. A caller reading the last value of any shape takes a
 * JSON-ish fragment in the trailing prose — a footnote {@code [1]} — as the answer.
 */
public final class ReplyJson {

    private static final String FENCE = "```";

    private ReplyJson() {}

    /**
     * @param value     the object the reply ends on
     * @param endsReply whether nothing but whitespace and one closing code fence follows it
     */
    public record Found(JsonObject value, boolean endsReply) {}

    /** The last value of either shape, parsed as leniently as {@code JsonParser.parseString}. */
    public static Optional<JsonElement> lenient(@Nullable String reply) {
        return last(reply, Strictness.LENIENT, _ -> true).map(Match::value);
    }

    /** The last object, parsed leniently; a trailing array is skipped rather than taken. */
    public static Optional<JsonObject> lenientObject(@Nullable String reply) {
        return last(reply, Strictness.LENIENT, JsonElement::isJsonObject).map(m -> m.value().getAsJsonObject());
    }

    /** The last array, parsed leniently; a trailing object is skipped rather than taken. */
    public static Optional<JsonArray> lenientArray(@Nullable String reply) {
        return last(reply, Strictness.LENIENT, JsonElement::isJsonArray).map(m -> m.value().getAsJsonArray());
    }

    /** The last object that is strict JSON, and whether the reply ends on it. */
    public static Optional<Found> strictObject(@Nullable String reply) {
        return last(reply, Strictness.STRICT, JsonElement::isJsonObject)
                .map(m -> new Found(m.value().getAsJsonObject(), m.endsReply()));
    }

    /**
     * The complete objects and arrays, parsed leniently, of the array the reply breaks off inside: the one under
     * {@code key}, or one nothing encloses that opens with an object. One that does not parse is given as its text.
     * Empty when the reply breaks off anywhere else.
     */
    public static Optional<JsonArray> cutOffRows(@Nullable String reply, String key) {
        if (reply == null) return Optional.empty();
        var scan = scan(reply, Strictness.LENIENT);
        var openings = scan.openings();
        for (int i = openings.size() - 1; i >= 0; i--) {
            int start = openings.get(i)[0];
            if (reply.charAt(start) != '[') continue;
            boolean bare = i == 0 && reply.substring(start + 1).stripLeading().startsWith("{");
            if (!bare && !followsKey(reply, start, key)) continue;
            // An opening's second number counts the pairs matched before it, so these are the pairs directly inside.
            int end = i + 1 < openings.size() ? openings.get(i + 1)[1] : scan.spans().size();
            var rows = new JsonArray();
            for (var span : scan.spans().subList(openings.get(i)[1], end)) {
                var text = reply.substring(span[0], span[1] + 1);
                var row = parse(text, Strictness.LENIENT);
                rows.add(row != null ? row : new JsonPrimitive(text));
            }
            return Optional.of(rows);
        }
        return Optional.empty();
    }

    /** Whether {@code key} and its colon stand right before {@code at}, quoted or not as Gson's lenient reader takes it. */
    private static boolean followsKey(String reply, int at, String key) {
        int colon = skipSpaceBack(reply, at) - 1;
        if (colon < 0 || reply.charAt(colon) != ':') return false;
        int end = skipSpaceBack(reply, colon);
        char last = end > 0 ? reply.charAt(end - 1) : ' ';
        if (last == '"' || last == '\'') return reply.startsWith(last + key, end - key.length() - 2);
        int start = end - key.length();
        return reply.startsWith(key, start) && (start == 0 || !Character.isJavaIdentifierPart(reply.charAt(start - 1)));
    }

    private static int skipSpaceBack(String reply, int end) {
        int at = end;
        while (at > 0 && Character.isWhitespace(reply.charAt(at - 1))) at--;
        return at;
    }

    private record Match(JsonElement value, boolean endsReply) {}

    private static Optional<Match> last(@Nullable String reply, Strictness strictness, Predicate<JsonElement> shape) {
        if (reply == null) return Optional.empty();
        JsonElement value = null;
        int end = -1;
        for (var span : scan(reply, strictness).spans()) {
            var parsed = parse(reply.substring(span[0], span[1] + 1), strictness);
            if (parsed != null && shape.test(parsed)) {
                value = parsed;
                end = span[1] + 1;
            }
        }
        if (value == null) return Optional.empty();
        var rest = reply.substring(end).strip();
        return Optional.of(new Match(value, rest.isEmpty() || rest.equals(FENCE)));
    }

    /**
     * @param spans    the matched bracket pairs no other matched pair contains, in order
     * @param openings the brackets that never close, outermost first, each with how many of {@code spans} precede it
     */
    private record Scan(List<int[]> spans, List<int[]> openings) {}

    /**
     * One pass. Quotes count only inside brackets, so an apostrophe in the reasoning cannot swallow
     * the answer, and a pair inside an opening that never closes still stands on its own.
     */
    private static Scan scan(String reply, Strictness strictness) {
        var spans = new ArrayList<int[]>();
        var openings = new ArrayList<int[]>();
        char quote = 0;
        for (int i = 0; i < reply.length(); i++) {
            char c = reply.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (!openings.isEmpty() && (c == '"' || (c == '\'' && strictness == Strictness.LENIENT))) {
                quote = c;
            } else if (c == '{' || c == '[') {
                openings.add(new int[] {i, spans.size()});
            } else if ((c == '}' || c == ']') && !openings.isEmpty()) {
                var opening = openings.removeLast();
                spans.subList(opening[1], spans.size()).clear();
                spans.add(new int[] {opening[0], i});
            }
        }
        return new Scan(spans, openings);
    }

    private static @Nullable JsonElement parse(String span, Strictness strictness) {
        try {
            var reader = new JsonReader(new StringReader(span));
            reader.setStrictness(strictness);
            var value = JsonParser.parseReader(reader);
            return reader.peek() == JsonToken.END_DOCUMENT ? value : null;
        } catch (JsonParseException | IOException _) {
            return null;
        }
    }
}
