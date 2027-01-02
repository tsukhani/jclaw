package services;

import agents.DangerousActionGate;
import agents.SideConversations;
import jakarta.persistence.Cache;
import jakarta.persistence.EntityManager;
import memory.MemoryStoreFactory;
import memory.graph.GraphLifecycle;
import models.Agent;
import models.AgentBinding;
import models.AgentSkillAllowedTool;
import models.AgentSkillConfig;
import models.AgentToolConfig;
import models.Config;
import models.MessageAttachment;
import models.SlackBinding;
import models.TelegramBinding;
import models.TelegramTopicBinding;
import models.WhatsAppBinding;
import org.hibernate.query.NativeQuery;
import play.db.jpa.JPA;
import services.scrape.ScrapeIndex;
import services.search.LuceneIndexer;
import services.secrets.SecretGrants;
import tools.HarnessSandbox;
import utils.InListChunks;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Gatherers;

/**
 * Deletion-cascade collaborator for agents (JCLAW-728). The DB-level {@code ON DELETE CASCADE}
 * (JCLAW-542) removes every FK-linked child when the root Agent row goes, but what lives outside
 * the FK graph needs an explicit sweep over the sub-agent subtree. This class owns that out-of-band
 * teardown, listed on {@link #delete}, then triggers the single cascading root delete.
 *
 * <p>Coordinates with the FK/cascade design (JCLAW-540): introduces <b>no new DB-level cascades</b>.
 * It only reaches the stores the DB cascade structurally cannot (external index, string-keyed config,
 * on-disk files).
 */
public final class AgentDeletionCascade {

    private AgentDeletionCascade() {}

    private static final String LOG_CATEGORY = "agent";

    /** Max conversation ids bound into one JPQL IN-clause, as {@link ConversationDeletionCascade} binds them. */
    private static final int ID_CHUNK_SIZE = 1000;

    /**
     * The second-level-cached entities whose rows the database's {@code ON DELETE CASCADE} removes with an agent.
     * Hibernate evicts only the rows it deletes itself, so {@link #delete} evicts these regions, and the subtree's
     * agents by id; {@code AgentDeletionCacheTest} fails when a cached entity the cascade reaches is missing here.
     */
    public static final List<Class<?>> CASCADE_CACHED_TYPES = List.of(AgentBinding.class, AgentSkillAllowedTool.class,
            AgentSkillConfig.class, AgentToolConfig.class, MessageAttachment.class, SlackBinding.class,
            TelegramBinding.class, TelegramTopicBinding.class, WhatsAppBinding.class);

