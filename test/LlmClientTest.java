import com.google.gson.JsonParser;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.ToolCallChunk;
import llm.LlmTypes.ToolDef;
import llm.ProviderRegistry;
import llm.ToolCallChunkMerger;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;

import java.util.List;
import java.util.Map;

class LlmClientTest extends UnitTest {

    @Test
    void chatMessageFactoryMethods() {
        var sys = ChatMessage.system("You are helpful");
        assertEquals("system", sys.role());
        assertEquals("You are helpful", sys.content());

        var user = ChatMessage.user("Hello");
        assertEquals("user", user.role());

        var asst = ChatMessage.assistant("Hi there");
        assertEquals("assistant", asst.role());

        var tool = ChatMessage.toolResult("call-1", "web_fetch", "result data");
        assertEquals("tool", tool.role());
        assertEquals("call-1", tool.toolCallId());
        assertEquals("web_fetch", tool.toolName());
    }

    @Test
    void toolDefCreation() {
        var tool = ToolDef.of("web_fetch", "Fetch a URL",
                Map.of("type", "object",
                        "properties", Map.of(
                                "url", Map.of("type", "string", "description", "The URL to fetch")
                        ),
                        "required", List.of("url")));

        assertEquals("function", tool.type());
        assertEquals("web_fetch", tool.function().name());
        assertEquals("Fetch a URL", tool.function().description());
    }

    @Test
    void providerConfigRecord() {
        var config = new ProviderConfig(
                "openrouter",
                "https://openrouter.ai/api/v1",
                "sk-test-key",
                List.of(
                        new ModelInfo("openai/gpt-4.1", "GPT-4.1", 1047576, 32768, false),
                        new ModelInfo("anthropic/claude-sonnet-4-6", "Claude Sonnet 4.6", 200000, 8192, false)
                ));

        assertEquals("openrouter", config.name());
        assertEquals(2, config.models().size());
        assertEquals("GPT-4.1", config.models().getFirst().name());
    }

    @Test
    void assistantMessageWithToolCalls() {
        var toolCalls = List.of(
                new ToolCall("call-1", "function", new FunctionCall("web_fetch", "{\"url\":\"https://example.com\"}"))
        );
        var msg = ChatMessage.assistant(null, toolCalls);
        assertEquals("assistant", msg.role());
        assertNull(msg.content());
        assertEquals(1, msg.toolCalls().size());
        assertEquals("web_fetch", msg.toolCalls().getFirst().function().name());
    }

    // --- Usage parser: verifies every field cache-related field flows from provider JSON ---

    @Test
    void parseUsageOpenAiShape() {
        // Plain OpenAI response: no caching fields at all.
        var usageObj = JsonParser.parseString("""
                {"prompt_tokens": 100, "completion_tokens": 50, "total_tokens": 150}
                """).getAsJsonObject();
        var usage = openAiProvider().parseUsage(usageObj);
        assertEquals(100, usage.promptTokens());
        assertEquals(50, usage.completionTokens());
        assertEquals(150, usage.totalTokens());
        assertEquals(0, usage.cachedTokens());
        assertEquals(0, usage.cacheCreationTokens());
        assertEquals(0, usage.reasoningTokens());
    }

    @Test
    void parseUsageOpenAiCacheReadHit() {
        // OpenAI shape with a 95% cache hit: cached_tokens nested under prompt_tokens_details.
        var usageObj = JsonParser.parseString("""
                {"prompt_tokens": 4891, "completion_tokens": 112, "total_tokens": 5003,
                 "prompt_tokens_details": {"cached_tokens": 4670},
                 "completion_tokens_details": {"reasoning_tokens": 76}}
                """).getAsJsonObject();
        var usage = openAiProvider().parseUsage(usageObj);
        assertEquals(4891, usage.promptTokens());
        assertEquals(112, usage.completionTokens());
        assertEquals(4670, usage.cachedTokens(), "cached reads must flow from prompt_tokens_details");
        assertEquals(0, usage.cacheCreationTokens(), "OpenAI routes never populate cache_creation");
        assertEquals(76, usage.reasoningTokens(), "nested reasoning tokens must flow");
    }

