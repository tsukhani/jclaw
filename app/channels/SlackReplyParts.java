package channels;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Where a reply too long for one Slack message breaks (JF-1825): at a blank line outside a code block once the message
 * is mostly full, else at the last line, or word, that fits. A code block that runs past its message is closed there
 * and opened again in the next.
 */
public final class SlackReplyParts {

    /** Kept free where a message is cut, for the line that closes a code block. */
    private static final int FENCE_ROOM = 16;
    private static final int FENCE_MIN = 3;
    /** A longer opening line is repeated without its language, so a part always holds more than its first line. */
    private static final int FENCE_LINE_MAX = 40;
    /** What can stand ahead of the fence a list item opens with, as in {@code 1. ```sh}. */
    private static final Pattern LIST_MARKERS = Pattern.compile("^(?:(?:[-*+•]|\\d{1,9}+[.)])\\s++)++");

    private SlackReplyParts() {}

    /**
     * How many characters of {@code more} go in the message that already shows {@code shown}: all of them while there is
     * room, and 0 when the next message starts with them. Past {@code enough} characters the message ends at the first
     * blank line; it never goes over {@code max}.
     */
    public static int fits(CharSequence shown, CharSequence more, int enough, int max) {
        int from = shown.length();
        if (from + more.length() <= enough) return more.length();
        var text = shown.toString() + more;
        for (int p = text.indexOf("\n\n", Math.max(enough, from) - 2); p >= 0 && p + 2 <= max;
                p = text.indexOf("\n\n", p + 1)) {
            if (openFence(text.substring(0, p + 2)) == null) return p + 2 - from;
        }
        if (text.length() <= max) return more.length();
        int end = max - FENCE_ROOM;
        // A break in the first half is not taken: one huge line of code would else leave a message of its opening line alone.
        int earliest = Math.max(from, max / 2);
        int cut = text.lastIndexOf('\n', end - 1) + 1;
        if (cut <= earliest) cut = text.lastIndexOf(' ', end - 1) + 1;
        if (cut <= earliest) cut = Character.isHighSurrogate(text.charAt(end - 1)) ? end - 1 : end;
        return Math.max(cut - from, 0);
    }

    /** {@code text} as messages of at most {@code max} characters each, in order; none when it is blank. */
    public static List<String> split(String text, int max) {
        var parts = new ArrayList<String>();
        var rest = text;
        while (rest.length() > max) {
            int n = fits("", rest, max * 3 / 4, max);
            var part = rest.substring(0, n);
            var fence = openFence(part);
            parts.add(closed(part.stripTrailing(), fence));
            rest = next(rest.substring(n), fence);
        }
        if (!rest.isBlank()) parts.add(rest);
        return parts;
    }

    /** The line that opened the code block {@code text} ends inside, or null when it ends outside one. */
    public static @Nullable String openFence(String text) {
        String open = null;
        for (var raw : text.split("\n")) {
            var line = open == null ? LIST_MARKERS.matcher(raw.strip()).replaceFirst("") : raw.strip();
            var fence = fence(line);
            if (fence.isEmpty()) continue;
            if (open == null) {
                // A line such as ```x``` is inline code: what follows an opening run of backticks holds none.
                if (fence.charAt(0) == '~' || line.indexOf('`', fence.length()) < 0) open = line;
            } else if (line.equals(fence) && fence.startsWith(fence(open))) {
                open = null;
            }
        }
        return open;
    }

    /** {@code part}, with the code block {@code fence} opened closed at its end; as it is when {@code fence} is null. */
    public static String closed(String part, @Nullable String fence) {
        if (fence == null) return part;
        return (part.endsWith("\n") ? part : part + "\n") + fence(fence);
    }

    /** What the next message starts with: {@code rest} less the blank lines a break leaves, in its code block again. */
    public static String next(String rest, @Nullable String fence) {
        if (fence == null) return withoutLeadingLineBreaks(rest);
        int eol = rest.indexOf('\n');
        var firstLine = eol < 0 ? rest : rest.substring(0, eol);
        // The block ended right at the break, so there is none to open again.
        if (openFence(fence + "\n" + firstLine) == null) {
            return eol < 0 ? "" : withoutLeadingLineBreaks(rest.substring(eol));
        }
        return (fence.length() <= FENCE_LINE_MAX ? fence : fence(fence)) + "\n" + rest;
    }

    private static String withoutLeadingLineBreaks(String text) {
        int i = 0;
        while (i < text.length() && text.charAt(i) == '\n') i++;
        return text.substring(i);
    }

    /** The run of three or more backticks or tildes {@code line} starts with, or "". */
    private static String fence(String line) {
        if (line.isEmpty() || (line.charAt(0) != '`' && line.charAt(0) != '~')) return "";
        int n = 1;
        while (n < line.length() && line.charAt(n) == line.charAt(0)) n++;
        return n >= FENCE_MIN && n < FENCE_ROOM ? line.substring(0, n) : "";
    }
}
