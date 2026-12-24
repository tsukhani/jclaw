package llm;

import agents.SystemPromptAssembler;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Anthropic's prompt-caching breakpoints, {@code cache_control: {"type": "ephemeral"}} on a content block, as both
 * routes to an Anthropic model place them: {@link OpenRouterProvider}, which forwards them, and
 * {@link AnthropicMessagesWire}, which sends them itself (JF-1464). The API allows four per request; the system prompt
 * takes at most two and the history one.
 */
final class CacheBreakpoints {

    private CacheBreakpoints() {}

    /**
     * Cut the system text at its markers into cached and uncached blocks.
     *
     * <p>Both markers present gives three segments: the static prefix and the core-memory
     * block each carry a breakpoint, so a core-memory write re-prefills only the core
     * block instead of the workspace files, skills and tool catalog above it (JCLAW-978).
     * Only the cache boundary present gives the two-segment split — the shape for an agent
     * with no core memories. Neither present falls back to one cached block, which is what
     * prompts predating the marker convention produce.
     *
     * <p>Empty segments are dropped rather than sent as empty text blocks, and a breakpoint
     * is never attached to the trailing segment: it is the per-turn-variable tail, so
     * caching it would write a block that can never be read back.
     */
    static JsonArray systemBlocks(String text) {
        var coreIdx = text.indexOf(SystemPromptAssembler.CORE_MEMORY_BOUNDARY_MARKER);
        var boundaryIdx = text.indexOf(SystemPromptAssembler.CACHE_BOUNDARY_MARKER);
        var blocks = new JsonArray();

        if (boundaryIdx < 0) {
            var block = textBlock(text);
            attachTo(block);
            blocks.add(block);
            return blocks;
        }

        // A core marker only counts when it precedes the cache boundary; anything else
        // means the text was assembled by something other than buildPrompt.
        if (coreIdx >= 0 && coreIdx < boundaryIdx) {
            addCached(blocks, text.substring(0, coreIdx));
            addCached(blocks, text.substring(
                    coreIdx + SystemPromptAssembler.CORE_MEMORY_BOUNDARY_MARKER.length(), boundaryIdx));
        } else {
            addCached(blocks, text.substring(0, boundaryIdx));
        }

        var suffix = text.substring(boundaryIdx + SystemPromptAssembler.CACHE_BOUNDARY_MARKER.length());
        if (!suffix.isEmpty()) {
            blocks.add(textBlock(suffix));
        }
        return blocks;
    }

    /** Append {@code segment} as a cache-tagged block, skipping it when empty. */
    private static void addCached(JsonArray blocks, String segment) {
        if (segment.isEmpty()) return;
        var block = textBlock(segment);
        attachTo(block);
        blocks.add(block);
    }

    static JsonObject textBlock(String text) {
        var block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text);
        return block;
    }

    static void attachTo(JsonObject block) {
        var cc = new JsonObject();
        cc.addProperty("type", "ephemeral");
        block.add("cache_control", cc);
    }
}
