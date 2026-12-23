package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.jspecify.annotations.Nullable;
import services.ConversationService;

import java.time.Instant;
import java.util.List;

@Entity
@Table(name = "conversation", indexes = {
        @Index(name = "idx_conversation_agent_channel_peer", columnList = "agent_id,channel_type,peer_id"),
        // Indexed where starred is not: the pinned section is fetched on every
        // conversations-page load, while the starred filter is opt-in.
        @Index(name = "idx_conversation_pinned", columnList = "pinned"),
        @Index(name = "idx_conversation_side_of", columnList = "side_of_id")
})
// An update writes only the columns it changed (JF-983, JF-1038). A turn's append saves this row while a compaction
// writes compaction_since, or a side's move or Include writes side_order or the Include mark, and a full update would
// put back the values the turn loaded: a lost compaction_since has the next turn summarize the chat again.
@DynamicUpdate
public class Conversation extends TimestampedModel {

    @ManyToOne(optional = false)
    @JoinColumn(name = "agent_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Agent agent;

    @Column(name = "channel_type", nullable = false)
    public String channelType;

    @Column(name = "peer_id")
    public String peerId;

    /**
     * Telegram {@code chat.type} ("private" / "group" / "supergroup") captured at
     * conversation-creation time (JCLAW-387 B4 follow-up). Null for non-Telegram
     * channels, for legacy rows created before this column existed, and for any
     * Telegram conversation whose creation site didn't pass a chat type. Lets
     * {@link services.ConversationService#effectiveHistoryLimit} resolve the
     * per-chat-type history cap for a plain DM vs group — which the composite
     * {@code peerId} alone can't disambiguate (a forum-topic suffix is the only
     * structural group marker on the peerId).
     */
    @Column(name = "chat_type")
    public String chatType;

    /**
     * Every row saved in this conversation, tool rounds and system rows included: the chat header's All saved messages,
     * kept here so the Conversations list sorts on it. Not updatable, so saving a copy loaded before another writer's
     * rows cannot write an older count back: {@code ConversationService} moves it in the database, with a JPQL update
     * in each append and in {@code countRows}, and {@code recountMessages} sets it to the rows at a boot whose last
     * stop did not mark the counts settled. A row given to {@code countLater} reaches it only with the conversation's
     * next such update, or that recount.
     */
    @Column(name = "message_count", nullable = false, updatable = false)
    public int messageCount = 0;

    @Column(length = 100)
    public String preview;

    /**
     * Operator-set favorite marker, surfaced as the {@code starred}
     * key in the conversation list's filter bar. Orthogonal to {@link #pinned} —
     * a conversation can be either, both, or neither.
     */
    @Column(nullable = false)
    @ColumnDefault("false")
    public boolean starred = false;

    /**
     * Operator-set pin. Pinned conversations render in their own
     * section above the paginated list and never appear inside it, so the cap in
     * {@link services.ConversationService#MAX_PINNED} is what keeps that section
     * a bounded header rather than a second unpaginated list.
     */
    @Column(nullable = false)
    @ColumnDefault("false")
    public boolean pinned = false;

    /**
     * JF-136: set once outside content entered this conversation, in a way the Persona files rule of
     * {@code docs/agents/trust.md} lists, and never cleared: the model reads the whole conversation, so an agent edit
     * to a persona file from here on waits for the operator. Not updatable: only {@code ConversationService}'s update
     * sets it, so saving a copy loaded earlier cannot write false back.
     */
    @Column(name = "read_outside_content", nullable = false, updatable = false)
    @ColumnDefault("false")
    public boolean readOutsideContent = false;

    /**
     * JF-689: the Queue panel's Always interrupt, for this web conversation only: each Chat send stops the running
     * reply and runs next, as Send now does. Not updatable: only {@code ConversationService.setAlwaysInterrupt} sets it,
     * so saving a copy loaded before a change in another tab cannot undo it.
     */
    @Column(name = "always_interrupt", nullable = false, updatable = false)
    @ColumnDefault("false")
    public boolean alwaysInterrupt = false;

    /**
     * JF-1399: on Telegram and Slack (JF-1403), whether a message that finds running a turn answering its own sender
     * stops that turn and runs next; {@code /interrupt} sets it. Null takes the default, on, so a conversation stored before the column
     * interrupts too. Web chat's counterpart is {@link #alwaysInterrupt}. Not updatable, as that one: only
     * {@code ConversationService.setNewMessageInterrupts} sets it.
     */
    @Column(name = "new_message_interrupts", updatable = false)
    public @Nullable Boolean newMessageInterrupts;

    /**
     * Streaming checkpoint (JCLAW-95). Set when the Telegram streaming sink
     * sends a placeholder message for this conversation; cleared when the
     * stream seals or errors. Non-null on startup means the prior JVM crashed
     * mid-stream — {@code TelegramStreamingRecoveryJob} edits the orphaned
     * placeholder with an interrupt note and clears the field.
     *
     * <p>Scoped to Conversation (not a separate entity) because the
     * per-binding model (one bot ↔ one agent, JCLAW-89) guarantees at
     * most one active stream per conversation row at any time.
     */
    @Column(name = "active_stream_message_id")
    public Integer activeStreamMessageId;

    /**
     * Companion to {@link #activeStreamMessageId}: the Telegram chat id the
     * placeholder lives in. Stored explicitly so the recovery job doesn't
     * have to re-derive it from the peerId column (in practice they're the
     * same value, but making the coupling explicit survives any future
     * peerId-semantics shift).
     */
    @Column(name = "active_stream_chat_id")
    public String activeStreamChatId;

    /**
     * Context watermark for {@code /reset} (JCLAW-26). When non-null,
     * {@link services.ConversationService#loadRecentMessages} excludes any
     * message whose {@code createdAt} predates this value — so the LLM sees
     * only post-reset history. Older messages remain in the DB (and remain
     * visible in the web sidebar) but stop being shipped to the model.
     *
     * <p>Cleared by no command: {@code /reset} overwrites with a fresh
     * {@code AppClock.now()}, {@code /new} creates a new row where this is
     * null by default, and history never un-resets.
     */
    @Column(name = "context_since")
    public Instant contextSince;

    /**
     * Context watermark for session compaction (JCLAW-38). When a turn
     * approaches the model's context window, {@code SessionCompactor}
     * summarizes the older Message rows into a {@link SessionCompaction}
     * row and bumps this timestamp to the {@code createdAt} of the first
     * kept (post-summary) message. {@link services.ConversationService#loadRecentMessages}
     * honors the max of {@link #contextSince} and this field, so
     * {@code /reset} (JCLAW-26) and compaction stack without overwriting
     * each other — the tighter of the two always wins.
     *
     * <p>Older Message rows remain in the DB and in the UI sidebar /
     * scrollback; only the LLM-facing view of history is truncated.
     */
    @Column(name = "compaction_since")
    public Instant compactionSince;

    /**
     * Conversation-scoped model override (JCLAW-108). When both
     * {@link #modelProviderOverride} and {@link #modelIdOverride} are
     * non-null, {@code agents.ModelResolver.resolveModelInfo} uses them in place of
     * the agent's default {@code modelProvider}/{@code modelId}. Either
     * both are set or both are null — a half-set override is undefined
     * behavior (see {@code ConversationService.setModelOverride} for the
     * atomic setter).
     *
     * <p>Null means "inherit from agent," which is also the default for
     * every conversation created before JCLAW-108 (no backfill). The
     * override is written by {@code /model NAME} and cleared by
     * {@code /model reset}; JCLAW-107's {@code /model} (no args) reads it
     * when displaying the current model.
     */
    @Column(name = "model_provider_override")
    public String modelProviderOverride;

    /** See {@link #modelProviderOverride}. */
    @Column(name = "model_id_override")
    public String modelIdOverride;

    /** {@link #thinkingModeOverride} value that turns reasoning off for the conversation. */
    public static final String THINKING_OFF = "off";

    /**
     * Conversation-scoped thinking override (JCLAW-1196): null inherits the agent's
     * {@code thinkingMode}, {@link #THINKING_OFF} turns reasoning off, anything else is an
     * effort level. Written by the web Think pill and {@code /think}; cleared by
     * {@code /think reset} or the composer's reset.
     */
    @Column(name = "thinking_mode_override")
    public String thinkingModeOverride;

    /**
     * Optional parent conversation (JCLAW-264). Set when this Conversation
     * belongs to a subagent spawned from another conversation; null for
     * top-level conversations, which is the default for every row created
     * before JCLAW-264. Subagent spawning logic lives in JCLAW-265 — this
     * column only carries the hierarchy.
     */
    @ManyToOne
    @JoinColumn(name = "parent_conversation_id")
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation parentConversation;

    /**
     * The conversation a {@code /side} started this one from (JF-233); null for every other conversation. A bare id
     * with no foreign key: deleting the parent leaves its sides, saved on their own (M1 D23).
     */
    @Column(name = "side_of_id")
    public Long sideOfId;

    /** The parent's title when the side started, which its banner names once the parent is deleted. */
    @Column(name = "side_of_title", length = 100)
    public String sideOfTitle;

    /** The last row the side copied from its parent (M1 D20): rows up to this id are inherited; null when none were. */
    @Column(name = "side_inherited_through")
    public Long sideInheritedThrough;

    /**
     * The side's answer its parent's Include last queued (JF-692 D22), so the Side list shows it included until the side
     * answers again; null until one was.
     */
    @Column(name = "side_included_through")
    public Long sideIncludedThrough;

    @Column(name = "side_included_at")
    public Instant sideIncludedAt;

    /** Its place in its parent's Side list once the operator reordered the list, 0 first (D19); null until then. */
    @Column(name = "side_order")
    public Integer sideOrder;

    /**
     * Inherited parent-conversation summary stamped at spawn time when the
     * parent calls {@code subagent_spawn} with {@code context="inherit"}
     * (JCLAW-268). Hard-capped at 8000 characters by the spawn path.
     * Re-injected into the child's system prompt on every turn by
     * {@link services.SessionCompactor#appendParentContextToPrompt} so the
     * child carries continuity with the parent's recent turns without having
     * to re-summarize each turn.
     *
     * <p>Null for fresh-mode spawns and every non-subagent conversation —
     * which is the default for every row created before JCLAW-268.
     */
    @Column(name = "parent_context", columnDefinition = "TEXT")
    public String parentContext;

    /**
     * The tool allow-list a subagent's conversation inherits, in {@code Task.enabledToolNames}'
     * format: the list of the fenced task whose fire it descends from. Every turn here is held
     * to it. Null, the usual case, leaves the agent's own tools.
     */
    @Column(name = "enabled_tool_names", columnDefinition = "TEXT")
    public String enabledToolNames;

    /** The run whose fire started this chat's tree (a fire's child and every chat below it copy it); null when no fire
     *  started it. A fire's guest-of-main ruling covers only its own tree ({@code DangerousActionGate.guestTurnOfMain}). */
    @Column(name = "fire_task_run_id")
    public @Nullable Long fireTaskRunId;

    /**
     * The agent's current list from its {@code checklist} tool, as a JSON array of
     * {@code {content, status, activeForm}}. Each successful call replaces it; {@code /reset} clears it,
     * and so does a turn that finds it abandoned; null when the agent has set none.
     */
    @Column(columnDefinition = "TEXT")
    public String checklist;

    /** When the call that stored {@link #checklist} ran; null with it. */
    @Column(name = "checklist_updated_at")
    public Instant checklistUpdatedAt;

    // Hibernate PersistentBag isn't Serializable, but JClaw never serializes
    // JPA entities off-heap (no session replication, no caching). The
    // Serializable on GenericModel is incidental — fields are JPA-tracked.
    @SuppressWarnings("java:S1948")
    @OneToMany(mappedBy = "conversation")
    @OrderBy("createdAt ASC")
    public List<Message> messages;

    /**
     * Resolve the current conversation for a (agent, channelType, peerId) tuple.
     * Returns the MOST RECENTLY CREATED row — critical for JCLAW-26's
     * {@code /new} where a freshly-created row for the same tuple must win
     * subsequent lookups over the prior row. Before JCLAW-26 there was at
     * most one row per tuple for non-web channels so ordering was moot; now
     * {@code /new} can produce multiple rows and we always want the newest.
     *
     * <p>Only a top-level row ({@link ConversationService#TOP_LEVEL}): a child chat copies its parent's channel and
     * peer, or a task fire's origin with no peer, so an {@code agent_spawn} callee's own messages there would
     * otherwise resume its hand-off chat (JF-1221).
     *
     * <p>Web reaches it from {@code ApiChatController}, for a send with no conversation and for a slash command on any
     * chat route; a streamed web turn with no conversation opens a new one instead
     * ({@code StreamingAgentRunner.resolveConversationAndAcquireQueue}).
     */
    public static Conversation findByAgentChannelPeer(Agent agent, String channelType, String peerId) {
        // A side shares its parent's channel and peer, and is no one's current conversation: the newest row would
        // otherwise make each /side the conversation a later message without an id lands in.
        if (peerId == null) {
            return Conversation.find("FROM Conversation c WHERE c.agent = ?1 AND c.channelType = ?2 AND c.peerId IS NULL"
                    + " AND c.sideOfId IS NULL AND " + ConversationService.TOP_LEVEL + " ORDER BY c.id DESC",
                    agent, channelType).first();
        }
        return Conversation.find("FROM Conversation c WHERE c.agent = ?1 AND c.channelType = ?2 AND c.peerId = ?3"
                + " AND c.sideOfId IS NULL AND " + ConversationService.TOP_LEVEL + " ORDER BY c.id DESC",
                agent, channelType, peerId).first();
    }

    public static List<Conversation> findByChannel(String channelType) {
        return findByChannel(channelType, 100);
    }

    public static List<Conversation> findByChannel(String channelType, int limit) {
        return Conversation.find("channelType = ?1 ORDER BY updatedAt DESC", channelType).fetch(limit);
    }
}
