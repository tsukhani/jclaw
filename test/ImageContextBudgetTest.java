import agents.ContextWindowManager;
import agents.ToolImages;
import agents.ToolRegistry;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.LlmTypes.ToolCall;
import llm.OpenAiProvider;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import services.ConfigService;
import utils.LlmErrorTemplates;

import javax.imageio.ImageIO;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * JF-839: a request's images count toward its context budget, by their size in pixels, in the clamp on the reply
 * ({@code effectiveMaxTokens}) and in the trim of a request a provider refused as too long, which counts the turn's
 * tool images with the results they follow and sends them as captions when that lets the request fit or, when neither
 * fits, leaves it the smaller.
 */
class ImageContextBudgetTest extends TransactionalUnitTest {

    private static final String PROVIDER = "jf839-budget";
    private static final String MODEL = "jf839-model";
    private static final String TOOL = "mcp_shots";
    private static final String CAPTION = "A login form with two empty fields.";
    /** What a 1568x1568 picture costs: 56 x 56 patches. */
    private static final int SQUARE_TOKENS = 3136;
    private static final int OUTPUT_SAFETY_MARGIN = 512;
    private static final int RESERVED_OUTPUT = 4096;

    private final ChatMessage system = ChatMessage.system("You operate a browser for the operator.");
    private final ChatMessage ask = ChatMessage.user("Log in and tell me what you see.");
    private final ChatMessage call = ChatMessage.assistant("", List.of(new ToolCall("c1", "function",
            new FunctionCall(TOOL, "{}"))));
    private final ChatMessage result = ChatMessage.toolResult("c1", TOOL, "Took a screenshot.");

    @BeforeEach
    void pinTheTokenizerCorrection() {
        ConfigService.set(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX + PROVIDER + "." + MODEL, "1.5");
    }

    @AfterEach
    void unpinIt() {
        ConfigService.delete(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX + PROVIDER + "." + MODEL);
    }

    // --- the estimate ---

    @Test
    void aPictureCostsItsSizeAndIsLeftOutOfTheTokenizersCorrection() throws IOException {
        var text = Map.<String, Object>of("type", "text", "text", "What does this show?");
        var withPicture = List.of(system, new ChatMessage("user", List.of(text, jpegPart(1568, 1018)), null, null, null));
        var withoutIt = List.of(system, new ChatMessage("user", List.of(text), null, null, null));

        assertEquals(2072, TokenUsageEstimator.estimateChatRequest(MODEL, withPicture, List.of()).imageTokens());
        assertEquals(adjusted(withoutIt) + 2072, adjusted(withPicture), "1.5 times the text, the picture as it is");
    }

    // --- the clamp on the reply ---

    @Test
    void theReplysRoomIsWhatTheWindowLeavesAfterThePicturesCostOnBothSidesOfTheCap() throws Exception {
        var text = Map.<String, Object>of("type", "text", "text", "What does this show?");
        var request = List.of(system, new ChatMessage("user", List.of(text, jpegPart(1568, 1018)), null, null, null));
        int textOnly = adjusted(List.of(system, new ChatMessage("user", List.of(text), null, null, null)));
        int window = textOnly + 2072 + OUTPUT_SAFETY_MARGIN + 2000;

        assertEquals(2000, effectiveMaxTokens(request, provider(window, 2000)), "the window leaves exactly the cap");
        assertEquals(1999, effectiveMaxTokens(request, provider(window - 1, 2000)), "one token less");
    }

    @Test
    void aModelWithoutVisionIsNotCountedThePicturesItIsSentCaptionsFor() throws Exception {
        var text = Map.<String, Object>of("type", "text", "text", "What does this show?");
        var withoutIt = List.of(system, new ChatMessage("user", List.of(text), null, null, null));
        var request = List.of(system, new ChatMessage("user", List.of(text, jpegPart(1568, 1018)), null, null, null));
        var blind = provider(adjusted(withoutIt) + OUTPUT_SAFETY_MARGIN + 1000, 4096, false);

        assertEquals(1000, effectiveMaxTokens(request, blind));
        assertEquals(1000, effectiveMaxTokens(withoutIt, blind));
    }

