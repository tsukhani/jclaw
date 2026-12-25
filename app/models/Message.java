package models;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostRemove;
import jakarta.persistence.PostUpdate;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.BatchSize;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.jspecify.annotations.Nullable;
import play.db.jpa.Model;
import services.ConversationService;
import services.search.LuceneIndexer;
import utils.AppClock;

import java.time.Instant;
import java.util.List;

@Entity
@Table(name = "message", indexes = {
        // H2 needs this one for the foreign key, and builds another if it is dropped (JF-901).
        @Index(name = "idx_message_conversation", columnList = "conversation_id"),
        @Index(name = "idx_message_conversation_created", columnList = "conversation_id,created_at"),
        // Each turn's newest-user-message lookup and the other reads by role read only that role's rows.
        @Index(name = "idx_message_conversation_role_created", columnList = "conversation_id,role,created_at"),
        @Index(name = "idx_message_subagent_run", columnList = "subagent_run_id"),
        // Covering index for TokenizerCalibrationJob's recurring scan:
        //   WHERE role = 'assistant' AND usageJson IS NOT NULL
        //         AND created_at > <since> ORDER BY created_at DESC
        // (role, created_at) narrows by the high-selectivity role column first
        // and then range-scans on created_at so LIMIT N short-circuits cleanly
        // without re-sorting. NULL filter on usage_json resolves per-row off
        // the index — fine at this row count, and partial indexes aren't
        // portable across H2 / Postgres / MySQL the way compound indexes are.
        @Index(name = "idx_message_role_created", columnList = "role,created_at")
})
public class Message extends Model {

