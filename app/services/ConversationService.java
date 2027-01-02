package services;

import agents.BackgroundCompletion;
import agents.SideConversations;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Query;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.WhatsAppBinding;
import org.hibernate.engine.spi.SessionImplementor;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.transcription.PendingTranscripts;
import services.transcription.TranscriptionRouter;
import utils.AppClock;
import utils.GsonHolder;
import utils.JpqlFilter;
import utils.JsonArgs;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

public final class ConversationService {

    /** Ceiling on simultaneously-pinned conversations. See {@link #pin}. */
    public static final int MAX_PINNED = 10;

    /** JF-136: conversations marked as having read outside text since boot; never pruned, since an id is never reused. */
    private static final Set<Long> READ_OUTSIDE = ConcurrentHashMap.newKeySet();

    /**
     * Rows {@link #countLater} saw saved, by conversation, until {@link #takeUncounted} takes them for that
     * conversation's next {@link #countRows} or append.
     */
    private static final ConcurrentHashMap<Long, Integer> UNCOUNTED = new ConcurrentHashMap<>();

    /** Written by a clean stop that owed no count, so the next boot skips {@link #recountMessages} (JF-1087). */
    public static final String MESSAGE_COUNTS_SETTLED_KEY = "chat.messageCountsSettled";

    /** Guards every merge into and take from {@link #UNCOUNTED}, {@link #countsInFlight} and {@link #countsSealed}. */
    private static final Object COUNT_LOCK = new Object();

    /** {@link #takeUncounted} calls holding rows they took from {@link #UNCOUNTED} until their transaction ends. */
    private static int countsInFlight;

    /** Set once {@link #sealMessageCounts} found no count owed: from then on every merge deletes its marker. */
    private static boolean countsSealed;

    private static volatile boolean markFailsForTest;

    private ConversationService() {}

    /**
     * JCLAW-267: per-thread inline-subagent-run marker. When non-null, every
     * Message persisted via {@link #appendMessage} on the current (virtual)
     * thread is stamped with this id so the chat UI can fold the nested-turn
     * trace into a collapsible block. Set by
     * {@code SubagentAcpRunner} around its inline branch's
     * {@code AgentRunner} call; cleared in a finally so unrelated traffic
     * on the same carrier thread never inherits a stale marker.
     *
     * <p>Plain {@link ThreadLocal} (not {@link ScopedValue}) so virtual threads
     * spawned by the inline run inherit nothing — the inline marker only
     * applies to messages the parent's spawn thread persists, and AgentRunner
     * runs everything on the calling thread anyway (its internal VTs are for
     * outbound LLM HTTP, not message persistence).
     */
    private static final ThreadLocal<Long> INLINE_SUBAGENT_RUN_ID = new ThreadLocal<>();

    private static final String PARAM_VALUE = "value";

    /** {@link Message#messageKind} of the row a stopped turn leaves under its unanswered request. */
    public static final String MESSAGE_KIND_STOP_MARKER = "stop_marker";
    public static final String STOP_MARKER_CONTENT = "(Stopped by the user before replying.)";
    /** What follows the text a web turn had streamed on its stop marker, so the next turn's model reads it as cut off. */
    public static final String STOPPED_REPLY_NOTE = "(Stopped by the user before finishing this reply.)";
    /**
     * The marker of a reply that a newer message of the same person's stopped on a channel: both are answered
     * together (JF-1821), and a model that reads {@link #STOP_MARKER_CONTENT} there leaves the first one out.
     */
    public static final String INTERRUPT_MARKER_CONTENT = "(The user's next message arrived before this one was answered.)";

    /**
     * Run {@code body} with {@link #INLINE_SUBAGENT_RUN_ID} bound to
     * {@code runId} so every {@link #appendMessage} call made on the current
     * thread stamps that id on the persisted Message. Always clears in a
     * finally — never leak the marker back to the caller.
     */
    public static <T> T withSubagentRunIdMarker(Long runId, Supplier<T> body) {
        var prev = INLINE_SUBAGENT_RUN_ID.get();
        INLINE_SUBAGENT_RUN_ID.set(runId);
        try {
            return body.get();
        } finally {
            if (prev == null) INLINE_SUBAGENT_RUN_ID.remove();
            else INLINE_SUBAGENT_RUN_ID.set(prev);
        }
    }

    public static Conversation findOrCreate(Agent agent, String channelType, String peerId) {
        return findOrCreate(agent, channelType, peerId, null);
    }

    /**
     * Chat-type-aware {@link #findOrCreate}. When a new row is created, its
     * {@link Conversation#chatType} is set to {@code chatType} (when non-null);
     * an existing row is returned unchanged — chat type is stamped once at
     * creation, never overwritten on subsequent turns. Telegram and WhatsApp
     * ingress pass a real value; every other caller delegates with {@code null}
     * via the 3-arg overload, leaving chatType null and behavior unchanged.
     *
     * @param agent       the owning agent
     * @param channelType the channel identifier
     * @param peerId      the channel-specific peer key
     * @param chatType    the channel's chat type, or null when it has none
     * @return the existing or newly-created conversation
     */
    public static Conversation findOrCreate(Agent agent, String channelType, String peerId, @Nullable String chatType) {
        var existing = Conversation.findByAgentChannelPeer(agent, channelType, peerId);
        if (existing != null) return existing;
        return create(agent, channelType, peerId, chatType);
    }

    /**
     * Read-only counterpart to {@link #findOrCreate}: return the existing
     * conversation for this {@code (agent, channelType, peerId)}, or
     * {@code null} when none exists yet. Lets callers detect first contact
     * (no row) without creating one.
     */
    public static Conversation find(Agent agent, String channelType, String peerId) {
        return Conversation.findByAgentChannelPeer(agent, channelType, peerId);
    }

    /**
     * Set both conversation-scoped override columns atomically (JCLAW-108).
     * Both non-null means "use these for this conversation's turns"; both
     * null clears the override and falls back to the agent's defaults.
     * Caller owns the transaction — this method assumes an active Tx so it
     * can piggy-back on {@code /model NAME}'s handler transaction without
     * a redundant Tx.run nesting. Switching models does not count as activity;
     * see {@link #applyWithoutTouchingActivity}.
     *
     * @param conversation the conversation whose override columns to set
     * @param provider     provider override, or null to clear
     * @param modelId      model-id override, or null to clear
     */
    public static void setModelOverride(Conversation conversation, @Nullable String provider,
                                        @Nullable String modelId) {
        applyWithoutTouchingActivity(conversation, JPA.em()
                .createQuery("UPDATE Conversation c SET c.modelProviderOverride = :provider, "
                        + "c.modelIdOverride = :modelId WHERE c.id = :id")
                .setParameter("provider", provider)
                .setParameter("modelId", modelId));
    }

    /** Clear the conversation-scoped override. See {@link #setModelOverride}. */
    public static void clearModelOverride(Conversation conversation) {
        setModelOverride(conversation, null, null);
    }

    /**
     * Clear every conversation's override naming {@code provider}'s {@code modelId}, as {@link #clearModelOverride}
     * does for one, and return their ids in id order. For a model leaving its provider's list: an override wins
     * whether or not its model is listed ({@link ModelOverrideResolver#configured}), so one left behind would keep
     * calling the removed model. Same transaction contract as {@link #setModelOverride}.
     */
    public static List<Long> clearModelOverridesNaming(String provider, String modelId) {
        return clearModelOverridesWhere("c.modelProviderOverride = :provider AND c.modelIdOverride = :modelId",
                Map.of("provider", provider, "modelId", modelId));
    }

    /**
     * Clear every conversation's override naming any model on {@code provider}, as {@link #clearModelOverridesNaming}
     * does for one model, and return their ids in id order. For a provider that is gone. Same transaction contract as
     * {@link #setModelOverride}.
     */
    public static List<Long> clearModelOverridesOn(String provider) {
        return clearModelOverridesWhere("c.modelProviderOverride = :provider", Map.of("provider", provider));
    }

    @SuppressWarnings("java:S2077") // both callers pass a constant predicate; every value is bound
    private static List<Long> clearModelOverridesWhere(String where, Map<String, String> params) {
        var em = JPA.em();
        var select = em.createQuery("SELECT c.id FROM Conversation c WHERE " + where + " ORDER BY c.id", Long.class);
        params.forEach(select::setParameter);
        var ids = select.getResultList();
        if (!ids.isEmpty()) {
            em.createQuery("UPDATE Conversation c SET c.modelProviderOverride = null, c.modelIdOverride = null "
                    + "WHERE c.id IN :ids").setParameter("ids", ids).executeUpdate();
        }
        return ids;
    }

    /**
     * Set or clear the conversation-scoped thinking override (JCLAW-1196). Same transaction
     * contract as {@link #setModelOverride}; does not count as activity.
     *
     * @param mode {@link Conversation#THINKING_OFF}, an effort level, or null to clear
     */
    public static void setThinkingOverride(Conversation conversation, @Nullable String mode) {
        applyWithoutTouchingActivity(conversation, JPA.em()
                .createQuery("UPDATE Conversation c SET c.thinkingModeOverride = :mode WHERE c.id = :id")
                .setParameter("mode", mode));
    }