    @Test
    void parseUsageAnthropicCacheWriteSeed() {
        // First turn of a new conversation on an Anthropic route: cache_creation_input_tokens
        // at the top level of usage; no cached reads yet (cache is being seeded).
        var usageObj = JsonParser.parseString("""
                {"prompt_tokens": 5000, "completion_tokens": 200, "total_tokens": 5200,
                 "cache_creation_input_tokens": 4800,
                 "prompt_tokens_details": {"cached_tokens": 0}}
                """).getAsJsonObject();
        var usage = openAiProvider().parseUsage(usageObj);
        assertEquals(5000, usage.promptTokens());
        assertEquals(0, usage.cachedTokens(), "no cache reads on the seeding turn");
        assertEquals(4800, usage.cacheCreationTokens(), "cache writes must flow from top-level field");
    }

    @Test
    void parseUsageAnthropicCacheMixedReadAndWrite() {
        // A later turn where some of the prefix is already cached (reads) AND a new
        // breakpoint was added (writes). Both subsets are disjoint and both count.
        var usageObj = JsonParser.parseString("""
                {"prompt_tokens": 6000, "completion_tokens": 150, "total_tokens": 6150,
                 "cache_creation_input_tokens": 500,
                 "prompt_tokens_details": {"cached_tokens": 5000}}
                """).getAsJsonObject();
        var usage = openAiProvider().parseUsage(usageObj);
        assertEquals(6000, usage.promptTokens());
        assertEquals(5000, usage.cachedTokens());
        assertEquals(500, usage.cacheCreationTokens());
        // Implicit uncached input = 6000 - 5000 - 500 = 500; the consumer of Usage
        // computes this (not the parser), so we just sanity-check the invariant.
        assertTrue(usage.cachedTokens() + usage.cacheCreationTokens() <= usage.promptTokens());
    }

    @Test
    void parseUsageHandlesMissingFields() {
        // Robustness: empty usage object, shouldn't NPE.
        var usage = openAiProvider().parseUsage(JsonParser.parseString("{}").getAsJsonObject());
        assertEquals(0, usage.promptTokens());
        assertEquals(0, usage.completionTokens());
        assertEquals(0, usage.totalTokens());
        assertEquals(0, usage.cachedTokens());
        assertEquals(0, usage.cacheCreationTokens());
    }

    @Test
    void streamAccumulatorStartsEmpty() {
        var acc = new LlmProvider.StreamAccumulator();
        assertFalse(acc.complete());
        assertEquals("", acc.content());
        assertTrue(acc.toolCalls().isEmpty());
        assertNull(acc.error());
    }

    @Test
    void streamAccumulatorReasoningDurationIsZeroWhenNoReasoning() {
        var acc = new LlmProvider.StreamAccumulator();
        assertEquals(0L, acc.reasoningDurationMs());
        assertEquals(0L, acc.reasoningStartNanos());
        assertEquals(0L, acc.reasoningEndNanos());
    }

    @Test
    void streamAccumulatorCapturesReasoningSpan() throws Exception {
        // Simulates JCLAW-70 timing capture: first reasoning chunk stamps the
        // start, the last chunk extends the end. Duration must be positive
        // and within a sane upper bound (the ~5ms delay plus scheduler noise).
        var acc = new LlmProvider.StreamAccumulator();
        acc.appendReasoningText("Thinking about sky...");
        // The accumulator stamps chunks with System.nanoTime, which no fake clock reaches.
        SimulatedDelay.of(5);
        acc.appendReasoningText(" because of Rayleigh.");

        var firstStart = acc.reasoningStartNanos();
        var duration = acc.reasoningDurationMs();
        assertTrue(duration >= 1L, "duration must be >= 1ms");
        assertTrue(duration < 500L, "duration must be < 500ms (the delay was 5ms)");

        // Start is latched on first append — later appends extend end, not start.
        acc.appendReasoningText(" Done.");
        assertEquals(firstStart, acc.reasoningStartNanos());
        assertTrue(acc.reasoningDurationMs() >= duration,
                "end must advance past the third chunk");
    }

    @Test
    void streamAccumulatorIgnoresNullReasoningText() {
        var acc = new LlmProvider.StreamAccumulator();
        acc.appendReasoningText(null);
        assertEquals(0L, acc.reasoningStartNanos());
        assertEquals(0L, acc.reasoningDurationMs());
    }

