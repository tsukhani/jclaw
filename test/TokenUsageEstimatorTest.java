import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolDef;
import llm.TokenUsageEstimator;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import javax.imageio.ImageIO;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;

class TokenUsageEstimatorTest extends UnitTest {

    @Test
    void chatPromptEstimateIncludesMessageFraming() {
        var message = ChatMessage.user("hello world");

        var messageOnly = TokenUsageEstimator.estimateMessage("gpt-4o", message);
        var request = TokenUsageEstimator.estimateChatRequest("gpt-4o", List.of(message), List.of());

        assertTrue(request.promptTokens() > messageOnly.tokens(),
                "request estimate must include assistant-primer framing, got " + request);
        assertEquals(0, request.toolTokens());
    }

    @Test
    void theFixedPartIsTheLeadingSystemMessagesAndTheToolsAsIfSentAlone() {
        var system = ChatMessage.system("You are a careful travel planner. Answer in plain English.");
        var tool = ToolDef.of("web_search", "Search the web",
                Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string"))));
        var alone = TokenUsageEstimator.estimateChatRequest("gpt-4o", List.of(system), List.of(tool));

        var request = TokenUsageEstimator.estimateChatRequest("gpt-4o", List.of(system, ChatMessage.user("Plan day one."),
                ChatMessage.assistant("Day one: Asakusa."), ChatMessage.system("A later system note is history.")),
                List.of(tool));

        assertEquals(alone.promptTokens(), request.fixedTokens(), "a later system row is not part of the fixed prefix");
        assertTrue(request.promptTokens() > request.fixedTokens());
    }

    @Test
    void aRequestWithNoLeadingSystemMessageHasOnlyThePrimerAndToolsFixed() {
        var alone = TokenUsageEstimator.estimateChatRequest("gpt-4o", List.of(), List.of());
        var request = TokenUsageEstimator.estimateChatRequest("gpt-4o",
                List.of(ChatMessage.user("hi"), ChatMessage.system("late")), List.of());

        assertEquals(alone.promptTokens(), request.fixedTokens());
    }

    @Test
    void toolSchemasContributeToPromptEstimate() {
        var messages = List.of(ChatMessage.user("search for this"));
        var withoutTools = TokenUsageEstimator.estimateChatRequest("gpt-4o", messages, List.of());
        var tool = ToolDef.of("web_search", "Search the web",
                Map.of("type", "object", "properties",
                        Map.of("query", Map.of("type", "string"))));

        var withTools = TokenUsageEstimator.estimateChatRequest("gpt-4o", messages, List.of(tool));

        assertTrue(withTools.toolTokens() > 0, "tool schema must be counted");
        assertTrue(withTools.promptTokens() > withoutTools.promptTokens(),
                "tool schema should increase prompt tokens");
    }

    @Test
    void modernUnknownOpenAiModelFallsBackToO200KBase() {
        var estimate = TokenUsageEstimator.estimateChatRequest(
                "gpt-5.1-preview", List.of(ChatMessage.user("hello")), List.of());

        assertEquals("o200k_base", estimate.encodingName());
        assertFalse(estimate.modelMatched(),
                "jtokkit 1.1.0 does not know future model ids, so fallback should be explicit");
    }

    @Test
    void providerPrefixedOpenAiModelStillUsesOpenAiFamilyEncoding() {
        var estimate = TokenUsageEstimator.estimateChatRequest(
                "openai/gpt-5.1-preview", List.of(ChatMessage.user("hello")), List.of());

        assertEquals("o200k_base", estimate.encodingName());
    }

    @Test
    void repeatedTokenizationOfIdenticalContentHitsTheCache() {
        // A chat request re-includes the full history every turn, so the same
        // immutable message is tokenized again on the next turn. The memo must
        // serve that repeat from cache while returning an identical count.
        var msg = ChatMessage.user("memoization probe: the quick brown fox jumps "
                + "over the lazy dog, repeatedly, across many conversation turns");

        long hitsBefore = TokenUsageEstimator.tokenCacheHitCount();
        var first = TokenUsageEstimator.estimateMessage("gpt-4o", msg);
        var second = TokenUsageEstimator.estimateMessage("gpt-4o", msg);

        assertEquals(first.tokens(), second.tokens(),
                "memoized re-count must equal the first count");
        assertTrue(TokenUsageEstimator.tokenCacheHitCount() > hitsBefore,
                "re-tokenizing identical content must be served from the cache");
    }

    @Test
    void completionEstimateIncludesReasoningText() {
        var contentOnly = TokenUsageEstimator.estimateCompletion(
                "gpt-4o", "final answer", List.of(), null);
        var withReasoning = TokenUsageEstimator.estimateCompletion(
                "gpt-4o", "final answer", List.of(), "private chain of thought");

        assertTrue(withReasoning.tokens() > contentOnly.tokens(),
                "reasoning text must contribute to fallback completion accounting");
    }

    // --- images (JF-839) ---

    @Test
    void anImagePartAddsItsPixelSizesCostToTheMessageAndIsReportedApart() throws IOException {
        var text = Map.<String, Object>of("type", "text", "text", "What is on this screen?");
        var withImage = new ChatMessage("user", List.of(text, imagePart(1568, 1018)), null, null, null);
        var textOnly = new ChatMessage("user", List.of(text), null, null, null);

        var counted = TokenUsageEstimator.estimateMessage("gpt-4o", withImage);

        assertEquals(TokenUsageEstimator.estimateMessage("gpt-4o", textOnly).tokens() + 2072, counted.tokens());
        assertEquals(2072, counted.imageTokens());
        assertEquals(0, TokenUsageEstimator.estimateMessage("gpt-4o", textOnly).imageTokens());
    }

    @Test
    void aRequestsImageTokensAreThoseOfAllItsImagesAndPartOfItsPrompt() throws IOException {
        var system = ChatMessage.system("You read screenshots.");
        var question = ChatMessage.user("Compare them.");
        var pictures = new ChatMessage("user", List.of(imagePart(1568, 1018), imagePart(40, 30)), null, null, null);
        var empty = new ChatMessage("user", List.of(), null, null, null);

        var request = TokenUsageEstimator.estimateChatRequest("gpt-4o", List.of(system, question, pictures), List.of());
        var withoutThem = TokenUsageEstimator.estimateChatRequest("gpt-4o", List.of(system, question, empty), List.of());

        assertEquals(2076, request.imageTokens());
        assertEquals(withoutThem.promptTokens() + 2076, request.promptTokens());
        assertEquals(withoutThem.fixedTokens(), request.fixedTokens(), "no image is in the fixed part");
        assertEquals(0, withoutThem.imageTokens());
    }

    private static Map<String, Object> imagePart(int width, int height) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "jpeg", out);
        return Map.of("type", "image_url", "image_url",
                Map.of("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(out.toByteArray())));
    }
}
