package agents;

import com.google.errorprone.annotations.MustBeClosed;
import org.jspecify.annotations.Nullable;
import services.ConversationService;
import services.TaskRunRegistry;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Per-tool-execution context (JCLAW-462). Carries the scope ids native tools
 * need but the Tool SPI doesn't pass — {@code ccr_retrieve} resolves a content
 * hash back to its original tool result, and that original lives in a different
 * table depending on the run:
 *
 * <ul>
 *   <li><b>Chat:</b> {@code conversationId} → scan the conversation's
 *       {@code Message} tool rows.</li>
 *   <li><b>Task fire:</b> {@code taskRunId} → scan the task run's
 *       {@code TaskRunMessage} tool rows (task fires run on a stub, unpersisted
 *       Conversation with a null id, so there is no conversation to scope to).</li>
 * </ul>
 *
 * <p>At most one of the two is set per run: an eval capture runs through the same unsaved stub as a
 * task fire but has no task run, so it binds neither. The dispatcher
 * ({@link ParallelToolExecutor}) sets/clears this on the tool's own virtual
 * thread around the call, so it can't leak between concurrent tools.
 */
public final class ToolContext {

    private ToolContext() {}

    /**
     * The scope ids visible to a tool during its dispatch; at most one of {@code conversationId} and
     * {@code taskRunId} is set. {@code requestId} is the USER row the dispatching turn answers in that conversation
     * ({@link AgentExecutionSink#requestId}), null when it names none; {@code cancel} reads the turn's stop signals
     * (Stop in chat, a subagent kill), or is null when it has none; {@code turnCancel} is the turn's own cancel flag,
     * which {@link #onCancel} registers against; {@code toolCallId} is the model's id for the call being dispatched;
     * {@code readOutsideBefore} is the conversation's outside-content mark as it stood before the call's tool round
     * began, null outside a round in a conversation ({@link #readOutsideBeforeCall}); {@code offeredTools} is the names
     * of the tools the turn offered its model, null when the dispatch does not say ({@link #offersAnyOf}).
     */
    public record Scope(@Nullable Long conversationId, @Nullable Long requestId, @Nullable Long taskRunId,
                        @Nullable BooleanSupplier cancel, @Nullable AtomicBoolean turnCancel,
                        @Nullable String toolCallId, @Nullable Boolean readOutsideBefore,
                        @Nullable Set<String> offeredTools) {}

    private static final ThreadLocal<Scope> SCOPE = new ThreadLocal<>();

    /** Run {@code body} with both scope ids visible via {@link #conversationId()} / {@link #taskRunId()}. */
    public static <T> T withScope(@Nullable Long conversationId, @Nullable Long taskRunId,
                                  Supplier<T> body) {
        return withScope(conversationId, taskRunId, null, body);
    }

    /** {@link #withScope(Long, Long, Supplier)} plus the turn's stop signal, read by {@link #cancelled()}. */
    public static <T> T withScope(@Nullable Long conversationId, @Nullable Long taskRunId,
                                  @Nullable BooleanSupplier cancel, Supplier<T> body) {
        return withScope(conversationId, taskRunId, cancel, null, body);
    }

    /** {@link #withScope(Long, Long, BooleanSupplier, Supplier)} plus the turn's cancel flag, for {@link #onCancel}. */
    public static <T> T withScope(@Nullable Long conversationId, @Nullable Long taskRunId,
                                  @Nullable BooleanSupplier cancel, @Nullable AtomicBoolean turnCancel,
                                  Supplier<T> body) {
        return withScope(conversationId, taskRunId, cancel, turnCancel, null, body);
    }

    /** {@link #withScope(Long, Long, BooleanSupplier, AtomicBoolean, Supplier)} plus the call's id, for {@link #toolCallId()}. */
    public static <T> T withScope(@Nullable Long conversationId, @Nullable Long taskRunId,
                                  @Nullable BooleanSupplier cancel, @Nullable AtomicBoolean turnCancel,
                                  @Nullable String toolCallId, Supplier<T> body) {
        return withScope(new Scope(conversationId, null, taskRunId, cancel, turnCancel, toolCallId, null, null), body);
    }