    /**
     * Delete an agent and its entire sub-agent subtree. Every FK from a child
     * row back to this agent (or any descendant) carries {@code ON DELETE CASCADE}
     * (JCLAW-542), so deleting the root Agent row removes all descendant agents
     * and every FK-linked child — conversations, messages, attachments, session
     * compactions, tasks, task runs and their messages, subagent-run audit rows,
     * channel bindings, skill/tool configs, tool-approval grants, and
     * notifications — in one statement whose delete order the database computes.
     *
     * <p>What lives outside the FK graph is cleaned up by an explicit walk over the
     * subtree, since {@code ON DELETE CASCADE} governs only rows in FK-linked tables:
     * <ul>
     *   <li>the on-disk workspace directory of each agent, once the delete commits; where it is a link, the link alone,
     *       and where another agent works in it too ({@link WorkspaceFiles#letterCaseTwin}), nothing;</li>
     *   <li>{@code agent.{name}.*} config rows (keyed by a string LIKE, not an FK);</li>
     *   <li>Lucene index docs for each agent's memories — an external store the DB
     *       cascade of the memory rows themselves cannot reach, so deletion is
     *       routed through {@link MemoryStoreFactory};</li>
     *   <li>the Lucene docs of the subtree's tasks and task-run messages, and of the messages and subagent runs of each
     *       conversation the delete takes, whose {@code @PostRemove} the cascade never fires, and of the pages of the
     *       subtree's searchable scrapes;</li>
     *   <li>{@link DangerousActionGate}'s in-process grant cache, which the gate ORs
     *       against the cascaded {@code tool_approval_grant} rows;</li>
     *   <li>each agent's knowledge graph, once the delete commits;</li>
     *   <li>the files {@link KeptSkillFiles} kept from its skills' old copies, outside the workspace;</li>
     *   <li>Hibernate's second-level cache of the rows the cascade deletes ({@link #CASCADE_CACHED_TYPES});</li>
     *   <li>the tool images of each conversation and task run the delete takes;</li>
     *   <li>the attachments of each conversation the delete takes whose files are in a workspace that stays;</li>
     *   <li>neither the images nor the attachments of the agent's own conversations where its workspace is a link: they
     *       are in the folder it leads to, which stays as it is, like everything else there;</li>
     *   <li>the subtree's task fires running on this JVM, asked to cancel once the delete commits;</li>
     *   <li>the commands the subtree's conversations and root workspaces left running, by conversation alone where a link
     *       leads the workspace to another agent's;</li>
     *   <li>the running commands' secret grants, checked once the delete commits;</li>
     *   <li>the {@link ConversationTurnStream} state, its turn and open streams, the {@link SideThreads} thread, why
     *       a {@link SideConversations side conversation} failed, what {@link ConversationTopics} keeps of its outline
     *       and the {@link ConversationQueue} line, its paused requests included, of each conversation the delete
     *       takes, another agent's child of one included, once the delete commits.</li>
     * </ul>
     *
     * <p>Workspace directories go only once the delete has committed: a delete that rolls back keeps them, and a tool
     * still running for the agent reads its conversation as there until then, so what it saves goes with them. A crash
     * between the commit and the removal leaves them on disk.
     *
     * @param agent the agent to delete (must have a persisted id)
     */
    public static void delete(Agent agent) {
        var rootId = agent.id;

        // Collect the subtree before anything is deleted; it's needed only for the
        // out-of-band cleanup — the DB computes the cascade's row-delete order itself.
        var subtree = collectSubtree(agent);
        var names = subtree.stream().map(a -> a.name).toList();

        var em = JPA.em();
        // A subagent has no workspace of its own: its root's stays, and so does a link there.
        var ownEntry = agent.parentAgent == null ? WorkspaceFiles.workspaceEntry(agent.name) : null;
        var linked = ownEntry != null && Files.isSymbolicLink(ownEntry);
        // Another agent works in the same folder, where the disk ignores the letter case their names differ in.
        var shared = ownEntry != null && !linked && WorkspaceFiles.letterCaseTwin(agent.name, ownEntry) != null;
        // Resolved now, while the rows still lead to each workspace and conversation (JCLAW-1574).
        var workspaces = commandFolders(names);
        // What a link leads to may be where another agent's commands run too. Judged by the folders resolved above and not
        // by linked, which was read before them: the entry may have become a link in between.
        var ownsWorkspace = ownEntry != null && !shared
                && (workspaces.equals(List.of(ownEntry)) || !anotherWorksIn(workspaces, agent));
        var subtreeIds = subtree.stream().map(a -> a.id).toList();
        var conversationIds = em.createQuery("SELECT c.id FROM Conversation c WHERE c.agent.id IN :ids", Long.class)
                .setParameter("ids", subtreeIds)
                .getResultList();
        var deletedConversationIds = withDescendants(em, conversationIds);
        var ownConversations = Set.copyOf(conversationIds);
        var handOffIds = deletedConversationIds.stream().filter(id -> !ownConversations.contains(id)).toList();
        var handOffWorkspaces = workspacesOf(em, handOffIds);
        // Every conversation the delete takes, not only those whose workspace goes below: a hand-off child's images
        // are in its own agent's workspace, which stays. What this agent's own left behind a link stays too.
        ToolImageDeletion.deleteAfterCommit(linked ? handOffIds : deletedConversationIds);
        // A subagent's attachments are in its root's workspace, a hand-off's in its own agent's: neither goes below, and
        // nor does a shared one.
        deleteAttachmentsAfterCommit(em, agent.parentAgent == null && !shared ? handOffIds : deletedConversationIds);
        // Only a root's workspace is removed below: a subagent's task runs saved theirs in its root's, which stays.
        if (!linked) {
            ToolImageDeletion.deleteForTaskRunsAfterCommit("r.task.agent.id IN :ids", q -> q.setParameter("ids", subtreeIds));
        }
        TaskWriteService.cancelFiresAfterCommit(() -> TaskRunRegistry.runsOfAgents(subtreeIds));
        // Out-of-band cleanup, per subtree node — the cascade only governs rows
        // in FK-linked tables, never the filesystem, string-keyed config, or the
        // external Lucene index:
        //   - Memory rows cascade at the DB, but their Lucene docs are external,
        //     so route deletion through the store to evict the index entries too.
        //   - agent.<name>.* config rows are keyed by a LIKE, not an FK. Native
        //     SQL, not a bulk HQL Config.delete: the HQL id-table DDL emits the
        //     entity attribute `key` unquoted, which H2 rejects as reserved.
        for (var node : subtree) {
            MemoryStoreFactory.get().deleteAll(String.valueOf(node.id));
            var configDelete = em.createNativeQuery("DELETE FROM config WHERE config_key LIKE ?1 ESCAPE '\\'")
                    .setParameter(1, AgentService.AGENT_CONFIG_PREFIX + likeLiteral(node.name) + ".%");
            // A native write naming no table makes Hibernate evict every second-level cache region, Agent's included.
            configDelete.unwrap(NativeQuery.class).addSynchronizedEntityClass(Config.class);
            configDelete.executeUpdate();
            // JCLAW-1226: the tool_approval_grant rows cascade at the DB, but the gate's
            // in-process grant cache is not FK-linked and would outlive them.
            DangerousActionGate.revokeGrantsForAgent(node.id);
            GraphLifecycle.deleteAgentAfterCommit(node.id);
            deleteKeptFilesAfterCommit(node.id, node.name);
        }
        // The FK cascade takes the secrets without a trace, so the running commands' grants are checked once it commits.
        SecretGrants.reconcileAfterCommit(agent);
        ConfigService.clearCache();
        // JCLAW-673: collect the subtree's full-text doc ids while the rows still
        // exist. The DB cascade removes the rows but never fires their
        // @PostRemove, so their Lucene docs would orphan — the
        // same problem MEMORY avoids above by routing through MemoryStoreFactory.
        evictLuceneDocs(em, subtreeIds, deletedConversationIds);
        ScrapeIndex.agentsDeleted(subtreeIds);
        em.flush();
        em.clear();
        // Re-fetch the root as a managed entity; its delete cascades the whole
        // subtree of Agent rows plus every FK-linked child at the DB level.
        Agent root = Agent.findById(rootId);
        root.delete();
        em.flush();
        var cache = em.getEntityManagerFactory().getCache();
        evictCascaded(cache, subtreeIds);
        // A reader that loaded one of these rows before the commit may have cached it again.
        Tx.afterCommit(() -> evictCascaded(cache, subtreeIds));

        // What the subtree's commands left running goes with it: by conversation where it shares a workspace,
        // and everything in a root's own, the only one its subagents work in too.
        BackgroundProcesses.stopForConversations(workspaces, conversationIds);
        if (ownsWorkspace) workspaces.forEach(BackgroundProcesses::stopAll);
        // A hand-off child's agent survives the delete, so a rollback must leave its commands running.
        Tx.afterCommit(() -> BackgroundProcesses.stopForConversations(handOffWorkspaces, handOffIds));
        ConversationDeletionCascade.deleteLateMessagesAfterCommit(deletedConversationIds);
        Tx.afterCommit(() -> deletedConversationIds.forEach(ConversationTurnStream::forget));
        Tx.afterCommit(() -> SideThreads.forget(deletedConversationIds));
        Tx.afterCommit(() -> SideConversations.forget(deletedConversationIds));
        Tx.afterCommit(() -> deletedConversationIds.forEach(ConversationTopics::forget));
        // Requests the operator paused in Chat's Queue never drain, so they would wait in memory until a restart.
        Tx.afterCommit(() -> ConversationQueue.forgetDeleted(deletedConversationIds));

        for (var name : names) {
            // Resolved with the rows gone, so a subagent's name leads to a folder of that name, never to its root's.
            var entry = WorkspaceFiles.workspaceEntry(name);
            Tx.afterCommit(() -> {
                WorkspaceFiles.deleteWorkspaceDirectory(name, entry);
                EventLogger.info(LOG_CATEGORY, name, null, "Agent deleted");
            });
        }
    }

