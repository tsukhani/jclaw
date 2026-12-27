package llm;

import llm.LlmTypes.ProviderContent;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.Usage;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Accumulates one streaming LLM round: assembled content, tool calls,
 * finish reason, provider usage, reasoning text/timing, and JTokkit
 * estimates. One {@link StreamAccumulator} is produced per round; rounds
 * fold into a {@link TurnUsage} via {@link TurnUsage#addRound}.
 *
 * <p>Every field is package-private (JCLAW-725): {@link LlmProvider} — same
 * package — writes them during stream accumulation, {@code app/agents} reads
 * through the record-style accessors below, and the default-package
 * streaming unit tests read through those same accessors and assemble round
 * fixtures via {@link Builder}. No field is publicly mutable, so the former
 * S1104 smell is gone.
 */
public final class StreamAccumulator {
    private final AtomicBoolean readerFailed = new AtomicBoolean();
    volatile String content = "";
    volatile List<ToolCall> toolCalls = List.of();
    volatile @Nullable String finishReason;
    volatile boolean complete;
    volatile @Nullable Exception error;
    volatile boolean deltaSent;
    volatile boolean textSent;
    volatile boolean reasoningDetected;
    volatile int reasoningTokens;
    /**
     * Accumulated reasoning text across all streamed deltas. Populated even
     * when the provider doesn't report {@code reasoning_tokens} in the usage
     * block, so callers can estimate a token count from the text length when
     * needed (see {@code UsageMetricsBuilder.effectiveReasoningTokens}).
     *
     * <p>Guarded by {@link #reasoningLock} (a {@link java.util.concurrent.locks.ReentrantLock}
     * rather than {@code synchronized}). The streaming callback fires on
     * an OkHttp virtual thread; under JEP-444 a {@code synchronized} block
     * pins the carrier for the duration of the lock — directly contradicting
     * the architecture rationale ("zero Thread is pinned events"). A
     * {@code ReentrantLock} parks the virtual thread instead, allowing
     * the carrier to be reused for other work.
     */
    private final StringBuilder reasoningTextBuffer = new StringBuilder();
    private final ReentrantLock reasoningLock =
            new ReentrantLock();
    volatile @Nullable Usage usage;
    /** The reply as its provider returned it, for a provider that needs it back unchanged (JF-1464); null else. */
    @SuppressWarnings("java:S3077") // an immutable record replaced whole
    volatile @Nullable ProviderContent providerContent;
    /**
     * The provider and model the call was last sent to, which a failover moves to its fallback; null on a fixture
     * that names none.
     */
    volatile @Nullable String servedProvider;
    volatile @Nullable String servedModel;
    /** nanoTime of the latest chunk carrying a tool call, and of the moment a second call began; 0 until then (JF-370). */
    volatile long lastToolCallChunkNanos;
    volatile long secondToolCallNanos;
    /** JTokkit-measured prompt tokens for this provider request, available even when provider usage is absent. */
    volatile TokenUsageEstimator.@Nullable ChatRequestTokens promptTokenEstimate;
    /** JTokkit-measured completion tokens for streamed content/tool calls/reasoning. */
    volatile TokenUsageEstimator.@Nullable TokenCount completionTokenEstimate;
    /** JTokkit-measured reasoning-token subset for streamed reasoning text. */
    volatile TokenUsageEstimator.@Nullable TokenCount reasoningTokenEstimate;
    // Wall-clock nanoTime at first and latest reasoning chunk. Both remain 0
    // when the model emitted no reasoning. reasoningEndNanos is updated on
    // every append so it naturally captures "end of reasoning phase" — the
    // gap between the last reasoning chunk and the first content chunk is
    // within one provider tick, accurate enough for a user-visible seconds
    // label. See UsageMetricsBuilder.buildUsageJson for the ms conversion.
    volatile long reasoningStartNanos;
    volatile long reasoningEndNanos;
    /**
     * Wall-clock nanoTime at the first content chunk of THIS round, or 0
     * if the round produced no content (tool-only round, or reasoning-only
     * response). {@link TurnUsage#addRound} aggregates the earliest
     * non-zero value across rounds so the persisted "Thought for X
     * seconds" matches what the user saw live: from first reasoning
     * event to first content event of the entire turn (including any
     * tool-execution gap between rounds).
     */
    volatile long firstContentNanos;
    /** nanoTime the call ended, finished or failed; 0 while it runs. */
    volatile long completedNanos;
    private final CountDownLatch latch = new CountDownLatch(1);
    @SuppressWarnings("java:S3077") // a Runnable swapped whole, never changed in place
    private volatile @Nullable Runnable cancel;
    private volatile boolean canceled;

    /**
     * What ends the attempt now running. A call that fails over registers its second attempt's after a
     * {@link #cancel} may already have run, so that one ends the attempt as it registers.
     */
    void cancelWith(Runnable cancel) {
        this.cancel = cancel;
        if (canceled) cancel.run();
    }

    /**
     * End the call unread (JF-377): the round settles at once with an error, nothing it streams afterwards reaches
     * its consumers, and its HTTP call is aborted, which never interrupts a thread. A no-op once the round is
     * complete.
     */
    public void cancel() {
        canceled = true;
        var c = cancel;
        if (c != null) c.run();
    }

    /** Whether the call's caller ended it, which leaves its failure to the caller rather than to a failover. */
    public boolean canceled() {
        return canceled;
    }

    /**
     * Drop what a failed attempt that sent no delta may have left, a finish reason, usage, timings and empty
     * reasoning, so the call's next attempt is measured on its own.
     */
    void forgetUnseenAttempt() {
        finishReason = null;
        usage = null;
        providerContent = null;
        reasoningDetected = false;
        reasoningTokens = 0;
        lastToolCallChunkNanos = 0L;
        secondToolCallNanos = 0L;
        reasoningLock.lock();
        try {
            reasoningTextBuffer.setLength(0);
            reasoningStartNanos = 0L;
            reasoningEndNanos = 0L;
        } finally {
            reasoningLock.unlock();
        }
    }

    public void appendReasoningText(String text) {
        if (text == null) return;
        reasoningLock.lock();
        try {
            reasoningTextBuffer.append(text);
            var now = System.nanoTime();
            if (reasoningStartNanos == 0L) reasoningStartNanos = now;
            reasoningEndNanos = now;
        } finally {
            reasoningLock.unlock();
        }
    }

    /**
     * Record the timestamp of the first content chunk in this round.
     * {@link TurnUsage#addRound} reads {@link #firstContentNanos} to
     * compute turn-level reasoning duration (first reasoning event of the
     * turn → first content event of the turn). Idempotent: only the first
     * call records.
     *
     * <p>Also bookends {@link #reasoningEndNanos} for the single-chunk
     * reasoning case, so the round-local {@link #reasoningDurationMs}
     * still computes a non-zero value for diagnostic / per-round needs.
     * Multi-chunk reasoning is unaffected (reasoningEndNanos was already
     * advanced past reasoningStartNanos via prior appends).
     */
    public void noteFirstContentChunk() {
        reasoningLock.lock();
        try {
            if (firstContentNanos != 0L) return;
            firstContentNanos = System.nanoTime();
            if (reasoningStartNanos != 0L && reasoningEndNanos == reasoningStartNanos) {
                reasoningEndNanos = firstContentNanos;
            }
        } finally {
            reasoningLock.unlock();
        }
    }

    /** Character count of accumulated reasoning text. Used for token estimation. */
    public int reasoningChars() {
        reasoningLock.lock();
        try {
            return reasoningTextBuffer.length();
        } finally {
            reasoningLock.unlock();
        }
    }

    /**
     * Full streamed reasoning text for this round. Returned as a plain
     * {@link String} (buffer is copied) so callers can hand it to JPA /
     * downstream consumers without racing against concurrent appends on
     * the streaming thread.
     */
    public String reasoningText() {
        reasoningLock.lock();
        try {
            return reasoningTextBuffer.toString();
        } finally {
            reasoningLock.unlock();
        }
    }

    /**
     * Milliseconds spent in the reasoning phase, or 0 when no reasoning was
     * streamed. Computed lazily so callers get a stable snapshot even if the
     * stream is still in flight.
     */
    public long reasoningDurationMs() {
        if (reasoningStartNanos == 0L) return 0L;
        return (reasoningEndNanos - reasoningStartNanos) / 1_000_000L;
    }

    /**
     * Milliseconds from the call's first thinking or visible chunk to its end: how long the model spent writing,
     * without the wait for its first token. 0 when it streamed neither, as a call that only names tools does.
     */
    public long writeMs() {
        long start;
        if (reasoningStartNanos == 0L) start = firstContentNanos;
        else start = firstContentNanos == 0L ? reasoningStartNanos : Math.min(reasoningStartNanos, firstContentNanos);
        if (start == 0L || completedNanos == 0L) return 0L;
        return Math.max(0L, (completedNanos - start) / 1_000_000L);
    }

    void markComplete() { completedNanos = System.nanoTime(); complete = true; latch.countDown(); }
    public void awaitCompletion() throws InterruptedException { latch.await(); }
    /** True only on this stream's first reader failure, so it is logged once. */
    boolean firstReaderFailure() { return readerFailed.compareAndSet(false, true); }

    public boolean awaitCompletion(long timeoutMs) throws InterruptedException {
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    // Record-style read accessors. The timing/status group below is for the
    // package-private fields (never read across the app boundary — only by
    // the default-package streaming tests and, for the nanos, by TurnUsage
    // in this same package via direct field access). The content/toolCalls/
    // finishReason/error group is what app/agents reads through, so those
    // call sites no longer reach into the fields directly (JCLAW-725).
    public boolean complete() { return complete; }
    public long reasoningStartNanos() { return reasoningStartNanos; }
    public long reasoningEndNanos() { return reasoningEndNanos; }
    public long firstContentNanos() { return firstContentNanos; }
    public String content() { return content; }

    /**
     * Whether a visible or thinking delta of this call has reached a reader or a watcher, after which the call cannot
     * be asked again from the top, nor handed to another model, without repeating it. A call nobody reads as it
     * streams, as an inline child's, reports false. Read it rather than {@link #content()}: content and tool calls
     * are set only once the call completes, so a failed call's are empty however much it streamed.
     */
    public boolean deltaSent() { return deltaSent; }

    /** {@link #deltaSent} for visible text alone: a call that only streamed thinking reports false. */
    public boolean textSent() { return textSent; }
    public List<ToolCall> toolCalls() { return toolCalls; }
    public @Nullable String finishReason() { return finishReason; }
    public @Nullable Usage usage() { return usage; }
    public @Nullable ProviderContent providerContent() { return providerContent; }
    public @Nullable String servedProvider() { return servedProvider; }
    public @Nullable String servedModel() { return servedModel; }
    public @Nullable Exception error() { return error; }
    public TokenUsageEstimator.@Nullable ChatRequestTokens promptTokenEstimate() { return promptTokenEstimate; }
    public TokenUsageEstimator.@Nullable TokenCount completionTokenEstimate() { return completionTokenEstimate; }

    /**
     * Fluent construction of a round fixture for the default-package unit
     * tests, exposing only the value fields a fixture sets. Production writes
     * the fields directly from {@link LlmProvider} (same package); reasoning
     * text and content timing are set by calling {@link #appendReasoningText}
     * / {@link #noteFirstContentChunk} on the built instance. Lets the fields
     * stay package-private without public setters (JCLAW-725 residual).
     */
    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private final StreamAccumulator acc = new StreamAccumulator();

        public Builder usage(Usage usage) { acc.usage = usage; return this; }
        public Builder providerContent(ProviderContent content) { acc.providerContent = content; return this; }
        public Builder servedBy(String provider, String model) {
            acc.servedProvider = provider;
            acc.servedModel = model;
            return this;
        }
        public Builder reasoningDetected(boolean detected) { acc.reasoningDetected = detected; return this; }
        public Builder promptTokenEstimate(TokenUsageEstimator.ChatRequestTokens estimate) { acc.promptTokenEstimate = estimate; return this; }
        public Builder completionTokenEstimate(TokenUsageEstimator.TokenCount estimate) { acc.completionTokenEstimate = estimate; return this; }
        public Builder reasoningTokenEstimate(TokenUsageEstimator.TokenCount estimate) { acc.reasoningTokenEstimate = estimate; return this; }

        /** The call's first thinking chunk, first visible chunk and end, as nanoTime values; 0 for one it never had. */
        public Builder timing(long reasoningStartNanos, long firstContentNanos, long completedNanos) {
            acc.reasoningStartNanos = reasoningStartNanos;
            acc.reasoningEndNanos = reasoningStartNanos;
            acc.firstContentNanos = firstContentNanos;
            acc.completedNanos = completedNanos;
            return this;
        }

        public StreamAccumulator build() { return acc; }
    }
}
