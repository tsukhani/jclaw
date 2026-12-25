package llm;

import llm.LlmTypes.ProviderContent;
import llm.LlmTypes.ProviderMetrics;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.Usage;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Extraction home (JCLAW-725) for the two streaming/usage value carriers that
 * {@link LlmProvider} used to nest: {@link StreamAccumulator} (per-round stream
 * accumulation) and {@link TurnUsage} (per-turn billing aggregate). Splitting
 * them out of {@code LlmProvider} separates wire-protocol handling from stream
 * accumulation and turn-level billing.
 *
 * <p>They live inside this host interface — which {@link LlmProvider}
 * {@code implements} — rather than as free-standing top-level classes so that
 * the qualified names {@code LlmProvider.StreamAccumulator} and
 * {@code LlmProvider.TurnUsage} keep resolving (as inherited member types)
 * across {@code app/agents} (StreamingAgentRunner, ToolCallLoopRunner,
 * UsageMetricsBuilder, CancellationManager).
 */
interface LlmStreamCarriers {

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
    class StreamAccumulator {
        private final AtomicBoolean readerFailed = new AtomicBoolean();
        volatile String content = "";
        volatile List<ToolCall> toolCalls = List.of();
        volatile @Nullable String finishReason;
        volatile boolean complete = false;
        volatile @Nullable Exception error;
        volatile boolean deltaSent;
        volatile boolean textSent;
        volatile boolean reasoningDetected = false;
        volatile int reasoningTokens = 0;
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
        volatile long reasoningStartNanos = 0L;
        volatile long reasoningEndNanos = 0L;
        /**
         * Wall-clock nanoTime at the first content chunk of THIS round, or 0
         * if the round produced no content (tool-only round, or reasoning-only
         * response). {@link TurnUsage#addRound} aggregates the earliest
         * non-zero value across rounds so the persisted "Thought for X
         * seconds" matches what the user saw live: from first reasoning
         * event to first content event of the entire turn (including any
         * tool-execution gap between rounds).
         */
        volatile long firstContentNanos = 0L;
        /** nanoTime the call ended, finished or failed; 0 while it runs. */
        volatile long completedNanos = 0L;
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

