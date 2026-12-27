import agents.AgentRunner;
import agents.PromptAnchor;
import agents.UsageMetricsBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmProvider;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderMetrics;
import llm.LlmTypes.Usage;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * JCLAW-76 — verifies that {@code UsageMetricsBuilder.buildUsageJson} surfaces
 * token counts summed across every LLM round in a turn, not just the
 * first round's values. Exercises the pure helper directly against a
 * {@link LlmProvider.TurnUsage} built up via {@link LlmProvider.TurnUsage#addRound}
 * so no streaming harness is needed.
 */
class AgentRunnerUsageTest extends UnitTest {

    // --- TurnUsage folding ---

    @Test
    void turnUsageSumsTokensAcrossRounds() {
        var t = new LlmProvider.TurnUsage();
        t.addRound(roundWithUsage(new Usage(100, 10, 110, 5, 20, 0)));
        t.addRound(roundWithUsage(new Usage(200, 50, 250, 15, 30, 2)));
        t.addRound(roundWithUsage(new Usage(150, 800, 950, 0, 25, 0)));

        assertEquals(450, t.promptTokens());
        assertEquals(150, t.lastPromptTokens(), "JCLAW-1201: the final round's prompt, not the sum");
        assertEquals(860, t.completionTokens());
        assertEquals(1310, t.totalTokens());
        assertEquals(20, t.reasoningTokens());
        assertEquals(75, t.cachedTokens());
        assertEquals(2, t.cacheCreationTokens());
        assertTrue(t.hasProviderUsage());
        assertEquals(800, t.lastCompletionTokens());
        assertEquals(0, t.lastReasoningTokens());
        assertEquals(25, t.lastCachedTokens());
    }

    @Test
    void turnUsageIsEmptyWhenNoRoundsReportUsage() {
        var t = new LlmProvider.TurnUsage();
        t.addRound(roundWithUsage(null));                 // provider returned no usage
        t.addRound(roundWithUsage(null));

        assertFalse(t.hasProviderUsage());
        assertEquals(0, t.promptTokens());
        assertEquals(0, t.completionTokens());
    }

    @Test
    void turnUsageTracksJtokkitMeasurementsSeparatelyFromProviderUsage() {
        var t = new LlmProvider.TurnUsage();
        var round = LlmProvider.StreamAccumulator.builder()
                .usage(new Usage(100, 10, 110, 0, 0, 0))
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(
                        40, 5, 45, "cl100k_base", false))
                .completionTokenEstimate(new TokenUsageEstimator.TokenCount(
                        12, "cl100k_base", false))
                .build();

        t.addRound(round);

        assertTrue(t.hasProviderUsage());
        assertTrue(t.hasJtokkitUsage());
        assertEquals(100, t.promptTokens(), "provider usage remains authoritative");
        assertEquals(45, t.jtokkitPromptTokens());
        assertEquals(45, t.lastJtokkitPromptTokens());
        assertEquals(12, t.jtokkitCompletionTokens());
        assertEquals(57, t.jtokkitTotalTokens());
    }

    @Test
    void turnUsageAccumulatesReasoningCharsAndDetectedFlagAcrossRounds() {
        var t = new LlmProvider.TurnUsage();
        var round1 = LlmProvider.StreamAccumulator.builder().reasoningDetected(true).build();
        round1.appendReasoningText("First round reasoning text");    // 26 chars
        t.addRound(round1);

        var round2 = LlmProvider.StreamAccumulator.builder().reasoningDetected(true).build();
        round2.appendReasoningText("second round thinking");         // 21 chars
        t.addRound(round2);

        assertTrue(t.reasoningDetected());
        assertEquals(47, t.reasoningChars());
    }

    // --- buildUsageJson output ---

    @Test
    void buildUsageJsonSumsAllDimensionsAcrossRounds() {
        // Simulates a two-round tool-using turn on Claude 3.7 Sonnet where
        // round 1 was the brief "call the tool" thinking and round 2 was
        // the 800-token synthesis. Pre-JCLAW-76 the emitted JSON reported
        // only round 1's numbers (10 prompt, 5 reasoning, 10 completion).
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(100, 10, 110, 5, 0, 0)));
        turn.addRound(roundWithUsage(new Usage(200, 800, 1000, 15, 0, 0)));

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertEquals(300, obj.get("prompt").getAsInt());
        assertEquals(200, obj.get("lastPrompt").getAsInt(), "JCLAW-1201: the meter's fill is the final call");
        assertEquals(810, obj.get("completion").getAsInt());
        assertEquals(1110, obj.get("total").getAsInt());
        assertEquals(20, obj.get("reasoning").getAsInt());
    }

    @Test
    void buildUsageJsonSingleRoundIsUnchangedFromPreFixBehavior() {
        // AC5 regression guard: a turn with zero tool rounds must produce
        // byte-equivalent numbers to pre-fix behavior. Everything lines up
        // with round 1's numbers because there are no later rounds to fold.
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(500, 300, 800, 50, 100, 0)));

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertEquals(500, obj.get("prompt").getAsInt());
        assertEquals(300, obj.get("completion").getAsInt());
        assertEquals(800, obj.get("total").getAsInt());
        assertEquals(50, obj.get("reasoning").getAsInt());
        assertEquals(100, obj.get("cached").getAsInt());
    }

    @Test
    void buildUsageJsonOmitsTokenFieldsWhenNoProviderUsage() {
        // When no round returned Usage (e.g. canceled pre-first-chunk), the
        // emitted JSON drops to a compact durationMs-only shape so the
        // frontend stats pills stay in a valid "no usage info" state instead
        // of misleading zero counts.
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(null));

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        assertFalse(json.contains("\"prompt\""), "no prompt field when zero usage: " + json);
        assertFalse(json.contains("\"completion\""), "no completion field when zero usage: " + json);
        assertTrue(json.contains("\"durationMs\""), "durationMs always present: " + json);
    }

    @Test
    void buildUsageJsonFallsBackToJtokkitWhenProviderUsageMissing() {
        var round = LlmProvider.StreamAccumulator.builder()
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(
                        20, 4, 24, "cl100k_base", false))
                .completionTokenEstimate(new TokenUsageEstimator.TokenCount(
                        8, "cl100k_base", false))
                .reasoningTokenEstimate(new TokenUsageEstimator.TokenCount(
                        3, "cl100k_base", false))
                .reasoningDetected(true)
                .build();
        round.appendReasoningText("reasoning");

        var turn = new LlmProvider.TurnUsage();
        turn.addRound(round);

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertEquals(24, obj.get("prompt").getAsInt());
        assertEquals(8, obj.get("completion").getAsInt());
        assertEquals(32, obj.get("total").getAsInt());
        assertEquals(3, obj.get("reasoning").getAsInt());
        assertEquals("jtokkit", obj.get("usageSource").getAsString());
        assertTrue(obj.get("estimated").getAsBoolean());
        assertEquals(24, obj.get("jtokkitPrompt").getAsInt());
        assertEquals("cl100k_base", obj.get("jtokkitEncoding").getAsString());
        assertEquals(8, obj.get("lastCompletion").getAsInt());
        assertEquals(3, obj.get("lastReasoning").getAsInt());
        assertEquals(0, obj.get("lastCached").getAsInt());
    }

    @Test
    void buildUsageJsonFallsBackToReasoningCharsWhenReasoningTokensZero() {
        // Several providers (Ollama Cloud on glm-5.1, some OpenRouter routes)
        // stream reasoning text but omit reasoning_tokens in the usage block.
        // The helper falls back to a char-count estimate (~4 chars per token)
        // so the reasoning badge stays truthy. This case also exercises the
        // cumulative reasoningChars across rounds.
        var turn = new LlmProvider.TurnUsage();

        var round1 = LlmProvider.StreamAccumulator.builder()
                .usage(new Usage(100, 10, 110, 0, 0, 0))  // reasoning_tokens = 0
                .reasoningDetected(true)
                .build();
        round1.appendReasoningText("A".repeat(200));
        turn.addRound(round1);

        var round2 = LlmProvider.StreamAccumulator.builder()
                .usage(new Usage(150, 400, 550, 0, 0, 0))  // reasoning_tokens = 0
                .reasoningDetected(true)
                .build();
        round2.appendReasoningText("B".repeat(100));
        turn.addRound(round2);

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        // 300 chars / 4 chars-per-token, rounded up = 75
        assertEquals(75, obj.get("reasoning").getAsInt());
        assertEquals(25, obj.get("lastReasoning").getAsInt(), "the final round's 100 chars alone");
    }

    @Test
    void theMetersBreakdownIsTheFinalCallNotTheTurnsSum() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(240_000, 1_200, 241_200, 300, 239_000, 0)));
        turn.addRound(roundWithUsage(new Usage(254_000, 900, 254_900, 150, 253_000, 0)));

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertEquals(900, obj.get("lastCompletion").getAsInt());
        assertEquals(150, obj.get("lastReasoning").getAsInt());
        assertEquals(253_000, obj.get("lastCached").getAsInt());
        assertEquals(492_000, obj.get("cached").getAsInt(), "the cost keeps every call's cache reads");
    }

    @Test
    void reasoningDurationMatchesFrontendLiveSemantics_singleRound() {
        // The persisted "Thought for X seconds" must equal what the user saw
        // streaming live — first reasoning chunk → first content chunk of the
        // turn. For a single-round turn that's just the round's own span,
        // here 2 ms on the nanoTime clock.
        var round = LlmProvider.StreamAccumulator.builder()
                .usage(new Usage(100, 10, 110, 5, 0, 0))
                .timing(1_000_000_000L, 1_002_000_000L, 0L)
                .build();

        var turn = new LlmProvider.TurnUsage();
        turn.addRound(round);

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertTrue(obj.has("reasoningDurationMs"), "duration field present for single-round turn: " + json);
        assertEquals(2L, obj.get("reasoningDurationMs").getAsLong(), "the round's reasoning span: " + json);
    }

    @Test
    void reasoningDurationSpansToolGapBetweenRounds() {
        // The actual bug: tool-using turns showed 1.23s persisted vs 9.60s
        // live because the persisted value was anchored to round 1's
        // reasoning span only, missing the tool-execution gap and any
        // subsequent rounds. Now the turn-level measurement runs from the
        // first reasoning chunk of round 1 to the first content chunk of
        // whatever round eventually emits content.
        // Round 1 reasons from 1 s on the nanoTime clock and emits no content (only tool calls fire in real flows).
        var round1 = LlmProvider.StreamAccumulator.builder()
                .usage(new Usage(100, 0, 100, 5, 0, 0))
                .timing(1_000_000_000L, 0L, 0L)
                .build();

        var turn = new LlmProvider.TurnUsage();
        turn.addRound(round1);

        // Simulate tool execution gap — far longer than the in-round
        // reasoning span, so round-1-anchored timing would massively
        // underreport the user-perceived wait. Round 2 streams content
        // directly, 20 ms after round 1 began reasoning.
        var round2 = LlmProvider.StreamAccumulator.builder()
                .usage(new Usage(150, 50, 200, 0, 0, 0))
                .timing(0L, 1_020_000_000L, 0L)
                .build();
        turn.addRound(round2);

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertTrue(obj.has("reasoningDurationMs"), "duration field present: " + json);
        assertEquals(0L, round1.reasoningDurationMs(), "round 1's own reasoning span");
        assertEquals(20L, obj.get("reasoningDurationMs").getAsLong(),
                "the turn-level duration runs to round 2's first content, the inter-round gap included: " + json);
    }

    @Test
    void reasoningDurationFallsBackToTurnEndWhenNoContentEverStreams() {
        // Reasoning-only response (some providers, or tool-only turns where
        // no content ever streams). Per-frontend convention the timer stops
        // at stream completion; backend equivalent uses the turnEndNanos
        // passed by buildUsageJson at end-of-turn.
        var round = LlmProvider.StreamAccumulator.builder()
                .usage(new Usage(50, 0, 50, 5, 0, 0))
                .build();
        round.appendReasoningText("thought but never emitted content");

        var turn = new LlmProvider.TurnUsage();
        turn.addRound(round);

        var duration = turn.reasoningDurationMs(round.reasoningStartNanos() + 5_000_000L);

        assertEquals(5L, duration, "reasoning-only turn must use turnEndNanos as fallback");
    }

    @Test
    void noteFirstContentChunkIsIdempotentSoEmptyContentChunksDontCollapseDuration() {
        // Regression for the v0.10.30 bug: OpenAI-compatible providers emit
        // chunks where the `content` field is always present in the schema
        // and defaults to "" when the chunk only carries reasoning. The
        // streaming callback's outer guard now skips empty-content chunks,
        // but verify here that even if noteFirstContentChunk DID fire on
        // the same instant as appendReasoningText, the idempotency check
        // protects subsequent (real) content chunks from re-stamping
        // firstContentNanos. This ensures the actual "first non-empty
        // content" instant wins.
        var acc = new LlmProvider.StreamAccumulator();
        // Simulate the racy pattern: reasoning chunk and a hypothetical
        // empty-content stamp landing in the same nanosecond.
        acc.appendReasoningText("reasoning");
        acc.noteFirstContentChunk();   // first call records this instant
        var earlyContentNanos = acc.firstContentNanos();

        awaitClockPast(earlyContentNanos);
        acc.noteFirstContentChunk();   // second call MUST be idempotent

        assertEquals(earlyContentNanos, acc.firstContentNanos(),
                "noteFirstContentChunk must record only the first call's instant");
    }

    @Test
    void roundLocalReasoningDurationStillUsesLastReasoningChunkForMultiChunk() {
        // Defensive: the per-round reasoningDurationMs (kept for diagnostic
        // use) anchors to the last appendReasoningText call. noteFirstContentChunk
        // must not push reasoningEndNanos forward when reasoning was already
        // multi-chunk (would over-report by the gap to first content).
        var acc = new LlmProvider.StreamAccumulator();
        acc.appendReasoningText("first");
        awaitClockPast(acc.reasoningStartNanos());
        acc.appendReasoningText("second");
        var reasoningEndBeforeBookend = acc.reasoningEndNanos();
        assertTrue(reasoningEndBeforeBookend > acc.reasoningStartNanos(),
                "setup sanity: multi-chunk reasoning ends after it starts");

        awaitClockPast(reasoningEndBeforeBookend);
        acc.noteFirstContentChunk();

        assertEquals(reasoningEndBeforeBookend, acc.reasoningEndNanos(),
                "bookend must not extend reasoningEndNanos when reasoning was multi-chunk");
    }

    @Test
    void buildUsageJsonIncludesModelPricingWhenProvided() {
        // ModelInfo carries per-token pricing that the frontend multiplies
        // against token counts to render the $ badge. Pricing fields ride
        // into the same usage JSON object so the frontend gets everything
        // it needs in one payload.
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(1000, 500, 1500, 0, 0, 0)));

        var model = new ModelInfo("test-model", "Test", 128000, 4096, false,
                3.0, 15.0, 0.30, 3.75);

        var json = UsageMetricsBuilder.buildUsageJson(turn, model, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertEquals(3.0, obj.get("promptPrice").getAsDouble(), 0.001);
        assertEquals(15.0, obj.get("completionPrice").getAsDouble(), 0.001);
    }

    @Test
    void buildUsageJsonPersistsModelIdentityAndContextWindow() {
        // JCLAW-107: each emitted message carries the agent's modelProvider +
        // modelId plus the model's contextWindow so JCLAW-108's per-conversation
        // cost aggregator can attribute every turn's cost to the model that
        // actually ran it — without re-resolving provider config at read time.
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(1000, 500, 1500, 0, 0, 0)));
        var model = new ModelInfo("flash-preview", "Google Flash Preview", 128000, 8192, false,
                0.30, 2.50, 0.08, 0.38);

        var agent = new Agent();
        agent.modelProvider = "openrouter";
        agent.modelId = "flash-preview";

        var json = UsageMetricsBuilder.buildUsageJson(turn, model, System.currentTimeMillis(), agent, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertEquals("openrouter", obj.get("modelProvider").getAsString());
        assertEquals("flash-preview", obj.get("modelId").getAsString());
        assertEquals(128000, obj.get("contextWindow").getAsInt());
        // Pricing fields remain alongside the new identity fields.
        assertEquals(0.30, obj.get("promptPrice").getAsDouble(), 0.001);
    }

    @Test
    void buildUsageJsonWritesResolvedOverrideValuesWhenConversationOverridesSet() {
        // JCLAW-108: when the conversation has a model override, the emitted
        // usageJson must attribute the turn to the OVERRIDE's modelProvider +
        // modelId, not the agent's underlying fields. This is what makes
        // per-turn cost attribution correct across mid-conversation switches.
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(1000, 500, 1500, 0, 0, 0)));
        var model = new ModelInfo("override-model", "Override", 100000, 4096, false,
                1.0, 2.0, 0.1, 0.2);

        var agent = new Agent();
        agent.modelProvider = "agent-provider";
        agent.modelId = "agent-model";

        var conversation = new Conversation();
        conversation.modelProviderOverride = "override-provider";
        conversation.modelIdOverride = "override-model";

        var json = UsageMetricsBuilder.buildUsageJson(turn, model, System.currentTimeMillis(), agent, conversation);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertEquals("override-provider", obj.get("modelProvider").getAsString(),
                "override provider wins over agent's: " + json);
        assertEquals("override-model", obj.get("modelId").getAsString(),
                "override model wins over agent's: " + json);
    }

    @Test
    void buildUsageJsonFallsBackToAgentWhenOverrideIsHalfSet() {
        // Defensive: if only one of the two override columns is non-null,
        // treat it as no-override (writing a half-override is undefined per
        // ConversationService.setModelOverride). The resolved identity comes
        // from the agent.
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(100, 50, 150, 0, 0, 0)));

        var agent = new Agent();
        agent.modelProvider = "agent-provider";
        agent.modelId = "agent-model";

        var conversation = new Conversation();
        conversation.modelProviderOverride = "only-provider-set";
        // modelIdOverride intentionally null

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), agent, conversation);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertEquals("agent-provider", obj.get("modelProvider").getAsString());
        assertEquals("agent-model", obj.get("modelId").getAsString());
    }

    @Test
    void buildUsageJsonOmitsIdentityFieldsWhenAgentIsNull() {
        // Defensive: AgentRunner passes a non-null agent in practice, but the
        // helper must tolerate a null agent (e.g. pure-logic tests) without
        // NPE. Missing modelProvider/modelId in the output is a clearer
        // signal than a synthesized default.
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(100, 50, 150, 0, 0, 0)));

        var json = UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null);
        var obj = JsonParser.parseString(json).getAsJsonObject();

        assertFalse(obj.has("modelProvider"), "no modelProvider field when agent is null: " + json);
        assertFalse(obj.has("modelId"), "no modelId field when agent is null: " + json);
    }

    // --- JCLAW-1147: provider-specific metrics ---

    private static Usage usageWithMetrics(Map<String, Double> metrics) {
        return new Usage(10, 5, 15, 0, 0, 0, 0d, new ProviderMetrics(metrics));
    }

    @Test
    void turnUsageSumsProviderMetricsKeyWise() {
        // Every field collected is additive per round, which is the premise that lets
        // the turn total be a plain sum — a tool-using turn runs several rounds.
        var t = new LlmProvider.TurnUsage();
        t.addRound(roundWithUsage(usageWithMetrics(Map.of(
                "cost_details.upstream_inference_cost", 0.0001,
                "prompt_tokens_details.audio_tokens", 4d))));
        t.addRound(roundWithUsage(usageWithMetrics(Map.of(
                "cost_details.upstream_inference_cost", 0.0002))));

        var summed = t.providerMetrics().values();
        assertEquals(0.0003, summed.get("cost_details.upstream_inference_cost"), 1e-9);
        assertEquals(4d, summed.get("prompt_tokens_details.audio_tokens"), 1e-9,
                "a key present in only one round must survive the fold");
    }

    @Test
    void turnUsageProviderMetricsStayEmptyWhenNoProviderReportsAny() {
        var t = new LlmProvider.TurnUsage();
        t.addRound(roundWithUsage(new Usage(100, 10, 110, 5, 20, 0)));
        assertTrue(t.providerMetrics().isEmpty(),
                "a provider that reports nothing extra must not manufacture an empty map entry");
    }

    @Test
    void buildUsageJsonNestsProviderMetricsUnderTheirOwnKey() {
        // Nested rather than flattened: a provider adding a field named like a
        // first-class usage key must not be able to overwrite it.
        var t = new LlmProvider.TurnUsage();
        t.addRound(roundWithUsage(usageWithMetrics(Map.of(
                "cost_details.upstream_inference_cost", 0.0001705))));

        var obj = JsonParser.parseString(
                UsageMetricsBuilder.buildUsageJson(t, null, System.currentTimeMillis(), null, null))
                .getAsJsonObject();

        assertTrue(obj.has("providerMetrics"), "providerMetrics must be emitted: " + obj);
        assertEquals(0.0001705,
                obj.getAsJsonObject("providerMetrics").get("cost_details.upstream_inference_cost").getAsDouble(),
                1e-12);
    }

    @Test
    void buildUsageJsonOmitsProviderMetricsWhenThereAreNone() {
        // Absent, not an empty object — same rule costUsd follows, so a reader can tell
        // "provider said nothing" from "provider said zero".
        var t = new LlmProvider.TurnUsage();
        t.addRound(roundWithUsage(new Usage(100, 10, 110, 5, 20, 0)));

        var obj = JsonParser.parseString(
                UsageMetricsBuilder.buildUsageJson(t, null, System.currentTimeMillis(), null, null))
                .getAsJsonObject();

        assertFalse(obj.has("providerMetrics"), "no metrics means no key at all: " + obj);
    }

    @Test
    void usageConstructorsWithoutMetricsDefaultToEmpty() {
        // AC4: the pre-JCLAW-1147 construction sites must keep compiling AND keep
        // producing a non-null map, so no reader has to null-check.
        assertTrue(new Usage(1, 2, 3, 0, 0, 0).providerMetrics().isEmpty());
        assertTrue(new Usage(1, 2, 3, 0, 0, 0, 1.5d).providerMetrics().isEmpty());
        assertTrue(new Usage(1, 2, 3, 0, 0, 0, 1.5d, null).providerMetrics().isEmpty(),
                "an explicit null must normalize rather than propagate");
    }

    // --- the turn's first call (JF-151) ---

    @Test
    void theUsageRecordKeepsTheFirstCallsPromptAndCacheReadsBesideTheLast() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(1_000, 10, 1_010, 0, 220, 0)));
        turn.addRound(roundWithUsage(new Usage(1_400, 20, 1_420, 0, 1_300, 0)));
        turn.addRound(roundWithUsage(new Usage(1_800, 30, 1_830, 0, 1_700, 0)));

        var obj = usageOf(turn);

        assertEquals(1_000, obj.get("firstPrompt").getAsInt());
        assertEquals(220, obj.get("firstCached").getAsInt());
        assertEquals(1_800, obj.get("lastPrompt").getAsInt());
        assertEquals(1_700, obj.get("lastCached").getAsInt());
        assertEquals(4_200, obj.get("prompt").getAsInt());
        assertEquals(3_220, obj.get("cached").getAsInt());
    }

    @Test
    void aSingleCallTurnRecordsItsCallAsBothFirstAndLast() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(500, 300, 800, 0, 120, 0)));

        var obj = usageOf(turn);

        assertEquals(500, obj.get("firstPrompt").getAsInt());
        assertEquals(120, obj.get("firstCached").getAsInt());
        assertEquals(500, obj.get("lastPrompt").getAsInt());
        assertEquals(120, obj.get("lastCached").getAsInt());
    }

    @Test
    void aProviderThatReportsNoCacheReadsRecordsFirstCachedAsZero() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(new Usage(600, 10, 610, 0, 0, 0)));
        turn.addRound(roundWithUsage(new Usage(650, 10, 660, 0, 0, 0)));

        var obj = usageOf(turn);

        assertEquals(600, obj.get("firstPrompt").getAsInt());
        assertEquals(0, obj.get("firstCached").getAsInt());
        assertEquals(0, obj.get("cached").getAsInt());
    }

    @Test
    void anEstimatedTurnTakesItsFirstPromptFromTheFirstCallsEstimate() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(LlmProvider.StreamAccumulator.builder()
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(20, 4, 24, "cl100k_base", false))
                .build());
        turn.addRound(LlmProvider.StreamAccumulator.builder()
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(36, 4, 40, "cl100k_base", false))
                .build());

        var obj = usageOf(turn);

        assertEquals(24, obj.get("firstPrompt").getAsInt());
        assertEquals(0, obj.get("firstCached").getAsInt());
        assertEquals(40, obj.get("lastPrompt").getAsInt());
    }

    @Test
    void aFirstCallThatReportedNoUsageIsNotStoodInForByTheSecond() {
        // The second call reads what the first just cached, so standing it in would overstate reuse across turns.
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(roundWithUsage(null));
        turn.addRound(roundWithUsage(new Usage(900, 10, 910, 0, 850, 0)));

        var obj = usageOf(turn);

        assertEquals(0, obj.get("firstPrompt").getAsInt());
        assertEquals(0, obj.get("firstCached").getAsInt());
        assertEquals(900, obj.get("lastPrompt").getAsInt());
    }

    // --- calls and writing time, for the message's usage popover ---

    @Test
    void theUsageRecordCountsEveryModelCallOfTheReply() {
        var three = new LlmProvider.TurnUsage();
        three.addRound(roundWithUsage(new Usage(100, 10, 110, 0, 0, 0)));
        three.addRound(roundWithUsage(null));
        three.addRound(roundWithUsage(new Usage(300, 30, 330, 0, 0, 0)));
        var one = new LlmProvider.TurnUsage();
        one.addRound(roundWithUsage(new Usage(100, 10, 110, 0, 0, 0)));

        assertEquals(3, usageOf(three).get("calls").getAsInt(), "a call that reported no usage still ran");
        assertEquals(1, usageOf(one).get("calls").getAsInt());
    }

    @Test
    void theWritingTimeIsTheFinalCallsFromItsFirstThinkingChunkToItsEnd() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(timedRound(0L, 1_000_000_000L, 1_900_000_000L));
        turn.addRound(timedRound(5_000_000_000L, 5_200_000_000L, 5_700_000_000L));

        assertEquals(700, usageOf(turn).get("lastWriteMs").getAsLong());
    }

    @Test
    void aCallThatDidNotThinkIsTimedFromItsFirstVisibleWord() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(timedRound(0L, 2_000_000_000L, 2_250_000_000L));

        assertEquals(250, usageOf(turn).get("lastWriteMs").getAsLong());
    }

    @Test
    void aFinalCallThatStreamedNothingRecordsNoWritingTimeEvenWhenAnEarlierCallDid() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(timedRound(0L, 1_000_000_000L, 1_500_000_000L));
        turn.addRound(timedRound(0L, 0L, 3_000_000_000L));

        var obj = usageOf(turn);

        assertFalse(obj.has("lastWriteMs"), "an earlier call's time is not the final call's: " + obj);
        assertEquals(2, obj.get("calls").getAsInt());
    }

    @Test
    void aCallStillRunningHasNoWritingTime() {
        assertEquals(0L, timedRound(1_000_000_000L, 1_100_000_000L, 0L).writeMs());
        assertEquals(100L, timedRound(1_000_000_000L, 1_100_000_000L, 1_100_000_000L).writeMs(),
                "thinking that starts first opens the window");
    }

    // --- per-round context frame ---

    @Test
    void eachRoundReportsTheContextItRanOnSoTheMeterMovesMidTurn() {
        var turn = new LlmProvider.TurnUsage();
        var statuses = new ArrayList<String>();
        UsageMetricsBuilder.addRoundAndReport(turn, roundWithUsage(new Usage(100, 10, 110, 0, 0, 0)), statusSink(statuses));
        UsageMetricsBuilder.addRoundAndReport(turn, roundWithUsage(new Usage(250, 20, 270, 0, 0, 0)), statusSink(statuses));

        assertEquals(List.of("{\"contextTokens\":100}", "{\"contextTokens\":250}"), statuses);
        assertEquals(350, turn.promptTokens(), "the round still folds into the turn");
    }

    @Test
    void aRoundWithoutProviderUsageReportsTheEstimatedContext() {
        var turn = new LlmProvider.TurnUsage();
        var statuses = new ArrayList<String>();
        var estimated = LlmProvider.StreamAccumulator.builder()
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(40, 5, 45, "cl100k_base", false))
                .build();
        UsageMetricsBuilder.addRoundAndReport(turn, estimated, statusSink(statuses));

        assertEquals(List.of("{\"contextTokens\":45}"), statuses);
    }

    @Test
    void aRoundThatMeasuredNothingReportsNothing() {
        var statuses = new ArrayList<String>();
        UsageMetricsBuilder.addRoundAndReport(new LlmProvider.TurnUsage(), roundWithUsage(null), statusSink(statuses));

        assertTrue(statuses.isEmpty(), "a zero reading would empty the meter mid-turn: " + statuses);
    }

    @Test
    void theUsageRecordKeepsTheFinalCallsOwnEstimateOfItsRequest() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(LlmProvider.StreamAccumulator.builder().usage(new Usage(900, 30, 930, 0, 0, 0))
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(1_000, 100, 1_100, "cl100k_base", false,
                        300)).build());
        turn.addRound(LlmProvider.StreamAccumulator.builder().usage(new Usage(1_500, 40, 1_540, 0, 0, 0))
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(1_600, 100, 1_700, "cl100k_base", false,
                        300)).build());

        var recorded = usageOf(turn).getAsJsonObject(PromptAnchor.ESTIMATE_FIELD);

        assertEquals(1_700, recorded.get("prompt").getAsInt(), "the final call's, beside its lastPrompt of 1,500");
        assertEquals(300, recorded.get("fixed").getAsInt());
        assertFalse(recorded.get("modelMatched").getAsBoolean());
    }

    @Test
    void theUsageRecordCountsWhatEveryCallsImagesCostInItsEstimate() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(LlmProvider.StreamAccumulator.builder().usage(new Usage(900, 30, 930, 0, 0, 0))
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(1_000, 100, 1_100, "cl100k_base", false,
                        300, 100)).build());
        turn.addRound(LlmProvider.StreamAccumulator.builder().usage(new Usage(1_500, 40, 1_540, 0, 0, 0))
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(1_600, 100, 1_700, "cl100k_base", false,
                        300, 200)).build());

        var usage = usageOf(turn);

        assertEquals(2_800, usage.get("jtokkitPrompt").getAsInt());
        assertEquals(300, usage.get(UsageMetricsBuilder.IMAGE_TOKENS_FIELD).getAsInt(), "both calls' images");
        assertEquals(200, usage.getAsJsonObject(PromptAnchor.ESTIMATE_FIELD).get(PromptAnchor.IMAGES_FIELD).getAsInt(),
                "the final call's");
    }

    @Test
    void aTurnWhoseCallsCarriedNoImagesRecordsNoImageCost() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(LlmProvider.StreamAccumulator.builder().usage(new Usage(900, 30, 930, 0, 0, 0))
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(1_000, 100, 1_100, "cl100k_base", false,
                        300)).build());

        var usage = usageOf(turn);

        assertFalse(usage.has(UsageMetricsBuilder.IMAGE_TOKENS_FIELD), usage.toString());
        assertFalse(usage.getAsJsonObject(PromptAnchor.ESTIMATE_FIELD).has(PromptAnchor.IMAGES_FIELD), usage.toString());
    }

    @Test
    void aFinalCallThatWasNotMeasuredRecordsNoEstimateEvenWhenAnEarlierCallWas() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(LlmProvider.StreamAccumulator.builder().usage(new Usage(900, 30, 930, 0, 0, 0))
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(1_000, 100, 1_100, "cl100k_base", false,
                        300)).build());
        turn.addRound(roundWithUsage(new Usage(1_500, 40, 1_540, 0, 0, 0)));

        var usage = usageOf(turn);

        assertFalse(usage.has(PromptAnchor.ESTIMATE_FIELD), "an earlier call's estimate is not the final call's: "
                + usage);
        assertEquals(1_500, usage.get("lastPrompt").getAsInt());
    }

    // --- JF-1251: rounds a fallback answered ---

    @Test
    void aRoundAnotherProviderAnsweredIsKeptOutOfTheRecordedModelsSums() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        turn.addRound(servedRound("local", "small", new Usage(100, 5, 105, 0, 0, 0)));
        turn.addRound(servedRound("paid", "big", new Usage(200, 9, 209, 3, 50, 4, 0.0123,
                new ProviderMetrics(Map.of("cost_details.upstream_inference_cost", 0.0123)))));

        assertEquals(1, turn.calls());
        assertEquals(100, turn.promptTokens());
        assertEquals(5, turn.completionTokens());
        assertEquals(105, turn.totalTokens());
        assertEquals(0, turn.reasoningTokens());
        assertEquals(0, turn.cachedTokens());
        assertEquals(0d, turn.costUsd(), 0d);
        assertTrue(turn.providerMetrics().isEmpty());
        var failover = turn.failover();
        assertNotNull(failover);
        assertEquals(List.of("paid", "big"), List.of(failover.provider(), failover.modelId()));
        assertEquals(List.of(1, 200, 50, 4, 9, 209, 3), counts(failover.sums()));
        assertEquals(0.0123, failover.sums().costUsd(), 0d);
        assertEquals(Map.of("cost_details.upstream_inference_cost", 0.0123),
                failover.sums().providerMetrics().values());
        assertEquals(200, turn.lastPromptTokens(), "the final call is the context the turn ends on, whoever answered");
    }

    @Test
    void aRoundAnotherModelOnTheRecordedProviderAnsweredIsKeptApartToo() {
        // A synthesis retry asks the fallback without checking its provider, and a router's next-best is often on the
        // same one, so a model of the recorded provider's that is not the recorded model is a fallback too.
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("openrouter", "small");
        turn.addRound(servedRound("openrouter", "small", new Usage(100, 5, 105, 0, 0, 0)));
        turn.addRound(servedRound("openrouter", "big", new Usage(200, 9, 209, 0, 0, 0, 0.0123, ProviderMetrics.EMPTY)));

        assertEquals(List.of(1, 100, 0, 0, 5, 105, 0), counts(turn.own()));
        var failover = turn.failover();
        assertNotNull(failover);
        assertEquals(List.of("openrouter", "big"), List.of(failover.provider(), failover.modelId()));
        assertEquals(List.of(1, 200, 0, 0, 9, 209, 0), counts(failover.sums()));
    }

    @Test
    void everyRoundTheFallbackAnsweredAddsUpInOnePart() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        turn.addRound(servedRound("paid", "big", new Usage(200, 9, 209, 0, 50, 0, 0.01, ProviderMetrics.EMPTY)));
        turn.addRound(servedRound("paid", "big", new Usage(300, 11, 311, 0, 0, 0, 0.02, ProviderMetrics.EMPTY)));

        var failover = turn.failover();
        assertNotNull(failover);
        assertEquals(List.of(2, 500, 50, 0, 20, 520, 0), counts(failover.sums()));
        assertEquals(0.03, failover.sums().costUsd(), 1e-12);
        assertEquals(0, turn.calls());
    }

    @Test
    void aFallbacksCallsThatMixReportedAndUnreportedUsageCountAsTheRepliesOwnDo() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        turn.addRound(LlmProvider.StreamAccumulator.builder().servedBy("paid", "big")
                .usage(new Usage(200, 9, 209, 0, 0, 0, 0.01, ProviderMetrics.EMPTY))
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(150, 5, 155, "cl100k_base", false))
                .build());
        turn.addRound(LlmProvider.StreamAccumulator.builder().servedBy("paid", "big")
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(40, 5, 45, "cl100k_base", false))
                .completionTokenEstimate(new TokenUsageEstimator.TokenCount(12, "cl100k_base", false))
                .build());

        var failover = usageOf(turn).getAsJsonObject("failover");

        assertEquals(2, failover.get("calls").getAsInt(), failover::toString);
        assertEquals(200, failover.get("prompt").getAsInt(), "a part a call reported usage for counts as reported");
        assertEquals(9, failover.get("completion").getAsInt());
        assertEquals("provider", failover.get("usageSource").getAsString());
        assertFalse(failover.has("estimated"), failover::toString);
        assertEquals(0.01, failover.get("costUsd").getAsDouble(), 0d);
        assertEquals(0, turn.jtokkitPromptTokens(), "the reply's measurement leaves the fallback's calls out");
        assertEquals(45, turn.lastJtokkitPromptTokens());
    }

    @Test
    void aFallbackRoundThatReportedNoUsageCountsAsTheTokenizerMeasuredIt() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        turn.addRound(LlmProvider.StreamAccumulator.builder().servedBy("paid", "big")
                .promptTokenEstimate(new TokenUsageEstimator.ChatRequestTokens(40, 5, 45, "cl100k_base", false))
                .completionTokenEstimate(new TokenUsageEstimator.TokenCount(12, "cl100k_base", false))
                .build());

        var failover = usageOf(turn).getAsJsonObject("failover");

        assertEquals(45, failover.get("prompt").getAsInt(), failover::toString);
        assertEquals(12, failover.get("completion").getAsInt());
        assertEquals("jtokkit", failover.get("usageSource").getAsString());
        assertTrue(failover.get("estimated").getAsBoolean());
    }

    @Test
    void eachPartCountsItsOwnReasoning() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        var local = LlmProvider.StreamAccumulator.builder().servedBy("local", "small")
                .usage(new Usage(100, 50, 150, 0, 0, 0)).reasoningDetected(true).build();
        local.appendReasoningText("x".repeat(40));
        turn.addRound(local);
        var paid = LlmProvider.StreamAccumulator.builder().servedBy("paid", "big")
                .usage(new Usage(200, 90, 290, 70, 0, 0, 0.0123, ProviderMetrics.EMPTY)).reasoningDetected(true).build();
        paid.appendReasoningText("y".repeat(400));
        turn.addRound(paid);

        var usage = usageOf(turn);

        assertEquals(10, usage.get("reasoning").getAsInt(), "the local model's 40 chars, not the fallback's 400");
        assertEquals(70, usage.getAsJsonObject("failover").get("reasoning").getAsInt(),
                "the fallback's reported reasoning tokens");
        assertEquals(70, usage.get("lastReasoning").getAsInt(), "the final call's, whoever answered it");
    }

    @Test
    void theFirstCallIsTheRecordedModelsFirstEvenWhenAFallbackAnsweredAheadOfIt() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        turn.addRound(servedRound("paid", "big", new Usage(900, 5, 905, 0, 800, 0, 0.01, ProviderMetrics.EMPTY)));
        turn.addRound(servedRound("local", "small", new Usage(1_000, 5, 1_005, 0, 600, 0)));

        var usage = usageOf(turn);

        assertEquals(1_000, usage.get("firstPrompt").getAsInt(), usage::toString);
        assertEquals(600, usage.get("firstCached").getAsInt(), usage::toString);
    }

    // --- JF-946: a turn handed to another model ---

    @Test
    void aTurnHandedOnBeforeItsModelAnsweredIsRecordedUnderTheModelThatTookIt() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("first", "small");

        assertTrue(turn.canHold("next", "big"));
        turn.handedTo("next", "big");
        assertTrue(turn.canHold("third", "other"));
        turn.handedTo("third", "other");
        turn.addRound(servedRound("third", "other", new Usage(100, 5, 105, 0, 0, 0)));

        assertEquals("third", turn.recordedProvider());
        assertEquals("other", turn.recordedModel());
        assertEquals(1, turn.own().calls());
        assertNull(turn.failover());
    }

    @Test
    void aTurnHandedOnAfterItsModelAnsweredKeepsItsNameAndHoldsOneOtherModelsCalls() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("first", "small");
        turn.addRound(servedRound("first", "small", new Usage(100, 5, 105, 0, 0, 0)));

        assertTrue(turn.canHold("next", "big"));
        turn.handedTo("next", "big");
        assertTrue(turn.canHold("third", "other"), "the next model has answered nothing yet");
        turn.addRound(servedRound("next", "big", new Usage(200, 9, 209, 0, 0, 0)));

        assertEquals("first", turn.recordedProvider());
        assertEquals("small", turn.recordedModel());
        assertEquals(1, turn.own().calls());
        var failover = turn.failover();
        assertNotNull(failover);
        assertEquals("next", failover.provider());
        assertEquals("big", failover.modelId());
        assertEquals(1, failover.sums().calls());
        assertFalse(turn.canHold("third", "other"), "no part is left for a third model's calls");
        assertFalse(turn.canHold("next", "other"), "another model of the same provider is a third one");
        assertTrue(turn.canHold("next", "big"));
        assertTrue(turn.canHold("first", "small"));
    }

    @Test
    void withNoRecordedModelEveryRoundCountsInTheSums() {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(servedRound("local", "small", new Usage(100, 5, 105, 0, 0, 0)));
        turn.addRound(servedRound("paid", "big", new Usage(200, 9, 209, 0, 0, 0, 0.0123, ProviderMetrics.EMPTY)));

        assertEquals(2, turn.calls());
        assertEquals(300, turn.promptTokens());
        assertEquals(0.0123, turn.costUsd(), 0d);
        assertNull(turn.failover());
    }

    @Test
    void theUsageRecordWritesTheFailoverPartBesideTheRepliesOwnCounts() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        turn.addRound(servedRound("local", "small", new Usage(100, 5, 105, 0, 0, 0)));
        turn.addRound(servedRound("unregistered-paid", "big",
                new Usage(200, 9, 209, 0, 50, 0, 0.0123, ProviderMetrics.EMPTY)));

        var usage = usageOf(turn);

        assertEquals(100, usage.get("prompt").getAsInt(), usage::toString);
        assertEquals(1, usage.get("calls").getAsInt(), usage::toString);
        assertFalse(usage.has("costUsd"), usage::toString);
        assertEquals("provider", usage.get("usageSource").getAsString());
        assertEquals(JsonParser.parseString("""
                {"provider":"unregistered-paid","model":"big","prompt":200,"completion":9,"total":209,"reasoning":0,
                 "cached":50,"cacheCreation":0,"calls":1,"costUsd":0.0123,"usageSource":"provider"}"""),
                usage.get("failover"), "a provider no longer configured has no prices to record");
    }

    @Test
    void aTurnTheFallbackAnsweredWholeRecordsZeroCountsOfItsOwnAsTheProvidersNotAsAnEstimate() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        turn.addRound(servedRound("paid", "big", new Usage(200, 9, 209, 0, 0, 0, 0.0123, ProviderMetrics.EMPTY)));

        var usage = usageOf(turn);

        assertEquals(0, usage.get("prompt").getAsInt(), usage::toString);
        assertEquals(0, usage.get("calls").getAsInt(), usage::toString);
        assertEquals("provider", usage.get("usageSource").getAsString(), usage::toString);
        assertFalse(usage.has("estimated"), usage::toString);
        assertEquals(0.0123, usage.getAsJsonObject("failover").get("costUsd").getAsDouble(), 0d);
    }

    @Test
    void aTurnThatDidNotFailOverWritesNoFailoverPart() {
        var turn = new LlmProvider.TurnUsage();
        turn.recordedOn("local", "small");
        turn.addRound(servedRound("local", "small", new Usage(100, 5, 105, 0, 0, 0)));

        var usage = usageOf(turn);

        assertFalse(usage.has("failover"), usage::toString);
        assertFalse(usage.has("costUsd"), usage::toString);
    }

    // --- Helpers ---

    /** Calls, prompt, cached, cache writes, completion, total and reported reasoning tokens. */
    private static List<Integer> counts(LlmProvider.TurnUsage.Sums sums) {
        return List.of(sums.calls(), sums.promptTokens(), sums.cachedTokens(), sums.cacheCreationTokens(),
                sums.completionTokens(), sums.totalTokens(), sums.reasoningTokens());
    }

    private static LlmProvider.StreamAccumulator servedRound(String provider, String model, Usage u) {
        return LlmProvider.StreamAccumulator.builder().servedBy(provider, model).usage(u).build();
    }

    /** Waits until {@link System#nanoTime}, which the accumulator stamps with, has moved past {@code nanos}. */
    private static void awaitClockPast(long nanos) {
        AwaitFixture.await().until(() -> System.nanoTime() > nanos);
    }

    private static LlmProvider.StreamAccumulator roundWithUsage(Usage u) {
        return LlmProvider.StreamAccumulator.builder().usage(u).build();
    }

    private static LlmProvider.StreamAccumulator timedRound(long reasoningStartNanos, long firstContentNanos,
                                                            long completedNanos) {
        return LlmProvider.StreamAccumulator.builder().usage(new Usage(100, 20, 120, 0, 0, 0))
                .timing(reasoningStartNanos, firstContentNanos, completedNanos).build();
    }

    private static JsonObject usageOf(LlmProvider.TurnUsage turn) {
        return JsonParser.parseString(
                UsageMetricsBuilder.buildUsageJson(turn, null, System.currentTimeMillis(), null, null)).getAsJsonObject();
    }

    private static AgentRunner.StreamingCallbacks statusSink(List<String> statuses) {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, statuses::add, _ -> { }, _ -> { },
                _ -> { }, () -> { });
    }
}
