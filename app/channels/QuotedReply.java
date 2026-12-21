package channels;

import org.jspecify.annotations.Nullable;
import slash.Commands;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The message an operator replies to or forwards, carried into the user turn the agent sees (JCLAW-1295).
 * A task result or reminder is sent to the channel without entering the conversation, so a reply
 * to one would otherwise reach the agent missing the text it answers.
 */
public final class QuotedReply {

    /** About 4,000 tokens: one quoted task result must not force a compaction by itself. */
    static final int MAX_CHARS = 16_000;

    /**
     * The most a {@link #block} runs after its header line, so a reader can find the words after one without reading
     * the rest of a long message: each line of the quote and of its cut note gains "\n>" and a space, which at most
     * doubles them.
     */
    public static final int MAX_QUOTE_CHARS = 2 * (MAX_CHARS + 64);

    /** What a web chat reply quotes (JCLAW-1299), keyed by the kind the chat sends. */
    private static final Map<String, String> WEB_SOURCES = Map.of(
            "assistant", "an earlier reply from you",
            "user", "an earlier message of mine",
            "delivered", "a message delivered to this chat",
            "reminder", "a reminder",
            "side_answer", "a side conversation's answer I included");

    /**
     * The web kinds whose text did not come from this chat's own turns: a delivery, which can carry whatever its
     * sender read, a reminder, whose text an agent wrote (JF-717), and a side conversation's answer, which can carry
     * what the side read (JF-692): the Include marks only the chat it lands in, and a reply can quote it in another.
     */
    private static final Set<String> WEB_OUTSIDE_KINDS = Set.of("delivered", "reminder", "side_answer");

    /** What a {@link #block}'s first line starts with: a whole message quoted, or part of one. */
    public static final String REPLYING_TO = "[Replying to ";
    public static final String QUOTING_PART_OF = "[Quoting part of ";

    /** The first line {@link #block} writes, to its last {@code ]}: a source can hold one, as a display name can. */
    private static final Pattern BLOCK_HEADER = Pattern.compile("\\[(?:Replying to|Quoting part of) [^\n]*\\]\n");

    private QuotedReply() {}

    /**
     * The quoted block: a bracketed line naming the source, then {@code quoted} as a Markdown
     * blockquote, keeping its first {@value #MAX_CHARS} characters and saying so when cut.
     *
     * @param source what was replied to, completing "Replying to …", e.g. "a reminder this bot sent"
     */
    public static String block(String source, String quoted, boolean partial) {
        return quoteUnder((partial ? QUOTING_PART_OF : REPLYING_TO) + source + "]", quoted);
    }

    /**
     * A forwarded message as the user turn carries it: a bracketed line naming where it came from, then its words
     * quoted as {@link #block} quotes a reply's, so the model never reads someone else's words as the sender's own.
     *
     * @param source where the message came from, completing "Forwarded from …", e.g. "the channel \"News\""
     */
    public static String forwardBlock(String source, String forwarded) {
        return quoteUnder("[Forwarded from " + source + "]", forwarded);
    }

    private static String quoteUnder(String header, String quoted) {
        var body = quoted.strip();
        if (body.length() > MAX_CHARS) {
            int cut = Character.isHighSurrogate(body.charAt(MAX_CHARS - 1)) ? MAX_CHARS - 1 : MAX_CHARS;
            body = body.substring(0, cut) + "\n[truncated: the original is %d characters]".formatted(body.length());
        }
        var sb = new StringBuilder(header);
        body.lines().forEach(line -> sb.append("\n>").append(line.isEmpty() ? "" : " " + line));
        return sb.toString();
    }

    /**
     * The words that follow the {@link #block} {@link #fold} put at the start of {@code text}: empty when there are none,
     * and null when {@code text} starts with no block. The chat's {@code splitQuotedReply} (frontend/utils/quoted-reply.ts)
     * parses the block the same way, so a queued message reads alike in Chat's Queued row and in {@code /queue}.
     */
    public static @Nullable String wordsAfterBlock(String text) {
        var header = BLOCK_HEADER.matcher(text);
        if (!header.lookingAt()) return null;
        var lines = text.substring(header.end()).split("\n", -1);
        int end = 0;
        while (end < lines.length && (lines[end].equals(">") || lines[end].startsWith("> "))) end++;
        if (end == 0) return null;
        if (end < lines.length && lines[end].isEmpty()) end++;
        return String.join("\n", Arrays.asList(lines).subList(end, lines.length));
    }

    /** The block for a web chat reply quoting {@code quoted}, or null for a kind the chat never sends. */
    public static @Nullable String webBlock(@Nullable String kind, String quoted) {
        var source = kind == null ? null : WEB_SOURCES.get(kind);
        return source == null ? null : block(source, quoted, false);
    }

    /**
     * The web chat turn {@code message} becomes as a reply quoting {@code quoted}, a message of {@code kind}, or null
     * for a kind the chat never sends.
     *
     * @param takenHere whether the client named the conversation the turn runs in as the one the quote was taken in.
     *                  A quote of the chat's own turns is that chat's text only there: taken in another conversation, or
     *                  in one a stale tab or another client did not name, it may carry whatever that one read (JF-784).
     */
    public static @Nullable Turn webTurn(String message, @Nullable String kind, String quoted, boolean takenHere) {
        if (kind == null) return null;
        var block = webBlock(kind, quoted);
        return block == null ? null : fold(message, block, WEB_OUTSIDE_KINDS.contains(kind) || !takenHere);
    }

    /**
     * A user turn, and whether it carries words its sender did not write, such as a task's result quoted or
     * forwarded into it, which can carry whatever its sender read (JF-717).
     */
    public record Turn(String text, boolean carriesOutsideText) {}

    /**
     * {@code text} with {@code block} ahead of it, so the operator's words come last. A slash
     * command is returned unchanged: the dispatcher matches commands on the turn's first token.
     */
    public static String fold(String text, @Nullable String block) {
        if (block == null || isCommand(text)) return text;
        return text.isEmpty() ? block : block + "\n\n" + text;
    }

    /** {@link #fold}, as a {@link Turn} that carries outside text when {@code block} went in and is such text. */
    public static Turn fold(String text, @Nullable String block, boolean blockIsOutsideText) {
        return new Turn(fold(text, block), blockIsOutsideText && block != null && !isCommand(text));
    }

    /** Whether {@code text} runs as a command, which {@link #fold} never quotes into. */
    public static boolean isCommand(String text) {
        return Commands.parse(text).isPresent() || Commands.isStart(text);
    }
}
