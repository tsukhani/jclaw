package services;

import agents.ToolImages;
import play.db.jpa.JPA;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Gatherers;

/**
 * Deletes the images tools saved in the turns of conversations being deleted (JF-848): the chat draws each from its
 * file, so it lives exactly as long as its conversation. Every route that deletes conversations calls this first, since
 * a bulk or cascading delete runs no entity hook ({@code ToolImageDeletionConformanceTest}).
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
        var byWorkspace = byWorkspace(conversationIds);
        Tx.afterCommit(() -> byWorkspace.forEach(ToolImageDeletion::deleteIn));
    }

    private static Map<Path, Set<Long>> byWorkspace(Collection<Long> conversationIds) {
        var byAgent = new LinkedHashMap<String, Set<Long>>();
        for (var chunk : conversationIds.stream().gather(Gatherers.windowFixed(ID_CHUNK_SIZE)).toList()) {
            for (var row : JPA.em().createQuery("SELECT c.id, c.agent.name FROM Conversation c WHERE c.id IN :ids",
                    Object[].class).setParameter("ids", chunk).getResultList()) {
                byAgent.computeIfAbsent((String) row[1], _ -> new HashSet<>()).add((Long) row[0]);
            }
        }
        var byWorkspace = new LinkedHashMap<Path, Set<Long>>();
        byAgent.forEach((agentName, ids) -> {
            try {
                byWorkspace.computeIfAbsent(AgentService.workspacePath(agentName), _ -> new HashSet<>()).addAll(ids);
            } catch (SecurityException e) {
                EventLogger.warn("tool", agentName, null,
                        "The images of the deleted conversations were not deleted: " + e.getMessage());
            }
        });
        return byWorkspace;
    }

    private static void deleteIn(Path workspace, Set<Long> conversationIds) {
        try {
            ToolImages.deleteTaken(workspace, conversationIds);
        } catch (IOException e) {
            EventLogger.warn("tool", String.valueOf(workspace.getFileName()), null,
                    "The images of the deleted conversations were not deleted from %s/%s: %s"
                            .formatted(workspace.getFileName(), ToolImages.FOLDER, e.getMessage()));
        }
    }
}