    /**
     * {@code conversationIds} and every conversation below them. The database's cascade on {@code parentConversation}
     * deletes a child another agent owns too, such as an agent_spawn hand-off's, which no query by agent finds.
     */
    private static List<Long> withDescendants(EntityManager em, List<Long> conversationIds) {
        var all = new LinkedHashSet<>(conversationIds);
        var level = conversationIds;
        while (!level.isEmpty()) {
            var unseen = new ArrayList<Long>();
            for (var chunk : level.stream().gather(Gatherers.windowFixed(ID_CHUNK_SIZE)).toList()) {
                for (var child : em.createQuery(
                                "SELECT c.id FROM Conversation c WHERE c.parentConversation.id IN :ids", Long.class)
                        .setParameter("ids", chunk).getResultList()) {
                    if (all.add(child)) unseen.add(child);
                }
            }
            level = unseen;
        }
        return List.copyOf(all);
    }

    /** The workspaces the agents owning {@code conversationIds} run their commands in. */
    private static List<Path> workspacesOf(EntityManager em, List<Long> conversationIds) {
        var names = new LinkedHashSet<String>();
        for (var chunk : conversationIds.stream().gather(Gatherers.windowFixed(ID_CHUNK_SIZE)).toList()) {
            names.addAll(em.createQuery(
                            "SELECT DISTINCT c.agent.name FROM Conversation c WHERE c.id IN :ids", String.class)
                    .setParameter("ids", chunk).getResultList());
        }
        return commandFolders(names);
    }