    /** Run {@code body} with {@code scope} visible to the accessors below. */
    public static <T> T withScope(Scope scope, Supplier<T> body) {
        var prev = SCOPE.get();
        SCOPE.set(scope);
        try {
            return body.get();
        } finally {
            if (prev == null) SCOPE.remove();
            else SCOPE.set(prev);
        }
    }

    /** Chat-path convenience: {@link #withScope} with no task-run id. */
    public static <T> T withConversation(@Nullable Long conversationId, Supplier<T> body) {
        return withScope(conversationId, null, body);
    }

    /** The active conversation id (chat path), or {@code null} outside a chat tool dispatch. */
    public static @Nullable Long conversationId() {
        var s = SCOPE.get();
        return s == null ? null : s.conversationId();
    }

    /** True inside a tool dispatch, of a chat's turn or any other. */
    public static boolean inToolCall() {
        return SCOPE.get() != null;
    }

    /**
     * True inside a tool dispatch whose turn has no saved conversation: every
     * {@link AgentRunner#runForTask} turn, a task fire or an eval capture alike, since its stub
     * conversation is never saved. Such a turn has no parent chat, so a tool must not stand one in
     * by recency: the agent's latest chat is someone else's (JF-158). False outside a dispatch.
     */
    public static boolean noParentChat() {
        var s = SCOPE.get();
        return s != null && s.conversationId() == null;
    }

    /**
     * The USER row the dispatching turn answers ({@link AgentExecutionSink#requestId}), or {@code null} outside a
     * dispatch or when the turn names none.
     */
    public static @Nullable Long requestId() {
        var s = SCOPE.get();
        return s == null ? null : s.requestId();
    }

    /** The active task-run id (task-fire path), or {@code null} outside a task tool dispatch. */
    public static @Nullable Long taskRunId() {
        var s = SCOPE.get();
        return s == null ? null : s.taskRunId();
    }

    /**
     * True once the turn dispatching this tool has been stopped — Stop pressed in chat, the task run
     * canceled, or the subagent run killed — so a long-running tool can end at its next step.
     */
    public static boolean cancelled() {
        var s = SCOPE.get();
        if (s == null) return false;
        var cancel = s.cancel();
        return (cancel != null && cancel.getAsBoolean()) || TaskRunRegistry.isCancelled(s.taskRunId());
    }

    /**
     * Whether text this call writes into another conversation, a child's task or a send to a running child, brings
     * outside content there (JF-719): its conversation's mark as it stood before the call's tool round began, since
     * the model wrote every call of a round before reading any of their results. True with no conversation: a task
     * fire's or an eval capture's own reads are never marked, so nothing shows that it read none.
     */
    public static boolean readOutsideBeforeCall() {
        var s = SCOPE.get();
        var conversationId = s == null ? null : s.conversationId();
        if (s == null || conversationId == null) return true;
        var before = s.readOutsideBefore();
        return before != null ? before : ConversationService.hasReadOutsideContent(conversationId);
    }

    /** Whether the turn dispatching this tool offered its model one of {@code tools}; false when the dispatch does not say. */
    public static boolean offersAnyOf(Set<String> tools) {
        var s = SCOPE.get();
        var offered = s == null ? null : s.offeredTools();
        return offered != null && tools.stream().anyMatch(offered::contains);
    }

    /** The id the model gave the call being dispatched, or {@code null} outside a dispatch that carries one. */
    public static @Nullable String toolCallId() {
        var s = SCOPE.get();
        return s == null ? null : s.toolCallId();
    }

    /** The dispatching turn's own cancel flag, or {@code null} when the scope carries none. */
    public static @Nullable AtomicBoolean turnCancel() {
        var s = SCOPE.get();
        return s == null ? null : s.turnCancel();
    }

    /**
     * Run {@code action} when the turn dispatching this tool is canceled, until the returned
     * registration is closed. A no-op registration when the scope carries no turn flag.
     */
    @MustBeClosed
    public static TurnCancellation.Registration onCancel(Runnable action) {
        var s = SCOPE.get();
        var flag = s == null ? null : s.turnCancel();
        if (flag == null) return TurnCancellation.Registration.none();
        return TurnCancellation.register(flag, action);
    }
}
