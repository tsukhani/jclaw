package tools;

import com.google.gson.Gson;
import com.google.gson.ToNumberPolicy;
import com.google.gson.reflect.TypeToken;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;
import utils.GsonHolder;

import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * JF-339: the transcript's record of a request to approve a coding run that edits JClaw's own files, and of what came
 * of it: a {@link MessageRole#SYSTEM} message of kind {@link #KIND} whose {@code metadata} carries the fields, updated
 * in place as the request moves on. The chat page draws it from {@code messageKind}, so a reload shows what the docked
 * prompt showed. {@code agents.MessageHydrator} leaves it out of the model's history: the tool result already tells the
 * model, and a system row inside a tool round would split the call from its result.
 *
 * <p>Only the message row is written, never the conversation's, whose count takes the row later: a turn's own
 * transaction can hold that row while a record is written from one of its tool calls' threads (JF-136).
 */
public final class JclawEditRecords {

    public static final String KIND = "self_edit_approval";
    /** Bus event: a record was written or changed. Payload: {@code conversationId}, {@code recordId} and its fields. */
    public static final String BUS_RECORD = "codingrun.jclawedit.record";

    public static final String PENDING = "pending";
    public static final String APPROVED = "approved";
    public static final String START_FAILED = "start_failed";
    public static final String DECLINED = "declined";
    public static final String LAPSED = "lapsed";
    public static final String NOT_ASKED = "not_asked";

    /** Why a request lapsed: its deadline passed, its turn ended, or JClaw restarted while it waited. */
    public static final String DEADLINE = "deadline";
    public static final String STOPPED = "stopped";
    public static final String RESTART = "restart";
    /**
     * Why a request was not asked: the conversation read outside content, no sandbox starts, the sandbox cannot confine
     * this run ({@link #FIELD_DETAIL} says why, in the operator's words), not the web chat, JClaw runs on Linux, JClaw
     * runs in DEV mode or JClaw's folder is not a git checkout.
     */
    public static final String OUTSIDE_CONTENT = "outside_content";
    public static final String SANDBOX = "sandbox";
    public static final String NOT_CONFINABLE = "not_confinable";
    public static final String NOT_WEB_CHAT = "not_web_chat";
    public static final String LINUX = "linux";
    public static final String DEV_MODE = "dev_mode";
    public static final String NOT_GIT_CHECKOUT = "not_git_checkout";

    static final String FIELD_STATE = "state";
    static final String FIELD_REASON = "reason";
    static final String FIELD_DETAIL = "detail";
    static final String FIELD_RUN_ID = "runId";
    static final String FIELD_ANSWERED_AT = "answeredAt";

    private static final String CATEGORY = SubagentSpawnTool.SUBAGENT_CHANNEL;
    private static final Type FIELDS = new TypeToken<LinkedHashMap<String, Object>>() {}.getType();
    /** Reads a run id back as the whole number it was written as, not as a double. */
    private static final Gson READ = GsonHolder.GSON.newBuilder()
            .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create();

    private JclawEditRecords() {}

    /**
     * Writes a record into {@code conversationId} at once, in a transaction of its own unless the caller holds one,
     * and announces it on the bus. Null when it could not be written, its conversation deleted meanwhile among the
     * causes: the request goes on without a record then.
     */
    public static @Nullable Long insert(long conversationId, Map<String, Object> fields) {
        Long id;
        try {
            id = Tx.run(() -> {
                var message = new Message();
                message.conversation = JPA.em().getReference(Conversation.class, conversationId);
                message.role = MessageRole.SYSTEM.value;
                message.content = line(fields);
                message.messageKind = KIND;
                message.metadata = GsonHolder.GSON.toJson(fields);
                message.save();
                ConversationService.countLater(conversationId);
                return message.id;
            });
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Could not record a request to edit JClaw's own files in conversation %d: %s"
                    .formatted(conversationId, e.getMessage()));
            return null;
        }
        publish(conversationId, id, fields);
        return id;
    }

    /** Puts {@code changes} into the record {@code recordId} and announces the result; nothing when it is gone. */
    public static void update(long conversationId, @Nullable Long recordId, Map<String, Object> changes) {
        if (recordId == null) return;
        Map<String, Object> fields;
        try {
            fields = Tx.run(() -> {
                Message message = Message.findById(recordId);
                if (message == null || !KIND.equals(message.messageKind)) return null;
                var merged = fieldsOf(message);
                merged.putAll(changes);
                message.metadata = GsonHolder.GSON.toJson(merged);
                message.content = line(merged);
                message.save();
                return merged;
            });
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Could not update the record %d of a request to edit JClaw's own files: %s"
                    .formatted(recordId, e.getMessage()));
            return;
        }
        if (fields != null) publish(conversationId, recordId, fields);
    }

    /** The fields of the record {@code recordId}, or null when there is none. */
    public static @Nullable Map<String, Object> read(long recordId) {
        return Tx.run(() -> Message.findById(recordId) instanceof Message m && KIND.equals(m.messageKind)
                ? fieldsOf(m) : null);
    }

    /**
     * Turns every {@link #PENDING} record but those in {@code live} into {@link #LAPSED} for {@link #RESTART}: a
     * restart drops the waiting requests with the calls behind them, and nothing else would move their records on.
     *
     * @return how many records it changed
     */
    public static int lapseAllPendingBut(Set<Long> live) {
        // The role narrows the scan to idx_message_role_created: system rows are few, and a boot waits on this.
        List<Message> pending = Tx.run(() -> Message.find("role = ?1 AND messageKind = ?2 AND metadata LIKE ?3",
                MessageRole.SYSTEM.value, KIND, "%\"" + FIELD_STATE + "\":\"" + PENDING + "\"%").fetch());
        int lapsed = 0;
        for (var message : pending) {
            if (live.contains(message.id)) continue;
            var conversationId = Tx.run(() -> Message.<Message>findById(message.id) instanceof Message m
                    ? m.conversation.id : null);
            if (conversationId == null) continue;
            update(conversationId, message.id, Map.of(FIELD_STATE, LAPSED, FIELD_REASON, RESTART));
            lapsed++;
        }
        return lapsed;
    }

    private static Map<String, Object> fieldsOf(Message message) {
        Map<String, Object> fields = message.metadata == null ? null : READ.fromJson(message.metadata, FIELDS);
        return fields == null ? new LinkedHashMap<>() : fields;
    }

    private static void publish(long conversationId, long recordId, Map<String, Object> fields) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("conversationId", conversationId);
        payload.put("recordId", recordId);
        payload.putAll(fields);
        NotificationBus.publishDetached(BUS_RECORD, payload);
    }

    /** The record in words, the row's {@code content}: what a search or an export shows of it. */
    static String line(Map<String, Object> fields) {
        var state = String.valueOf(fields.get(FIELD_STATE));
        var reason = String.valueOf(fields.get(FIELD_REASON));
        var subject = "a coding run that edits JClaw's own files";
        return switch (state) {
            case PENDING -> "Waiting for the operator to approve " + subject + ".";
            case APPROVED -> "The operator approved " + subject + ": subagent run " + runNumber(fields.get(FIELD_RUN_ID)) + ".";
            case START_FAILED -> "The operator approved " + subject + ", but it did not start: "
                    + fields.get(FIELD_DETAIL) + ".";
            case DECLINED -> "The operator declined " + subject + ".";
            case LAPSED -> switch (reason) {
                case RESTART -> "JClaw restarted before the operator answered a request for " + subject + ".";
                case STOPPED -> "The turn ended before the operator answered a request for " + subject + ".";
                default -> "The operator did not answer a request for " + subject + " in time.";
            };
            case NOT_ASKED -> "JClaw did not ask the operator to approve " + subject + ": " + switch (reason) {
                case OUTSIDE_CONTENT -> "the conversation has read outside content.";
                case SANDBOX -> "the coding-run sandbox cannot start on this computer.";
                case NOT_CONFINABLE -> "its sandbox cannot confine it: " + fields.get(FIELD_DETAIL) + ".";
                case LINUX -> "JClaw does not run one on Linux, where its sandbox has gaps.";
                case DEV_MODE -> "JClaw runs in DEV mode, which would load the run's edits before the operator read them.";
                case NOT_GIT_CHECKOUT -> "JClaw's folder is not a git checkout, so git cannot show what the run changed.";
                default -> "JClaw asks only in its web chat.";
            };
            default -> "A request for " + subject + ".";
        };
    }

    private static String runNumber(@Nullable Object runId) {
        return runId instanceof Number n ? String.valueOf(n.longValue()) : String.valueOf(runId);
    }
}