    /**
     * Why {@code mode} cannot be a thinking override for the model {@code provider}/{@code modelId}
     * resolves to, or null when it can. {@link Conversation#THINKING_OFF} is always allowed; a
     * level must be one the model advertises.
     */
    public static @Nullable String thinkingOverrideRejection(@Nullable String provider, @Nullable String modelId,
                                                             String mode) {
        return thinkingOverrideRejection(provider, provider, modelId, mode);
    }

    /** {@link #thinkingOverrideRejection(String, String, String)}, naming the provider {@code providerShown}. */
    public static @Nullable String thinkingOverrideRejection(@Nullable String provider, @Nullable String providerShown,
                                                             @Nullable String modelId, String mode) {
        if (Conversation.THINKING_OFF.equals(mode)) return null;
        if (!ModelRouter.PROVIDER.equals(provider) && (provider == null || ProviderRegistry.get(provider) == null)) {
            return "Provider '" + providerShown + "' is not configured.";
        }
        var model = ModelRouter.findModel(provider, modelId);
        if (model.isEmpty()) return "Provider '" + providerShown + "' has no model with id '" + modelId + "'.";
        if (!model.orElseThrow().supportsThinking()) return "Model '" + modelId + "' does not support thinking.";
        var levels = model.orElseThrow().effectiveThinkingLevels();
        if (!levels.contains(mode)) {
            return "Model '" + modelId + "' advertises thinking levels " + levels + ", not '" + mode + "'.";
        }
        return null;
    }

    /**
     * JF-136: record that outside text entered the conversation, in one of the cases the Persona files rule of
     * {@code docs/agents/trust.md} lists. A bulk update, so it does not count as activity, and once set it stays: an
     * agent edit to a persona file in this conversation then waits for the operator.
     */
    public static void markReadOutsideContent(Long conversationId) {
        noteReadOutsideContent(conversationId);
        persistReadOutsideContent(conversationId);
    }

    /**
     * Records the mark in memory only, for a tool call running on its own thread: its transaction would wait on the
     * conversation row the turn's transaction holds. The turn then writes it with {@link #persistReadOutsideContent}.
     */
    public static void noteReadOutsideContent(Long conversationId) {
        READ_OUTSIDE.add(conversationId);
    }

    /**
     * Turns the Queue panel's Always interrupt on or off for {@code conversationId} (JF-689), with an update of that
     * column alone, so no other change to the row is lost.
     *
     * @return whether the conversation exists
     */
    public static boolean setAlwaysInterrupt(Long conversationId, boolean on) {
        return Tx.run(() -> JPA.em().createQuery("UPDATE Conversation c SET c.alwaysInterrupt = :on WHERE c.id = :id")
                .setParameter("on", on).setParameter("id", conversationId).executeUpdate() > 0);
    }

    /**
     * Sets Telegram's {@code /interrupt} for {@code conversationId} (JF-1399), with an update of that column alone, as
     * {@link #setAlwaysInterrupt} does.
     *
     * @return whether the conversation exists
     */
    public static boolean setNewMessageInterrupts(Long conversationId, boolean on) {
        return Tx.run(() -> JPA.em()
                .createQuery("UPDATE Conversation c SET c.newMessageInterrupts = :on WHERE c.id = :id")
                .setParameter("on", on).setParameter("id", conversationId).executeUpdate() > 0);
    }

    /**
     * Whether a new message on {@code conversation} stops a running turn that answers its own sender: a Telegram
     * conversation's {@code /interrupt} (JF-1399) or a Slack one's {@code !interrupt} (JF-1403), on unless turned off,
     * and on WhatsApp the setting of the agent's connection, off unless turned on (JF-1823). Every other channel's
     * messages wait in line, web chat's Always interrupt aside, which stops whatever runs.
     */
    public static boolean newMessageInterrupts(Conversation conversation) {
        if (ChannelType.WHATSAPP.value.equals(conversation.channelType)) {
            return whatsAppInterrupts(conversation.agent);
        }
        return (ChannelType.TELEGRAM.value.equals(conversation.channelType)
                || ChannelType.SLACK.value.equals(conversation.channelType))
                && !Boolean.FALSE.equals(conversation.newMessageInterrupts);
    }

    /** Whether new messages interrupt on {@code agent}'s WhatsApp connection; not when it has none. */
    public static boolean whatsAppInterrupts(Agent agent) {
        return Tx.run(() -> {
            var binding = WhatsAppBinding.findByAgent(agent);
            return binding != null && binding.newMessageInterrupts;
        });
    }

    /**
     * Writes a mark {@link #noteReadOutsideContent} recorded; call it on the turn's own thread. Repeated on purpose,
     * so a mark whose transaction rolled back is written again by the next batch.
     */
    public static void persistReadOutsideContent(Long conversationId) {
        if (!READ_OUTSIDE.contains(conversationId)) return;
        Tx.run(() -> JPA.em().createQuery("UPDATE Conversation c SET c.readOutsideContent = true"
                        + " WHERE c.id = :id AND c.readOutsideContent = false")
                .setParameter("id", conversationId).executeUpdate());
    }

    /** Whether the conversation has read outside text: a mark counts here at once, before its transaction commits. */
    public static boolean hasReadOutsideContent(Long conversationId) {
        if (READ_OUTSIDE.contains(conversationId)) return true;
        return Tx.run(() -> {
            var flags = JPA.em().createQuery("SELECT c.readOutsideContent FROM Conversation c WHERE c.id = :id",
                    Boolean.class).setParameter("id", conversationId).getResultList();
            // A conversation that is gone is no place to trust an edit from.
            return flags.isEmpty() || flags.getFirst();
        });
    }

    /**
     * Run a bound {@code UPDATE Conversation} that must not count as activity,
     * then re-sync the managed entity.
     *
     * <p>Naming, starring, pinning and switching the model are operator
     * annotations, not activity, but the list renders and sorts by
     * {@code updatedAt} as "Last Activity". {@code save()} would stamp it through
     * the inherited {@link models.TimestampedModel} {@code @PreUpdate}; a bulk
     * JPQL update bypasses that callback.
     *
     * <p>The caller must not also assign the field: a dirty managed field is
     * flushed at commit as a second UPDATE and stamps {@code updatedAt} after
     * all. The {@code refresh} keeps a same-transaction re-read — {@code /model}'s
     * handler, the service tests — from seeing the stale pre-write value.
     */
    private static void applyWithoutTouchingActivity(Conversation conversation, Query update) {
        update.setParameter("id", conversation.id).executeUpdate();
        JPA.em().refresh(conversation);
    }

    /**
     * Overwrite the conversation's display name. Writes {@link Conversation#preview}
     * itself rather than a parallel title column, so every surface that reads it
     * shows the rename with no per-surface fallback.
     *
     * <p>{@code name} must be non-blank and within the column's 100-character
     * cap; the caller validates both, because a silent truncate here would hide
     * the mismatch from the operator who typed it.
     */
    public static void rename(Conversation conversation, String name) {
        applyWithoutTouchingActivity(conversation, JPA.em()
                .createQuery("UPDATE Conversation c SET c.preview = :value WHERE c.id = :id")
                .setParameter(PARAM_VALUE, name));
    }

    /** Set or clear the favorite marker. Idempotent. */
    public static void setStarred(Conversation conversation, boolean starred) {
        applyWithoutTouchingActivity(conversation, JPA.em()
                .createQuery("UPDATE Conversation c SET c.starred = :value WHERE c.id = :id")
                .setParameter(PARAM_VALUE, starred));
    }

    /**
     * Pin the conversation, refusing once {@link #MAX_PINNED} are already pinned.
     * Refusing rather than evicting the oldest pin: silently unpinning something
     * the operator chose is the more surprising of the two failures.
     *
     * @return false when the cap is already reached and this conversation is not
     *         itself pinned; true when the pin landed (including a no-op re-pin)
     */
    public static boolean pin(Conversation conversation) {
        if (conversation.pinned) return true;
        if (countPinned() >= MAX_PINNED) return false;
        setPinned(conversation, true);
        return true;
    }

    /** Unpin the conversation. Idempotent. */
    public static void unpin(Conversation conversation) {
        setPinned(conversation, false);
    }

    private static void setPinned(Conversation conversation, boolean pinned) {
        applyWithoutTouchingActivity(conversation, JPA.em()
                .createQuery("UPDATE Conversation c SET c.pinned = :value WHERE c.id = :id")
                .setParameter(PARAM_VALUE, pinned));
    }

    /** Number of pinned top-level conversations, i.e. what {@link #MAX_PINNED} caps. */
    public static long countPinned() {
        return Conversation.count("pinned = true AND parentConversation IS NULL");
    }

    private static final String NO_PARENT = ".parentConversation IS NULL AND NOT EXISTS (SELECT 1 FROM SubagentRun sr WHERE "
            + "sr.childConversation = ";
    private static final String NO_PARENT_RUN = " AND sr.parentConversation IS NULL)";

