package services;

import mcp.McpElicitations;
import org.jspecify.annotations.Nullable;
import tools.JclawEditApprovals;

import java.time.Instant;
import java.util.Collections;
import java.util.stream.Stream;

/**
 * The questions waiting on the operator in a conversation (JF-715): coding runs asking to edit JClaw's own files
 * ({@link JclawEditApprovals}) and MCP servers' forms ({@link McpElicitations}), counted alike. Both registries live in
 * memory, so a restart drops them. Each changes its map before publishing the bus event that announces a question asked
 * or closed, so a read the event prompts already counts the change.
 */
public final class WaitingQuestions {

    private WaitingQuestions() {}

    /** {@code count} questions wait, the soonest to lapse unanswered at {@code until}. */
    public record Waiting(int count, Instant until) {}

    /** What waits in {@code conversationId}, or null when nothing does. */
    public static @Nullable Waiting in(long conversationId) {
        var deadlines = Stream.concat(
                        JclawEditApprovals.pendingFor(conversationId).stream().map(JclawEditApprovals.Request::expiresAt),
                        McpElicitations.pendingFor(conversationId).stream().map(McpElicitations.Question::expiresAt))
                .map(Instant::parse)
                .toList();
        return deadlines.isEmpty() ? null : new Waiting(deadlines.size(), Collections.min(deadlines));
    }
}
