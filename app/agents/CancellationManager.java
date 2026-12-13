package agents;

import llm.LlmProvider;
import models.Agent;
import org.jspecify.annotations.Nullable;
import services.EventLogger;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Client-disconnect cancellation primitives for the streaming agent loop.
 * Extracted from {@link AgentRunner} as part of JCLAW-299; the four
 * operations here are the checkpoint-detection plus early-exit-fallback
 * contract that the rest of the loop composes around.
 *
 * <p>Cancellation in JClaw flows from one source — the {@code AtomicBoolean
 * isCancelled} flag held by the SSE / Telegram transport — and is observed
 * at four moments:
 * <ol>
 *   <li>Between LLM rounds via {@link #checkCancelled} — the most common
 *       checkpoint, called at safe boundaries in the streaming loop.</li>
 *   <li>While a model call runs, via {@link #awaitAccumulatorOrCancel},
 *       whose wait the turn's cancel ends by ending the call.</li>
 *   <li>On detection, the cancellation is logged via {@code EventLogger}
 *       with {@link #STREAM_CANCELLED_MSG}, once a turn, so operators can
 *       correlate the cancel with the round in which it landed.</li>
 *   <li>When synthesis was canceled before the model produced any content,
 *       {@link #cancelledReturn} chooses between handing back prior content
 *       (if any) and emitting a labeled fallback so the client UI doesn't
 *       render an empty assistant turn.</li>
 * </ol>
 *
 * <p>The class keeps no state of its own: its side effects go through
 * {@link EventLogger}, {@link TurnCancellation} and the caller-supplied
 * callbacks, and whether a turn has logged its cancel is the turn's
 * ({@link StreamedCall}). The subagent-side cancellation path
 * (cooperative {@link services.SubagentRegistry} flag plus
 * {@link RunCancelledException}) is a separate concern that
 * stays in {@code AgentRunner} alongside the subagent-scope code (JCLAW-291)
 * — it surfaces as a thrown exception rather than a boolean checkpoint.
 */
public final class CancellationManager {

    static final String STREAM_CANCELLED_MSG = "Stream canceled by client disconnect";

    private CancellationManager() {
    }

    /**
     * Check whether the streaming client has disconnected. Logs the
     * cancellation the first time a turn sees it, fires {@code onCancel} so
     * transports can quiesce side-channel state (e.g. the Telegram typing
     * heartbeat — JCLAW-181 follow-up), and returns {@code true} so the caller
     * can short-circuit. {@code onCancel} itself is idempotent on every
     * wired implementation, so multiple checkpoints along an early-return
     * path are safe.
     */
    static boolean checkCancelled(@Nullable AtomicBoolean isCancelled, Agent agent,
                                  @Nullable String channelType,
                                  AgentRunner.StreamingCallbacks cb) {
        if (isCancelled != null && isCancelled.get()) {
            if (StreamedCall.claimStopLine(isCancelled)) {
                EventLogger.info("llm", agent.name, channelType, STREAM_CANCELLED_MSG);
            }
            if (cb != null && cb.onCancel() != null) cb.onCancel().run();
            return true;
        }
        return false;
    }

    /**
     * Wait for an accumulator to settle. Returns {@code true} if it settled with the turn still live, {@code false} if
     * the turn was canceled by then (in which case the cancellation has already been logged via
     * {@link #checkCancelled}). The wait has no timeout, as many virtual threads must not park timed (JDK-8373224):
     * {@link TurnCancellation#cancel} ends it by ending the call ({@link LlmProvider.StreamAccumulator#cancel}), and a
     * flag set without it is seen once the call settles. A call no reader watches has settled already, its stop
     * having ended it ({@link StreamedCall}).
     */
    static boolean awaitAccumulatorOrCancel(LlmProvider.StreamAccumulator accumulator, AtomicBoolean isCancelled,
                                            Agent agent, @Nullable String channelType,
                                            AgentRunner.StreamingCallbacks cb)
            throws InterruptedException {
        if (!accumulator.complete()) {
            try (var _ = TurnCancellation.register(isCancelled, accumulator::cancel)) {
                accumulator.awaitCompletion();
            }
        }
        return !checkCancelled(isCancelled, agent, channelType, cb);
    }

    /**
     * Resolve the return value for a cancellation early-exit inside
     * {@code handleToolCallsStreaming}. When {@code priorContent} is
     * non-blank (the round-1 model emitted a preamble before the tool
     * calls), preserve it untouched — the user already saw it streamed.
     *
     * <p>When {@code priorContent} is empty, the model emitted only
     * tool_calls on round 1 and the synthesis was about to run. Returning
     * {@code ""} here was the silent-data-loss bug behind "(empty
     * response)" reports: a heartbeat write fail, token write fail, or
     * 600s safety timeout flips {@code cancelled}, the tool result is
     * already on screen, and the synthesis disappears with no diagnostic.
     * Emit a labeled fallback instead so the persisted assistant row is
     * non-empty and the user sees what happened.
     *
     * <p>The fallback is also pushed via
     * {@link AgentRunner.StreamingCallbacks#onToken()} for symmetry with
     * {@code handleToolCallsStreaming}'s empty-retry diagnostic. If the
     * SSE channel is already dead the underlying {@code sse.send} call
     * is a no-op (SseStream catches the write exception and auto-closes);
     * on Telegram the sink's {@code update} is similarly tolerant.
     */
    static String cancelledReturn(@Nullable String priorContent, List<String> collectedImages,
                                  @Nullable String channelType, AgentRunner.StreamingCallbacks cb,
                                  Agent agent, int round) {
        if (priorContent != null && !priorContent.isBlank()) {
            return priorContent;
        }
        EventLogger.warn("llm", Agent.nameOf(agent), null,
                "Canceled in round %d before any synthesis content — emitting labeled fallback"
                        .formatted(round + 1));
        var images = collectedImages != null ? collectedImages : List.<String>of();
        var fallbackPrefix = images.isEmpty() ? "" : String.join("\n\n", images) + "\n\n";
        var fallbackSuffix = MessageDeduplicator.buildDownloadSuffix(images, "", channelType);
        var fallback = fallbackPrefix
                + "*[Synthesis was canceled before the model produced any output. Tool results are in the conversation history above — try resending the request.]*"
                + fallbackSuffix;
        cb.onToken().accept(fallback);
        return fallback;
    }
}