    /**
     * JPQL predicate over alias {@code c}: a conversation the lists show. A subagent's child is
     * out either way — started from a chat it names its parent, started by a task fire its run
     * names no conversation.
     */
    public static final String TOP_LEVEL = "c" + NO_PARENT + "c" + NO_PARENT_RUN;

    /** {@link #TOP_LEVEL} over conversation alias {@code alias}. */
    public static String topLevel(String alias) {
        return alias + NO_PARENT + alias + NO_PARENT_RUN;
    }

    /** Whether the conversation is one {@link #TOP_LEVEL} admits; false for a missing id. */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    public static boolean isTopLevel(Long conversationId) {
        return JPA.em().createQuery("SELECT COUNT(c) FROM Conversation c WHERE c.id = :id AND " + TOP_LEVEL, Long.class)
                .setParameter("id", conversationId)
                .getSingleResult() > 0;
    }

    public static Conversation create(@Nullable Agent agent, String channelType, @Nullable String peerId) {
        return create(agent, channelType, peerId, null);
    }

    /**
     * Chat-type-aware {@link #create}. Sets {@link Conversation#chatType} only
     * when {@code chatType} is non-null, so callers
     * without a chat type leave the column null.
     *
     * @param agent       the owning agent
     * @param channelType the channel identifier
     * @param peerId      the channel-specific peer key
     * @param chatType    the channel's chat type, or null
     * @return the newly-created conversation
     */
    public static Conversation create(@Nullable Agent agent, String channelType, @Nullable String peerId, @Nullable String chatType) {
        var convo = new Conversation();
        convo.agent = agent;
        convo.channelType = channelType;
        convo.peerId = peerId;
        if (chatType != null) convo.chatType = chatType;
        convo.save();

        EventLogger.info("agent", Agent.nameOf(agent), channelType,
                "New conversation created (agent: %s, peer: %s)"
                        .formatted(Agent.nameOf(agent), peerId != null ? peerId : "none"));
        return convo;
    }

    public static Message appendMessage(Conversation conversation, MessageRole role, String content,
                                         @Nullable String toolCalls, @Nullable String toolResults, @Nullable String usageJson) {
        return appendMessage(conversation, role, content, toolCalls, toolResults, usageJson, null);
    }

    public static Message appendMessage(Conversation conversation, MessageRole role, @Nullable String content,
                                         @Nullable String toolCalls, @Nullable String toolResults, @Nullable String usageJson,
                                         @Nullable String reasoning) {
        return appendMessage(conversation, role, content, toolCalls, toolResults, usageJson, reasoning, null);
    }

    private static Message appendMessage(Conversation conversation, MessageRole role, @Nullable String content,
                                          @Nullable String toolCalls, @Nullable String toolResults,
                                          @Nullable String usageJson, @Nullable String reasoning,
                                          @Nullable Instant receivedAt) {
        var msg = unsaved(role, content, toolCalls, toolResults, usageJson, reasoning);
        msg.receivedAt = receivedAt;
        return append(conversation, msg);
    }

    /** A row for {@link #append}: set every other column first, since a second save writes and indexes it again. */
    private static Message unsaved(MessageRole role, @Nullable String content, @Nullable String toolCalls,
                                   @Nullable String toolResults, @Nullable String usageJson, @Nullable String reasoning) {
        var msg = new Message();
        msg.role = role.value;
        msg.content = content;
        msg.toolCalls = toolCalls;
        msg.toolResults = toolResults;
        msg.usageJson = usageJson;
        msg.reasoning = reasoning;
        return msg;
    }

    /**
     * Save {@code msg}, filled in but for its conversation, as {@code conversation}'s newest row.
     *
     * @throws ConversationDeletedException when the conversation is gone; nothing was saved then
     */
    private static Message append(Conversation conversation, Message msg) {
        return append(conversation, msg, null);
    }

    /** {@link #append(Conversation, Message)}'s row id; null when the conversation is gone. */
    private static @Nullable Long appendUnlessDeleted(Conversation conversation, Message msg) {
        try {
            return append(conversation, msg).id;
        } catch (ConversationDeletedException _) {
            return null;
        }
    }

    /** {@link #append(Conversation, Message)}, a first preview taken from {@code previewWords} when non-null. */
    private static Message append(Conversation conversation, Message msg, @Nullable String previewWords) {
        msg.conversation = conversation;
        // JCLAW-267: stamp the inline-subagent-run marker on every message
        // persisted during an inline-mode child run so the chat UI can fold
        // the nested-turn trace into a collapsible block. ThreadLocal is null
        // (cleared) for every other call path — top-level turns and
        // session-mode children alike.
        msg.subagentRunId = INLINE_SUBAGENT_RUN_ID.get();

        // Counted before it is saved: the count waits for a delete of the conversation and finds it gone, while H2 takes
        // a row under a conversation whose delete is not committed yet, and would keep it with none (JF-1831).
        var role = MessageRole.fromValue(msg.role);
        var content = role == MessageRole.USER ? operatorWords(msg) : msg.content;
        // Only user and final-assistant rows move the last activity: a tool round's rows leave updatedAt alone.
        if (role == MessageRole.USER || (role == MessageRole.ASSISTANT && content != null)) {
            var words = previewWords != null ? previewWords : content;
            var firstPreview = role == MessageRole.USER && words != null && conversation.preview == null
                    ? previewOf(words) : null;
            countActivity(conversation, firstPreview);
        } else {
            countRows(conversation, 1);
        }
        msg.save();
        return msg;
    }

    /**
     * Counts a row, with those {@link #countLater} left, moves the last activity, and sets {@code preview} when
     * non-null, in one UPDATE (JF-1098).
     */
    private static void countActivity(Conversation conversation, @Nullable String preview) {
        int by = withUncounted(conversation.id, 1);
        var now = AppClock.now();
        var update = JPA.em().createQuery("UPDATE Conversation c SET c.messageCount = c.messageCount + :by,"
                        + " c.updatedAt = :now" + (preview != null ? ", c.preview = :preview" : "")
                        + " WHERE c.id = :id")
                .setParameter("by", by).setParameter("now", now).setParameter("id", conversation.id);
        if (preview != null) update.setParameter("preview", preview);
        if (update.executeUpdate() == 0) throw new ConversationDeletedException(conversation.id);

        conversation.messageCount += by;
        conversation.updatedAt = now;
        if (preview != null) conversation.preview = preview;
        markWritten(conversation, preview != null);
    }

    /**
     * Records the copy's {@code updatedAt}, and its preview when {@code preview}, as written, so its later save does
     * not write them again. Only those: a field the caller set and has yet to save stays its to save, as a side's start
     * saves the fields it set after appending the exchange it continues, since {@code Conversation} has no bytecode
     * dirty tracking and no {@code CustomEntityDirtinessStrategy} is configured, either of which {@code postUpdate}
     * would clear.
     */
    private static void markWritten(Conversation conversation, boolean preview) {
        var entry = JPA.em().unwrap(SessionImplementor.class).getPersistenceContextInternal().getEntry(conversation);
        // A copy the persistence context does not hold, or holds read-only, is never dirty-checked.
        if (entry == null) return;
        var loaded = entry.getLoadedState();
        if (loaded == null) return;
        var persister = entry.getPersister();
        var state = loaded.clone();
        state[persister.findAttributeMapping("updatedAt").getStateArrayPosition()] = conversation.updatedAt;
        if (preview) state[persister.findAttributeMapping("preview").getStateArrayPosition()] = conversation.preview;
        entry.postUpdate(conversation, state, null);
    }

    /**
     * Saves {@code conversation} with its last activity now, as a subagent's announce moves it: a request or a reply
     * moves it in its append's own UPDATE. The count is no column a save writes, so a copy with nothing else changed
     * would save nothing.
     */
    public static void touch(Conversation conversation) {
        conversation.updatedAt = AppClock.now();
        conversation.save();
    }

    /** {@link #countRows(long, int)}, moving the count of the copy in memory by as much. */
    public static void countRows(Conversation conversation, int rows) {
        conversation.messageCount += countRows(conversation.id, rows);
    }

    /**
     * Moves {@code conversationId}'s stored message count by {@code rows}, negative for rows deleted, adding the rows
     * {@link #countLater} left for it: an update of that column alone, in the caller's transaction, so no copy of the
     * conversation, however old, writes another count over it. It takes the conversation's row lock.
     *
     * @return how far it moved the count: {@code rows} plus the rows {@link #countLater} left
     * @throws ConversationDeletedException when {@code rows} were added to a conversation that is gone: save them after
     *     this call, or let it roll them back
     */
    public static int countRows(long conversationId, int rows) {
        int by = withUncounted(conversationId, rows);
        if (by != 0) {
            int counted = JPA.em()
                    .createQuery("UPDATE Conversation c SET c.messageCount = c.messageCount + :by WHERE c.id = :id")
                    .setParameter("by", by).setParameter("id", conversationId).executeUpdate();
            if (counted == 0 && rows > 0) throw new ConversationDeletedException(conversationId);
        }
        return by;
    }

    /** {@code rows} plus the rows {@link #countLater} left for the conversation, taken by {@link #takeUncounted}. */
    private static int withUncounted(long conversationId, int rows) {
        // Every append comes through here, so it takes the lock only when there are rows to take.
        return UNCOUNTED.containsKey(conversationId) ? rows + takeUncounted(conversationId) : rows;
    }