    @Test
    void aPictureThatTakesTheRequestPastTheWindowLeavesTheReplyItsFloor() throws Exception {
        var text = Map.<String, Object>of("type", "text", "text", "What does this show?");
        var withoutIt = List.of(system, new ChatMessage("user", List.of(text), null, null, null));
        var request = List.of(system, new ChatMessage("user", List.of(text, jpegPart(1568, 1018)), null, null, null));
        var provider = provider(adjusted(withoutIt) + OUTPUT_SAFETY_MARGIN + 1000, 4096);

        assertEquals(1000, effectiveMaxTokens(withoutIt, provider));
        assertEquals(256, effectiveMaxTokens(request, provider));
    }

    // --- the trim before the turn's first request ---

    @Test
    void aRequestWhosePicturesFitTheWindowIsNotTrimmedAndOneTokenLessDropsTheOldestMessage() throws Exception {
        var request = withEarlierExchangeAndTwoPictures();
        int window = adjusted(request) + RESERVED_OUTPUT;

        assertEquals(request, trim(request, provider(window, 4096)));
        var trimmed = trim(request, provider(window - 1, 4096));
        assertEquals(List.of(withTrimNotice(system, 1), request.get(2), request.get(3)), trimmed);
        assertTrue(adjusted(request) - 2 * SQUARE_TOKENS + RESERVED_OUTPUT < window - 1,
                "the text alone fits, so the pictures are what the trim made room for");
    }

    @Test
    void aModelWithoutVisionIsNotTrimmedForThePicturesItIsSentCaptionsFor() throws Exception {
        var request = withEarlierExchangeAndTwoPictures();

        assertEquals(request, trim(request, provider(adjusted(request) + RESERVED_OUTPUT - 1, 4096, false)));
    }

    // --- the trim of a refused request: nothing left to drop ---

    @Test
    void aRequestWhosePicturesFitItsBudgetIsSentAsItIs() throws Exception {
        var images = imagesOf(1568, 1568);
        var view = List.of(system, ask, call, result);
        int pictures = adjusted(images.forModel(true).to(view));

        assertNull(fitToBudget(view, pictures, images.forModel(true)));
        assertFalse(images.downgraded());
    }

    @Test
    void oneTokenUnderThePicturesTheCaptionsThatFitTakeTheirPlaceForTheRestOfTheTurn() throws Exception {
        var images = imagesOf(1568, 1568);
        var view = List.of(system, ask, call, result);
        var pixels = images.forModel(true);
        int pictures = adjusted(pixels.to(view));

        assertEquals(view, fitToBudget(view, pictures - 1, pixels));
        assertTrue(images.downgraded());
        assertEquals(images.forModel(false).to(view), pixels.to(view), "the pictures now go as captions");
    }

    @Test
    void atTheCaptionsCostTheyTakeThePicturesPlace() throws Exception {
        var images = imagesOf(1568, 1568);
        var view = List.of(system, ask, call, result);
        int captions = adjusted(images.forModel(false).to(view));

        assertEquals(view, fitToBudget(view, captions, images.forModel(true)));
        assertTrue(images.downgraded());
    }

    @Test
    void oneTokenUnderTheCaptionsNeitherFitsAndTheCaptionsWhichCostLessAreSent() throws Exception {
        var images = imagesOf(1568, 1568);
        var view = List.of(system, ask, call, result);
        int captions = adjusted(images.forModel(false).to(view));

        assertEquals(view, fitToBudget(view, captions - 1, images.forModel(true)));
        assertTrue(images.downgraded());
    }

    @Test
    void whenNeitherFitsAPictureThatCostsLessThanItsCaptionStays() throws Exception {
        var images = imagesOf(40, 30);
        var view = List.of(system, ask, call, result);
        var pixels = images.forModel(true);
        int pictures = adjusted(pixels.to(view));
        assertTrue(pictures < adjusted(images.forModel(false).to(view)), "precondition: 4 tokens, under its caption");

        assertNull(fitToBudget(view, pictures - 1, pixels), "nothing to drop, nothing changed");
        assertFalse(images.downgraded());
    }

    // --- the trim of a refused request: an earlier exchange to drop ---

    @Test
    void anEarlierExchangeIsDroppedToMakeRoomForPicturesThatThenFit() throws Exception {
        var images = imagesOf(40, 30);
        var view = withEarlierExchange();
        var kept = List.of(withTrimNotice(system, 2), ask, call, result);
        var pixels = images.forModel(true);
        int budget = adjusted(pixels.to(kept)) + 5;
        assertTrue(budget < adjusted(pixels.to(view)), "precondition: the whole request is over the budget");

        assertEquals(kept, fitToBudget(view, budget, pixels));
        assertFalse(images.downgraded());
    }