    /** Whether an agent other than {@code agent} works in one of {@code folders}. */
    private static boolean anotherWorksIn(List<Path> folders, Agent agent) {
        var own = WorkspaceFiles.workspacePathAsNamed(agent.name);
        return folders.stream().anyMatch(folder -> HarnessSandbox.otherAgentsWorkspace(folder, own) != null);
    }

    /** The workspaces the agents {@code names} run their commands in, each once. */
    private static List<Path> commandFolders(Collection<String> names) {
        var folders = new LinkedHashSet<Path>();
        for (var name : names) {
            try {
                folders.add(BackgroundProcesses.workspaceOf(name));
            } catch (SecurityException _) {
                // A link that leads nowhere or out of the workspaces folder: no command runs there.
            }
        }
        return List.copyOf(folders);
    }

    private static void deleteAttachmentsAfterCommit(EntityManager em, List<Long> conversationIds) {
        for (var chunk : conversationIds.stream().gather(Gatherers.windowFixed(ID_CHUNK_SIZE)).toList()) {
            for (var row : em.createQuery("SELECT c.id, c.agent.name FROM Conversation c WHERE c.id IN :ids",
                    Object[].class).setParameter("ids", chunk).getResultList()) {
                AttachmentService.deleteConversationAttachmentsAfterCommit((String) row[1], (Long) row[0]);
            }
        }
    }

    private static void evictCascaded(Cache cache, List<Long> subtreeIds) {
        subtreeIds.forEach(id -> cache.evict(Agent.class, id));
        CASCADE_CACHED_TYPES.forEach(cache::evict);
    }

    /** A rolled-back delete keeps the agent, so its kept files wait for the commit, as its graph does. */
    private static void deleteKeptFilesAfterCommit(long agentId, String name) {
        Tx.afterCommit(() -> {
            try {
                KeptSkillFiles.deleteForAgent(agentId);
            } catch (IOException | UncheckedIOException e) {
                EventLogger.warn(LOG_CATEGORY, name, null, "Could not delete the agent's kept skill files: " + e.getMessage());
            }
        });
    }