    /**
     * Takes the rows {@link #countLater} left for {@code conversationId}, held in flight until the caller's transaction
     * ends and put back if it rolls back, so a stop meanwhile counts them as owed.
     */
    private static int takeUncounted(long conversationId) {
        synchronized (COUNT_LOCK) {
            var later = UNCOUNTED.remove(conversationId);
            if (later == null) return 0;
            // Counted before the registration: one that throws leaves the rows owed, so the next boot recounts them.
            countsInFlight++;
            Tx.afterCompletion(committed -> {
                synchronized (COUNT_LOCK) {
                    countsInFlight--;
                    if (!Boolean.TRUE.equals(committed)) mergeUncounted(conversationId, later);
                }
            });
            return later;
        }
    }

    /**
     * Counts a row saved into {@code conversationId} by a writer that must not wait on the conversation's row lock: a
     * turn's transaction can hold it while the writer runs on one of the turn's tool calls' threads (JF-136). The
     * conversation's next {@link #countRows}, or next row an append saves in it, adds the row, once the transaction
     * that saved it commits; call this inside that transaction. A restart before then leaves it to
     * {@link #recountMessages}.
     */
    public static void countLater(long conversationId) {
        Tx.afterCommit(() -> {
            synchronized (COUNT_LOCK) {
                mergeUncounted(conversationId, 1);
            }
        });
    }

    /**
     * Leaves {@code rows} to {@code conversationId}'s next {@link #countRows} or append. Caller holds
     * {@link #COUNT_LOCK}.
     */
    private static void mergeUncounted(long conversationId, int rows) {
        UNCOUNTED.merge(conversationId, rows, Integer::sum);
        if (!countsSealed) return;
        try {
            Tx.inOwnTransaction(() -> {
                if (markFailsForTest) throw new IllegalStateException("the mark was not deleted (test)");
                ConfigService.delete(MESSAGE_COUNTS_SETTLED_KEY);
            });
        } catch (RuntimeException e) {
            EventLogger.warn("system", "A message count is owed but the mark that the counts are settled was not "
                    + "removed, so the next start may skip its recount: " + EventLogger.rootCause(e));
        }
    }

    /**
     * A clean stop's last step: writes {@link #MESSAGE_COUNTS_SETTLED_KEY} when no count is owed, that is no row
     * {@link #countLater} left and no {@link #countRows} or append holding rows it took until its transaction ends, so
     * the next boot skips {@link #recountMessages}. With a count owed it writes nothing, and the next boot recounts.
     * One attempt, in a transaction of its own: a failure is logged, never thrown, and leaves the recount to the next
     * boot.
     */
    public static void sealMessageCounts() {
        seal(() -> ConfigService.set(MESSAGE_COUNTS_SETTLED_KEY, "true"));
    }

    /** Test seam: {@link #sealMessageCounts()} writing its marker with {@code writeMarker}, which a test makes fail. */
    public static void sealMessageCountsForTest(Runnable writeMarker) {
        seal(writeMarker);
    }

    private static void seal(Runnable writeMarker) {
        synchronized (COUNT_LOCK) {
            if (!UNCOUNTED.isEmpty() || countsInFlight > 0) return;
            // Before the write: one that throws may still have committed, and a later merge must delete that marker.
            countsSealed = true;
            try {
                Tx.inOwnTransaction(writeMarker);
            } catch (RuntimeException e) {
                EventLogger.warn("system", "The message counts were not marked settled, so the next start recounts "
                        + "them: " + EventLogger.rootCause(e));
            }
        }
    }

    /**
     * Whether the last stop marked the message counts settled, deleting whatever mark it left, in the caller's
     * transaction: the boot's recount job joins it there. Only {@code "true"} is settled.
     */
    public static boolean takeSettledMark() {
        return Tx.run(() -> {
            if (markFailsForTest) throw new IllegalStateException("the mark was not read (test)");
            var mark = ConfigService.get(MESSAGE_COUNTS_SETTLED_KEY);
            if (mark == null) return false;
            ConfigService.delete(MESSAGE_COUNTS_SETTLED_KEY);
            return "true".equals(mark);
        });
    }

    /**
     * Test seam: forget what a restart forgets of the message counts, the rows {@link #countLater} left, those held in
     * flight and the seal, and let the mark's reads and deletes work again.
     */
    public static void restartMessageCountsForTest() {
        synchronized (COUNT_LOCK) {
            UNCOUNTED.clear();
            countsInFlight = 0;
            countsSealed = false;
            markFailsForTest = false;
        }
    }

    /**
     * Test seam: whether the boot's read and delete of the settled mark, and the delete a merge after the seal makes,
     * throw, as when the database cannot be read or written. Process-wide, so it reaches a commit's own thread.
     */
    public static void failMarkOperationsForTest(boolean fail) {
        markFailsForTest = fail;
    }

    /** What {@link #recountMessages} did: the conversations whose count it checked, and how many of those it corrected. */
    public record MessageRecount(long checked, int corrected) {}

    /**
     * Sets each conversation's stored message count to its rows wherever the two differ, in the caller's transaction.
     *
     * @return every conversation checked, and the counts corrected: none once every count is right
     */
    public static MessageRecount recountMessages() {
        long checked = JPA.em().createQuery("SELECT COUNT(c) FROM Conversation c", Long.class).getSingleResult();
        int corrected = JPA.em().createQuery("UPDATE Conversation c SET c.messageCount = "
                        + "(SELECT COUNT(m) FROM Message m WHERE m.conversation = c) "
                        + "WHERE c.messageCount <> (SELECT COUNT(m) FROM Message m WHERE m.conversation = c)")
                .executeUpdate();
        return new MessageRecount(checked, corrected);
    }

    /**
     * The listing's {@code side} filter as a JPQL clause to append (JF-233): {@code TRUE} keeps only side conversations,
     * {@code FALSE} leaves them out, and null, no constraint, adds nothing.
     */
    public static String sideClause(@Nullable Boolean side) {
        if (side == null) return "";
        return side ? " AND c.sideOfId IS NOT NULL" : " AND c.sideOfId IS NULL";
    }

    /** {@code text} as a conversation's title: the whole of it, or its start and "..." past the column's 100 characters. */
    public static String previewOf(String text) {
        // Budget is the @Column(length=100) cap on Conversation.preview, not
        // the input length — so truncate to 97 and reserve 3 chars for the
        // ellipsis marker so the UI can show "real prompt was longer."
        return text.length() <= 100 ? text : text.substring(0, 97) + "...";
    }

    public static Message appendUserMessage(Conversation conversation, String content) {
        return appendMessage(conversation, MessageRole.USER, content, null, null, null);
    }

    /**
     * A request the operator steered into a running turn (JF-205 D15): what the model is sent, the Ask's framing
     * included, so the next turn's prompt begins as this turn's did, with its form as the kind and the operator's own
     * words under {@code text} in its metadata, which the transcript shows. A request that waited with a kind of its own
     * keeps that kind's metadata instead, whose {@code text} is what its bubble shows: a side conversation's included
     * answer keeps its side and the answer alone, so the transcript shows it under both labels (JF-692).
     */
    public static Message appendSteeredMessage(Conversation conversation, ConversationQueue.Steered steered) {
        var msg = new Message();
        msg.role = MessageRole.USER.value;
        msg.content = steered.form().content(steered.text());
        msg.receivedAt = steered.queuedAt();
        msg.messageKind = steered.form().messageKind;
        var kind = steered.kind();
        msg.metadata = kind != null && kind.metadata() != null
                ? kind.metadata() : GsonHolder.GSON.toJson(Map.of("text", steered.text()));
        // The request as it waited: the row's content wraps an Ask in its framing, and an included answer's metadata
        // drops the line naming its side, which the preview of one sent as a request keeps.
        return append(conversation, msg, steered.text());
    }

    /**
     * The words the operator wrote in {@code m}: for their own steered words, the text its metadata keeps, since an
     * Ask's content is the framing the model was sent around them; else the row's content.
     */
    public static @Nullable String operatorWords(Message m) {
        return operatorWords(m.content, m.messageKind, m.metadata);
    }

    /** {@link #operatorWords(Message)} of a row read as its columns. */
    public static @Nullable String operatorWords(@Nullable String content, @Nullable String messageKind,
                                                 @Nullable String metadata) {
        var words = operatorWrote(messageKind, metadata) ? steeredWords(messageKind, metadata) : null;
        return words != null ? words : content;
    }

    /**
     * The text search indexes for a row (JF-919), which the save hook and a rebuild both read: for one steered into a
     * turn, the request as it waited, without the framing an Ask wrapped it in for the model, so a search matches the
     * words the transcript shows; else the row's content. A side conversation's answer steered in as an Ask reads as
     * a Redirect of it saves it, under the line naming its side.
     */
    public static @Nullable String searchText(@Nullable String content, @Nullable String messageKind,
                                              @Nullable String metadata) {
        var included = includedAnswer(messageKind, metadata);
        if (included == null) return operatorWords(content, messageKind, metadata);
        var answer = included.text();
        return ConversationQueue.SteerForm.ofKind(messageKind) == ConversationQueue.SteerForm.ASK && answer != null
                ? SideConversations.request(included.title(), answer) : content;
    }