    /**
     * Cumulative token usage across every LLM round in a single user turn.
     * A "turn" is one user message → one final assistant message, which for
     * tool-using models can span many LLM API calls (each round has its own
     * {@link StreamAccumulator}). Token counts get folded in via
     * {@link #addRound(StreamAccumulator)} after each round's stream completes.
     *
     * <p>Summing per-round usage is the billing-correct behavior because each
     * round is a separate API call; it also matches user intuition for
     * reasoning/completion counts (the user sees all reasoning and all
     * synthesis output across rounds, not just round 1). Reasoning-phase
     * <em>timing</em> is also turn-level (see {@link #turnReasoningStartNanos}
     * and {@link #turnFirstContentNanos}): the persisted "Thought for X
     * seconds" matches what the user saw live — from first reasoning event
     * of the turn to first content event of the turn, including any tool-
     * execution gap between rounds. Anchoring it to round 1 only (the
     * pre-fix behavior) made reloaded turns show e.g. 1.23s while the
     * live UI showed 9.60s for the same turn.
     *
     * <p>The sums are kept per model (JF-1251): the recorded model's rounds in {@link #own()}, which the usage record's
     * own counts are, and a fallback's in {@link #failover()}, since each is billed at its own model's prices. The
     * final call's counts, the timing and the reasoning text count every round, whoever answered it.
     *
     * <p>See JCLAW-76 for the accounting defect this class fixes.
     */
    // Cumulative-usage value carrier (JCLAW-725). Every counter is
    // package-private: addRound (this class) writes them through Sums.add, and both
    // app/agents/UsageMetricsBuilder and the default-package AgentRunnerUsageTest
    // read through the record-style accessors below — no field is publicly
    // mutable. The two turn-local nanos and the per-model parts (own, failover and
    // the recorded model) have no cross-boundary reader and stay private.
    class TurnUsage {
        /**
         * What one model's calls in a turn add up to, priced at that model's rates: the recorded model's, or the
         * fallback's that answered in its place (JF-1251).
         */
        public static final class Sums {
            int calls;
            int promptTokens;
            int completionTokens;
            int totalTokens;
            /** Sum of provider-reported {@code reasoning_tokens} across these calls. */
            int reasoningTokens;
            int cachedTokens;
            int cacheCreationTokens;
            /**
             * Sum of provider-reported per-call cost across these calls, in USD (JCLAW-901). Stays 0 when no call
             * reported one, which is how the usage JSON tells "cost nothing" apart from "provider said nothing".
             */
            double costUsd;
            /**
             * Key-wise sum of the provider-specific metrics reported by each call (JCLAW-1147). Stays
             * {@link ProviderMetrics#EMPTY} for providers that report nothing beyond the OpenAI usage schema.
             */
            ProviderMetrics providerMetrics = ProviderMetrics.EMPTY;
            /**
             * Each provider the calls name as having served them ({@link Usage#servingProvider}), keyed
             * case-insensitively in first-seen order, with those calls' part, and whether a call that reported usage
             * named none (JF-1297): summed costs cannot tell two hosts that charge alike apart, nor be divided by
             * provider afterwards (JF-1298).
             */
            final LinkedHashMap<String, ProviderPart> providerParts = new LinkedHashMap<>();
            boolean someCallUnnamed;
            /** True once a call returned a {@link Usage}, which the sums are then made of. */
            boolean providerUsage;
            /** True once a call has a JTokkit request/response measurement. */
            boolean jtokkitUsage;
            int jtokkitPromptTokens;
            /** The part of {@link #jtokkitPromptTokens} the calls' images cost ({@link ImageTokens}), which no tokenizer counts. */
            int jtokkitImageTokens;
            int jtokkitCompletionTokens;
            int jtokkitReasoningTokens;
            int jtokkitTotalTokens;
            @Nullable String jtokkitEncoding;
            boolean jtokkitModelMatched = true;
            /** Sum of streamed reasoning-text chars, a token fallback when the provider returns 0 reasoning_tokens. */
            int reasoningChars;
            /** True once a call has detected reasoning, which gates that fallback. */
            boolean reasoningDetected;
            /**
             * The first of these calls' prompt and cache reads (JF-151): only the model's first call of the turn can
             * reuse what its previous turn cached, so a fallback's call ahead of it does not stand in for it.
             */
            int firstPromptTokens;
            int firstJtokkitPromptTokens;
            int firstCachedTokens;

            void add(StreamAccumulator acc) {
                var u = acc.usage;
                // A first call that reported nothing stays 0: the second reads what the first just cached.
                if (calls == 0) {
                    firstPromptTokens = u != null ? u.promptTokens() : 0;
                    firstCachedTokens = u != null ? u.cachedTokens() : 0;
                    firstJtokkitPromptTokens = acc.promptTokenEstimate != null
                            ? acc.promptTokenEstimate.promptTokens() : 0;
                }
                calls++;
                if (u != null) {
                    providerUsage = true;
                    promptTokens += u.promptTokens();
                    completionTokens += u.completionTokens();
                    totalTokens += u.totalTokens();
                    reasoningTokens += u.reasoningTokens();
                    cachedTokens += u.cachedTokens();
                    cacheCreationTokens += u.cacheCreationTokens();
                    costUsd += u.costUsd();
                    providerMetrics = providerMetrics.plus(u.providerMetrics());
                    var serving = u.servingProvider();
                    if (serving == null) someCallUnnamed = true;
                    else providerParts.merge(serving.toLowerCase(Locale.ROOT), ProviderPart.of(serving, u),
                            ProviderPart::plus);
                }
                addJtokkit(acc);
                if (acc.reasoningDetected) reasoningDetected = true;
                reasoningChars += acc.reasoningChars();
            }

