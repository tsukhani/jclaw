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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Adds, removes and lists the tags of the conversations the caller reaches ({@link ConversationToolReach}). */
public class ConversationTagTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = "conversation_tag";
    private static final String PARAM_ACTION = "action";
    private static final String PARAM_TAGS = "tags";
    private static final String PARAM_CONVERSATION_ID = "conversationId";
    private static final String ACTION_ADD = "add";
    private static final String ACTION_REMOVE = "remove";
    private static final String ACTION_LIST = "list";
    private static final String NO_CONVERSATION_IN_PROGRESS = "Error: others read this task's replies, so conversation_tag "
            + "reaches only the conversation in progress, and a task runs in none.";

    @Override
    public String name() { return TOOL_NAME; }

    @Override
    public String category() { return "System"; }

    @Override
    public String icon() { return "tag"; }

    @Override
    public String shortDescription() {
        return "Tag your conversations by topic, project or status, and read their tags.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction(ACTION_ADD, "Add tags to a conversation."),
                new ToolAction(ACTION_REMOVE, "Take tags off a conversation."),
                new ToolAction(ACTION_LIST, "Read a conversation's tags."));
    }

    @Override
    public String description() {
        return """
                Tag a conversation so it can be found and filtered later: the operator filters the \
                Conversations page by tag. Required: `action` (add, remove or list). `tags` (array of \
                strings) is required for add and remove. `conversationId` is optional and defaults to \
                the conversation you are in. A tag is stored lowercased with its spaces collapsed, at \
                most %d characters and with no comma; a conversation holds at most %d. Adding a tag it \
                has, or removing one it lacks, changes nothing. Answers the conversation's tags after \
                the action. Scope: your own conversations and those of any subagent beneath you, and \
                only those the Conversations page lists, not a subagent's. In a chat others read, such \
                as a guest's or a group's, the scope is the conversation you are in alone. A \
                conversation outside the scope is not found."""
                .formatted(ConversationTags.MAX_LENGTH, ConversationTags.MAX_PER_CONVERSATION);
    }

    @Override
    public String summary() {
        return "Add, remove or list the tags of your conversations.";
    }

    @Override
    public Map<String, Object> parameters() {
        var props = new LinkedHashMap<String, Object>();
        props.put(PARAM_ACTION, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.ENUM, List.of(ACTION_ADD, ACTION_REMOVE, ACTION_LIST),
                SchemaKeys.DESCRIPTION, "add, remove or list."));
        props.put(PARAM_TAGS, Map.of(SchemaKeys.TYPE, SchemaKeys.ARRAY,
                SchemaKeys.ITEMS, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING),
                SchemaKeys.DESCRIPTION, "The tags to add or remove."));
        props.put(PARAM_CONVERSATION_ID, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                SchemaKeys.DESCRIPTION, "The conversation; defaults to the one you are in."));
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, props,
                SchemaKeys.REQUIRED, List.of(PARAM_ACTION));
    }

    @Override
    public String execute(String argsJson, Agent callingAgent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        var action = args.has(PARAM_ACTION) && args.get(PARAM_ACTION).isJsonPrimitive()
                ? args.get(PARAM_ACTION).getAsString() : "";
        var current = ToolContext.conversationId();
        var ownerTurn = ConversationToolReach.ownerTurn();
        if (!ownerTurn && current == null) return NO_CONVERSATION_IN_PROGRESS;
        try {
            return Tx.run(() -> {
                var reach = ConversationToolReach.of(callingAgent);
                return switch (action) {
                    case ACTION_LIST -> {
                        var conversation = target(args, current, reach, ownerTurn);
                        yield render(conversation, ConversationTags.of(conversation.id));
                    }
                    case ACTION_ADD -> {
                        var tags = tags(args);
                        var conversation = target(args, current, reach, ownerTurn);
                        yield render(conversation, ConversationTags.add(conversation, tags));
                    }
                    case ACTION_REMOVE -> {
                        var tags = tags(args);
                        var conversation = target(args, current, reach, ownerTurn);
                        yield render(conversation, ConversationTags.remove(conversation, tags));
                    }
                    default -> throw new ConversationToolReach.Refusal("'action' must be add, remove or list.");
                };
            });
        } catch (ConversationToolReach.Refusal e) {
            return "Error: " + e.reason();
        } catch (ConversationTags.TagRuleException e) {
            return "Error: " + e.rule();
        }
    }

    /** On a turn others read, the conversation in progress alone: any other answers as one outside {@code reach}. */
    private static Conversation target(JsonObject args, @Nullable Long current, ConversationLinks.Reach reach,
                                       boolean ownerTurn) {
        var conversation = ConversationToolReach.resolve(args, PARAM_CONVERSATION_ID, current,
                "'conversationId' is required outside a conversation.", reach);
        if (!ownerTurn && !conversation.id.equals(current)) {
            throw new ConversationToolReach.Refusal("conversation " + conversation.id + " not found.");
        }
        return conversation;
    }

    /** The {@code tags} argument: an array of strings, or one string for one tag. */
    private static List<String> tags(JsonObject args) {
        var value = args.get(PARAM_TAGS);
        if (value != null && value.isJsonPrimitive()) return List.of(value.getAsString());
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().isEmpty()) {
            throw new ConversationToolReach.Refusal("'tags' must be an array of one or more strings.");
        }
        var out = new ArrayList<String>();
        for (var element : value.getAsJsonArray()) {
            if (!element.isJsonPrimitive()) {
                throw new ConversationToolReach.Refusal("'tags' must be an array of one or more strings.");
            }
            out.add(element.getAsString());
        }
        return out;
    }

    private static String render(Conversation conversation, List<String> tags) {
        var subject = ConversationToolReach.subject(conversation);
        if (tags.isEmpty()) return subject + " has no tags.";
        return subject + " has " + tags.size() + (tags.size() == 1 ? " tag: " : " tags: ") + String.join(", ", tags)
                + ".";
    }
}