    /**
     * The words a row steered into a turn keeps in its metadata, which its bubble shows: the operator's own, or a side
     * conversation's answer they included (JF-692); null for a row of another kind, or one whose metadata holds none.
     */
    public static @Nullable String steeredWords(@Nullable String messageKind, @Nullable String metadata) {
        if (ConversationQueue.SteerForm.ofKind(messageKind) == null) return null;
        var object = jsonObject(metadata);
        return object == null ? null : JsonArgs.optString(object, "text");
    }

    /**
     * Whether a USER row of {@code messageKind} holds words the operator wrote: a request, or one they steered into a
     * turn, but never a {@link #holdsSideAnswer side's answer} they included.
     */
    public static boolean operatorWrote(@Nullable String messageKind, @Nullable String metadata) {
        if (messageKind == null) return true;
        return ConversationQueue.SteerForm.ofKind(messageKind) != null && !holdsSideAnswer(messageKind, metadata);
    }

    /**
     * Whether a USER row of {@code messageKind} holds a side conversation's answer the operator included, queued or
     * steered into a turn (JF-692): the side's words, its tool and web output among them, though the operator sent
     * them. Steered, the row takes the steer's kind and keeps the side's id in its {@code metadata}.
     */
    public static boolean holdsSideAnswer(@Nullable String messageKind, @Nullable String metadata) {
        return SideConversations.MESSAGE_KIND_INCLUDED.equals(messageKind) || includedAnswer(messageKind, metadata) != null;
    }

    /**
     * A side conversation's answer the operator included (JF-692), as its row's metadata keeps it.
     *
     * @param text the answer alone, without the line naming the side; null when the metadata lost it
     */
    public record IncludedAnswer(long sideId, String title, @Nullable String text) {}

    /**
     * The side conversation's answer a USER row of {@code messageKind} holds, queued or steered into a turn (JF-692):
     * its metadata names the side by a numeric id. Null for any other row.
     */
    public static @Nullable IncludedAnswer includedAnswer(@Nullable String messageKind, @Nullable String metadata) {
        if (!SideConversations.MESSAGE_KIND_INCLUDED.equals(messageKind)
                && ConversationQueue.SteerForm.ofKind(messageKind) == null) {
            return null;
        }
        var object = jsonObject(metadata);
        if (object == null || !(object.get(SideConversations.INCLUDED_SIDE_ID) instanceof JsonPrimitive id
                && id.isNumber())) {
            return null;
        }
        var title = stringAt(object, "title");
        return new IncludedAnswer(id.getAsLong(), title != null ? title : "", stringAt(object, "text"));
    }

    private static @Nullable String stringAt(JsonObject object, String key) {
        return object.get(key) instanceof JsonPrimitive value && value.isString() ? value.getAsString() : null;
    }

    private static @Nullable JsonObject jsonObject(@Nullable String json) {
        if (json == null) return null;
        try {
            return JsonParser.parseString(json) instanceof JsonObject object ? object : null;
        } catch (JsonParseException _) {
            return null;
        }
    }

    /**
     * Persist a user message together with its attached files (JCLAW-25).
     * Each attachment's staged file gets moved to the conversation-keyed
     * final directory by {@link AttachmentService#finalizeAttachment} and a
     * {@link models.MessageAttachment} row is written against the new
     * message. A {@code VISION_ATTACHMENT_INGEST} event is emitted per image
     * attachment.
     *
     * @param conversation the conversation to append into
     * @param content      the user's message text
     * @param attachments  roundtripped verbatim from the upload response;
     *                     each entry's staged file is finalized against the
     *                     new message row
     * @return the persisted user message
     */
    public static Message appendUserMessage(Conversation conversation, String content,
                                             @Nullable List<AttachmentService.Input> attachments) {
        return appendUserMessage(conversation, content, attachments, null);
    }

    /**
     * {@link #appendUserMessage(Conversation, String, List)} for a message that waited in the queue.
     *
     * @param receivedAt when it arrived, which the chat's outline shows as its time; null for one saved as it arrived
     */
    public static Message appendUserMessage(Conversation conversation, String content,
                                             @Nullable List<AttachmentService.Input> attachments,
                                             @Nullable Instant receivedAt) {
        return appendUserMessage(conversation, content, attachments, receivedAt, null);
    }

    /**
     * {@link #appendUserMessage(Conversation, String, List, Instant)} for a request whose row carries {@code kind}, as a
     * side conversation's included answer does (JF-692); null for a plain one.
     */
    public static Message appendUserMessage(Conversation conversation, String content,
                                             @Nullable List<AttachmentService.Input> attachments,
                                             @Nullable Instant receivedAt, Message.@Nullable Kind kind) {
        var msg = new Message();
        msg.role = MessageRole.USER.value;
        msg.content = content;
        msg.receivedAt = receivedAt;
        if (kind != null) {
            msg.messageKind = kind.messageKind();
            msg.metadata = kind.metadata();
        }
        append(conversation, msg);
        if (attachments != null && !attachments.isEmpty()) {
            for (var input : attachments) {
                var att = AttachmentService.finalizeAttachment(conversation.agent, msg, input);
                if (att.isImage()) {
                    EventLogger.info("VISION_ATTACHMENT_INGEST",
                            conversation.agent.name, conversation.channelType,
                            "image=%s (%s, %d bytes)"
                                    .formatted(att.originalFilename, att.mimeType, att.sizeBytes));
                } else if (att.isAudio()) {
                    EventLogger.info("AUDIO_ATTACHMENT_INGEST",
                            conversation.agent.name, conversation.channelType,
                            "audio=%s (%s, %d bytes)"
                                    .formatted(att.originalFilename, att.mimeType, att.sizeBytes));
                    // JCLAW-165: dispatch transcription on a virtual thread the
                    // moment the audio row commits. The future is registered
                    // in PendingTranscripts so AgentRunner's text-only branch
                    // and the format-rejection retry path can await it on demand
                    // without blocking the prepared-data transaction.
                    if (conversation.agent.transcriptionEnabled) dispatchTranscription(att);
                }
            }
        }
        return msg;
    }

    public static Message appendAssistantMessage(Conversation conversation, @Nullable String content,
                                                   @Nullable String toolCalls) {
        return appendAssistantMessage(conversation, content, toolCalls, null, null);
    }

    public static Message appendAssistantMessage(Conversation conversation, String content,
                                                   String toolCalls, String usageJson) {
        return appendAssistantMessage(conversation, content, toolCalls, usageJson, null);
    }

    public static Message appendAssistantMessage(Conversation conversation, @Nullable String content,
                                                   @Nullable String toolCalls, @Nullable String usageJson, @Nullable String reasoning) {
        return appendAssistantMessage(conversation, content, toolCalls, usageJson, reasoning, false);
    }

    /**
     * JCLAW-291 overload: persist the assistant turn AND stamp
     * {@link Message#truncated} when the runner detected
     * {@code finish_reason=length / max_tokens} on a non-tool-call reply
     * (the empty-{@code toolCalls} truncation branch). The chat UI reads
     * the column and renders a "Reply was truncated by the model" marker.
     *
     * @param conversation the conversation to append into
     * @param content      assistant body text
     * @param toolCalls    JSON-encoded tool-call list, or {@code null}
     * @param usageJson    JSON-encoded token-usage record, or {@code null}
     * @param reasoning    model-reported reasoning trace, or {@code null}
     * @param truncated    true when the model hit {@code finish_reason=length}
     * @return the persisted assistant message
     */
    public static Message appendAssistantMessage(Conversation conversation, @Nullable String content,
                                                   @Nullable String toolCalls, @Nullable String usageJson, @Nullable String reasoning,
                                                   boolean truncated) {
        var msg = unsaved(MessageRole.ASSISTANT, content, toolCalls, null, usageJson, reasoning);
        msg.truncated = truncated;
        return append(conversation, msg);
    }

    /** One tool call's assistant row; {@code roundText} is what the model wrote in the round, on its first call only. */
    public static Message appendToolCallRow(Conversation conversation, @Nullable String content,
                                            @Nullable String toolCalls, @Nullable String roundText) {
        var msg = unsaved(MessageRole.ASSISTANT, content, toolCalls, null, null, null);
        msg.roundText = roundText;
        return append(conversation, msg);
    }

    public static Message appendToolResult(Conversation conversation, String toolCallId, String result) {
        return appendToolResult(conversation, toolCallId, result, null);
    }

    /**
     * JCLAW-170 overload: persist a tool-result row with an optional
     * structured JSON payload (e.g. web-search result list with favicons)
     * the UI renders as rich widgets.
     *
     * @param conversation   the conversation to append into
     * @param toolCallId     id correlating this result with the assistant
     *                       turn's {@code tool_calls} entry
     * @param result         plain-text result body the LLM sees next turn
     * @param structuredJson optional structured payload; {@code null} for
     *                       tools that don't produce structured output
     * @return the persisted tool-result message
     */
    public static Message appendToolResult(Conversation conversation, @Nullable String toolCallId,
                                            String result, @Nullable String structuredJson) {
        var msg = unsaved(MessageRole.TOOL, result, null, toolCallId, null, null);
        msg.toolResultStructured = structuredJson;
        return append(conversation, msg);
    }

