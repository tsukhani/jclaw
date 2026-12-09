package tools;

import agents.SteerJoin;
import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolCall;
import models.Agent;
import models.Conversation;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import utils.AppClock;
import utils.JsonArgs;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class CheckListTool implements ToolRegistry.Tool {

    private static final String NAME = "checklist";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_ACTIVE_FORM = "activeForm";

    /** Section heading of {@link #reminder}, shared with the tests that assert it. */
    public static final String REMINDER_HEADING = "## Your checklist";

    /** User messages a stored list may go without an update before {@link #reminder} treats it as abandoned. */
    public static final int ABANDONED_AFTER_USER_MESSAGES = 3;

    /**
     * Tool rounds after the turn's latest call, with an item still open, before {@link #staleNote} asks for an
     * update. On 2026-11-23 a flash model set a 7-item list, ran 44 tool rounds and marked all 7 completed in one
     * call before its reply, so the chat showed step 1 running throughout; its steps took about 7 rounds each.
     */
    public static final int STALE_AFTER_ROUNDS = 8;

    /** Sent with one model call; {@code %d} is the tool rounds run since the latest call. */
    public static final String STALE_NOTE = "Your checklist has not changed in the last %d tool rounds, and the "
            + "operator watches it while you work. If an item has finished since, mark it completed and the next "
            + "item in_progress in your next response, beside that response's other tool calls; otherwise carry on.";

    private static final String CALL_OUT_OF_CONTEXT =
            "The checklist call that set this list is no longer in the conversation above. Its current state:\n";
    private static final String CLOSED_SINCE_CALL = "After your reply, the items it finished were marked completed, so"
            + " this list has moved on from your last checklist call above. Its current state:\n";

    @Override
    public String name() { return NAME; }

    @Override
    public String category() { return "Utilities"; }

    @Override
    public String icon() { return "check"; }

    @Override
    public String shortDescription() {
        return "Create and manage structured checklists to track multi-step work in progress.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction("update", "Submit a checklist with items and statuses; at most one item may be in_progress at a time")
        );
    }

    @Override
    public String description() {
        return """
                Create and manage a structured checklist for tracking multi-step work. \
                Submit a list of items; each item requires three fields: \
                `content` (imperative form, e.g. "Run tests"), \
                `status` (one of pending, in_progress, completed), and \
                `activeForm` (present-progressive form, e.g. "Running tests"). \
                At most one item may be in_progress at a time (zero is also valid, e.g. before starting or after finishing). \
                The operator watches the list while you work, so update it as each item finishes: \
                mark that item completed and the next one in_progress, and send that call in the same response \
                as the next item's first tool call, not in a response of its own. \
                Never save several completions for one later call. \
                Your reply ends the turn, so mark the last finished item completed before you write it.""";
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, Map.of(
                        SchemaKeys.ITEMS, Map.of(
                                SchemaKeys.TYPE, SchemaKeys.ARRAY,
                                SchemaKeys.ITEMS, Map.of(
                                        SchemaKeys.TYPE, SchemaKeys.OBJECT,
                                        SchemaKeys.PROPERTIES, Map.of(
                                                FIELD_CONTENT, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING),
                                                FIELD_STATUS, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                                        SchemaKeys.ENUM, List.of("pending", "in_progress", "completed")),
                                                FIELD_ACTIVE_FORM, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING)
                                        ),
                                        SchemaKeys.REQUIRED, List.of(FIELD_CONTENT, FIELD_STATUS, FIELD_ACTIVE_FORM)
                                )
                        )
                ),
                SchemaKeys.REQUIRED, List.of(SchemaKeys.ITEMS)
        );
    }

    @Override
    public String execute(String argsJson, Agent agent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        if (!args.has(SchemaKeys.ITEMS) || !args.get(SchemaKeys.ITEMS).isJsonArray()) {
            return "Error: `items` is required and must be an array.";
        }
        var itemsArray = args.getAsJsonArray(SchemaKeys.ITEMS);

        int inProgressCount = 0;
        for (int i = 0; i < itemsArray.size(); i++) {
            var validation = validateItem(itemsArray.get(i), i);
            if (validation.error() != null) return validation.error();
            if (validation.inProgress()) inProgressCount++;
        }

        if (inProgressCount > 1) {
            return "Error: At most one item may be in_progress. Found %d.".formatted(inProgressCount);
        }

        // A task fire runs on an unsaved conversation; its calls stay in the fire's own messages.
        var conversationId = ToolContext.conversationId();
        if (conversationId != null) store(conversationId, itemsArray);
        return "Checklist updated successfully (%d items).".formatted(itemsArray.size());
    }

    private static void store(Long conversationId, JsonArray items) {
        var stored = new JsonArray();
        for (var el : items) {
            var item = el.getAsJsonObject();
            var copy = new JsonObject();
            for (var field : List.of(FIELD_CONTENT, FIELD_STATUS, FIELD_ACTIVE_FORM)) copy.add(field, item.get(field));
            stored.add(copy);
        }
        Tx.run(() -> {
            var conversation = (Conversation) Conversation.findById(conversationId);
            if (conversation == null) return;
            conversation.checklist = stored.toString();
            conversation.checklistUpdatedAt = AppClock.now();
            conversation.save();
        });
    }

    /**
     * Store {@code items} as the conversation's list unless a list was stored after {@code storedAt}. One statement
     * checks and writes, so a later call is never overwritten. Returns whether it stored them.
     */
    public static boolean storeIfUnchanged(Long conversationId, Instant storedAt, JsonArray items) {
        return Tx.run(() -> JPA.em().createQuery("UPDATE Conversation c SET c.checklist = :items,"
                        + " c.checklistUpdatedAt = :now WHERE c.id = :id AND c.checklistUpdatedAt = :storedAt")
                .setParameter("items", items.toString())
                .setParameter("now", AppClock.now())
                .setParameter("id", conversationId)
                .setParameter("storedAt", storedAt)
                .executeUpdate() == 1);
    }

    /** One line per item, numbered from 1 in the list's order: {@code 3. [in progress] Fix the parser}. */
    public static String numbered(JsonArray items) {
        var lines = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i).getAsJsonObject();
            lines.append(i + 1).append(". [")
                    .append(JsonArgs.optString(item, FIELD_STATUS, "pending").replace('_', ' ')).append("] ")
                    .append(JsonArgs.optString(item, FIELD_CONTENT, "")).append('\n');
        }
        return lines.toString();
    }

    /** A copy of {@code items} with the items numbered in {@code numbers}, counted from 1, marked completed. */
    public static JsonArray completing(JsonArray items, Set<Integer> numbers) {
        var copy = items.deepCopy();
        for (int n : numbers) copy.get(n - 1).getAsJsonObject().addProperty(FIELD_STATUS, "completed");
        return copy;
    }

    /** The conversation's stored list, or null when it has none or the stored text is not a JSON array. */
    public static @Nullable JsonArray storedItems(@Nullable String checklist) {
        if (checklist == null) return null;
        try {
            var parsed = JsonParser.parseString(checklist);
            return parsed.isJsonArray() ? parsed.getAsJsonArray() : null;
        } catch (JsonParseException _) {
            return null;
        }
    }

    /**
     * A reminder of the conversation's stored list for the turn's trailing context, or null when there is
     * nothing to remind: no list, every item completed, or a {@code checklist} call still in {@code messages}
     * that the list matches. A list that is the latest such call with items since marked completed, as
     * {@link agents.ChecklistCloseout} leaves it, is shown whatever its items. An unfinished list that more than
     * {@link #ABANDONED_AFTER_USER_MESSAGES} user messages have passed without an update is abandoned: this clears
     * it, so the chat stops showing it as well.
     */
    public static @Nullable String reminder(Conversation conversation, List<ChatMessage> messages) {
        var items = storedItems(conversation.checklist);
        if (items == null) return null;
        boolean open = hasOpenItem(items);
        if (open && abandoned(conversation)) {
            forget(conversation);
            return null;
        }
        if (callInContext(messages)) {
            var called = latestCallItems(messages);
            return called != null && closedSince(called, items) ? reminderOf(items, CLOSED_SINCE_CALL) : null;
        }
        return open ? reminderOf(items, CALL_OUT_OF_CONTEXT) : null;
    }

    private static String reminderOf(JsonArray items, String note) {
        var lines = new StringBuilder();
        for (var el : items) {
            var item = el.getAsJsonObject();
            var status = JsonArgs.optString(item, FIELD_STATUS, "pending");
            var text = "in_progress".equals(status)
                    ? JsonArgs.optString(item, FIELD_ACTIVE_FORM, "")
                    : JsonArgs.optString(item, FIELD_CONTENT, "");
            lines.append("- [").append(status.replace('_', ' ')).append("] ").append(text).append('\n');
        }
        return "\n" + REMINDER_HEADING + "\n" + note + lines;
    }

    private static @Nullable JsonArray latestCallItems(List<ChatMessage> messages) {
        for (var m : messages.reversed()) {
            var calls = m.toolCalls();
            if (calls == null || calls.isEmpty()) continue;
            var latest = latestCall(calls);
            if (latest != null) return callItems(latest);
        }
        return null;
    }

    /** {@code stored} is {@code called}, item for item, with at least one open item since marked completed. */
    private static boolean closedSince(JsonArray called, JsonArray stored) {
        if (called.size() != stored.size()) return false;
        boolean moved = false;
        for (int i = 0; i < stored.size(); i++) {
            if (!called.get(i).isJsonObject() || !stored.get(i).isJsonObject()) return false;
            var was = called.get(i).getAsJsonObject();
            var now = stored.get(i).getAsJsonObject();
            if (!Objects.equals(JsonArgs.optString(was, FIELD_CONTENT), JsonArgs.optString(now, FIELD_CONTENT))) {
                return false;
            }
            var before = JsonArgs.optString(was, FIELD_STATUS, "pending");
            var after = JsonArgs.optString(now, FIELD_STATUS, "pending");
            if (before.equals(after)) continue;
            if (!"completed".equals(after)) return false;
            moved = true;
        }
        return moved;
    }

    /**
     * {@link #STALE_NOTE} for the next model call, or null. It goes when the turn's latest {@code checklist} call
     * left an item open and a multiple of {@link #STALE_AFTER_ROUNDS} tool rounds have run since, counting
     * back from the end of {@code messages}. A list set before the latest user-role message, the turn's question
     * or the clock message after it, belongs to an earlier question, so it never prompts one; a request steered into
     * the turn ({@link SteerJoin#isSteered}) is part of it, so the count runs on past one.
     */
    public static @Nullable String staleNote(List<ChatMessage> messages) {
        int rounds = 0;
        for (var m : messages.reversed()) {
            if (MessageRole.USER.value.equals(m.role()) && !SteerJoin.isSteered(m)) return null;
            var calls = m.toolCalls();
            if (calls == null || calls.isEmpty()) continue;
            var latest = latestCall(calls);
            if (latest == null) {
                rounds++;
                continue;
            }
            var items = callItems(latest);
            boolean due = rounds > 0 && rounds % STALE_AFTER_ROUNDS == 0 && items != null && hasOpenItem(items);
            return due ? STALE_NOTE.formatted(rounds) : null;
        }
        return null;
    }

    private static @Nullable ToolCall latestCall(List<ToolCall> calls) {
        for (var call : calls.reversed()) {
            if (NAME.equals(call.function().name())) return call;
        }
        return null;
    }

    /** The items a call's arguments carry, or null when the model sent something the tool would refuse. */
    private static @Nullable JsonArray callItems(ToolCall call) {
        try {
            var args = JsonParser.parseString(call.function().arguments());
            if (!args.isJsonObject()) return null;
            var items = args.getAsJsonObject().get(SchemaKeys.ITEMS);
            return items != null && items.isJsonArray() ? items.getAsJsonArray() : null;
        } catch (JsonParseException _) {
            return null;
        }
    }

    public static boolean hasOpenItem(JsonArray items) {
        for (var el : items) {
            if (isOpen(el)) return true;
        }
        return false;
    }

    /** An item not yet completed. */
    public static boolean isOpen(JsonElement item) {
        return item.isJsonObject() && !"completed".equals(JsonArgs.optString(item.getAsJsonObject(), FIELD_STATUS, "pending"));
    }

    /**
     * Counted in messages a person sent, not time or all messages: one tool-heavy turn adds dozens of the latter.
     * A subagent's returning result is a user-role row too (it wakes the parent), tagged with a kind, and an inline
     * child's rows carry its run id; neither counts, or delegating four steps would erase a live list. A request the
     * operator steered into a turn has a kind too, and counts, but not a side conversation's answer they included,
     * which a steered one shows only in its metadata ({@link ConversationService#operatorWrote}).
     */
    private static boolean abandoned(Conversation conversation) {
        var updatedAt = conversation.checklistUpdatedAt;
        if (updatedAt == null) return true;
        List<Object[]> later = Tx.run(() -> JPA.em().createQuery("SELECT m.messageKind, m.metadata FROM Message m"
                        + " WHERE m.conversation.id = :c AND m.role = :role"
                        + " AND (m.messageKind IS NULL OR m.messageKind IN :steered)"
                        + " AND m.subagentRunId IS NULL AND m.createdAt > :since", Object[].class)
                .setParameter("c", conversation.id)
                .setParameter("role", MessageRole.USER.value)
                .setParameter("steered", List.of(ConversationQueue.SteerForm.REDIRECT.messageKind,
                        ConversationQueue.SteerForm.ASK.messageKind))
                .setParameter("since", updatedAt)
                .getResultList());
        return later.stream().filter(r -> ConversationService.operatorWrote((String) r[0], (String) r[1])).count()
                > ABANDONED_AFTER_USER_MESSAGES;
    }

    private static void forget(Conversation conversation) {
        conversation.checklist = null;
        conversation.checklistUpdatedAt = null;
        Tx.run(() -> {
            var managed = (Conversation) Conversation.findById(conversation.id);
            if (managed == null) return;
            managed.checklist = null;
            managed.checklistUpdatedAt = null;
            managed.save();
        });
    }

    private static boolean callInContext(List<ChatMessage> messages) {
        for (var m : messages) {
            var calls = m.toolCalls();
            if (calls == null) continue;
            for (var call : calls) {
                if (NAME.equals(call.function().name())) return true;
            }
        }
        return false;
    }

    /** Per-item validation result. {@code error} non-null short-circuits the loop. */
    private record ItemValidation(@Nullable String error, boolean inProgress) {
        static ItemValidation fail(String msg) { return new ItemValidation(msg, false); }
        static ItemValidation ok(boolean inProgress) { return new ItemValidation(null, inProgress); }
    }

    private static ItemValidation validateItem(JsonElement el, int i) {
        if (!el.isJsonObject()) {
            return ItemValidation.fail("Error: Item %d must be an object.".formatted(i));
        }
        var item = el.getAsJsonObject();
        String content = JsonArgs.optString(item, FIELD_CONTENT);
        if (content == null) return ItemValidation.fail("Error: Item %d is missing required field `content`.".formatted(i));
        String status = JsonArgs.optString(item, FIELD_STATUS);
        if (status == null) return ItemValidation.fail("Error: Item %d is missing required field `status`.".formatted(i));
        String activeForm = JsonArgs.optString(item, FIELD_ACTIVE_FORM);
        if (activeForm == null) return ItemValidation.fail("Error: Item %d is missing required field `activeForm`.".formatted(i));

        if (content.isBlank()) return ItemValidation.fail("Error: All items must have non-blank content.");
        if (activeForm.isBlank()) return ItemValidation.fail("Error: All items must have non-blank activeForm.");
        return ItemValidation.ok("in_progress".equals(status));
    }
}
