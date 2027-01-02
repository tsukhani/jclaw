package services;

import agents.SideConversations;
import jakarta.persistence.Cache;
import models.Agent;
import models.MessageAttachment;
import play.db.jpa.JPA;
import services.search.LuceneIndexer;
import utils.InListChunks;

import java.util.List;
import java.util.stream.Gatherers;

/**
 * Deletion-cascade collaborator for conversations (JCLAW-829), as
 * {@link AgentDeletionCascade} is for agents. A Conversation delete carries
 * {@code ON DELETE CASCADE} for its FK-linked children (JCLAW-542), but five
 * things live outside the FK graph and need an explicit sweep over the
 * subagent-child subtree before the root rows go:
 * <ul>
 *   <li>the on-disk attachment bytes under {@code workspace/{agent}/attachments/{conversationId}/}, and the images
 *       its turns' tools saved ({@link ToolImageDeletion});</li>
 *   <li>{@code SubagentRun} audit rows that FK both ends of a parent/child pair;</li>
 *   <li>the external Lucene index docs for messages and subagent runs — a store
 *       the DB cascade structurally cannot reach, and which a bulk / cascade
 *       delete never fires {@code @PostRemove} for;</li>
 *   <li>its attachments' entries in Hibernate's second-level cache, once the delete commits;</li>
 *   <li>the conversation's {@link ConversationTurnStream} state, its turn and open streams, its
 *       {@link SideThreads} thread, what {@link ConversationTopics} keeps of its outline, its
 *       {@link ConversationQueue} line, and the staged uploads of its {@link InterruptedRequests}, once the delete
 *       commits.</li>
 * </ul>
 *
 * <p>Introduces <b>no new DB-level cascades</b> (JCLAW-540): it only reaches the
 * stores the DB cascade can't (external index, on-disk files, cross-linked audit
 * rows). The id list is chunked so no single JPQL {@code IN}-clause exceeds the
 * prod pgjdbc bind-parameter ceiling.
 */
public final class ConversationDeletionCascade {

    private ConversationDeletionCascade() {}

    /** Max conversation ids bound into one JPQL IN-clause (pgjdbc bind-param headroom). */
    private static final int ID_CHUNK_SIZE = 1000;

