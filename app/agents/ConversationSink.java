package agents;

import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.PendingInbound;
import models.VideoGenerationJob;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.SubagentRegistry;
import services.Tx;

import java.lang.ScopedValue.CallableOp;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link AgentExecutionSink} backed by a {@link Conversation}. All
 * {@code append...} methods forward to the static helpers on
 * {@link ConversationService}, preserving the existing message
 * persistence semantics for chat flows.
 *
 * <h2>Detached-entity safety</h2>
 * Callers on virtual threads (webhooks, the streaming
 * runStreaming entry point) pass a {@link Conversation} loaded in an
 * already-committed {@code Tx.run()} block — that entity is detached
 * when AgentRunner sees it, and {@code conversation.save()} inside
 * {@link ConversationService#appendMessage} would throw
 * {@code PersistentObjectException}. Each write method therefore
 * re-fetches the managed entity by id from the current persistence
 * context before delegating, matching the pattern the chat code path
 * used before this sink was introduced. The re-fetch is cheap inside
 * an open Tx because JPA's L1 cache returns the same instance.
 *
 * <p>Lifecycle methods are no-ops. The Conversation already exists
 * before the runner is invoked, and the chat UI treats "completion" as
 * the natural end of the streaming response — there's nothing to mark
 * on a row that already represents the conversation as a whole.
 * {@code TaskRunSink} (sibling implementation in the JCLAW-21 series)
 * overrides {@link #onComplete} and
 * {@link #onFailure} because the TaskRun row's lifecycle bookends the
 * agent loop one-to-one with a single fire.
 *
 * <p>Exposes the underlying {@link #conversation()} via accessor so the
 * subset of AgentRunner code that still needs conversation-specific
 * metadata (channelType, peerId, id) can reach it without going through
 * the sink interface. The read-side fields used on AgentRunner's paths
 * (channelType, id, agent.name) are eager primitives or strings that
 * stay readable on the detached entity, so no re-fetch is needed for
 * metadata access.
 *
 * <p>Part of JCLAW-21's Tasks foundation.
 */
public class ConversationSink implements AgentExecutionSink {

    private static final String ASSISTANT = "assistant";

    private static final ScopedValue<Runnable> BEFORE_REPLY_COMMIT_FOR_TEST = ScopedValue.newInstance();

    private final Conversation conversation;
    private final boolean fenced;
    private final long generation;
    private final @Nullable AtomicBoolean turnCancel;
    private final List<Long> pendingIds;
    /** The kind its request's USER row is saved with; null for a plain request. */
    private final Message.@Nullable Kind kind;
    /** Whether its rows are the owning turn's, which hold the text that turn streamed; an inline child's are not. */
    private final boolean ownsTurn;
    /**
     * Sticky: once a write is refused, a commit or the request's USER row, every later one of this turn is counted, not
     * made.
     */
    private volatile boolean discarding;
    private volatile boolean requestSkipped;
    private volatile @Nullable Long savedRequestId;
    private volatile @Nullable Long answeredRequestId;
    private final AtomicInteger droppedRows = new AtomicInteger();

    public ConversationSink(Conversation conversation) {
        this(conversation, false, 0, null, List.of(), null, false);
    }

    /**
     * A sink whose {@link #commit} writes only while the turn still owns {@code conversation} at
     * {@code generation} and {@code turnCancel} (when non-null) is unset.
     */
    public ConversationSink(Conversation conversation, long generation, @Nullable AtomicBoolean turnCancel) {
        this(conversation, true, generation, turnCancel, List.of(), null, true);
    }

    /**
     * A fenced sink whose user-message append also deletes {@code pendingIds}, the stored rows of the
     * queued messages it carries (JCLAW-1521), and saves the row with {@code kind}, the drained request's (JF-692).
     */
    public ConversationSink(Conversation conversation, long generation, @Nullable AtomicBoolean turnCancel,
                            List<Long> pendingIds, Message.@Nullable Kind kind) {
        this(conversation, true, generation, turnCancel, pendingIds, kind, true);
    }

    /**
     * The sink of the turn that owns {@code conversation}. When {@code fenced}, it writes only while the turn still
     * owns it at {@code generation} and {@code turnCancel} (when non-null) is unset.
     *
     * @param pendingIds the stored rows of the queued messages it carries, deleted with its user-message append
     */
    public static ConversationSink owningTurn(Conversation conversation, boolean fenced, long generation,
                                              @Nullable AtomicBoolean turnCancel, List<Long> pendingIds) {
        return new ConversationSink(conversation, fenced, generation, turnCancel, pendingIds, null, true);
    }

    /**
     * The sink of an inline child, which writes into its parent's conversation inside the parent's turn: its commits
     * leave the parent's streamed text unsaved, so a stop of the parent still keeps that text.
     */
    public static ConversationSink insideParentTurn(Conversation conversation, boolean fenced, long generation,
                                                    @Nullable AtomicBoolean turnCancel) {
        return new ConversationSink(conversation, fenced, generation, turnCancel, List.of(), null, false);
    }

    private ConversationSink(Conversation conversation, boolean fenced, long generation,
                             @Nullable AtomicBoolean turnCancel, List<Long> pendingIds, Message.@Nullable Kind kind,
                             boolean ownsTurn) {
        if (conversation == null) {
            throw new IllegalArgumentException("conversation must not be null");
        }
        this.conversation = conversation;
        this.fenced = fenced;
        this.generation = generation;
        this.turnCancel = turnCancel;
        this.pendingIds = List.copyOf(pendingIds);
        this.kind = kind;
        this.ownsTurn = ownsTurn;
    }

    /**
     * Commit {@code writes} under {@link ConversationQueue#commitIfOwner}. A refused commit still
     * runs {@code writes}, so the caller's in-memory state stays consistent, but with every append
     * turned into a count.
     */
    @Override
    public boolean commit(Runnable writes) {
        return commit(writes, false);
    }

    /** {@link #commit}, recorded as the owning turn's reply; an inline child's reply is not its parent's. */
    @Override
    public boolean commitReply(Runnable writes) {
        if (BEFORE_REPLY_COMMIT_FOR_TEST.isBound()) BEFORE_REPLY_COMMIT_FOR_TEST.get().run();
        return commit(writes, ownsTurn);
    }

    /**
     * Test seam: run {@code body} with {@code beforeCommit} called on this thread as each reply's commit begins, so a
     * test can hold the write a turn's trace times. {@code CapabilityRulesTest} fails the build if {@code app/} calls it.
     */
    public static <T, X extends Throwable> T callWithReplyCommitHookForTest(Runnable beforeCommit,
                                                                           CallableOp<T, X> body) throws X {
        return ScopedValue.where(BEFORE_REPLY_COMMIT_FOR_TEST, beforeCommit).call(body);
    }

    @Override
    public void roundStarts(List<ToolCall> calls) {
        if (!fenced || !ownsTurn) return;
        ConversationTurnStream.roundStarted(conversation.id, generation, calls.stream().map(ToolCall::function)
                .filter(call -> !ToolRegistry.readsOnly(call.name(), call.arguments()))
                .map(FunctionCall::name).distinct().toList());
    }

    private boolean commit(Runnable writes, boolean reply) {
        if (!fenced) {
            Tx.run(writes);
            // Unfenced and not the owner: a child inside a conversation nothing owns, whose rows no turn's frames carry.
            if (!ownsTurn) ConversationTurnStream.rowsSaved(conversation.id);
            else SubagentRegistry.childRowsSaved(conversation.id);
            return true;
        }
        Runnable fencedWrites = () -> {
            Tx.run(writes);
            if (ownsTurn) ConversationTurnStream.turnCommitted(conversation.id, generation);
        };
        if (!discarding && (reply
                ? ConversationQueue.commitReplyIfOwner(conversation.id, generation, turnCancel, fencedWrites)
                : ConversationQueue.commitIfOwner(conversation.id, generation, turnCancel, fencedWrites))) {
            // Outside commitIfOwner's lock, since the bus's own listeners run on this thread.
            SubagentRegistry.childRowsSaved(conversation.id);
            return true;
        }
        discarding = true;
        writes.run();
        return false;
    }

    /** Whether a write of this turn, a commit or its request's USER row, was refused: it lost the conversation first. */
    boolean refused() {
        return discarding;
    }

    /** Whether its request's USER row found the conversation deleted, so the request has no conversation to run in. */
    boolean requestSkipped() {
        return requestSkipped;
    }

    /** Rows this turn would have written after it lost the conversation. */
    public int droppedRows() {
        return droppedRows.get();
    }

    /** Count the row instead of writing it once the turn has lost the conversation. */
    private boolean dropping() {
        if (!discarding) return false;
        droppedRows.incrementAndGet();
        return true;
    }

    /**
     * The underlying Conversation. Exposed so AgentRunner code that
     * still reads conversation metadata directly has an escape hatch
     * during the incremental migration to a metadata-aware sink API.
     */
    public Conversation conversation() {
        return conversation;
    }

    @Override
    public void appendUserMessage(String content,
                                  @Nullable List<AttachmentService.Input> attachments) {
        // Before the row: the queue's monitor is never awaited while this transaction holds the conversation row a stop
        // writes its marker to (the sync prologue's transaction goes on to assemble the whole prompt).
        if (!discarding && fenced && !ConversationQueue.startRequestWrite(conversation.id, generation)) {
            discarding = true;
        }
        if (dropping()) {
            // The stop that refused this row dropped the message; a restart must not run it.
            ConversationQueue.discardPending(pendingIds);
            return;
        }
        // On a rollback too: a stop before the commit cannot read the row, and holds the conversation for its marker.
        if (fenced) {
            Tx.afterCompletion(committed -> ConversationQueue.endRequestWrite(conversation.id, generation, committed));
        }
        var managed = ConversationService.findById(conversation.id);
        if (managed == null) {
            requestSkipped = true;
            warnSkipped("user");
            return;
        }
        savedRequestId = ConversationService.appendUserMessage(managed, content, attachments,
                PendingInbound.earliestArrival(pendingIds), kind).id;
        PendingInbound.deleteByIds(pendingIds);
    }

    @Override
    public @Nullable Long savedRequestId() {
        return savedRequestId;
    }

    /** For a turn that saves no request, such as a woken turn reading its notice: the row it answers. */
    public void answers(@Nullable Long requestId) {
        answeredRequestId = requestId;
    }

    @Override
    public @Nullable Long requestId() {
        var saved = savedRequestId;
        return saved != null ? saved : answeredRequestId;
    }

    @Override
    public void appendSteeredMessage(ConversationQueue.Steered steered) {
        if (dropping()) return;
        var managed = ConversationService.findById(conversation.id);
        if (managed == null) {
            warnSkipped("user");
            return;
        }
        ConversationService.appendSteeredMessage(managed, steered);
        if (steered.pendingId() != null) PendingInbound.deleteByIds(List.of(steered.pendingId()));
    }

    @Override
    public void appendAssistantMessage(@Nullable String content, @Nullable String toolCalls,
                                       @Nullable String usageJson, @Nullable String reasoning,
                                       boolean truncated) {
        if (dropping()) return;
        var managed = ConversationService.findById(conversation.id);
        if (managed == null) {
            warnSkipped(ASSISTANT);
            return;
        }
        ConversationService.appendAssistantMessage(managed, content, toolCalls,
                usageJson, reasoning, truncated);
    }

    @Override
    public List<MessageAttachment> appendAssistantMessage(
            @Nullable String content, @Nullable String toolCalls,
            List<GeneratedAttachment> attachments, @Nullable String roundText) {
        if (dropping()) return List.of();
        var managed = ConversationService.findById(conversation.id);
        if (managed == null) {
            warnSkipped(ASSISTANT);
            return List.of();
        }
        var msg = ConversationService.appendToolCallRow(managed, content, toolCalls, roundText);
        // JCLAW-228/562: inline every tool-produced attachment on the ONE assistant turn that
        // carried the call, and return the rows so the runner can push them onto the live SSE
        // tool_call frame.
        var persisted = new ArrayList<MessageAttachment>(attachments.size());
        for (var a : attachments) {
            persisted.add(AttachmentService.persistGeneratedAttachment(
                    managed.agent, msg, a.bytes(), a.mimeType(), a.metadata(), a.filename()));
        }
        return persisted;
    }

    @Override
    public @Nullable MessageAttachment appendVideoPlaceholder(@Nullable String content,
            @Nullable String toolCalls, ToolRegistry.VideoJobRef videoJob, @Nullable String roundText) {
        if (dropping()) return null;
        var managed = ConversationService.findById(conversation.id);
        if (managed == null) {
            warnSkipped(ASSISTANT);
            return null;
        }
        var msg = ConversationService.appendToolCallRow(managed, content, toolCalls, roundText);
        if (videoJob == null || videoJob.jobId() == null) {
            return null;
        }
        // JCLAW-236: backfill the job's conversation (the tool submits without one) so the Settings jobs
        // panel can link each job back into its chat.
        VideoGenerationJob job = VideoGenerationJob.findById(videoJob.jobId());
        if (job != null && job.conversation == null) {
            job.conversation = managed;
            job.save();
        }
        // JCLAW-234/235: a zero-byte placeholder linked to the job; the runner fills it on completion
        // and the chat swaps the generating card for the inline player. Returned so the runner ships it
        // on the live SSE tool_call frame (which starts the frontend's progress poll).
        return AttachmentService.createGeneratedVideoPlaceholder(
                managed.agent, msg, videoJob.jobId(), videoJob.generationMetadata());
    }

    @Override
    public void appendToolResult(@Nullable String toolCallId, String result,
                                 @Nullable String structuredJson) {
        if (dropping()) return;
        var managed = ConversationService.findById(conversation.id);
        if (managed == null) {
            warnSkipped("tool-result");
            return;
        }
        ConversationService.appendToolResult(managed, toolCallId, result, structuredJson);
    }

    /**
     * Mirror the pre-sink AgentRunner pattern: when the conversation was
     * deleted between the LLM call and the write (loadtest cleanup,
     * manual UI delete, etc.), log + skip rather than insert a Message
     * with a null FK. The chat UI never displays these — they're
     * operator-only diagnostics.
     */
    private void warnSkipped(String kind) {
        var channel = conversation.channelType;
        EventLogger.warn("agent", null, channel,
                "Persist skipped (%s): conversation %d was deleted before persist completed"
                        .formatted(kind, conversation.id));
    }

    @Override
    public String executionLabel() {
        return "conversation:" + conversation.id;
    }
}
