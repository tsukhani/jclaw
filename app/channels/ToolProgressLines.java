package channels;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * The "Working…" list a channel's live reply shows of the turn's last completed tool calls before the reply text
 * begins (JCLAW-346 on Slack, JF-1398 on Telegram): tool names only, never their arguments or results. Not
 * thread-safe: each sink guards it with its own lock.
 */
final class ToolProgressLines {

    static final int MAX_LINES = 8;

    private final Deque<String> lines = new ArrayDeque<>();

    /** Adds {@code toolName}, dropping the oldest past {@link #MAX_LINES}, and returns the list as it now reads. */
    String add(String toolName) {
        lines.addLast(toolName);
        while (lines.size() > MAX_LINES) {
            lines.removeFirst();
        }
        var text = new StringBuilder("Working…");
        for (var line : lines) {
            text.append("\n• ").append(line);
        }
        return text.toString();
    }
}