    /**
     * JCLAW-165: kick off transcription for a freshly-finalized audio
     * attachment on a virtual thread. Registers a {@link CompletableFuture}
     * in {@link PendingTranscripts} so downstream branches in AgentRunner
     * can await on demand.
     *
     * <p>The thread starts once the caller's transaction commits, since it
     * saves the transcript on a row it cannot see before then. A rollback
     * resolves the future with {@code ""} and transcribes nothing. So nothing
     * may await the future inside the transaction that saved the attachment.
     *
     * <p>Failure handling is silent per AC: any throwable resolves the
     * future with the empty string {@code ""} and leaves
     * {@code MessageAttachment.transcript} NULL. Callers awaiting the
     * future treat empty-string as "could not transcribe" and substitute
     * the standard fallback note.
     *
     * <p>Restart resilience: in-flight VTs do not survive a JVM restart.
     * Per AC, no backfill — the row's transcript stays NULL and any
     * future read by a non-supportsAudio model on a later turn falls
     * through to the fallback note.
     */
    static void dispatchTranscription(MessageAttachment attachment) {
        var serviceOpt = TranscriptionRouter.configuredService();
        if (serviceOpt.isEmpty()) return;
        var service = serviceOpt.orElseThrow();
        var attId = attachment.id;
        if (attId == null) return; // attachment not yet persisted — shouldn't happen
        var future = new CompletableFuture<String>();
        PendingTranscripts.register(attId, future);
        Runnable transcription = () -> {
            String transcript;
            try {
                var result = service.transcribe(attachment);
                transcript = result == null ? "" : result;
            } catch (@SuppressWarnings("java:S1181") Throwable t) {
                // Top-level guard for background transcription VT — must never propagate (JNI/native errors included)
                EventLogger.warn("transcription",
                        "Transcription failed for attachment %d: %s"
                                .formatted(attId, t.getMessage()));
                transcript = "";
            }
            // Per AC: empty result means failure → leave transcript NULL.
            // Non-empty result is persisted, even if any branch never
            // awaited the future (history search + replay invariants).
            if (!transcript.isEmpty()) {
                final String finalTranscript = transcript;
                try {
                    Tx.run(() -> {
                        var fresh = (MessageAttachment) MessageAttachment.findById(attId);
                        if (fresh != null) {
                            fresh.transcript = finalTranscript;
                            fresh.save();
                        } else {
                            EventLogger.warn("transcription",
                                    "Transcript of attachment %d was not saved: the attachment no longer exists"
                                            .formatted(attId));
                        }
                    });
                } catch (@SuppressWarnings("java:S1181") Throwable t) {
                    // Background VT — DB persistence failure must not propagate
                    EventLogger.warn("transcription",
                            "Failed to persist transcript for attachment %d: %s"
                                    .formatted(attId, t.getMessage()));
                }
            }
            future.complete(transcript);
        };
        Tx.afterCompletion(committed -> {
            if (Boolean.TRUE.equals(committed)) Thread.ofVirtual().name("transcription-" + attId).start(transcription);
            else future.complete("");
        });
    }

    /**
     * Load recent messages for context window assembly, returned in chronological order.
     *
     * <p>Honors two independent watermarks, whichever is tighter wins:
     * <ul>
     *   <li>{@link Conversation#contextSince} — {@code /reset} (JCLAW-26).
     *       User-driven: when invoked, the LLM sees an empty slate on the
     *       next turn while history stays in the DB.</li>
     *   <li>{@link Conversation#compactionSince} — session compaction
     *       (JCLAW-38). Automatic: older turns have been summarized into a
     *       {@link models.SessionCompaction} row and the summary is
     *       injected into the system prompt in place of the raw messages.</li>
     * </ul>
     * The two are orthogonal — a user can {@code /reset} a compacted
     * conversation, or compaction can fire on a conversation that's
     * already had a reset — so the effective floor is {@code max(..)}.
     *
     * <p>Every row in the window is returned, whatever its {@code messageKind};
     * {@link agents.MessageHydrator} decides how each one reaches the model.
     */
    public static List<Message> loadRecentMessages(Conversation conversation) {
        var maxMessages = effectiveHistoryLimit(conversation);
        // findRecent returns DESC order; reversed() is the ASC view, without copying.
        return Message.findRecent(conversation, maxMessages, historyFloor(conversation)).reversed();
    }

    /**
     * {@link #loadRecentMessages} as a turn starting at {@code before} read them: the rows since are left out before the
     * limit counts, so a long turn running there pushes none of the earlier rows out. Null is no cut.
     */
    public static List<Message> loadRecentMessagesBefore(Conversation conversation, @Nullable Instant before) {
        if (before == null) return loadRecentMessages(conversation);
        return Message.findRecentBefore(conversation, effectiveHistoryLimit(conversation), historyFloor(conversation),
                before).reversed();
    }

    /**
     * The floor {@link #loadRecentMessages} loads from: the later of {@link Conversation#contextSince} and
     * {@link Conversation#compactionSince}, or null when neither is set.
     */
    public static @Nullable Instant historyFloor(Conversation conversation) {
        return latestOf(conversation.contextSince, conversation.compactionSince);
    }

    /** The rows {@link #loadRecentMessages} chooses from, every one since the floor, counted rather than loaded (JF-159). */
    public static long countSinceFloor(Conversation conversation) {
        var floor = historyFloor(conversation);
        return floor == null ? Message.count("conversation = ?1", conversation)
                : Message.count("conversation = ?1 AND createdAt >= ?2", conversation, floor);
    }

    /**
     * The instant before which none of {@code conversation}'s rows is loaded by {@link #loadRecentMessages}: the floor,
     * or the oldest row it loads when more rows since the floor exist than it loads. Null when it loads every row.
     */
    public static @Nullable Instant historyStart(Conversation conversation) {
        var floor = historyFloor(conversation);
        // Ordered as findRecent orders: a row strictly older than the oldest it loads is never loaded, whatever the tie order.
        List<Instant> edge = JPA.em().createQuery("SELECT m.createdAt FROM Message m WHERE m.conversation = :conversation"
                        + " AND m.createdAt >= :floor ORDER BY m.createdAt DESC, m.id DESC", Instant.class)
                .setParameter("conversation", conversation)
                .setParameter("floor", floor != null ? floor : Instant.EPOCH)
                .setFirstResult(Math.max(0, effectiveHistoryLimit(conversation) - 1))
                .setMaxResults(2)
                .getResultList();
        return edge.size() == 2 ? edge.getFirst() : floor;
    }

    /** The oldest {@code limit} rows since the floor, in chronological order: where a compaction starts (JF-159). */
    public static List<Message> loadOldestMessages(Conversation conversation, int limit) {
        return Message.findOldest(conversation, limit, historyFloor(conversation));
    }

    /**
     * Append the stop marker under the newest user request when no reply or marker follows it,
     * in its own transaction when none is active. The one write both stop paths use.
     *
     * <p>On a web conversation the marker keeps what the stopped turn had streamed and no row saved ({@code shown}):
     * its reply text, followed by {@link #STOPPED_REPLY_NOTE}, and its reasoning, so Chat shows the same row live and
     * after a reload (JF-217). Elsewhere it keeps none: Chat's stream is the only view known to show exactly what
     * streamed, and a WhatsApp customer sees none of it, so the next turn's model would take as said what was not.
     *
     * @return {@code true} when a marker was written
     */
    public static boolean appendStopMarkerIfUnanswered(Long conversationId, ConversationTurnStream.Unsaved shown) {
        return appendStopMarker(conversationId, shown, null) != null;
    }

