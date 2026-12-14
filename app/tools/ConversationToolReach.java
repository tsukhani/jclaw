package tools;

import agents.AgentRunner;
import agents.DangerousActionGate;
import agents.ToolContext;
import com.google.gson.JsonObject;
import models.Agent;
import models.Conversation;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.ConversationLinks;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * What {@code conversation_tag} and {@code conversation_link} reach: the caller's own conversations and those of every
 * agent beneath it in the subagent tree, the main agent included, the same predicate as {@code conversation_search}.
 * The operator ruled on 2026-12-14 that no agent's tools edit or describe another agent's conversations, whatever the
 * main agent may do through the API (JF-1030). On a turn the owner does not read alone, a guest's or a group's, the
 * main agent's own conversations hold other people's words, so the operator also ruled that {@code conversation_link}
 * is withheld there and {@code conversation_tag} reaches only the conversation in progress. The tools that read or
 * address the agent's subagent runs reach on such a turn only the runs started from it ({@link RunReach}).
 */
final class ConversationToolReach {

    /** A refusal the tool answers as {@code Error: <message>}, before anything is written. */
    static final class Refusal extends RuntimeException {
        private final String reason;

        Refusal(String reason) {
            super(reason, null, false, false);
            this.reason = reason;
        }

        String reason() {
            return reason;
        }
    }

    private ConversationToolReach() {}

    /**
     * Whether only the owner reads this call's turn: {@link DangerousActionGate#ownerReadsAlone(Long)} on its
     * conversation, or for a task fire, which runs in none, {@link AgentRunner#fireOffersOwnerTools}, the rule that
     * offers {@code jclaw_api}.
     */
    static boolean ownerTurn() {
        var conversationId = ToolContext.conversationId();
        return conversationId != null ? DangerousActionGate.ownerReadsAlone(conversationId)
                : AgentRunner.fireOffersOwnerTools(ToolContext.taskRunId());
    }

    /**
     * What this call's turn reaches of its agent's subagent runs: all of them on the owner's turn ({@link #ownerTurn}),
     * and on any other only those started from its conversation, or for a task fire, which runs in none, from that
     * fire, since the agent's runs include those it started for the operator (JF-1033). A list's query and a single
     * run's check both go through {@link #restrict}, so the two cannot disagree.
     */
    static final class RunReach {
        private static final long NO_PARENT = -1L;

        private final boolean ownerTurn;
        private final String parent;
        private final long parentId;

        private RunReach(boolean ownerTurn, String parent, long parentId) {
            this.ownerTurn = ownerTurn;
            this.parent = parent;
            this.parentId = parentId;
        }

        static RunReach ofTurn() {
            var conversationId = ToolContext.conversationId();
            var taskRunId = ToolContext.taskRunId();
            var owner = ConversationToolReach.ownerTurn();
            if (conversationId != null) return new RunReach(owner, "parentConversation.id", conversationId);
            return new RunReach(owner, "parentTaskRun.id", taskRunId != null ? taskRunId : NO_PARENT);
        }

        boolean ownerTurn() {
            return ownerTurn;
        }

        /** Narrow a JPQL query on {@link SubagentRun} to this reach, numbering its parameter after {@code params}. */
        void restrict(StringBuilder jpql, List<Object> params) {
            if (ownerTurn) return;
            params.add(parentId);
            jpql.append(" AND ").append(parent).append(" = ?").append(params.size());
        }

        /** Whether run {@code runId} is within reach. Inside a transaction. */
        boolean reaches(long runId) {
            if (ownerTurn) return true;
            var jpql = new StringBuilder("id = ?1");
            var params = new ArrayList<Object>(List.of(runId));
            restrict(jpql, params);
            return SubagentRun.count(jpql.toString(), params.toArray()) > 0;
        }
    }

    static ConversationLinks.Reach of(Agent caller) {
        return ConversationLinks.Reach.agents(AgentService.subtreeIds(caller.id));
    }

    /**
     * The conversation {@code param} names, or {@code fallback} when the call leaves it out. One that is missing and
     * one outside {@code reach} answer the same, so a refusal never says that another agent's conversation exists.
     *
     * @param whenAbsent the refusal when neither the argument nor a fallback names a conversation
     */
    static Conversation resolve(JsonObject args, String param, @Nullable Long fallback, String whenAbsent,
                                ConversationLinks.Reach reach) {
        var value = args.get(param);
        long id;
        if (value == null || value.isJsonNull()) {
            if (fallback == null) throw new Refusal(whenAbsent);
            id = fallback;
        } else {
            try {
                id = value.getAsLong();
            } catch (NumberFormatException | UnsupportedOperationException | IllegalStateException _) {
                throw new Refusal("'" + param + "' must be a conversation id.");
            }
        }
        Conversation conversation = Conversation.findById(id);
        if (conversation == null || !reach.includes(conversation.agent.id)) {
            throw new Refusal("conversation " + id + " not found.");
        }
        return conversation;
    }

    /** {@link #describe(Conversation)} to open a sentence. */
    static String subject(Conversation conversation) {
        return "C" + describe(conversation).substring(1);
    }

    static String describe(Conversation conversation) {
        return describe(conversation.id, conversation.preview);
    }

    static String describe(Long id, @Nullable String name) {
        return "conversation " + id + (name == null || name.isBlank() ? " (no name)" : " \"" + name + "\"");
    }

    /** One line of a list of conversations, its activity in the operator's zone as {@code conversation_search} gives. */
    static String line(Long id, @Nullable String name, String agentName, String channel, Instant lastActivity) {
        return "- " + describe(id, name) + " | agent " + agentName + " | " + channel + " | last active "
                + ConversationSearchTool.stamp(lastActivity);
    }
}