            private void addJtokkit(StreamAccumulator acc) {
                if (acc.promptTokenEstimate == null && acc.completionTokenEstimate == null) return;
                jtokkitUsage = true;
                if (acc.promptTokenEstimate != null) {
                    jtokkitPromptTokens += acc.promptTokenEstimate.promptTokens();
                    jtokkitImageTokens += acc.promptTokenEstimate.imageTokens();
                    noteJtokkitEncoding(acc.promptTokenEstimate.encodingName(), acc.promptTokenEstimate.modelMatched());
                }
                if (acc.completionTokenEstimate != null) {
                    jtokkitCompletionTokens += acc.completionTokenEstimate.tokens();
                    noteJtokkitEncoding(acc.completionTokenEstimate.encodingName(),
                            acc.completionTokenEstimate.modelMatched());
                }
                if (acc.reasoningTokenEstimate != null) {
                    jtokkitReasoningTokens += acc.reasoningTokenEstimate.tokens();
                    noteJtokkitEncoding(acc.reasoningTokenEstimate.encodingName(),
                            acc.reasoningTokenEstimate.modelMatched());
                }
                jtokkitTotalTokens = jtokkitPromptTokens + jtokkitCompletionTokens;
            }

            private void noteJtokkitEncoding(String encoding, boolean modelMatched) {
                if (encoding != null && jtokkitEncoding == null) jtokkitEncoding = encoding;
                jtokkitModelMatched &= modelMatched;
            }

            /**
             * Whether the sums are the provider's counts rather than the local tokenizer's. With no call, every sum is
             * 0 whichever it says, and a 0 the tokenizer never measured is no estimate.
             */
            public boolean fromProvider() { return providerUsage || calls == 0; }
            public int calls() { return calls; }
            public int promptTokens() { return promptTokens; }
            public int completionTokens() { return completionTokens; }
            public int totalTokens() { return totalTokens; }
            public int reasoningTokens() { return reasoningTokens; }
            public int cachedTokens() { return cachedTokens; }
            public int cacheCreationTokens() { return cacheCreationTokens; }
            public double costUsd() { return costUsd; }
            public ProviderMetrics providerMetrics() { return providerMetrics; }
            public List<String> servingProviders() {
                return providerParts.values().stream().map(ProviderPart::provider).toList();
            }
            public List<ProviderPart> providerParts() { return List.copyOf(providerParts.values()); }
            public boolean someCallUnnamed() { return someCallUnnamed; }
            public boolean providerUsage() { return providerUsage; }
            public boolean jtokkitUsage() { return jtokkitUsage; }
            public int jtokkitPromptTokens() { return jtokkitPromptTokens; }
            public int jtokkitImageTokens() { return jtokkitImageTokens; }
            public int jtokkitCompletionTokens() { return jtokkitCompletionTokens; }
            public int jtokkitReasoningTokens() { return jtokkitReasoningTokens; }
            public int jtokkitTotalTokens() { return jtokkitTotalTokens; }
            public @Nullable String jtokkitEncoding() { return jtokkitEncoding; }
            public boolean jtokkitModelMatched() { return jtokkitModelMatched; }
            public int reasoningChars() { return reasoningChars; }
            public boolean reasoningDetected() { return reasoningDetected; }
            public int firstPromptTokens() { return firstPromptTokens; }
            public int firstJtokkitPromptTokens() { return firstJtokkitPromptTokens; }
            public int firstCachedTokens() { return firstCachedTokens; }
        }

        /** The rounds a fallback answered in place of the recorded model, under the provider and model it named. */
        public record FailoverPart(String provider, String modelId, Sums sums) {}

