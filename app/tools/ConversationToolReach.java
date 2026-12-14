package tools;

import com.google.gson.JsonObject;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.ConversationLinks;

import java.time.Instant;

/**
 * What {@code conversation_tag} and {@code conversation_link} reach: the caller's own conversations and those of every
 * agent beneath it in the subagent tree, the main agent included, the same predicate as {@code conversation_search}.
 * The operator ruled on 2026-12-14 that no agent's tools edit or describe another agent's conversations, whatever the
 * main agent may do through the API (JF-1030).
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