    @Test
    void llmExceptionPreservesMessage() {
        var ex = new LlmProvider.LlmException("Provider down");
        assertEquals("Provider down", ex.getMessage());

        var caused = new LlmProvider.LlmException("Retry failed", new RuntimeException("network"));
        assertEquals("Retry failed", caused.getMessage());
        assertNotNull(caused.getCause());
    }

    @Test
    void providerRegistryLoadsFromConfig() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();

        ConfigService.set("provider.openrouter.baseUrl", "http://127.0.0.1:1/api/v1");
        ConfigService.set("provider.openrouter.apiKey", "sk-test");
        ConfigService.set("provider.openrouter.models", """
                [{"id":"openai/gpt-4.1","name":"GPT-4.1","contextWindow":1000000,"maxTokens":32768}]
                """);

        ConfigService.set("provider.ollama-cloud.baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider.ollama-cloud.apiKey", "ollama-key");

        ProviderRegistry.refresh();

        var providers = ProviderRegistry.listAll();
        assertEquals(2, providers.size());

        var openrouter = ProviderRegistry.get("openrouter");
        assertNotNull(openrouter);
        assertEquals("http://127.0.0.1:1/api/v1", openrouter.config().baseUrl());
        assertEquals(1, openrouter.config().models().size());

        var ollama = ProviderRegistry.get("ollama-cloud");
        assertNotNull(ollama);
        assertEquals("http://127.0.0.1:1/v1", ollama.config().baseUrl());
    }

    @Test
    void providerRegistryPrimaryAndSecondary() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();

        ConfigService.set("provider.primary.baseUrl", "http://127.0.0.1:1/primary/v1");
        ConfigService.set("provider.primary.apiKey", "pk-1");
        ConfigService.set("provider.secondary.baseUrl", "http://127.0.0.1:1/secondary/v1");
        ConfigService.set("provider.secondary.apiKey", "pk-2");

        ProviderRegistry.refresh();

        assertNotNull(ProviderRegistry.getPrimary());
        assertEquals(2, ProviderRegistry.listAll().size());
    }

    // ─── mergeToolCallChunks (JCLAW-120) ─────────────────────────────

    @Test
    void mergeToolCallChunks_wellBehavedStreamingKeepsOneSlot() {
        // Streaming lifecycle of a single call: first chunk carries id+name+"",
        // subsequent chunks carry just the arguments fragments. All share
        // index=0. Must collapse into exactly one ToolCall.
        var acc = new java.util.HashMap<Integer, ToolCallChunkMerger.ToolCallBuilder>();
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, "call_a", "function", new FunctionCall("web_search", ""))
        ), acc);
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, null, null, new FunctionCall(null, "{\"query\":"))
        ), acc);
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, null, null, new FunctionCall(null, "\"x\"}"))
        ), acc);

        assertEquals(1, acc.size());
        var built = acc.get(0).build();
        assertEquals("call_a", built.id());
        assertEquals("web_search", built.function().name());
        assertEquals("{\"query\":\"x\"}", built.function().arguments());
    }

    @Test
    void mergeToolCallChunks_parallelCallsWithDistinctIndicesStayDistinct() {
        // OpenAI-compliant: parallel calls get distinct index values.
        var acc = new java.util.HashMap<Integer, ToolCallChunkMerger.ToolCallBuilder>();
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, "call_a", "function", new FunctionCall("web_search", "{\"q\":\"a\"}")),
                new ToolCallChunk(1, "call_b", "function", new FunctionCall("web_search", "{\"q\":\"b\"}"))
        ), acc);

        assertEquals(2, acc.size());
        assertEquals("call_a", acc.get(0).build().id());
        assertEquals("call_b", acc.get(1).build().id());
        assertEquals("{\"q\":\"a\"}", acc.get(0).build().function().arguments());
        assertEquals("{\"q\":\"b\"}", acc.get(1).build().function().arguments());
    }

    @Test
    void mergeToolCallChunks_reusedIndexWithDistinctIdsSplitsSlots() {
        // JCLAW-120 production offender: Gemini-via-Ollama sends every parallel
        // call at index=0 but with distinct ids. Must split into separate slots.
        var acc = new java.util.HashMap<Integer, ToolCallChunkMerger.ToolCallBuilder>();
        // Separate deltas simulate per-chunk streaming.
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, "functions.web_search:1", "function",
                        new FunctionCall("web_search", "{\"query\":\"tech\"}"))
        ), acc);
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, "functions.web_search:2", "function",
                        new FunctionCall("web_search", "{\"query\":\"biz\"}"))
        ), acc);
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, "functions.datetime:3", "function",
                        new FunctionCall("datetime", "{\"action\":\"now\"}"))
        ), acc);

        assertEquals(3, acc.size());
        // Each call's arguments and name must stay intact — the production bug
        // was concatenating args and overwriting name to "datetime".
        assertEquals("{\"query\":\"tech\"}", acc.get(0).build().function().arguments());
        assertEquals("web_search", acc.get(0).build().function().name());
        assertEquals("{\"query\":\"biz\"}", acc.get(1).build().function().arguments());
        assertEquals("web_search", acc.get(1).build().function().name());
        assertEquals("{\"action\":\"now\"}", acc.get(2).build().function().arguments());
        assertEquals("datetime", acc.get(2).build().function().name());
    }

    @Test
    void mergeToolCallChunks_reusedIndexWithDifferentNamesSplitsSlots() {
        // Provider sends two calls at index=0, same (null) id, different names.
        // Name mismatch alone must force a new slot.
        var acc = new java.util.HashMap<Integer, ToolCallChunkMerger.ToolCallBuilder>();
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, null, "function", new FunctionCall("web_search", "{\"q\":\"a\"}"))
        ), acc);
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, null, "function", new FunctionCall("datetime", "{\"action\":\"now\"}"))
        ), acc);

        assertEquals(2, acc.size());
        assertEquals("web_search", acc.get(0).build().function().name());
        assertEquals("datetime", acc.get(1).build().function().name());
    }

    @Test
    void mergeToolCallChunks_sameDeltaIndexCollisionSplitsSlots() {
        // Defensive: provider bundles two parallel calls in one delta's
        // tool_calls list, both at index=0. Must split even if id/name
        // checks happen to pass (e.g., incomplete metadata).
        var acc = new java.util.HashMap<Integer, ToolCallChunkMerger.ToolCallBuilder>();
        ToolCallChunkMerger.mergeToolCallChunks(List.of(
                new ToolCallChunk(0, "a", "function", new FunctionCall("web_search", "{\"q\":\"x\"}")),
                new ToolCallChunk(0, "b", "function", new FunctionCall("web_search", "{\"q\":\"y\"}"))
        ), acc);

        assertEquals(2, acc.size());
        assertEquals("a", acc.get(0).build().id());
        assertEquals("b", acc.get(1).build().id());
    }

    @Test
    void mergeToolCallChunks_nullInputIsNoOp() {
        var acc = new java.util.HashMap<Integer, ToolCallChunkMerger.ToolCallBuilder>();
        ToolCallChunkMerger.mergeToolCallChunks(null, acc);
        ToolCallChunkMerger.mergeToolCallChunks(List.of(), acc);
        assertEquals(0, acc.size());
    }

    // ─── OpenRouter two-breakpoint prompt caching (JCLAW-128) ────────

    @Test
    void openrouter_cache_splitsSystemAtBoundary() {
        // Marker present: system message splits into two text blocks —
        // prefix with cache_control, suffix without. Marker text itself is
        // consumed by the split (never reaches the wire).
        var marker = agents.SystemPromptAssembler.CACHE_BOUNDARY_MARKER;
        var systemText = "stable skills + tools catalog\n" + marker + "\n<dynamic memories>";
        var req = chatRequest("anthropic/claude-3-7-sonnet",
                List.of(llm.LlmTypes.ChatMessage.system(systemText),
                        llm.LlmTypes.ChatMessage.user("hello")));

        var body = serialize(openRouterProvider(), req);
        var systemMsg = firstSystem(body);
        var blocks = systemMsg.getAsJsonArray("content");

        assertEquals(2, blocks.size(), "expected prefix + suffix blocks");
        var prefix = blocks.get(0).getAsJsonObject();
        var suffix = blocks.get(1).getAsJsonObject();
        assertTrue(prefix.has("cache_control"), "prefix must have cache_control");
        assertFalse(suffix.has("cache_control"), "suffix must NOT have cache_control");
        assertFalse(prefix.get("text").getAsString().contains(marker), "prefix must not contain marker");
        assertFalse(suffix.get("text").getAsString().contains(marker), "suffix must not contain marker");
        assertTrue(prefix.get("text").getAsString().contains("stable"));
        assertTrue(suffix.get("text").getAsString().contains("dynamic"));
    }

    @Test
    void openrouter_cache_coreMarkerSplitsPrefixIntoTwoCachedBlocks() {
        // JCLAW-978: the static prefix and the core-memory block get independent
        // breakpoints, so a core-memory write re-prefills only the core block.
        var core = agents.SystemPromptAssembler.CORE_MEMORY_BOUNDARY_MARKER;
        var marker = agents.SystemPromptAssembler.CACHE_BOUNDARY_MARKER;
        var req = chatRequest("anthropic/claude-3-7-sonnet",
                List.of(llm.LlmTypes.ChatMessage.system(
                                "skills and tools\n" + core + "\ncore memories\n" + marker + "\nrecalled"),
                        llm.LlmTypes.ChatMessage.user("hello")));

        var blocks = firstSystem(serialize(openRouterProvider(), req)).getAsJsonArray("content");

        assertEquals(3, blocks.size(), "expected static + core + variable blocks");
        var stat = blocks.get(0).getAsJsonObject();
        var coreBlock = blocks.get(1).getAsJsonObject();
        var tail = blocks.get(2).getAsJsonObject();
        assertTrue(stat.has("cache_control"), "static prefix keeps its own breakpoint");
        assertTrue(coreBlock.has("cache_control"), "core block gets a second breakpoint");
        assertFalse(tail.has("cache_control"), "the per-turn tail must never be cached");
        assertTrue(stat.get("text").getAsString().contains("skills and tools"));
        assertTrue(coreBlock.get("text").getAsString().contains("core memories"));
        assertTrue(tail.get("text").getAsString().contains("recalled"));
        for (var b : blocks) {
            var t = b.getAsJsonObject().get("text").getAsString();
            assertFalse(t.contains(core) || t.contains(marker), "markers are consumed by the split");
        }
    }

    @Test
    void openrouter_cache_noCoreMarker_keepsTheTwoBlockShape() {
        // An agent with no core memories emits no core marker, and must still split in two.
        var marker = agents.SystemPromptAssembler.CACHE_BOUNDARY_MARKER;
        var req = chatRequest("anthropic/claude-3-7-sonnet",
                List.of(llm.LlmTypes.ChatMessage.system("stable\n" + marker + "\ndynamic"),
                        llm.LlmTypes.ChatMessage.user("hello")));

        var blocks = firstSystem(serialize(openRouterProvider(), req)).getAsJsonArray("content");
        assertEquals(2, blocks.size(), "no core marker → unchanged two-block split");
        assertTrue(blocks.get(0).getAsJsonObject().has("cache_control"));
        assertFalse(blocks.get(1).getAsJsonObject().has("cache_control"));
    }

    @Test
    void openrouter_cache_noBoundaryMarker_fallsBackToSingleBlock() {
        // Regression guard for prompts that predate the marker convention —
        // still get cache_control, just on a single block.
        var req = chatRequest("anthropic/claude-3-7-sonnet",
                List.of(llm.LlmTypes.ChatMessage.system("legacy system prompt, no marker"),
                        llm.LlmTypes.ChatMessage.user("hello")));

        var body = serialize(openRouterProvider(), req);
        var blocks = firstSystem(body).getAsJsonArray("content");

        assertEquals(1, blocks.size(), "no marker → single block fallback");
        assertTrue(blocks.get(0).getAsJsonObject().has("cache_control"));
    }

    @Test
    void openrouter_cache_trailingUserMessageGetsBreakpoint() {
        // Breakpoint B: when the last message is role=user, tag its final
        // content block with cache_control. Extends cached prefix through
        // all conversation history.
        var req = chatRequest("anthropic/claude-3-7-sonnet",
                List.of(llm.LlmTypes.ChatMessage.system("sys"),
                        llm.LlmTypes.ChatMessage.user("first turn"),
                        llm.LlmTypes.ChatMessage.assistant("response"),
                        llm.LlmTypes.ChatMessage.user("follow-up")));

        var body = serialize(openRouterProvider(), req);
        var messages = body.getAsJsonArray("messages");
        var last = messages.get(messages.size() - 1).getAsJsonObject();

        assertEquals("user", last.get("role").getAsString());
        var content = last.get("content");
        assertTrue(content.isJsonArray(), "trailing user content must be blocks");
        var blocks = content.getAsJsonArray();
        assertTrue(blocks.get(blocks.size() - 1).getAsJsonObject().has("cache_control"),
                "last block of trailing user message must have cache_control");
    }

    @Test
    void openrouter_cache_breakpointSkipsTheTrailingClockMessage() {
        // JCLAW-900: the clock rides as its own trailing message and changes every
        // turn. Anchoring to it would put a volatile value inside the cached prefix
        // — which is the whole defect. The breakpoint must land on the last STABLE
        // message instead, leaving the clock past it, uncached and always fresh.
        var req = chatRequest("anthropic/claude-3-7-sonnet",
                List.of(llm.LlmTypes.ChatMessage.system("sys"),
                        llm.LlmTypes.ChatMessage.user("first turn"),
                        llm.LlmTypes.ChatMessage.assistant("response"),
                        llm.LlmTypes.ChatMessage.user("follow-up"),
                        llm.LlmTypes.ChatMessage.user(agents.CurrentTimeInjector.block())));

        var body = serialize(openRouterProvider(), req);
        var messages = body.getAsJsonArray("messages");
        var clock = messages.get(messages.size() - 1).getAsJsonObject();
        var anchor = messages.get(messages.size() - 2).getAsJsonObject();

        assertFalse(clock.get("content").isJsonArray(),
                "the clock message must be left untouched — no breakpoint on it");
        var blocks = anchor.get("content").getAsJsonArray();
        assertTrue(blocks.get(blocks.size() - 1).getAsJsonObject().has("cache_control"),
                "breakpoint must anchor to the last stable message, not the clock");
    }

    @Test
    void openrouter_cache_aToolRoundPutsTheHistoryBreakpointOnTheLastToolResult() {
        // JF-366: rounds 2 onward used to carry system breakpoints alone, so the provider
        // prefilled the whole history again every round. A tool result never changes once
        // written, so a breakpoint there lets the next round read all of it.
        var req = chatRequest("anthropic/claude-3-7-sonnet", toolRound(llm.LlmTypes.ChatMessage.user("look it up")));

        var body = serialize(openRouterProvider(), req);
        var messages = body.getAsJsonArray("messages");
        var tool = messages.get(messages.size() - 1).getAsJsonObject();
        var blocks = tool.getAsJsonArray("content");

        assertEquals("tool", tool.get("role").getAsString());
        assertEquals(1, blocks.size());
        assertEquals("tool output", blocks.get(0).getAsJsonObject().get("text").getAsString());
        assertEquals("ephemeral", blocks.get(0).getAsJsonObject().getAsJsonObject("cache_control")
                .get("type").getAsString());
        assertFalse(tool.has("cache_control"), "OpenRouter refuses a marker on the tool message itself");
        assertFalse(messages.get(1).toString().contains("cache_control"),
                "one history breakpoint, on the last stable message: the user's message carries none");
        assertTrue(firstSystem(body).get("content").isJsonArray(), "the system breakpoint still applies");
    }

    @Test
    void openrouter_cache_onAToolRoundTheTurnsClockStaysInsideTheCachedPrefix() {
        // The clock is fixed for the whole turn, so on a tool round it sits before the
        // breakpoint and is read back with the rest; only the turn's first call leaves it
        // past the breakpoint (JCLAW-900).
        var req = chatRequest("anthropic/claude-3-7-sonnet", toolRound(
                llm.LlmTypes.ChatMessage.user("follow-up"),
                llm.LlmTypes.ChatMessage.user(agents.CurrentTimeInjector.block())));

        var messages = serialize(openRouterProvider(), req).getAsJsonArray("messages");
        var clock = messages.get(2).getAsJsonObject();
        var tool = messages.get(messages.size() - 1).getAsJsonObject();

        assertTrue(clock.get("content").isJsonPrimitive(), "the clock message is left as it is");
        assertTrue(tool.getAsJsonArray("content").get(0).getAsJsonObject().has("cache_control"));
    }

    @Test
    void openrouter_cache_aTrailingAssistantDraftGetsNoBreakpoint() {
        var req = chatRequest("anthropic/claude-3-7-sonnet",
                List.of(llm.LlmTypes.ChatMessage.system("sys"),
                        llm.LlmTypes.ChatMessage.user("hello"),
                        llm.LlmTypes.ChatMessage.assistant("")));

        var messages = serialize(openRouterProvider(), req).getAsJsonArray("messages");

        assertFalse(messages.get(1).toString().contains("cache_control"));
        assertFalse(messages.get(2).toString().contains("cache_control"));
    }

    @Test
    void openrouter_cache_aToolRoundStaysWithinTheBreakpointBudget() {
        var core = agents.SystemPromptAssembler.CORE_MEMORY_BOUNDARY_MARKER;
        var marker = agents.SystemPromptAssembler.CACHE_BOUNDARY_MARKER;
        var messages = new java.util.ArrayList<>(toolRound(llm.LlmTypes.ChatMessage.user("look it up")));
        messages.set(0, llm.LlmTypes.ChatMessage.system("stable\n" + core + "\ncore\n" + marker + "\ndynamic"));

        assertEquals(3, breakpointCount(messages),
                "the two system breakpoints and one on the last tool result, within Anthropic's 4");
    }

    @Test
    void openrouter_cache_aToolRoundOnAModelWithoutExplicitCachingGetsNoBreakpoint() {
        var req = chatRequest("openai/gpt-4", toolRound(llm.LlmTypes.ChatMessage.user("look it up")));

        assertFalse(serialize(openRouterProvider(), req).toString().contains("cache_control"));
    }

    @Test
    void openrouter_cache_aTildeAliasOfAnAnthropicModelGetsTheSameBreakpoints() {
        // OpenRouter's "latest" aliases carry a leading tilde (~anthropic/claude-sonnet-latest), which the
        // prefix rule did not see, so a conversation on one cached nothing at all.
        var marker = agents.SystemPromptAssembler.CACHE_BOUNDARY_MARKER;
        var messages = List.of(llm.LlmTypes.ChatMessage.system("stable\n" + marker + "\ndynamic"),
                llm.LlmTypes.ChatMessage.user("hello"));

        var json = serialize(openRouterProvider(), chatRequest("~anthropic/claude-sonnet-latest", messages)).toString();
        int count = 0;
        for (int idx = 0; (idx = json.indexOf("cache_control", idx)) >= 0; idx++) count++;

        assertEquals(2, count, "the system prefix and the user's message, as for anthropic/claude-sonnet-5.5");
    }

    /** {@code system}, then {@code head}, then an assistant call to web_fetch and its result. */
    private static List<llm.LlmTypes.ChatMessage> toolRound(llm.LlmTypes.ChatMessage... head) {
        var messages = new java.util.ArrayList<llm.LlmTypes.ChatMessage>();
        messages.add(llm.LlmTypes.ChatMessage.system("sys"));
        messages.addAll(List.of(head));
        messages.add(llm.LlmTypes.ChatMessage.assistant("", List.of(
                new ToolCall("call_1", "function", new FunctionCall("web_fetch", "{}")))));
        messages.add(llm.LlmTypes.ChatMessage.toolResult("call_1", "web_fetch", "tool output"));
        return messages;
    }

    @Test
    void openrouter_cache_nonAnthropicModel_skipsBothBreakpoints() {
        // Non-Anthropic route: no cache_control anywhere.
        var req = chatRequest("openai/gpt-4",
                List.of(llm.LlmTypes.ChatMessage.system("sys with no marker"),
                        llm.LlmTypes.ChatMessage.user("hello")));

        var body = serialize(openRouterProvider(), req);
        var json = body.toString();

        assertFalse(json.contains("cache_control"),
                "non-Anthropic route must not emit cache_control: " + json);
    }

    @Test
    void openrouter_cache_qwenGetsBreakpointsButImplicitCachersDoNot() {
        // JCLAW-980: eligibility is per-upstream and was settled by probe. Qwen caches
        // measurably better with an explicit breakpoint; Grok already caches fully on its
        // own, so a directive would only add the cold-call write premium.
        var marker = agents.SystemPromptAssembler.CACHE_BOUNDARY_MARKER;
        var messages = List.of(
                llm.LlmTypes.ChatMessage.system("stable\n" + marker + "\nvariable"),
                llm.LlmTypes.ChatMessage.user("hello"));

        assertTrue(serialize(openRouterProvider(), chatRequest("qwen/qwen3.7-plus", messages))
                        .toString().contains("cache_control"),
                "qwen/ requires an explicit breakpoint to cache well");
        assertFalse(serialize(openRouterProvider(), chatRequest("x-ai/grok-4.5", messages))
                        .toString().contains("cache_control"),
                "x-ai/grok- caches implicitly; a breakpoint would only cost a write premium");
    }

    @Test
    void openrouter_cache_nonAnthropicModel_stripsBoundaryMarker() {
        // Non-caching route: the marker substring is scrubbed from the
        // system content so it doesn't reach the model.
        var marker = agents.SystemPromptAssembler.CACHE_BOUNDARY_MARKER;
        var systemText = "stable\n" + marker + "\ndynamic";
        var req = chatRequest("openai/gpt-4",
                List.of(llm.LlmTypes.ChatMessage.system(systemText),
                        llm.LlmTypes.ChatMessage.user("hello")));

        var body = serialize(openRouterProvider(), req);
        var systemContent = firstSystem(body).get("content");
        assertTrue(systemContent.isJsonPrimitive(),
                "non-caching route leaves system as plain string");
        assertFalse(systemContent.getAsString().contains(marker),
                "marker must be stripped from outbound system text");
    }

    @Test
    void openrouter_cache_breakpointCountAtMost4() {
        // Anthropic allows ≤4 cache_control markers per request. Defensive
        // assertion: no matter what we do upstream, we must not blow past 4.
        var core = agents.SystemPromptAssembler.CORE_MEMORY_BOUNDARY_MARKER;
        var marker = agents.SystemPromptAssembler.CACHE_BOUNDARY_MARKER;
        var tail = List.of(llm.LlmTypes.ChatMessage.user("first"),
                llm.LlmTypes.ChatMessage.assistant("reply"),
                llm.LlmTypes.ChatMessage.user("follow-up"));

        var noCore = new java.util.ArrayList<llm.LlmTypes.ChatMessage>();
        noCore.add(llm.LlmTypes.ChatMessage.system("stable\n" + marker + "\ndynamic"));
        noCore.addAll(tail);
        assertEquals(2, breakpointCount(noCore),
                "JCLAW-128 shape — system prefix plus trailing user message");

        var withCore = new java.util.ArrayList<llm.LlmTypes.ChatMessage>();
        withCore.add(llm.LlmTypes.ChatMessage.system(
                "stable\n" + core + "\ncore\n" + marker + "\ndynamic"));
        withCore.addAll(tail);
        int n = breakpointCount(withCore);
        assertEquals(3, n, "JCLAW-978 adds the core-memory breakpoint and no more");
        assertTrue(n <= 4, "must not exceed Anthropic's 4-breakpoint budget, got " + n);
    }

    private static int breakpointCount(List<llm.LlmTypes.ChatMessage> messages) {
        var json = serialize(openRouterProvider(), chatRequest("anthropic/claude-3-7-sonnet", messages))
                .toString();
        int count = 0;
        int idx = 0;
        while ((idx = json.indexOf("cache_control", idx)) >= 0) { count++; idx++; }
        return count;
    }

    // ─── helpers ─────────────────────────────────────────────────────

    private static llm.OpenRouterProvider openRouterProvider() {
        return new llm.OpenRouterProvider(new llm.LlmTypes.ProviderConfig(
                "openrouter", "https://openrouter.ai/api/v1", "sk-test", List.of()));
    }

    private static llm.OpenAiProvider openAiProvider() {
        return new llm.OpenAiProvider(new llm.LlmTypes.ProviderConfig(
                "custom-compat", "http://localhost:1234/v1", "sk-test", List.of()));
    }

    private static llm.LlmTypes.ChatRequest chatRequest(String model, List<llm.LlmTypes.ChatMessage> messages) {
        return new llm.LlmTypes.ChatRequest(model, messages, null, false, null, null);
    }

    private static com.google.gson.JsonObject serialize(llm.LlmProvider provider, llm.LlmTypes.ChatRequest req) {
        try {
            var m = llm.LlmProvider.class.getDeclaredMethod("serializeRequest", llm.LlmTypes.ChatRequest.class);
            m.setAccessible(true);
            var json = (String) m.invoke(provider, req);
            return JsonParser.parseString(json).getAsJsonObject();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static com.google.gson.JsonObject firstSystem(com.google.gson.JsonObject body) {
        for (var el : body.getAsJsonArray("messages")) {
            var msg = el.getAsJsonObject();
            if ("system".equals(msg.get("role").getAsString())) return msg;
        }
        throw new AssertionError("no system message in body: " + body);
    }
}
