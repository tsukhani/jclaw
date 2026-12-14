package tools;

import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.ConversationLinks;
import services.ConversationTags;
import services.Tx;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Links, unlinks, lists and finds the conversations the caller reaches ({@link ConversationToolReach}). Linked
 * conversations show as one group on the Conversations page.
 */
public class ConversationLinkTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = "conversation_link";
    /** The most conversations one {@code find} answers. */
    public static final int FIND_LIMIT = 20;
    private static final String NOT_AN_OWNER_TURN =
            "Error: conversation_link is available only on a turn the owner reads alone.";
    private static final String PARAM_ACTION = "action";
    private static final String PARAM_CONVERSATION_ID = "conversationId";
    private static final String PARAM_OTHER_CONVERSATION_ID = "otherConversationId";
    private static final String PARAM_QUERY = "query";
    private static final String ACTION_LINK = "link";
    private static final String ACTION_UNLINK = "unlink";
    private static final String ACTION_LIST = "list";
    private static final String ACTION_FIND = "find";

    @Override
    public String name() { return TOOL_NAME; }

    @Override
    public String category() { return "System"; }

    @Override
    public String icon() { return "link"; }

    @Override
    public String shortDescription() {
        return "Link related conversations, so they show as one group, and find conversations by name.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction(ACTION_LINK, "Link two conversations."),
                new ToolAction(ACTION_UNLINK, "Remove the link between two conversations."),
                new ToolAction(ACTION_LIST, "List the conversations a conversation is linked to."),
                new ToolAction(ACTION_FIND, "Find conversations by name, to link them."));
    }

    @Override
    public String description() {
        return """
                Link conversations that continue or relate to each other. A link works both ways, and \
                conversations linked directly or through others show as one group on the operator's \
                Conversations page. Required: `action` (link, unlink, list or find). `conversationId` \
                is optional and defaults to the conversation you are in. `otherConversationId` is \
                required for link and unlink. `query` is required for find: it matches conversation \
                names, ignoring case, and answers up to %d, the most recently active first, with \
                their ids and tags. Linking a linked pair, or unlinking an unlinked one, changes \
                nothing. A side conversation stays linked to the conversation it started from, and \
                that link cannot be removed. Answers the conversation's links after the action. \
                Scope: your own conversations and those of any subagent beneath you, and only those \
                the Conversations page lists, not a subagent's. A conversation outside that scope is \
                not found."""
                .formatted(FIND_LIMIT);
    }

    @Override
    public String summary() {
        return "Link, unlink, list or find your conversations.";
    }

    @Override
    public Map<String, Object> parameters() {
        var props = new LinkedHashMap<String, Object>();
        props.put(PARAM_ACTION, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.ENUM, List.of(ACTION_LINK, ACTION_UNLINK, ACTION_LIST, ACTION_FIND),
                SchemaKeys.DESCRIPTION, "link, unlink, list or find."));
        props.put(PARAM_CONVERSATION_ID, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                SchemaKeys.DESCRIPTION, "The conversation; defaults to the one you are in."));
        props.put(PARAM_OTHER_CONVERSATION_ID, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                SchemaKeys.DESCRIPTION, "The conversation to link or unlink it with."));
        props.put(PARAM_QUERY, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION, "Text a conversation's name holds, for find."));
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, props,
                SchemaKeys.REQUIRED, List.of(PARAM_ACTION));
    }

    @Override
    public String execute(String argsJson, Agent callingAgent) {
        // Not offered on such a turn either (ToolRegistry.OPERATOR_TURN_ONLY); this is the net for a call that arrives
        // anyway.
        if (!ConversationToolReach.ownerTurn()) return NOT_AN_OWNER_TURN;
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        var action = args.has(PARAM_ACTION) && args.get(PARAM_ACTION).isJsonPrimitive()
                ? args.get(PARAM_ACTION).getAsString() : "";
        var current = ToolContext.conversationId();
        try {
            return Tx.run(() -> {
                var reach = ConversationToolReach.of(callingAgent);
                return switch (action) {
                    case ACTION_LIST -> links(target(args, current, reach), reach);
                    case ACTION_LINK -> {
                        var conversation = target(args, current, reach);
                        var other = other(args, ACTION_LINK, reach);
                        ConversationLinks.link(conversation, other);
                        yield ConversationToolReach.subject(conversation) + " and "
                                + ConversationToolReach.describe(other) + " are linked.\n" + links(conversation, reach);
                    }
                    case ACTION_UNLINK -> {
                        var conversation = target(args, current, reach);
                        var other = other(args, ACTION_UNLINK, reach);
                        ConversationLinks.unlink(conversation, other);
                        yield ConversationToolReach.subject(conversation) + " and "
                                + ConversationToolReach.describe(other) + " are not linked.\n"
                                + links(conversation, reach);
                    }
                    case ACTION_FIND -> find(args, reach);
                    default -> throw new ConversationToolReach.Refusal("'action' must be link, unlink, list or find.");
                };
            });
        } catch (ConversationToolReach.Refusal e) {
            return "Error: " + e.reason();
        } catch (ConversationLinks.LinkRuleException e) {
            return "Error: " + e.rule();
        }
    }

    private static Conversation target(JsonObject args, @Nullable Long current, ConversationLinks.Reach reach) {
        return ConversationToolReach.resolve(args, PARAM_CONVERSATION_ID, current,
                "'conversationId' is required outside a conversation.", reach);
    }

    private static Conversation other(JsonObject args, String action, ConversationLinks.Reach reach) {
        return ConversationToolReach.resolve(args, PARAM_OTHER_CONVERSATION_ID, null,
                "'otherConversationId' is required to " + action + ".", reach);
    }

    private static String links(Conversation conversation, ConversationLinks.Reach reach) {
        var links = ConversationLinks.linksOf(conversation, reach);
        var subject = ConversationToolReach.subject(conversation);
        if (links.isEmpty()) return subject + " has no links.";
        var out = new StringBuilder(subject).append(" is linked to ").append(links.size()).append(':');
        for (var link : links) {
            out.append('\n').append(ConversationToolReach.line(link.id(), link.name(), link.agentName(),
                    link.channel(), Instant.parse(link.lastActivity())));
            if (link.implicit()) out.append(" | side conversation link, cannot be removed");
        }
        return out.toString();
    }

    private static String find(JsonObject args, ConversationLinks.Reach reach) {
        var value = args.get(PARAM_QUERY);
        var query = value != null && value.isJsonPrimitive() ? value.getAsString().strip() : "";
        if (query.isEmpty()) throw new ConversationToolReach.Refusal("'query' is required to find.");
        var fetched = ConversationLinks.findLinkable(query, reach, FIND_LIMIT + 1);
        if (fetched.isEmpty()) return "No conversation's name holds \"" + query + "\".";
        var found = fetched.subList(0, Math.min(fetched.size(), FIND_LIMIT));
        var tags = ConversationTags.byConversation(found.stream().map(c -> c.id).toList());
        var out = new StringBuilder();
        if (fetched.size() > FIND_LIMIT) {
            out.append("More than ").append(FIND_LIMIT).append(" conversations' names hold \"").append(query)
                    .append("\"; the ").append(FIND_LIMIT).append(" most recently active:");
        } else if (found.size() == 1) {
            out.append("1 conversation's name holds \"").append(query).append("\":");
        } else {
            out.append(found.size()).append(" conversations' names hold \"").append(query).append("\":");
        }
        for (var c : found) {
            out.append('\n').append(ConversationToolReach.line(c.id, c.preview, c.agent.name, c.channelType, c.updatedAt));
            var those = tags.getOrDefault(c.id, List.of());
            if (!those.isEmpty()) out.append(" | tags: ").append(String.join(", ", those));
        }
        return out.toString();
    }
}
