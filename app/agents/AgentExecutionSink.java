package agents;

import llm.LlmTypes.ToolCall;
import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.ConversationQueue;
import services.Tx;

import java.util.List;

/**
 * Write-target abstraction for {@link AgentRunner}. Decouples message
 * persistence (where the user/assistant turns end up) from the rest of the
 * runner's logic so the same agent loop can serve two storage backends:
 *
 * <ul>
 *   <li>{@link ConversationSink} — writes Message rows linked to a
 *       {@link models.Conversation}. Powers all existing chat flows
 *       (web, Telegram, slash commands, channel adapters).</li>
 *   <li>{@code TaskRunSink} — writes
 *       {@code task_run_message} rows linked to a {@code TaskRun}, so
 *       task fires record their per-turn transcript without
 *       manufacturing a Conversation.</li>
 * </ul>
 *
 * <p>This interface intentionally covers ONLY the write surface. Read-side
 * concerns (channel metadata, peer id, conversation history loading) stay on
 * the caller's side; the few AgentRunner code paths that need
 * conversation-specific metadata downcast via
 * {@link ConversationSink#conversation()}.
 *
 * <p>Lifecycle methods ({@link #onStart}, {@link #onComplete},
 * {@link #onFailure}) are no-ops by default. {@link ConversationSink}
 * leaves them empty because the Conversation already exists before the
 * run; {@code TaskRunSink} uses the last two to close the
 * {@code TaskRun} row that bookends the agent loop.
 *
 * <p>Naming note: "sink" in this codebase has historically meant a
 * channel-side streaming adapter (e.g. {@code TelegramStreamingSink}
 * handles live token edits to Telegram messages). Those are about UX
 * during a turn. {@code AgentExecutionSink} is about persistence of the
 * turn's history. Same word, different layers; the qualifier in the
 * type name keeps them apart.
 *
 * <p>Part of JCLAW-21's Tasks foundation.
 */
public interface AgentExecutionSink {

    /**
     * Called once before any {@code append...} method, after the runner
     * has finished its preliminaries (config load, queue acquire) but
     * before the user input is persisted. Default no-op for sinks whose
     * storage context (e.g. a Conversation) already exists.
     */
    default void onStart() {}

    /**
     * Commit {@code writes} — a block of {@code append...} calls — in one transaction.
     *
     * @return {@code true} when the rows were written; {@code false} when the sink dropped them
     *         because its turn no longer owns the conversation
     */
    default boolean commit(Runnable writes) {
        Tx.run(writes);
        return true;
    }

    /**
     * {@link #commit} of the turn's reply: a sink whose turn owns a conversation records that only the reply's send
     * is left (JF-263).
     */
    default boolean commitReply(Runnable writes) {
        return commit(writes);
    }

    /**
     * Persist the user turn.
     *
     * @param content     the user's message text
     * @param attachments file attachments riding with the message; may be
     *                    {@code null} or empty for a text-only message
     */
    void appendUserMessage(String content, @Nullable List<AttachmentService.Input> attachments);

    /** The id of the row {@link #appendUserMessage} saved last; null when it saved none or keeps no conversation rows. */
    default @Nullable Long savedRequestId() {
        return null;
    }

    /**
     * The USER row the turn answers, which its memories cite: the one it saved, else, for a turn that saves none, the
     * one it was started to answer. Null when it has neither.
     */
    default @Nullable Long requestId() {
        return savedRequestId();
    }

    /**
     * Persist a request the operator steered into this turn (JF-205). The default saves what the model is sent as a
     * plain user message; {@link ConversationSink} also records its form and the operator's own words.
     */
    default void appendSteeredMessage(ConversationQueue.Steered steered) {
        appendUserMessage(steered.form().content(steered.text()), null);
    }

    /**
     * Persist an assistant turn with all optional metadata. Other
     * overloads forward to this method with null or false defaults for
     * omitted fields.
     *
     * @param content the assistant text (may be empty when the turn was
     *                a pure tool-call dispatch with no surface response)
     * @param toolCalls JSON-encoded tool-call list, or {@code null}
     * @param usageJson JSON-encoded token-usage record, or {@code null}
     * @param reasoning model-reported reasoning trace, or {@code null}
     * @param truncated true if the model hit {@code finish_reason=length}
     */
    void appendAssistantMessage(@Nullable String content, @Nullable String toolCalls,
                                @Nullable String usageJson, @Nullable String reasoning,
                                boolean truncated);

    /**
     * Convenience overload: assistant turn without usage, reasoning, or truncated.
     *
     * @param content   assistant text
     * @param toolCalls JSON-encoded tool-call list, or {@code null}
     */
    default void appendAssistantMessage(@Nullable String content, @Nullable String toolCalls) {
        appendAssistantMessage(content, toolCalls, null, null, false);
    }