    /**
     * JCLAW-673: remove the Lucene docs of four scopes for all this delete takes: what
     * the subtree's agents own, and what goes with {@code conversationIds}, those handed to
     * another agent included (JF-1770). A cascade / bulk delete never fires the entities'
     * {@code @PostRemove} hooks, so their full-text docs would linger after the rows are gone.
     * Collects the doc ids by querying the still-present rows, removes each doc, and commits
     * each scope once. No-op scopes (empty result, or a closed index) cost nothing.
     */
    private static void evictLuceneDocs(EntityManager em, List<Long> subtreeIds, List<Long> conversationIds) {
        // A run's row cascades from either of its agents and from either of its conversations.
        var subagentRunIds = new LinkedHashSet<>(em.createQuery(
                "SELECT sr.id FROM SubagentRun sr "
                        + "WHERE sr.parentAgent.id IN :ids OR sr.childAgent.id IN :ids", Long.class)
                .setParameter("ids", subtreeIds).getResultList());
        subagentRunIds.addAll(InListChunks.lookup(conversationIds, ids -> em.createQuery(
                "SELECT sr.id FROM SubagentRun sr "
                        + "WHERE sr.parentConversation.id IN :ids OR sr.childConversation.id IN :ids", Long.class)
                .setParameter("ids", ids).getResultList()));
        List<Long> taskIds = em.createQuery(
                "SELECT t.id FROM Task t WHERE t.agent.id IN :ids", Long.class)
                .setParameter("ids", subtreeIds).getResultList();
        List<Long> taskRunMessageIds = em.createQuery(
                "SELECT m.id FROM TaskRunMessage m WHERE m.taskRun.task.agent.id IN :ids", Long.class)
                .setParameter("ids", subtreeIds).getResultList();
        var conversationMessageIds = InListChunks.lookup(conversationIds, ids -> em.createQuery(
                "SELECT m.id FROM Message m WHERE m.conversation.id IN :ids", Long.class)
                .setParameter("ids", ids).getResultList());
        evictAfterCommit(LuceneIndexer.Scope.SUBAGENT_RUN, subagentRunIds);
        evictAfterCommit(LuceneIndexer.Scope.TASK, taskIds);
        // TASK_RUN_MESSAGE docs orphan too: an agent delete cascades
        // Task -> TaskRun -> TaskRunMessage, and none of those fire @PostRemove.
        evictAfterCommit(LuceneIndexer.Scope.TASK_RUN_MESSAGE, taskRunMessageIds);
        evictAfterCommit(LuceneIndexer.Scope.CONVERSATION_MESSAGE, conversationMessageIds);
    }

    /**
     * Drop {@code ids} from {@code scope} and commit the index, once this cascade's
     * transaction commits (JCLAW-1042).
     *
     * <p>These sweeps commit the Lucene index durably, and ran while the cascade still had
     * config rows to delete, other scopes to evict and the Agent row itself to cascade. A
     * throw anywhere after them left the documents permanently gone with their rows alive —
     * present in the database and on the UI, invisible to search until a restart noticed
     * {@code docCount < rowCount} and rebuilt the whole scope. The MEMORY scope of this same
     * cascade was given exactly this treatment by JCLAW-1014; these three were not.
     */
    private static void evictAfterCommit(LuceneIndexer.Scope scope, Collection<Long> ids) {
        if (ids.isEmpty()) return;
        var snapshot = List.copyOf(ids);
        Tx.afterCommit(() -> {
            for (Long id : snapshot) {
                LuceneIndexer.remove(scope, id);
            }
            LuceneIndexer.commit(scope);
        });
    }

    /**
     * Direct children of {@code parentId} — Agent rows whose
     * {@code parent_agent_id} equals it. Fetched eagerly into a typed list so
     * {@link #delete} can mutate the underlying rows during iteration without
     * tripping a ConcurrentModificationException from a live result-set cursor.
     * Sub-agents typically have shallow fan-out (1–3 children per spawn round)
     * so the per-call cost is bounded.
     */
    private static List<Agent> findDirectChildren(Long parentId) {
        return Agent.find("parentAgent.id = ?1", parentId).fetch();
    }

    /**
     * The agent plus all transitive sub-agent descendants (rows reachable by
     * walking {@code parent_agent_id} downward), gathered depth-first. Used by
     * {@link #delete} to run the out-of-band cleanup (workspace dirs, config
     * rows, Lucene docs) on every node before one cascading root delete clears
     * the DB rows themselves.
     */
    private static List<Agent> collectSubtree(Agent root) {
        var acc = new ArrayList<Agent>();
        collectSubtreeInto(root, acc);
        return acc;
    }

    private static void collectSubtreeInto(Agent node, List<Agent> acc) {
        for (var child : findDirectChildren(node.id)) {
            collectSubtreeInto(child, acc);
        }
        acc.add(node);
    }

    /** The pattern, under {@code ESCAPE '\'}, matching {@code text} alone: an agent name may hold {@code _}. */
    private static String likeLiteral(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