    @ManyToOne(optional = false)
    @JoinColumn(name = "conversation_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation conversation;

    /**
     * JCLAW-267: marker for messages produced during an inline-mode subagent run.
     * Set on (a) the spawn-boundary start/end markers the parent emits around
     * the nested call, and (b) every Message AgentRunner persists while executing
     * the child run (threaded in via the ThreadLocal in
     * {@link services.ConversationService#withSubagentRunIdMarker}). The chat
     * UI folds runs of adjacent messages sharing this id into a single
     * collapsible block so the operator can read the parent log linearly.
     *
     * <p>Null for every non-inline-subagent message (the dominant case) — both
     * top-level turns and session-mode subagent children leave this column
     * empty. Session-mode children render as their own Conversation via the
     * Conversation FK; nested-turn folding doesn't apply.
     */
    @Column(name = "subagent_run_id")
    public Long subagentRunId;

    @Column(nullable = false)
    public String role;

    @Column(columnDefinition = "TEXT")
    public String content;

    @Column(name = "tool_calls", columnDefinition = "TEXT")
    public String toolCalls;

    @Column(name = "tool_results", columnDefinition = "TEXT")
    public String toolResults;

    /**
     * JCLAW-170: optional structured JSON payload for tool-result rows, keyed
     * off the {@code toolResults} tool_call_id. Rendered by the chat UI as
     * rich widgets (e.g. clickable search-result chips with favicons);
     * absent for tools that don't produce structured output. The LLM never
     * sees this column — it only rehydrates the plain-text {@link #content}.
     */
    @Column(name = "tool_result_structured", columnDefinition = "TEXT")
    public String toolResultStructured;

    /**
     * Streamed reasoning / extended-thinking text for assistant turns that
     * ran with thinking enabled. Persisted so the collapsible thinking
     * bubble renders the same content after a conversation reload as it did
     * during the live stream. Aggregated across every LLM round in the turn
     * to match the visible live bubble (see JCLAW-76 for the round-folding
     * behavior on the token counts). Null for user/tool rows and for
     * assistant turns that emitted no reasoning.
     */
    @Column(columnDefinition = "TEXT")
    public String reasoning;

    /**
     * The text the model wrote in the round whose first stored tool call this row is, so the chat can show it
     * beside that call once the turn has ended. Null on every other row. It is kept out of {@link #content}, which
     * the chat's reload and the model's history read as a reply, so the model never gets it back.
     */
    @Column(name = "round_text", columnDefinition = "TEXT")
    public String roundText;

    /**
     * JCLAW-270: discriminator for non-LLM-confusing system-role messages that
     * the chat UI should render as a structured card rather than as an opaque
     * system prompt. E.g. {@code "subagent_announce"} for async-spawn
     * completion announcements. Null for an ordinary row — the dominant case.
     *
     * <p>The chat view inspects this field and, when set, switches the message
     * to a kind-specific render path (the subagent announce card) instead of
     * the assistant-or-user bubble. The model reads a SYSTEM-role announce as
     * its own earlier reply ({@code agents.MessageHydrator}, JCLAW-1602).
     */
    @Column(name = "message_kind")
    public String messageKind;

    /**
     * JCLAW-270: kind-specific JSON payload for rows whose {@link #messageKind}
     * is set. For {@code "subagent_announce"} the payload carries
     * {@code {runId, label, status, reply, childConversationId}}. Frontend
     * parses this and renders the announce card; LLM history assembly ignores
     * the column. Null when {@link #messageKind} is null.
     */
    @Column(name = "metadata", columnDefinition = "TEXT")
    public String metadata;

    /** A row's {@link #messageKind} with its {@link #metadata}, carried to the row a waiting request becomes. */
    public record Kind(String messageKind, @Nullable String metadata) {}

    /** JSON-serialized usage metrics (tokens, cost, duration) from the LLM response. */
    @Column(name = "usage_json", columnDefinition = "TEXT")
    public String usageJson;

    /**
     * JCLAW-291: model output was cut off by the provider's max_tokens budget
     * (finish_reason = length / max_tokens). The chat UI renders a small
     * "Reply was truncated by the model" marker on these rows so the operator
     * does not mistake the cut-off text for a complete answer. Default false
     * for every other row — only the assistant turn that hit the cap and the
     * subagent_announce row that carries a truncated child reply ever flip it.
     */
    @Column(name = "truncated", nullable = false, columnDefinition = "BOOLEAN DEFAULT FALSE")
    public boolean truncated;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    /**
     * When a user message that waited in the queue arrived, its {@link PendingInbound} row's time: {@link #createdAt}
     * is when its turn ran and saved it. Null for a message saved as it arrived.
     */
    @Column(name = "received_at")
    public Instant receivedAt;

    /**
     * Files attached to this message (JCLAW-25). Populated on user turns that
     * arrived with uploads; {@code null}/empty for assistant and tool rows and
     * for user turns without attachments. Cascade deletes the rows and the
     * on-disk storage-path references fall out with them.
     */
    // Hibernate PersistentBag isn't Serializable, but JClaw never serializes
    // JPA entities off-heap (no session replication, no caching). The
    // Serializable on GenericModel is incidental — fields are JPA-tracked.
    @SuppressWarnings("java:S1948")
    // Hydration walks a whole history window and initializes this bag per user
    // row (MessageHydrator, then again in VisionAudioAssembler), so without a
    // batch the window costs one SELECT per message; at this size a default
    // window drains in one query.
    @BatchSize(size = ConversationService.DEFAULT_HISTORY_LIMIT)
    @OneToMany(mappedBy = "message", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("id ASC")
    public List<MessageAttachment> attachments;

    @PrePersist
    void onCreate() {
        createdAt = AppClock.now();
        requireUsageOnlyOnReply();
    }

    // Chat Cost reads usage only from assistant replies, through their role index (JF-1512): usage on any other row
    // would drop out of its totals unseen.
    @PreUpdate
    void requireUsageOnlyOnReply() {
        if (usageJson != null && !MessageRole.ASSISTANT.value.equals(role)) {
            throw new IllegalStateException("Usage is recorded only on assistant replies, not on a " + role + " message");
        }
    }

    /**
     * JCLAW-304: mirror this row into the Lucene full-text index under
     * {@link services.search.LuceneIndexer.Scope#CONVERSATION_MESSAGE}, as
     * {@link ConversationService#searchText} reads it.
     * Same no-throw contract as the TaskRunMessage hook — the indexer
     * catches and logs failures internally so a transient FS issue
     * never aborts the parent JPA transaction.
     */
    @PostPersist
    @PostUpdate
    void onIndexUpsert() {
        if (id != null) {
            LuceneIndexer.upsert(
                    LuceneIndexer.Scope.CONVERSATION_MESSAGE,
                    id, ConversationService.searchText(content, messageKind, metadata));
        }
    }

    @PostRemove
    void onIndexRemove() {
        if (id != null) {
            LuceneIndexer.remove(
                    LuceneIndexer.Scope.CONVERSATION_MESSAGE, id);
        }
    }

    public static List<Message> findRecent(Conversation conversation, int limit) {
        return findRecent(conversation, limit, null);
    }

    /**
     * Fetch up to {@code limit} most-recent messages for {@code conversation},
     * optionally bounded below by {@code since} — messages with
     * {@code createdAt < since} are excluded. Used by {@code /reset}
     * (JCLAW-26) where a watermark on the Conversation row hides pre-reset
     * messages from LLM context without deleting them. Rows of one time come newest id first, the reverse of
     * {@link #findOldest}, so the two order a tie alike, as a notice a compaction moved onto its floor makes (JF-732).
     */
    public static List<Message> findRecent(Conversation conversation, int limit, Instant since) {
        if (since == null) {
            return Message.find("conversation = ?1 ORDER BY createdAt DESC, id DESC", conversation)
                    .fetch(limit);
        }
        // Inclusive ">=" so a post-reset user message that lands in the
        // same clock tick as {@code contextSince} (low-resolution Linux
        // clocks can collide within a microsecond) is still included.
        // /reset no longer persists its ack (see Commands.executeReset),
        // so there's no equal-to-watermark ack to exclude.
        return Message.find(
                "conversation = ?1 AND createdAt >= ?2 ORDER BY createdAt DESC, id DESC",
                conversation, since).fetch(limit);
    }

    /** {@link #findRecent(Conversation, int, Instant)} among the rows created before {@code before}. */
    public static List<Message> findRecentBefore(Conversation conversation, int limit, Instant since, Instant before) {
        return Message.find("conversation = ?1 AND createdAt >= ?2 AND createdAt < ?3 ORDER BY createdAt DESC, id DESC",
                conversation, since != null ? since : Instant.EPOCH, before).fetch(limit);
    }

    /** The oldest {@code limit} messages for {@code conversation} at or after {@code since} (all when null), oldest first. */
    public static List<Message> findOldest(Conversation conversation, int limit, Instant since) {
        if (since == null) {
            return Message.find("conversation = ?1 ORDER BY createdAt ASC, id ASC", conversation).fetch(limit);
        }
        return Message.find("conversation = ?1 AND createdAt >= ?2 ORDER BY createdAt ASC, id ASC",
                conversation, since).fetch(limit);
    }
}