    @Test
    void picturesThatNoDropCouldFitGoAsCaptionsThatKeepTheEarlierExchange() throws Exception {
        var images = imagesOf(1568, 1568);
        var view = withEarlierExchange();
        var pixels = images.forModel(true);
        int budget = adjusted(images.forModel(false).to(view));
        var kept = List.of(withTrimNotice(system, 2), ask, call, result);
        assertTrue(budget < adjusted(pixels.to(kept)), "precondition: the pictures are over it with every drop made");

        assertEquals(view, fitToBudget(view, budget, pixels));
        assertTrue(images.downgraded());
    }

    @Test
    void whenNeitherFitsWithTheEarlierExchangeDroppedTheCaptionsAreSentWithoutIt() throws Exception {
        var images = imagesOf(1568, 1568);
        var view = withEarlierExchange();
        var kept = List.of(withTrimNotice(system, 2), ask, call, result);
        int budget = adjusted(images.forModel(false).to(kept)) - 1;

        assertEquals(kept, fitToBudget(view, budget, images.forModel(true)));
        assertTrue(images.downgraded(), "the captions leave the smaller request");
    }

    @Test
    void aRoundsPicturesAreDroppedWithItsResults() throws Exception {
        var images = new ToolImages(_ -> CAPTION);
        var view = new ArrayList<>(List.of(system, ask));
        for (var id : List.of("c1", "c2", "c3")) {
            addRound(images, id, 1568, 1568);
            view.add(ChatMessage.assistant("", List.of(new ToolCall(id, "function", new FunctionCall(TOOL, "{}")))));
            view.add(ChatMessage.toolResult(id, TOOL, "Took screenshot " + id + "."));
        }
        var pixels = images.forModel(true);
        var kept = List.of(withTrimNotice(system, 2), ask, view.get(4), view.get(5), view.get(6), view.get(7));
        // Dropping c1's call and result leaves the budget short by its picture, unless the picture goes with them.
        int budget = adjusted(pixels.to(kept)) + 5;
        assertEquals(2 * SQUARE_TOKENS, TokenUsageEstimator.estimateChatRequest(MODEL, pixels.to(kept), List.of())
                .imageTokens(), "precondition: c2's and c3's pictures fit with their results");

        assertEquals(kept, fitToBudget(view, budget, pixels));
        assertFalse(images.downgraded());
    }

    // --- the budget a refusal sets ---

    @Test
    void theBudgetARefusalSetsCountsThePicturesTheRefusedRequestCarried() throws Exception {
        var images = imagesOf(1568, 1568);
        var view = withEarlierExchange();
        var pixels = images.forModel(true);
        var overflow = new ContextWindowManager.OverflowBudget();
        int refused = adjusted(pixels.to(view));
        assertTrue(refused > adjusted(view) + SQUARE_TOKENS, "precondition: the picture is in the refused request");

        trimForRetry(overflow, view, pixels);

        assertEquals((int) (refused * 0.75), budgetOf(overflow), "three quarters of the refused request");
        assertTrue(images.downgraded(), "the picture is over the budget with the exchange dropped; its caption is not");
    }

    // --- helpers ---

    private List<ChatMessage> withEarlierExchangeAndTwoPictures() throws IOException {
        var question = ChatMessage.user("Which accounts did the harbor office close last year? ".repeat(20));
        var answer = ChatMessage.assistant("The two ledger accounts.");
        var pictures = new ChatMessage("user", List.of(Map.<String, Object>of("type", "text", "text", "And these?"),
                jpegPart(1568, 1568), jpegPart(1568, 1568)), null, null, null);
        return List.of(system, question, answer, pictures);
    }

    private List<ChatMessage> withEarlierExchange() {
        var question = ChatMessage.user("Which accounts did the harbor office close last year? ".repeat(20));
        var answer = ChatMessage.assistant("The harbor office closed the ledger accounts for two vessels. ".repeat(20));
        return List.of(system, question, answer, ask, call, result);
    }

    /** A turn's tool images holding one round, c1's, with a picture of the given size. */
    private static ToolImages imagesOf(int width, int height) throws Exception {
        var images = new ToolImages(_ -> CAPTION);
        addRound(images, "c1", width, height);
        return images;
    }