        private final Sums own = new Sums();
        private @Nullable FailoverPart failover;
        private @Nullable String recordedProvider;
        private @Nullable String recordedModel;
        /** True once any round returned a non-null {@link Usage}. Gates the zero-usage JSON path. */
        boolean hasProviderUsage;
        /** True once any round has a JTokkit request/response measurement. */
        boolean hasJtokkitUsage;
        /** True once any round has detected reasoning, which gates the final call's reasoning estimate. */
        boolean anyReasoningDetected;
        /** The most recent round's counts (JCLAW-1201): the context a turn ends on, where the sums are what it cost. */
        int lastPromptTokens;
        int lastJtokkitPromptTokens;
        int lastCompletionTokens;
        int lastJtokkitCompletionTokens;
        int lastReasoningTokens;
        int lastJtokkitReasoningTokens;
        int lastReasoningChars;
        int lastCachedTokens;
        /** The last call's {@link StreamAccumulator#writeMs}. */
        long lastWriteMs;
        /** The final call's request as the local tokenizer measured it; null when that call was not measured. */
        TokenUsageEstimator.@Nullable ChatRequestTokens lastPromptEstimate;
        /**
         * Wall-clock nanoTime at the first reasoning chunk anywhere in this
         * turn (any round). Set on the first {@code addRound} that sees a
         * non-zero {@link StreamAccumulator#reasoningStartNanos}; never
         * overwritten — matches the frontend's "stamp once" semantics.
         */
        private volatile long turnReasoningStartNanos = 0L;
        /**
         * Wall-clock nanoTime at the first content chunk anywhere in this
         * turn (any round). Same first-non-zero-wins propagation rule as
         * {@link #turnReasoningStartNanos}. Stays 0 if the turn was
         * reasoning-only (no content streamed); see
         * {@link #reasoningDurationMs} for that fallback.
         */
        private volatile long turnFirstContentNanos = 0L;
        /**
         * Concatenated reasoning text across every LLM round in the turn.
         * Matches what the frontend bubble displays live (reasoning SSE
         * events stream in across all rounds before the first content byte)
         * so persisting this and rendering it on conversation reload keeps
         * historical bubbles consistent with how they first appeared.
         */
        private final StringBuilder reasoningText = new StringBuilder();

        /**
         * A call the turn started and canceled unseen (JF-377). Its provider bills it, but it is no part of the
         * reply, so it stays out of the sums, which the answering model's prices apply to.
         *
         * @param providerUsage whether the counts are the provider's, which only a call that finished reports;
         *                      otherwise they are the local tokenizer's
         * @param costUsd       the cost the provider reported, or 0 when it reported none
         * @param promptPrice   the model's price per million prompt tokens, or -1 when unknown, as is
         *                      {@code completionPrice}
         */
        public record DiscardedCall(String provider, String modelId, int promptTokens, int completionTokens,
                                    boolean providerUsage, double costUsd, double promptPrice, double completionPrice) {}

        private @Nullable DiscardedCall discarded;

        /**
         * The tokens of the calls that named one serving provider, and OpenRouter's upstream costs for them, under the
         * provider's spelling in the first of those calls.
         */
        public record ProviderPart(String provider, int prompt, int cached, int cacheCreation, int completion,
                                   double upstreamPromptCost, double upstreamCompletionCost) {

            public static final String UPSTREAM_PROMPT_COST = "cost_details.upstream_inference_prompt_cost";
            public static final String UPSTREAM_COMPLETION_COST = "cost_details.upstream_inference_completions_cost";

            static ProviderPart of(String provider, Usage u) {
                var costs = u.providerMetrics().values();
                return new ProviderPart(provider, u.promptTokens(), u.cachedTokens(), u.cacheCreationTokens(),
                        u.completionTokens(), costs.getOrDefault(UPSTREAM_PROMPT_COST, 0d),
                        costs.getOrDefault(UPSTREAM_COMPLETION_COST, 0d));
            }

            ProviderPart plus(ProviderPart other) {
                return new ProviderPart(provider, prompt + other.prompt, cached + other.cached,
                        cacheCreation + other.cacheCreation, completion + other.completion,
                        upstreamPromptCost + other.upstreamPromptCost,
                        upstreamCompletionCost + other.upstreamCompletionCost);
            }
        }

        public synchronized void discarded(DiscardedCall call) {
            discarded = call;
        }

        public synchronized @Nullable DiscardedCall discarded() {
            return discarded;
        }