    /**
     * {@link #appendStopMarkerIfUnanswered} that returns the marker's id, which an interrupted request is listed with
     * (JF-689); null when none was written.
     *
     * @param warning what the marker says when JClaw stops the turn as it goes down (JF-1766), in place of the user's
     *                stop; null for the user's
     */
    public static @Nullable Long appendStopMarker(Long conversationId, ConversationTurnStream.Unsaved shown,
                                                  @Nullable String warning) {
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            if (conversation == null || !isUnanswered(conversation)) return null;
            var kept = ChannelType.WEB.value.equals(conversation.channelType) ? shown : ConversationTurnStream.Unsaved.NONE;
            var reply = kept.reply().stripTrailing();
            var warned = warning == null ? null : RestartWarning.inChat(warning, shown);
            var bare = warned != null ? warned : STOP_MARKER_CONTENT;
            var note = warned != null ? warned : STOPPED_REPLY_NOTE;
            var msg = unsaved(MessageRole.ASSISTANT,
                    reply.isBlank() ? bare : closeOpenFence(reply) + "\n\n" + note,
                    null, null, null,
                    kept.reasoning().isBlank() ? null : kept.reasoning());
            msg.messageKind = MESSAGE_KIND_STOP_MARKER;
            if (warned != null) msg.metadata = CutOffSteps.toMetadata(shown.openCalls());
            return appendUnlessDeleted(conversation, msg);
        });
    }

    /**
     * {@link #appendStopMarker} for a reply the same person's next message stopped. It keeps the calls that were running,
     * since {@link UnansweredMessages} has the request answered after all.
     */
    static @Nullable Long appendInterruptMarker(Long conversationId, ConversationTurnStream.Unsaved shown) {
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            if (conversation == null || !isUnanswered(conversation)) return null;
            var msg = unsaved(MessageRole.ASSISTANT, INTERRUPT_MARKER_CONTENT, null, null, null, null);
            msg.messageKind = MESSAGE_KIND_STOP_MARKER;
            msg.metadata = CutOffSteps.toMetadata(shown.openCalls());
            return appendUnlessDeleted(conversation, msg);
        });
    }

    /**
     * A person's stop of a message that had just cut in, before it was saved: the request it cut in on is stopped too,
     * or their next message would have it answered after all.
     */
    static void stopInterrupted(Long conversationId) {
        Tx.run(() -> {
            Message newest = Message.find("conversation.id = ?1 ORDER BY createdAt DESC, id DESC", conversationId).first();
            if (newest == null || !UnansweredMessages.isInterruptMarker(newest)) return;
            newest.content = STOP_MARKER_CONTENT;
            newest.metadata = null;
            newest.save();
        });
    }

    /** Append a stop marker that says {@code content}, unless a reply or a marker follows the newest request. */
    static void appendStopMarker(Long conversationId, String content) {
        Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            if (conversation == null || !isUnanswered(conversation)) return;
            var msg = unsaved(MessageRole.ASSISTANT, content, null, null, null, null);
            msg.messageKind = MESSAGE_KIND_STOP_MARKER;
            appendUnlessDeleted(conversation, msg);
        });
    }

    /** A fence line as CommonMark reads one: up to three spaces, then three or more backticks or tildes. */
    private static final Pattern CODE_FENCE = Pattern.compile(" {0,3}(`{3,}+|~{3,}+)(.*)");

    /**
     * {@code text} with the code fence it leaves open closed, so the note after a reply stopped mid-fence renders, and
     * reads to the next turn's model, as prose rather than code. A fence closes only on its own character, at least as
     * long and with nothing after it; a backtick opener's info string holds no backtick.
     */
    private static String closeOpenFence(String text) {
        @Nullable String open = null;
        for (var line : text.split("\n", -1)) {
            var fence = CODE_FENCE.matcher(line);
            if (!fence.matches()) continue;
            var marker = fence.group(1);
            var rest = fence.group(2);
            if (open == null) {
                if (marker.charAt(0) != '`' || rest.indexOf('`') < 0) open = marker;
            } else if (marker.charAt(0) == open.charAt(0) && marker.length() >= open.length() && rest.isBlank()) {
                open = null;
            }
        }
        return open == null ? text : text + "\n" + open;
    }

    /**
     * Whether the newest top-level user row has neither a final reply nor a stop marker after it.
     * No row window: a stopped tool loop can put its request hundreds of rows back, and an inline
     * subagent's rows (its start row, its child's reply) never count as the parent's reply.
     */
    static boolean isUnanswered(Conversation conversation) {
        // A background notice no turn has taken is no request yet (JF-206): a stop landing once the turn saved its
        // reply would otherwise find the notice unanswered and write its marker under it.
        var held = BackgroundCompletion.untaken(conversation.id);
        List<Message> newest = Message.find(
                "conversation = ?1 AND role = ?2 AND subagentRunId IS NULL ORDER BY createdAt DESC, id DESC",
                conversation, MessageRole.USER.value).fetch(held.size() + 1);
        var newestRequest = newest.stream().filter(m -> !held.contains(m.id)).findFirst();
        if (newestRequest.isEmpty()) return false;
        Message request = newestRequest.orElseThrow();
        List<Message> closers = Message.find(
                "conversation = ?1 AND (createdAt > ?2 OR (createdAt = ?2 AND id > ?3))"
                        + " AND (messageKind = ?4 OR (role = ?5 AND subagentRunId IS NULL"
                        + " AND messageKind IS NULL AND toolCalls IS NULL))",
                conversation, request.createdAt, request.id, MESSAGE_KIND_STOP_MARKER,
                MessageRole.ASSISTANT.value).fetch();
        for (Message m : closers) {
            if (MESSAGE_KIND_STOP_MARKER.equals(m.messageKind)) return false;
            if (m.content != null && !m.content.isBlank()) return false;
        }
        return true;
    }

    /** Global history-limit fallback, also the default for the per-type key. */
    public static final String KEY_GLOBAL_MAX = "chat.maxContextMessages";
    /**
     * Rows loaded when {@code chat.maxContextMessages} is unset, and what a fresh install seeds.
     * Each tool call and tool result is a row, so the cap must hold many busy turns.
     */
    public static final int DEFAULT_HISTORY_LIMIT = 1000;
    /** Per-type override for GROUP-chat conversations (JCLAW-387 B4). */
    public static final String KEY_GROUP_LIMIT = "groupChat.historyLimit";
    /**
     * Per-type override for DM / private conversations (JCLAW-387 B4). Now
     * reachable: the persisted {@link Conversation#chatType} distinguishes a
     * plain DM from a plain group, which the composite {@code peerId} alone
     * could not.
     */
    public static final String KEY_DM_LIMIT = "dmHistoryLimit";

    /** Telegram {@code chat.type} for a one-on-one DM. */
    private static final String CHAT_TYPE_PRIVATE = "private";
    /** Telegram {@code chat.type} values that denote a multi-member group. */
    private static final String CHAT_TYPE_GROUP = "group";
    private static final String CHAT_TYPE_SUPERGROUP = "supergroup";

    /**
     * Resolve the effective history-load cap for {@code conversation} (JCLAW-387 B4).
     *
     * <p>The global {@code chat.maxContextMessages} (default {@value #DEFAULT_HISTORY_LIMIT}) is the baseline.
     * A GROUP-chat conversation may override it via {@code groupChat.historyLimit};
     * a DM / private conversation via {@code dmHistoryLimit}. Each per-type key
     * defaults to the resolved global value when its own key isn't set.
     *
     * <p><b>Chat-type resolution.</b> The persisted {@link Conversation} now
     * carries the inbound Telegram {@code chat.type} on {@link Conversation#chatType}
     * (stamped at creation by the Telegram ingress paths), so a plain DM and a
     * plain group are distinguishable on the row:
     * <ul>
     *   <li><b>Non-Telegram channels</b> (web, slack, …) → global. No per-type
     *       notion applies.</li>
     *   <li><b>Telegram, stored {@code chatType="private"}</b> → the DM limit.</li>
     *   <li><b>Telegram, stored {@code chatType="group"}/"supergroup"</b> → the
     *       GROUP limit.</li>
     *   <li><b>Telegram forum-topic conversations</b> — whose {@code peerId}
     *       carries the structural {@code ":topic:<threadId>"} suffix that
     *       JClaw's own keying ({@code AgentRunner.telegramConversationPeerId})
     *       writes for group/supergroup topic chats → GROUP limit. Retained as a
     *       secondary signal so legacy rows created before {@code chatType}
     *       existed still resolve a forum topic to the group cap.</li>
     *   <li><b>Telegram, no stored {@code chatType} and no {@code :topic:}
     *       suffix</b> (a legacy plain peerId) → global. A plain DM and a plain
     *       group can't be told apart on such a row, so it falls through to the
     *       global default rather than risk mis-classifying.</li>
     * </ul>
     *
     * @param conversation the conversation whose history cap to resolve
     * @return the effective max number of recent messages to load
     */
    public static int effectiveHistoryLimit(Conversation conversation) {
        var globalMax = ConfigService.getInt(KEY_GLOBAL_MAX, DEFAULT_HISTORY_LIMIT);
        var perTypeKey = perTypeHistoryKey(conversation);
        if (perTypeKey == null) return globalMax;
        return ConfigService.getInt(perTypeKey, globalMax);
    }

    /**
     * Pick the per-chat-type config key for {@code conversation}, or {@code null}
     * when chat type isn't cleanly derivable from the persisted row (so the
     * caller falls back to the global cap). See {@link #effectiveHistoryLimit}
     * for the full resolution contract.
     */
    private static @Nullable String perTypeHistoryKey(Conversation conversation) {
        if (!ChannelType.TELEGRAM.value.equals(conversation.channelType)) {
            return null; // non-Telegram: no per-type notion, use global
        }
        // Primary signal: the chat.type stamped at creation. Distinguishes a
        // plain DM from a plain group, which the peerId alone cannot.
        var stored = conversation.chatType;
        if (CHAT_TYPE_PRIVATE.equals(stored)) {
            return KEY_DM_LIMIT;
        }
        if (CHAT_TYPE_GROUP.equals(stored) || CHAT_TYPE_SUPERGROUP.equals(stored)) {
            return KEY_GROUP_LIMIT;
        }
        // Secondary signal for legacy rows created before chat_type existed: a
        // forum-topic peerId carries the ":topic:" suffix — an unambiguous group
        // marker — so resolve it to the group cap.
        var peerId = conversation.peerId;
        if (peerId != null && peerId.contains(":topic:")) {
            return KEY_GROUP_LIMIT;
        }
        // No stored chatType and no topic suffix: DM vs group not safely
        // distinguishable → global.
        return null;
    }

    private static Instant latestOf(Instant a, Instant b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }

    /** Play's {@code Model.findById} returns null for a missing row, so this can too
     *  (JCLAW-1160). */
    public static @Nullable Conversation findById(Long id) {
        return Conversation.findById(id);
    }

    /**
     * {@link #findById} under a write lock held until the transaction ends, so that a {@code /reset} and a summary being
     * stored each see what the other committed, and are dated in the order they commit (JF-1788). With the row already
     * loaded in this transaction, it takes the lock and keeps the in-memory copy.
     */
    public static @Nullable Conversation findByIdForUpdate(Long id) {
        // The id alone is locked first: a find that locks throws for a row deleted while its lock was waited for.
        var row = JPA.em().createQuery("SELECT c.id FROM Conversation c WHERE c.id = :id", Long.class).setParameter("id", id)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        return row.isEmpty() ? null : JPA.em().find(Conversation.class, id);
    }

    /**
     * The id of {@code conversationId}'s newest saved row, or null when it has none: a turn that saves no request, as a
     * notice's woken turn, takes its rows after it, whatever rows its notice was saved among (JF-1472).
     */
    public static @Nullable Long newestMessageId(Long conversationId) {
        return JPA.em().createQuery("SELECT MAX(m.id) FROM Message m WHERE m.conversation.id = :c", Long.class)
                .setParameter("c", conversationId).getSingleResult();
    }

    /** The id of the agent the conversation belongs to, or null when there is no such conversation. */
    public static @Nullable Long agentIdOf(Long conversationId) {
        var owners = JPA.em().createQuery("SELECT c.agent.id FROM Conversation c WHERE c.id = :id", Long.class)
                .setParameter("id", conversationId).getResultList();
        return owners.isEmpty() ? null : owners.getFirst();
    }

    /**
     * JCLAW-153: entity-lookup accessor for a single {@link Message} so
     * controllers route through the service layer instead of calling
     * {@code Message.findById(...)} raw. Thin passthrough relying on the
     * caller's ambient JPA transaction.
     */
    public static Message findMessageById(Long id) {
        return Message.findById(id);
    }

    /**
     * JCLAW-153: load and delete a single message inside its own transaction,
     * one row off its conversation's count.
     * The controller still loads the message (via {@link #findMessageById}) to
     * validate it belongs to the addressed conversation; this method owns the
     * delete transaction. A no-op when the id no longer resolves. Once it
     * commits, a side conversation's answer the row held, the parent keeping
     * no other copy, is offered for Include again (JF-955), so the caller must
     * hold no transaction, which would commit the delete only after that read.
     * Its attachments' files go once the delete commits, and with them the
     * copy a generated image's call saved for the model, unless that call's
     * result row, which names it, went first.
     */
    public static void deleteMessage(Long messageId) {
        var deleted = Tx.run(() -> {
            Message message = Message.findById(messageId);
            if (message == null) return null;
            var attachments = MessageAttachment.findByMessage(message);
            AttachmentService.deleteFilesAfterCommit(attachments);
            ToolImageDeletion.deleteCopiesForModelAfterCommit(attachments);
            var kept = message.conversation == null || message.messageKind == null ? null
                    : new KindedRow(message.conversation.id, new Message.Kind(message.messageKind, message.metadata));
            message.delete();
            if (message.conversation != null) countRows(message.conversation.id, -1);
            return kept;
        });
        if (deleted != null) SideConversations.takenOut(deleted.conversationId(), List.of(deleted.kind()));
    }

    private record KindedRow(long conversationId, Message.Kind kind) {}

    /**
     * Bulk-delete conversations (and their messages) by ID. Both single and
     * bulk delete routes use this to ensure consistent behavior. The
     * cross-subsystem cascade (subagent-child subtree, on-disk attachments,
     * cross-linked SubagentRun audit rows, external Lucene docs) lives in
     * {@link ConversationDeletionCascade}, mirroring {@link AgentDeletionCascade}.
     *
     * @param ids conversation ids to delete (children, SubagentRuns, and
     *            attached messages cascade automatically)
     * @return the number of conversations deleted
     */
    public static int deleteByIds(List<Long> ids) {
        return ConversationDeletionCascade.deleteByIds(ids);
    }

    /**
     * Resolve every conversation id matching the given filter (same predicates
     * the listing endpoint accepts), then delegate to {@link #deleteByIds} so
     * the cascade ordering and FK handling stay in one place. Every filter
     * argument may be {@code null}/blank to mean "no constraint on this
     * field"; passing them all as null deletes every conversation the
     * Conversations page's paged list would show: none pinned, and none
     * {@link #activeIds} names as the delete starts.
     *
     * <p>Two-step (resolve ids, then delete) rather than a single
     * filtered-DELETE because the cascade has to delete attachments and
     * messages first, and JPQL DELETE statements don't support sub-selects
     * across the conversation/message join in every dialect we run on.
     *
     * @param channel  channel constraint, or null/blank for any channel
     * @param agentId  agent constraint, or null for any agent
     * @param name     case-insensitive substring of the conversation
     *                 preview, or null/blank for any preview
     * @param peer     case-insensitive substring of the peer id, or
     *                 null/blank for any peer
     * @param starred  {@code TRUE} to delete only starred conversations, or
     *                 null for any
     * @param side     {@code TRUE} for side conversations only, {@code FALSE} for none of them, null for either
     * @param tags     the tags a conversation must all carry, or null for any
     * @param conversationIds already-resolved id set to intersect with (the
     *                 caller's {@code q} keyword search), or null for no such
     *                 constraint. An empty list means the keyword matched
     *                 nothing and deletes nothing — never everything.
     * @return the number of conversations deleted
     */
    public static int deleteByFilter(@Nullable String channel, @Nullable Long agentId,
                                     @Nullable String name, @Nullable String peer,
                                     @Nullable Boolean starred, @Nullable Boolean side,
                                     ConversationTags.@Nullable Filter tags, @Nullable List<Long> conversationIds) {
        // Resolved-but-empty is the dangerous case: `IN ()` is invalid JPQL, and
        // dropping the predicate instead would delete everything the other
        // filters match rather than the nothing the keyword actually selected.
        if (conversationIds != null && conversationIds.isEmpty()) return 0;
        if (tags != null && tags.matchesNothing()) return 0;
        var filter = new JpqlFilter()
                .eq("channelType", channel)
                .eq("agent.id", agentId)
                .like("LOWER(preview)", name != null && !name.isBlank() ? "%" + name.toLowerCase() + "%" : null)
                .like("LOWER(peerId)", peer != null && !peer.isBlank() ? "%" + peer.toLowerCase() + "%" : null)
                .eq("starred", starred);

        // Bulk-delete must mirror the listing endpoint's three exclusions, or
        // "Delete all N matching" destroys rows the operator never counted:
        // subagent children (invisible in the list, and their FKs back a
        // possibly-RUNNING SubagentRun), and pinned rows and active ones (each
        // shown in its own section, outside the paginated set the N came from).
        // Per-id deletes still reach all three — those are explicit, scoped
        // operator actions.
        var dynamicWhere = filter.toWhereClause();
        var baseWhere = TOP_LEVEL + " AND c.pinned = false" + sideClause(side);
        var fullWhere = dynamicWhere.isEmpty() ? baseWhere : baseWhere + " AND " + dynamicWhere;
        var named = new HashMap<String, Object>();
        if (tags != null) fullWhere = fullWhere + tags.clause(named);
        if (conversationIds != null) fullWhere = fullWhere + " AND c.id IN :ids";
        String jpql = "SELECT c.id FROM Conversation c WHERE " + fullWhere;
        var q = JPA.em().createQuery(jpql, Long.class);
        var params = filter.paramList();
        IntStream.range(0, params.size()).forEach(i -> q.setParameter(i + 1, params.get(i)));
        named.forEach(q::setParameter);
        if (conversationIds != null) q.setParameter("ids", conversationIds);
        // The delete is the operator's, whose list counts every agent's background work.
        var active = activeIds(null);
        var ids = q.getResultList().stream().filter(id -> !active.contains(id)).toList();
        return deleteByIds(ids);
    }

    /**
     * The conversations the Conversations page lists as running: a turn or a notice holds it ({@link
     * ConversationQueue#busyIds}), or background work it started or receives is going ({@link
     * BackgroundWork#goingByConversation}). Must run inside a JPA transaction.
     *
     * @param owner the agent whose background work alone counts, as {@link BackgroundWork#of} takes it
     */
    public static Set<Long> activeIds(@Nullable Long owner) {
        var ids = new HashSet<>(ConversationQueue.busyIds());
        ids.addAll(BackgroundWork.goingByConversation(owner).keySet());
        return ids;
    }

}
