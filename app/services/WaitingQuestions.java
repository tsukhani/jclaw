package services;

import mcp.McpElicitations;
import org.jspecify.annotations.Nullable;
import tools.JclawEditApprovals;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;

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
        var deadlines = new ArrayList<Instant>();
        for (var r : JclawEditApprovals.pendingFor(conversationId)) deadlines.add(Instant.parse(r.expiresAt()));
        for (var q : McpElicitations.pendingFor(conversationId)) deadlines.add(Instant.parse(q.expiresAt()));
        return deadlines.isEmpty() ? null : new Waiting(deadlines.size(), Collections.min(deadlines));
    }
}