        /**
         * The provider and model the turn's usage record names. A round another model answered, as the fallback does
         * whether or not it is on the same provider, is then kept in {@link #failover()}. Unset, every round counts in
         * {@link #own()}, as for a call that records the model which answered it.
         */
        public synchronized void recordedOn(String provider, String modelId) {
            recordedProvider = provider;
            recordedModel = modelId;
        }

        /** The provider {@link #recordedOn} named; null when none was. */
        public synchronized @Nullable String recordedProvider() {
            return recordedProvider;
        }

        /** The model {@link #recordedOn} named; null when none was. */
        public synchronized @Nullable String recordedModel() {
            return recordedModel;
        }

        /**
         * Whether the record has a part for the calls {@code modelId} on {@code provider} would answer from here on: it
         * holds the recorded model's calls and one other's, and the recorded name can move only while its model has
         * answered none.
         */
        public synchronized boolean canHold(String provider, String modelId) {
            var other = failover;
            return own.calls == 0 || other == null || recorded(provider, modelId)
                    || (provider.equals(other.provider()) && modelId.equals(other.modelId()));
        }

        /**
         * The rest of the turn runs on {@code modelId} of {@code provider}: the record names it when the recorded model
         * has answered no call, and otherwise keeps its name, the new model's calls going to {@link #failover()}.
         */
        public synchronized void handedTo(String provider, String modelId) {
            if (own.calls == 0) recordedOn(provider, modelId);
        }

        private boolean recorded(String provider, String modelId) {
            return provider.equals(recordedProvider) && modelId.equals(recordedModel);
        }

        /** The recorded model's calls: the usage record's own counts. */
        public synchronized Sums own() {
            return own;
        }

        public synchronized @Nullable FailoverPart failover() {
            return failover;
        }

        /** Fold one call into the turn: into the sums of the model that answered it, and into the turn's context. */
        public synchronized void addRound(StreamAccumulator acc) {
            if (acc == null) return;
            lastWriteMs = acc.writeMs();
            lastPromptEstimate = acc.promptTokenEstimate;
            var u = acc.usage;
            if (u != null) {
                hasProviderUsage = true;
                lastPromptTokens = u.promptTokens();
                lastCompletionTokens = u.completionTokens();
                lastReasoningTokens = u.reasoningTokens();
                lastCachedTokens = u.cachedTokens();
            }
            if (acc.promptTokenEstimate != null || acc.completionTokenEstimate != null) {
                hasJtokkitUsage = true;
                if (acc.promptTokenEstimate != null) lastJtokkitPromptTokens = acc.promptTokenEstimate.promptTokens();
                if (acc.completionTokenEstimate != null) lastJtokkitCompletionTokens = acc.completionTokenEstimate.tokens();
                if (acc.reasoningTokenEstimate != null) lastJtokkitReasoningTokens = acc.reasoningTokenEstimate.tokens();
            }
            var servedProvider = acc.servedProvider;
            var servedModel = acc.servedModel;
            if (recordedProvider != null && servedProvider != null && servedModel != null
                    && !recorded(servedProvider, servedModel)) {
                // A turn resolves its fallback once, and a routed one is promoted only to a model that canHold allows, so
                // every such round names the same provider and model.
                var part = failover;
                if (part == null) {
                    part = new FailoverPart(servedProvider, servedModel, new Sums());
                    failover = part;
                }
                part.sums().add(acc);
            } else {
                own.add(acc);
            }
            if (acc.reasoningDetected) anyReasoningDetected = true;
            lastReasoningChars = acc.reasoningChars();
            reasoningText.append(acc.reasoningText());
            if (acc.reasoningStartNanos != 0L && turnReasoningStartNanos == 0L) {
                turnReasoningStartNanos = acc.reasoningStartNanos;
            }
            if (acc.firstContentNanos != 0L && turnFirstContentNanos == 0L) {
                turnFirstContentNanos = acc.firstContentNanos;
            }
        }

        /** Returns the aggregated reasoning text, or {@code null} if nothing was streamed. */
        public synchronized @Nullable String reasoningText() {
            return reasoningText.isEmpty() ? null : reasoningText.toString();
        }

