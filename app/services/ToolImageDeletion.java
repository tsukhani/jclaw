package services;

import agents.ToolImages;
import agents.ToolImages.TakenIn;
import jakarta.persistence.Query;
import models.MessageAttachment;
import models.MessageRole;
import play.db.jpa.JPA;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Gatherers;

/**
 * Deletes the images tools saved in the turns of conversations (JF-848) or task runs (JF-854) being deleted. The chat
 * draws a conversation's from its file, so it lives exactly as long as the conversation. The Tasks page draws no task
 * run's, and by the operator's rule it goes with its run all the same, even one a delivered reply embeds in a chat.
 * A generated image is the exception (JF-1001): the chat draws it from its attachment, and its file here goes with that
 * attachment or with the conversation or task run, whichever is deleted first. Every route that deletes a conversation
 * or a task run calls this first, since a bulk or cascading delete runs no entity hook
 * ({@code ToolImageDeletionConformanceTest}).
 */
public final class ToolImageDeletion {

    private ToolImageDeletion() {}

    /** Max conversation ids bound into one JPQL IN-clause, as {@link ConversationDeletionCascade} binds them. */
    private static final int ID_CHUNK_SIZE = 1000;

    /**
     * Deletes the images of {@code conversationIds} once the caller's transaction commits, so a delete that rolls back
     * keeps them. Call it before the rows go: each conversation's workspace is found now, through its agent's row, as a
     * subagent saves in its root agent's workspace.
     */
    public static void deleteAfterCommit(Collection<Long> conversationIds) {
        if (conversationIds.isEmpty()) return;
        var rows = new ArrayList<Object[]>();
        for (var chunk : conversationIds.stream().gather(Gatherers.windowFixed(ID_CHUNK_SIZE)).toList()) {
            rows.addAll(JPA.em().createQuery("SELECT c.id, c.agent.name FROM Conversation c WHERE c.id IN :ids",
                    Object[].class).setParameter("ids", chunk).getResultList());
        }
        deleteTakenAfterCommit(TakenIn.CONVERSATION, rows);
    }

    /**
     * Deletes the images of the task runs matching {@code taskRunWhere} once the caller's transaction commits, as
     * {@link #deleteAfterCommit(Collection)} does a conversation's. Call it before the rows go, with the predicate they
     * are deleted by.
     *
     * @param taskRunWhere the JPQL predicate over {@code TaskRun r} the caller deletes by
     * @param bind         binds that predicate's parameters
     */
    @SuppressWarnings("java:S2077") // taskRunWhere is a constant at every call site and its values arrive through bind
    public static void deleteForTaskRunsAfterCommit(String taskRunWhere, Consumer<Query> bind) {
        var query = JPA.em().createQuery("SELECT r.id, r.task.agent.name FROM TaskRun r WHERE " + taskRunWhere,
                Object[].class);
        bind.accept(query);
        deleteTakenAfterCommit(TakenIn.TASK_RUN, query.getResultList());
    }

    /**
     * Deletes the copies saved for the model of the images among {@code attachments} that a tool drew, once the
     * caller's transaction commits: the chat offers to delete an image from the workspace, and freeing only the
     * attachment's file would leave the picture there. Call it before the rows go, with rows of one conversation. A
     * call's result names its copy, and is the first tool row after the call's own, as {@code ParallelToolExecutor}
     * stores the two together; when another call's row comes first, the result is gone and the copy stays. An
     * attachment on any other row, as an upload is, has none.
     */
    public static void deleteCopiesForModelAfterCommit(Collection<MessageAttachment> attachments) {
        var calls = attachments.stream().map(a -> a.message).filter(m -> m.toolCalls != null).distinct().toList();
        if (calls.isEmpty()) return;
        var results = JPA.em().createQuery("SELECT r.content FROM Message c, Message r WHERE c IN :calls"
                        + " AND r.role = :tool AND r.content IS NOT NULL AND r.id = (SELECT MIN(n.id) FROM Message n"
                        + " WHERE n.conversation = c.conversation AND n.id > c.id"
                        + " AND (n.role = :tool OR n.toolCalls IS NOT NULL))", String.class)
                .setParameter("calls", calls).setParameter("tool", MessageRole.TOOL.value).getResultList();
        if (results.isEmpty()) return;
        var conversation = calls.getFirst().conversation;
        var conversationId = conversation.id;
        var agentName = conversation.agent.name;
        Path workspace;
        try {
            workspace = AgentService.workspacePath(agentName);
        } catch (SecurityException e) {
            warnCopyKept(agentName, e);
            return;
        }
        Tx.afterCommit(() -> {
            try {
                ToolImages.deleteNamed(workspace, conversationId, String.join("\n", results));
            } catch (IOException e) {
                warnCopyKept(agentName, e);
            }
        });
    }

    private static void warnCopyKept(String agentName, Exception e) {
        EventLogger.warn("tool", agentName, null, "A deleted image's copy for the model was not deleted from %s/%s: %s"
                .formatted(agentName, ToolImages.FOLDER, e.getMessage()));
    }

    /** {@code rows}, each an id and the name of the agent whose turn it was, deleted from their workspaces. */
    private static void deleteTakenAfterCommit(TakenIn takenIn, List<Object[]> rows) {
        if (rows.isEmpty()) return;
        var byWorkspace = byWorkspace(takenIn, rows);
        Tx.afterCommit(() -> byWorkspace.forEach((workspace, ids) -> deleteIn(workspace, takenIn, ids)));
    }

    private static Map<Path, Set<Long>> byWorkspace(TakenIn takenIn, List<Object[]> rows) {
        var byAgent = rows.stream().collect(Collectors.groupingBy(row -> (String) row[1], LinkedHashMap::new,
                Collectors.mapping(row -> (Long) row[0], Collectors.toUnmodifiableSet())));
        var byWorkspace = new LinkedHashMap<Path, Set<Long>>();
        byAgent.forEach((agentName, ids) -> {
            try {
                byWorkspace.computeIfAbsent(AgentService.workspacePath(agentName), _ -> new HashSet<>()).addAll(ids);
            } catch (SecurityException e) {
                EventLogger.warn("tool", agentName, null,
                        "The images of the deleted %s were not deleted: %s".formatted(what(takenIn), e.getMessage()));
            }
        });
        return byWorkspace;
    }

    private static void deleteIn(Path workspace, TakenIn takenIn, Set<Long> ids) {
        try {
            ToolImages.deleteTaken(workspace, takenIn, ids);
        } catch (IOException e) {
            EventLogger.warn("tool", String.valueOf(workspace.getFileName()), null,
                    "The images of the deleted %s were not deleted from %s/%s: %s".formatted(what(takenIn),
                            workspace.getFileName(), ToolImages.FOLDER, e.getMessage()));
        }
    }

    private static String what(TakenIn takenIn) {
        return switch (takenIn) {
            case CONVERSATION -> "conversations";
            case TASK_RUN -> "task runs";
        };
    }
}