    /**
     * Bulk-delete conversations (and their messages) by ID using JPQL.
     * Chunks the id list so no single JPQL IN-clause exceeds the prod
     * pgjdbc bind-parameter ceiling on a large "delete all" / big-selection
     * sweep. Each chunk carries its own cascade + Lucene eviction; the
     * caller's transaction still spans them all.
     *
     * @param ids conversation ids to delete (children, SubagentRuns, and
     *            attached messages cascade automatically)
     * @return the number of conversations deleted
     */
    public static int deleteByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        int deleted = 0;
        for (var chunk : ids.stream().gather(Gatherers.windowFixed(ID_CHUNK_SIZE)).toList()) {
            deleted += deleteIdChunk(chunk);
        }
        return deleted;
    }

    /** Delete one already-chunked (≤ {@link #ID_CHUNK_SIZE}) id batch. See {@link #deleteByIds}. */
    private static int deleteIdChunk(List<Long> ids) {
        var em = JPA.em();
        // Subagent-tree cascade: a Conversation can be the parent of one or
        // more child Conversations (subagent runs), and SubagentRun audit
        // rows hold FKs to both ends. The listing filter excludes children
        // (so /conversations doesn't double-show them), so a parent's id list
        // never carries them and they need this explicit cascade.
        // 1. Recursive deleteByIds for child conversations (depth-first —
        //    handles grandchildren / SubagentRuns / Messages / etc).
        List<Long> childIds = em.createQuery(
                "SELECT c.id FROM Conversation c WHERE c.parentConversation.id IN :ids",
                Long.class).setParameter("ids", ids).getResultList();
        if (!childIds.isEmpty()) {
            deleteByIds(childIds);
        }
        // 2. SubagentRun rows referencing any of these conversations on
        //    either side. Done after the child cascade so a recursive call
        //    doesn't try to double-delete a SubagentRun the parent's
        //    cleanup would have removed. JCLAW-673: collect the ids first so
        //    their SUBAGENT_RUN full-text docs can be evicted after the bulk
        //    JPQL DELETE, which never fires SubagentRun.@PostRemove.
        // JCLAW-1066: capture the spawned agents before their run rows go. Once the
        // run is deleted nothing references them, so they would survive as rows no
        // code path can reach again. Spawned only: an agent_spawn hand-off ran on one of
        // the operator's own agents, whose parent link is null, and that agent is not the run's to take.
        List<Long> childAgentIds = em.createQuery(
                "SELECT sr.childAgent.id FROM SubagentRun sr "
                        + "WHERE (sr.parentConversation.id IN :ids "
                        + "   OR sr.childConversation.id IN :ids) "
                        + "AND sr.childAgent.parentAgent IS NOT NULL", Long.class)
                .setParameter("ids", ids).getResultList();
        List<Long> subagentRunIds = em.createQuery(
                "SELECT sr.id FROM SubagentRun sr "
                        + "WHERE sr.parentConversation.id IN :ids "
                        + "   OR sr.childConversation.id IN :ids", Long.class)
                .setParameter("ids", ids).getResultList();
        em.createQuery(
                "DELETE FROM SubagentRun sr "
                        + "WHERE sr.parentConversation.id IN :ids "
                        + "   OR sr.childConversation.id IN :ids")
                .setParameter("ids", ids).executeUpdate();
        // 3a. JCLAW-209: free the on-disk attachment bytes before dropping the rows that
        // point at them. All of a conversation's attachments live under one directory
        // (workspace/{agent}/attachments/{conversationId}/), so a per-conversation sweep
        // reclaims them; without this the files would be orphaned on disk forever once the
        // rows are cascade-deleted below. Child conversations are handled by the recursive
        // call above. Done while the conversation→agent join is still intact.
        @SuppressWarnings("unchecked")
        List<Object[]> agentDirs = em.createQuery(
                "SELECT c.id, c.agent.name FROM Conversation c WHERE c.id IN :ids")
                .setParameter("ids", ids).getResultList();
        for (var row : agentDirs) {
            AttachmentService.deleteConversationAttachments((String) row[1], (Long) row[0]);
        }
        ToolImageDeletion.deleteAfterCommit(ids);
        // Resolved now, while a subagent's row still leads to the root agent's workspace it ran in.
        var workspaces = agentDirs.stream().map(row -> BackgroundProcesses.workspaceOf((String) row[1])).toList();
        var conversationIds = List.copyOf(ids);
        Tx.afterCommit(() -> BackgroundProcesses.stopForConversations(workspaces, conversationIds));
        // A page still open on a deleted conversation's stream would otherwise keep it, heartbeats and all, for 24 h.
        Tx.afterCommit(() -> conversationIds.forEach(ConversationTurnStream::forget));
        Tx.afterCommit(() -> SideThreads.forget(conversationIds));
        // A deleted side leaves its parent's Side list (M1 D23); a parent deleted with it has no list to tell.
        List<Long> sideParents = em.createQuery("SELECT DISTINCT c.sideOfId FROM Conversation c WHERE c.id IN :ids"
                + " AND c.sideOfId IS NOT NULL", Long.class).setParameter("ids", ids).getResultList();
        Tx.afterCommit(() -> {
            SideConversations.forget(conversationIds);
            sideParents.stream().filter(p -> !conversationIds.contains(p)).forEach(SideConversations::publish);
        });
        Tx.afterCommit(() -> conversationIds.forEach(ConversationTopics::forget));
        // Requests the operator paused in Chat's Queue would otherwise wait in memory until a restart (JF-228).
        Tx.afterCommit(() -> ConversationQueue.forgetDeleted(conversationIds));
        // Their rows go with the conversation; the uploads of one stopped before its turn took them are in staging.
        InterruptedRequests.discardStagedAfterCommit(conversationIds);
        // 3b. JCLAW-135: collect the message ids so their CONVERSATION_MESSAGE
        // Lucene docs can be evicted after the delete. The DB cascades
        // chat_message_attachment / message / session_compaction off the
        // Conversation delete below (ON DELETE CASCADE, JCLAW-542) — but a bulk /
        // cascade delete never fires Message.@PostRemove, so the full-text docs
        // would orphan without this explicit cleanup. (Child-conversation
        // messages are handled by the recursive call in step 1.)
        List<Long> messageIds = em.createQuery(
                "SELECT m.id FROM Message m WHERE m.conversation.id IN :ids", Long.class)
                .setParameter("ids", ids).getResultList();
        List<Long> attachmentIds = em.createQuery(
                "SELECT a.id FROM MessageAttachment a WHERE a.message.conversation.id IN :ids", Long.class)
                .setParameter("ids", ids).getResultList();
        int deleted = em.createQuery("DELETE FROM Conversation c WHERE c.id IN :ids")
                .setParameter("ids", ids).executeUpdate();
        evictAttachmentsAfterCommit(em.getEntityManagerFactory().getCache(), attachmentIds);
        evictAndCommit(LuceneIndexer.Scope.CONVERSATION_MESSAGE, messageIds);
        deleteLateMessagesAfterCommit(conversationIds);
        // JCLAW-673: evict the SUBAGENT_RUN docs for the rows swept in step 2.
        evictAndCommit(LuceneIndexer.Scope.SUBAGENT_RUN, subagentRunIds);
        // Delete through AgentService so each agent's own cascade still runs — its
        // workspace directory, memories and full-text docs sit outside the FK graph.
        // Null-guarded because two runs in one chunk can name the same child agent.
        for (var agentId : childAgentIds) {
            Agent childAgent = Agent.findById(agentId);
            if (childAgent != null) AgentService.delete(childAgent);
        }
        return deleted;
    }

    /**
     * Deletes, once the caller's delete of {@code conversationIds} has committed, the messages saved in them meanwhile
     * by a writer that waits for no lock on them ({@link ConversationService#countLater}): H2 takes such a row and keeps
     * it with no conversation (JF-1831).
     */
    static void deleteLateMessagesAfterCommit(List<Long> conversationIds) {
        Tx.afterCommit(() -> {
            try {
                Tx.inOwnTransaction(() -> deleteMessagesOf(conversationIds));
            } catch (RuntimeException e) {
                EventLogger.warn("system", "Messages saved as their conversations were deleted may be left: "
                        + EventLogger.rootCause(e));
            }
        });
    }

    private static void deleteMessagesOf(List<Long> conversationIds) {
        var em = JPA.em();
        var late = InListChunks.lookup(conversationIds, ids -> em.createQuery(
                "SELECT m.id FROM Message m WHERE m.conversation.id IN :ids", Long.class)
                .setParameter("ids", ids).getResultList());
        if (late.isEmpty()) return;
        em.createQuery("DELETE FROM Message m WHERE m.id IN :ids").setParameter("ids", late).executeUpdate();
        LuceneIndexer.removeAll(LuceneIndexer.Scope.CONVERSATION_MESSAGE, late);
    }

    /**
     * The database deletes attachments without Hibernate, which evicts only the rows it deletes itself, and their region
     * has no bound, so an entry left there would stay until a restart or an agent delete (JF-925). After the commit, since
     * a reader before it still finds the row and may cache it again.
     */
    private static void evictAttachmentsAfterCommit(Cache cache, List<Long> attachmentIds) {
        Tx.afterCommit(() -> {
            for (var id : attachmentIds) {
                cache.evict(MessageAttachment.class, id);
            }
        });
    }

    /**
     * Remove every doc for {@code ids} from {@code scope}, then commit once —
     * a bulk / cascade DELETE never fires the entities' {@code @PostRemove}, so
     * their external Lucene docs would orphan without this explicit sweep. No-op
     * (and no commit) when {@code ids} is empty.
     */
    private static void evictAndCommit(LuceneIndexer.Scope scope, List<Long> ids) {
        if (ids.isEmpty()) return;
        // Deferred to the caller's commit (JCLAW-1042): this commits the index durably while
        // the cascade's own transaction is still open, so a throw later in the cascade left
        // the documents gone and the rows alive — unsearchable until a restart rebuilt the
        // scope. Same shape as JpaMemoryStore.evictAfterCommit (JCLAW-1014).
        var snapshot = List.copyOf(ids);
        Tx.afterCommit(() -> {
            for (Long id : snapshot) {
                LuceneIndexer.remove(scope, id);
            }
            LuceneIndexer.commit(scope);
        });
    }
}