    /**
     * JCLAW-228/562: persist a tool-call assistant turn AND inline the tool-produced attachments onto
     * it ({@code generate_image}'s image). The default
     * ignores the attachments — sinks with no chat surface (e.g. {@code TaskRunSink}) fall back to the
     * plain overload; {@link ConversationSink} overrides to attach them via
     * {@code AttachmentService.persistGeneratedAttachment} so they render in chat.
     *
     * @param content     assistant text (typically {@code null} for a pure tool-call dispatch)
     * @param toolCalls   JSON-encoded tool-call list
     * @param attachments the produced attachments to inline, in order; empty for an ordinary tool call
     * @param roundText   what the model wrote in the round, on its first stored call only, else {@code null};
     *                    the default drops it, as it drops the attachments
     * @return the persisted {@link models.MessageAttachment} rows (so the caller can surface them on
     *         the live SSE {@code tool_call} frame), empty when nothing was inlined
     */
    default List<MessageAttachment> appendAssistantMessage(
            @Nullable String content, @Nullable String toolCalls,
            List<GeneratedAttachment> attachments, @Nullable String roundText) {
        appendAssistantMessage(content, toolCalls);
        return List.of();
    }

    /**
     * JCLAW-235: persist a tool-call assistant turn AND create a zero-byte placeholder attachment linked
     * to a submitted video-generation job (the {@code generate_video} tool). The default ignores the ref
     * — sinks with no chat surface fall back to the plain overload; {@link ConversationSink} overrides to
     * create the placeholder via {@code AttachmentService.createGeneratedVideoPlaceholder} so the chat
     * shows a generating card the runner later fills.
     *
     * @param roundText what the model wrote in the round, on its first stored call only, else {@code null}
     * @return the persisted placeholder {@link MessageAttachment} (so the caller can surface it on the
     *         live SSE {@code tool_call} frame), or {@code null} otherwise
     */
    default @Nullable MessageAttachment appendVideoPlaceholder(@Nullable String content,
            @Nullable String toolCalls, ToolRegistry.VideoJobRef videoJob, @Nullable String roundText) {
        appendAssistantMessage(content, toolCalls);
        return null;
    }

    /**
     * Persist the result of a tool invocation. The rich-widget renderer
     * (web_search favicons, etc.) reads {@code structuredJson} when present.
     *
     * @param toolCallId     id correlating this result with the assistant
     *                       turn's {@code tool_calls} entry
     * @param result         plain-text result body the LLM sees on its next
     *                       turn
     * @param structuredJson optional structured payload for richer UI
     *                       rendering; {@code null} for tools that don't
     *                       produce one
     */
    void appendToolResult(@Nullable String toolCallId, String result,
                          @Nullable String structuredJson);

    /**
     * JCLAW-883: note whether the registry actually dispatched the call behind
     * {@code toolCallId}, or refused it as an unknown / not-offered name.
     *
     * <p>Default no-op: the persistence sinks store the tool's text either way, and
     * the model sees the refusal as its result. The eval capture overrides it,
     * because "the agent called three tools" and "the agent invented three names and
     * executed nothing" are different measurements and the text alone separates them
     * only by matching on the word "Error". {@link TaskRunSink} overrides it too:
     * once a tool has run, a failed task fire is not retried.
     *
     * @param toolCallId id correlating with the {@code tool_calls} entry
     * @param outcome    whether a tool ran, and if not, why not
     */
    default void noteToolOutcome(@Nullable String toolCallId, ToolRegistry.ToolResult.Outcome outcome) {}

    /**
     * The round {@code calls} make up is about to run; its {@link #commit} saves it. Default no-op: only a conversation's
     * turn can be stopped with a word to the person about the round it drops.
     */
    default void roundStarts(List<ToolCall> calls) {}

    /**
     * Convenience overload: tool result with no structured payload.
     *
     * @param toolCallId id correlating this result with the assistant
     *                   turn's {@code tool_calls} entry
     * @param result     plain-text result body
     */
    default void appendToolResult(@Nullable String toolCallId, String result) {
        appendToolResult(toolCallId, result, null);
    }

    /**
     * Called once after the run completes successfully.
     * {@link ConversationSink} ignores this; {@code TaskRunSink} stores
     * {@code outputSummary} on the TaskRun row so the monitoring UI can
     * show a one-line summary in the Timeline.
     *
     * @param outputSummary the agent's final assistant text (post-tool-loop)
     */
    default void onComplete(String outputSummary) {}

    /**
     * Called once if the run fails. {@link ConversationSink} ignores this;
     * {@code TaskRunSink} records the failure reason on the TaskRun row
     * and closes it.
     *
     * @param error human-readable failure reason
     */
    default void onFailure(String error) {}

    /**
     * Short identifier suitable for log lines. Defaults to {@code "unknown"};
     * implementations override to expose conversation id, task run id, etc.
     */
    default String executionLabel() { return "unknown"; }
}