    /** Adds a round to {@code images}: the call {@code callId}, which returned a picture of the given size. */
    private static void addRound(ToolImages images, String callId, int width, int height) throws Exception {
        var image = ToolImages.encode(png(width, height), "tool-images/" + callId + ".png");
        var add = ToolImages.class.getDeclaredMethod("addRound", List.class, ToolRegistry.ToolResult[].class);
        add.setAccessible(true);
        add.invoke(images, List.of(new ToolCall(callId, "function", new FunctionCall(TOOL, "{}"))),
                new ToolRegistry.ToolResult[] {ToolRegistry.ToolResult.text("Took a screenshot.")
                        .withModelImages(List.of(image))});
    }

    private static int adjusted(List<ChatMessage> request) {
        return ContextWindowManager.adjustedPromptTokens(PROVIDER, MODEL,
                TokenUsageEstimator.estimateChatRequest(MODEL, request, List.of()));
    }

    private static LlmProvider provider(int contextWindow, int maxTokens) {
        return provider(contextWindow, maxTokens, true);
    }

    private static LlmProvider provider(int contextWindow, int maxTokens, boolean vision) {
        return new OpenAiProvider(new ProviderConfig(PROVIDER, "http://test", "key", List.of(new ModelInfo(MODEL,
                "Model", contextWindow, maxTokens, false, vision, false, false, true, -1, -1, -1, -1, null, false))));
    }

    private static Agent agent() {
        var agent = new Agent();
        agent.name = "jf839-budget";
        agent.modelId = MODEL;
        return agent;
    }

    private static Integer effectiveMaxTokens(List<ChatMessage> messages, LlmProvider provider) throws Exception {
        var m = ContextWindowManager.class.getDeclaredMethod("effectiveMaxTokens",
                Agent.class, Conversation.class, LlmProvider.class, List.class, List.class);
        m.setAccessible(true);
        return (Integer) m.invoke(null, agent(), null, provider, messages, List.of());
    }

    @SuppressWarnings("unchecked")
    private static List<ChatMessage> trim(List<ChatMessage> messages, LlmProvider provider) throws Exception {
        var m = ContextWindowManager.class.getDeclaredMethod("trimToContextWindow",
                List.class, Agent.class, Conversation.class, LlmProvider.class);
        m.setAccessible(true);
        return (List<ChatMessage>) m.invoke(null, messages, agent(), null, provider);
    }

    @SuppressWarnings("unchecked")
    private static List<ChatMessage> fitToBudget(List<ChatMessage> messages, int budget,
                                                 ContextWindowManager.Additions additions) throws Exception {
        var m = ContextWindowManager.class.getDeclaredMethod("fitToBudget", List.class, Agent.class,
                Conversation.class, LlmProvider.class, List.class, int.class, ContextWindowManager.Additions.class);
        m.setAccessible(true);
        return (List<ChatMessage>) m.invoke(null, messages, agent(), null, provider(100_000, 4096), List.of(), budget,
                additions);
    }

    private static void trimForRetry(ContextWindowManager.OverflowBudget overflow, List<ChatMessage> refused,
                                     ContextWindowManager.Additions additions) throws Exception {
        var m = ContextWindowManager.OverflowBudget.class.getDeclaredMethod("trimForRetry", List.class, Agent.class,
                Conversation.class, LlmProvider.class, List.class, ContextWindowManager.Additions.class,
                LlmErrorTemplates.Failure.class);
        m.setAccessible(true);
        m.invoke(overflow, refused, agent(), null, provider(100_000, 4096), List.of(), additions, null);
    }

    private static int budgetOf(ContextWindowManager.OverflowBudget overflow) throws Exception {
        var f = ContextWindowManager.OverflowBudget.class.getDeclaredField("tokens");
        f.setAccessible(true);
        return (Integer) f.get(overflow);
    }

    private static ChatMessage withTrimNotice(ChatMessage system, int dropped) throws Exception {
        var m = ContextWindowManager.class.getDeclaredMethod("withTrimNotice", ChatMessage.class, int.class, List.class);
        m.setAccessible(true);
        return (ChatMessage) m.invoke(null, system, dropped, List.of());
    }

    private static Map<String, Object> jpegPart(int width, int height) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "jpeg", out);
        return Map.of("type", "image_url", "image_url",
                Map.of("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(out.toByteArray())));
    }

    private static byte[] png(int width, int height) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }
}