        /**
         * Milliseconds from the first reasoning chunk of this turn to the
         * first content chunk of this turn. Matches the frontend's live
         * {@code _thinkingDurationMs} measurement so a turn shows the same
         * "Thought for X seconds" value during streaming and after reload.
         *
         * <p>Reasoning-only turns (no content ever streamed) fall back to
         * {@code turnEndNanos} — pass {@code System.nanoTime()} from the
         * caller at end-of-turn. Returns 0 when no reasoning was detected
         * (so the persistence layer can omit the field, matching the
         * pre-feature historical-message rendering).
         */
        public synchronized long reasoningDurationMs(long turnEndNanos) {
            if (turnReasoningStartNanos == 0L) return 0L;
            long endNanos = turnFirstContentNanos != 0L ? turnFirstContentNanos : turnEndNanos;
            long diffNanos = endNanos - turnReasoningStartNanos;
            return diffNanos > 0L ? diffNanos / 1_000_000L : 0L;
        }

        // Record-style read accessors so app/agents/UsageMetricsBuilder reads
        // the cumulative counters without reaching into the fields directly
        // (JCLAW-725). Plain reads, no synchronization — identical semantics to
        // the former direct field access; the counters are only read after the
        // turn's rounds have all folded in. The sums' accessors read own().
        public int lastPromptTokens() { return lastPromptTokens; }
        public int lastJtokkitPromptTokens() { return lastJtokkitPromptTokens; }
        public int lastCompletionTokens() { return lastCompletionTokens; }
        public int lastJtokkitCompletionTokens() { return lastJtokkitCompletionTokens; }
        public int lastReasoningTokens() { return lastReasoningTokens; }
        public int lastJtokkitReasoningTokens() { return lastJtokkitReasoningTokens; }
        public int lastReasoningChars() { return lastReasoningChars; }
        public int lastCachedTokens() { return lastCachedTokens; }
        public long lastWriteMs() { return lastWriteMs; }
        public TokenUsageEstimator.@Nullable ChatRequestTokens lastPromptEstimate() { return lastPromptEstimate; }
        public boolean hasProviderUsage() { return hasProviderUsage; }
        public boolean hasJtokkitUsage() { return hasJtokkitUsage; }
        public boolean anyReasoningDetected() { return anyReasoningDetected; }
        public int firstPromptTokens() { return own.firstPromptTokens; }
        public int firstJtokkitPromptTokens() { return own.firstJtokkitPromptTokens; }
        public int firstCachedTokens() { return own.firstCachedTokens; }
        public int calls() { return own.calls; }
        public int promptTokens() { return own.promptTokens; }
        public int completionTokens() { return own.completionTokens; }
        public int totalTokens() { return own.totalTokens; }
        public int reasoningTokens() { return own.reasoningTokens; }
        public int cachedTokens() { return own.cachedTokens; }
        public int cacheCreationTokens() { return own.cacheCreationTokens; }
        public double costUsd() { return own.costUsd; }
        public ProviderMetrics providerMetrics() { return own.providerMetrics; }
        public List<String> servingProviders() { return own.servingProviders(); }
        public List<ProviderPart> providerParts() { return own.providerParts(); }
        public boolean someCallUnnamed() { return own.someCallUnnamed; }
        public int reasoningChars() { return own.reasoningChars; }
        public boolean reasoningDetected() { return own.reasoningDetected; }
        public int jtokkitPromptTokens() { return own.jtokkitPromptTokens; }
        public int jtokkitImageTokens() { return own.jtokkitImageTokens; }
        public int jtokkitCompletionTokens() { return own.jtokkitCompletionTokens; }
        public int jtokkitReasoningTokens() { return own.jtokkitReasoningTokens; }
        public int jtokkitTotalTokens() { return own.jtokkitTotalTokens; }
        public @Nullable String jtokkitEncoding() { return own.jtokkitEncoding; }
        public boolean jtokkitModelMatched() { return own.jtokkitModelMatched; }
    }
}
