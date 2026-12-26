import agents.DangerousActionGate;
import agents.ToolContext;
import agents.ToolRegistry;
import agents.TurnCancellation;
import channels.InboundCallback;
import channels.TelegramApprovalService;
import channels.TelegramCallbackDispatcher;
import channels.TelegramChannel;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmTypes.ToolDef;
import models.Agent;
import models.TelegramBinding;
import models.ToolApprovalGrant;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import tools.ConfirmationRequestTool;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code confirmation_request} (JF-1398) against the embedded {@link MockTelegramServer}: the question as the chat
 * receives it, and each tap driven through {@link TelegramCallbackDispatcher}, as the poller and the webhook hand it on.
 */
class ConfirmationRequestToolTest extends UnitTest {

    private static final String BOT_TOKEN = "confirm-bot-token";
    private static final String OWNER = "777";
    private static final int PRIVATE_PROMPT_ID = 41;
    private static final String ASKER = "4242";
    private static final String OTHER_MEMBER = "5151";
    private static final String GROUP = "-100500";
    private static final String QUESTION = "Book Friday 3pm & send the invite?";
    private static final String GROUP_PROMPT =
            "<b>Ada &lt;Lovelace&gt;, please confirm:</b>\nBook Friday 3pm &amp; send the invite?";
    private static final String YES = "They tapped Yes: confirmed. Go ahead with what you asked about. Their yes is "
            + "theirs alone: a tool that needs the operator's approval still asks.";

    private MockTelegramServer server;
    private Agent agent;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        TelegramApprovalService.clearAll();
        server = new MockTelegramServer();
        server.start();
        TelegramChannel.installForTest(BOT_TOKEN, server.telegramUrl());
        agent = Tx.run(() -> {
            var a = AgentService.create("confirm-agent", "openrouter", "gpt-4.1");
            var binding = new TelegramBinding();
            binding.agent = a;
            binding.botToken = BOT_TOKEN;
            binding.telegramUserId = OWNER;
            binding.enabled = true;
            binding.save();
            return a;
        });
    }

    @AfterEach
    void teardown() {
        if (server != null) server.close();
        TelegramChannel.clearForTest(BOT_TOKEN);
        TelegramApprovalService.clearAll();
        ConfigService.delete(DangerousActionGate.APPROVAL_TIMEOUT_KEY);
        ConfigService.delete("telegram.keyboardScope");
    }

    // ── Asking, and who may answer ──

    @Test
    void aGroupQuestionNamesTheAskerAndOnlyTheirTapAnswersIt() throws Exception {
        var answer = ask(GROUP, ASKER, "Ada <Lovelace>", QUESTION, null);
        var prompt = awaitPrompt();
        assertEquals(GROUP, prompt.get("chat_id").getAsString());
        assertEquals(GROUP_PROMPT, prompt.get("text").getAsString());
        assertEquals(List.of("✓ Yes", "✕ No"), buttonLabels(prompt));

        tap(OTHER_MEMBER, yes(prompt));
        tap(OWNER, yes(prompt));
        assertTrue(TelegramApprovalService.isPending(approvalId(prompt)),
                "another member's tap, the owner's included, answers nothing: " + server.requests());
        assertEquals(2, acks().stream().filter(a -> a.contains("not issued for you")).count(), "acks=" + acks());

        tap(ASKER, yes(prompt));

        assertEquals(YES, answer.get(5, TimeUnit.SECONDS));
        assertEquals(List.of(GROUP_PROMPT + "\n\n✓ Confirmed."), edits());
        assertEquals(List.of(), deletions(), "the group still sees what was decided");
    }

    @Test
    void aYesInAPrivateChatIsAcknowledgedThenTheQuestionIsDeleted() throws Exception {
        var answer = ask(OWNER, OWNER, null, QUESTION, null);
        var prompt = awaitPrompt();

        tapInPrivateChat(yes(prompt));

        assertEquals(YES, answer.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("sendmessage", "answercallbackquery", "deletemessages"), methods());
        assertEquals(List.of("Confirmed."), acks());
        assertEquals(List.of(OWNER + ":[" + PRIVATE_PROMPT_ID + "]"), deletions());
    }

    @Test
    void aNoInAPrivateChatIsAcknowledgedThenTheQuestionIsDeleted() throws Exception {
        var answer = ask(OWNER, OWNER, null, QUESTION, null);
        var prompt = awaitPrompt();

        tapInPrivateChat(no(prompt));

        assertEquals("They tapped No: declined. Do not go ahead.", answer.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("sendmessage", "answercallbackquery", "deletemessages"), methods());
        assertEquals(List.of("Declined."), acks());
        assertEquals(List.of(OWNER + ":[" + PRIVATE_PROMPT_ID + "]"), deletions());
    }

    @Test
    void aPrivateQuestionTelegramWillNotDeleteLosesItsButtonsAndShowsTheAnswer() throws Exception {
        server.respondWith("deleteMessages", 400,
                "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: message can't be deleted\"}");
        var answer = ask(OWNER, OWNER, null, QUESTION, null);
        var prompt = awaitPrompt();

        tapInPrivateChat(yes(prompt));

        assertEquals(YES, answer.get(5, TimeUnit.SECONDS));
        assertEquals(List.of(prompt.get("text").getAsString() + "\n\n✓ Confirmed."), edits());
        assertFalse(bodies("editMessageText").getFirst().has("reply_markup"), "an edit without a keyboard drops the buttons");
    }

    @Test
    void aPrivateQuestionNoOneAnswersInTimeSaysSoAndIsNotDeleted() throws Exception {
        ConfigService.set(DangerousActionGate.APPROVAL_TIMEOUT_KEY, "1");
        var answer = ask(OWNER, OWNER, null, QUESTION, null);
        var prompt = awaitPrompt();
        answer.get(10, TimeUnit.SECONDS);

        tapInPrivateChat(yes(prompt));

        assertEquals(List.of(prompt.get("text").getAsString() + "\n\n⏲ No answer in time."), edits());
        assertEquals(List.of(), deletions(), "a late tap deletes nothing either");
    }

    /** Telegram calls a small group "group" and a larger one "supergroup". */
    @Test
    void aSmallGroupsQuestionStaysWithTheAnswerToo() throws Exception {
        var answer = ask(GROUP, ASKER, "Ada <Lovelace>", QUESTION, null);
        var prompt = awaitPrompt();

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, agent,
                new InboundCallback("cb-group", GROUP, "group", ASKER, 1, yes(prompt)));

        assertEquals(YES, answer.get(5, TimeUnit.SECONDS));
        assertEquals(List.of(GROUP_PROMPT + "\n\n✓ Confirmed."), edits());
        assertEquals(List.of(), deletions());
    }

    @Test
    void theAskersNoDeclines() throws Exception {
        var answer = ask(GROUP, ASKER, "Ada <Lovelace>", QUESTION, null);
        var prompt = awaitPrompt();

        tap(ASKER, no(prompt));

        assertEquals("They tapped No: declined. Do not go ahead.", answer.get(5, TimeUnit.SECONDS));
        assertEquals(List.of(GROUP_PROMPT + "\n\n✕ Declined."), edits());
    }

    @Test
    void anAlwaysTapTheButtonsNeverOfferedCountsAsAYesAndRecordsNoGrant() throws Exception {
        var answer = ask(GROUP, ASKER, "Ada <Lovelace>", QUESTION, null);
        var prompt = awaitPrompt();

        tap(ASKER, "a:a:" + approvalId(prompt));

        assertEquals(YES, answer.get(5, TimeUnit.SECONDS));
        assertFalse(Tx.run(() -> ToolApprovalGrant.exists(agent.id, ConfirmationRequestTool.TOOL_NAME)));
        assertEquals(0L, (long) Tx.run(() -> ToolApprovalGrant.count()), "a visitor's yes grants nothing");
    }

    @Test
    void aQuestionNoOneAnswersInTimeCountsAsNoAndALaterTapReleasesNothing() throws Exception {
        ConfigService.set(DangerousActionGate.APPROVAL_TIMEOUT_KEY, "1");
        var answer = ask(GROUP, ASKER, "Ada <Lovelace>", QUESTION, null);
        var prompt = awaitPrompt();

        assertEquals("No answer within the 1-second wait, which counts as No. Do not go ahead; you can ask again in "
                + "your reply.", answer.get(10, TimeUnit.SECONDS));
        assertEquals(List.of(GROUP_PROMPT + "\n\n⏲ No answer in time."), edits());

        tap(ASKER, yes(prompt));

        assertEquals(1, edits().size(), "the late tap changes nothing: " + edits());
        assertTrue(acks().getLast().contains("no longer pending"), "acks=" + acks());
    }

    @Test
    void aTapThatArrivesWhileTheSendIsStillOnTheWireAnswers() throws Exception {
        var release = new CountDownLatch(1);
        server.holdNext("sendMessage", release);
        var answer = ask(GROUP, ASKER, "Ada <Lovelace>", QUESTION, null);
        try {
            // Telegram has the message, so the asker can tap it, before its send has returned to JClaw.
            tap(ASKER, yes(awaitPrompt()));
        } finally {
            release.countDown();
        }

        assertEquals(YES, answer.get(5, TimeUnit.SECONDS));
    }

    @Test
    void aQuestionThatFailsToSendIsReportedAndLeavesNothingPending() throws Exception {
        server.respondWith("sendMessage", 400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: chat not found\"}");

        var answer = ask(GROUP, ASKER, "Ada", QUESTION, null).get(5, TimeUnit.SECONDS);

        assertEquals("Error: the question could not be sent to the chat. Do not go ahead; ask in your reply instead.",
                answer);
        tap(ASKER, yes(bodies("sendMessage").getFirst()));
        assertTrue(acks().getLast().contains("no longer pending"), "acks=" + acks());
        assertEquals(0, server.countRequests("editMessageText"));
    }

    @Test
    void aStoppedTurnWithdrawsTheQuestion() throws Exception {
        var turnCancel = new AtomicBoolean();
        var answer = ask(GROUP, ASKER, "Ada <Lovelace>", QUESTION, turnCancel);
        var prompt = awaitPrompt();

        TurnCancellation.cancel(turnCancel);

        assertEquals("The question was withdrawn before they answered, as the turn was stopped. Do not go ahead.",
                answer.get(5, TimeUnit.SECONDS));
        // The stop's own thread retires the message, after the answer it completed.
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(GROUP_PROMPT + "\n\n⏲ No answer in time."),
                edits()));
        assertFalse(TelegramApprovalService.isPending(approvalId(prompt)));
    }

    @Test
    void aDmQuestionAsksWithoutANameAndTheOwnersTapAnswersIt() throws Exception {
        var answer = ask(OWNER, OWNER, "Tarun", QUESTION, null);
        var prompt = awaitPrompt();
        assertEquals(OWNER, prompt.get("chat_id").getAsString());
        assertEquals("<b>Please confirm:</b>\nBook Friday 3pm &amp; send the invite?", prompt.get("text").getAsString());

        tap(OWNER, yes(prompt));

        assertEquals(YES, answer.get(5, TimeUnit.SECONDS));
    }

    @Test
    void aForumTopicsQuestionGoesToThatTopic() {
        ask(GROUP + ":topic:7", ASKER, "Ada", QUESTION, null);
        var prompt = awaitPrompt();

        assertEquals(GROUP, prompt.get("chat_id").getAsString());
        assertEquals(7, prompt.get("message_thread_id").getAsInt());
    }

    // ── Refused before anything is sent ──

    @Test
    void aQuestionOfTheMostCharactersIsAskedAndOneMoreIsRefused() throws Exception {
        var longest = "x".repeat(ConfirmationRequestTool.QUESTION_MAX_CHARS);
        ask(GROUP, ASKER, "Ada", longest, null);
        assertTrue(awaitPrompt().get("text").getAsString().endsWith(longest));

        var refused = ask(GROUP, ASKER, "Ada", longest + "x", null).get(5, TimeUnit.SECONDS);

        assertEquals("Error: the question is 1001 characters, and it may be at most 1000. Shorten it.", refused);
        assertEquals(1, server.countRequests("sendMessage"));
    }

    @Test
    void aBlankQuestionIsRefused() throws Exception {
        assertEquals("Error: give the question to ask in 'question'.",
                ask(GROUP, ASKER, "Ada", "   ", null).get(5, TimeUnit.SECONDS));
        assertEquals(0, server.countRequests("sendMessage"));
    }

    @Test
    void aTurnAnsweringNoOneAsksNoOne() throws Exception {
        assertEquals("Error: this turn answers no one's message, so there is no one to ask. Ask in your reply instead.",
                ask(GROUP, null, null, QUESTION, null).get(5, TimeUnit.SECONDS));
        assertEquals(0, server.countRequests("sendMessage"));
    }

    @Test
    void aChatWhoseButtonsAreTurnedOffIsNotAsked() throws Exception {
        ConfigService.set("telegram.keyboardScope", "dm");

        assertEquals("Error: buttons are turned off in this chat (telegram.keyboardScope), so no one can tap one. "
                + "Ask in your reply instead.", ask(GROUP, ASKER, "Ada", QUESTION, null).get(5, TimeUnit.SECONDS));
        assertEquals(0, server.countRequests("sendMessage"));
    }

    @Test
    void aWebConversationIsNotAsked() throws Exception {
        var conversationId = Tx.run(() -> ConversationService.create(agent, "web", "admin").id);

        var answer = run(conversationId, ASKER, "Ada", QUESTION, null).get(5, TimeUnit.SECONDS);

        assertTrue(answer.startsWith("Error: this turn is not in a Telegram chat with an enabled bot"), answer);
        assertEquals(0, server.countRequests("sendMessage"));
    }

    // ── How long it waits, and where it is offered ──

    @Test
    void aGroupWaitsTwoMinutesAtMostAndADmTheWholeApprovalTimeout() {
        assertEquals(Duration.ofSeconds(120), ConfirmationRequestTool.waitFor(true));
        assertEquals(Duration.ofSeconds(300), ConfirmationRequestTool.waitFor(false));
        ConfigService.set(DangerousActionGate.APPROVAL_TIMEOUT_KEY, "60");
        assertEquals(Duration.ofSeconds(60), ConfirmationRequestTool.waitFor(true), "a shorter timeout wins");
    }

    @Test
    void onlyATelegramConversationIsOfferedTheTool() {
        var defs = Tx.run(() -> ToolRegistry.getToolDefsForAgent(agent));
        assertTrue(names(defs).contains(ConfirmationRequestTool.TOOL_NAME), "test precondition: registered and on");

        assertTrue(names(ToolRegistry.forChannel(defs, "telegram")).contains(ConfirmationRequestTool.TOOL_NAME));
        for (var channel : new String[]{"web", "slack", "whatsapp", null}) {
            assertFalse(names(ToolRegistry.forChannel(defs, channel)).contains(ConfirmationRequestTool.TOOL_NAME),
                    "offered on " + channel);
            var disabled = Tx.run(() -> ToolRegistry.withChannelTools(agent, null, channel));
            assertNotNull(disabled);
            assertTrue(disabled.contains(ConfirmationRequestTool.TOOL_NAME), "listed in the prompt on " + channel);
        }
        assertNull(Tx.run(() -> ToolRegistry.withChannelTools(agent, null, "telegram")),
                "a Telegram turn keeps the agent's own set");
    }

    // ── Helpers ──

    private CompletableFuture<String> ask(String peerId, @Nullable String asker, @Nullable String name,
                                          String question, @Nullable AtomicBoolean turnCancel) {
        var conversationId = Tx.run(() -> ConversationService.create(agent, "telegram", peerId).id);
        return run(conversationId, asker, name, question, turnCancel);
    }

    private CompletableFuture<String> run(Long conversationId, @Nullable String asker, @Nullable String name,
                                          String question, @Nullable AtomicBoolean turnCancel) {
        var args = new JsonObject();
        args.addProperty("question", question);
        var answer = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try {
                answer.complete(ToolContext.withScope(conversationId, null, null, turnCancel,
                        () -> DangerousActionGate.withSender(asker, name,
                                () -> new ConfirmationRequestTool().execute(args.toString(), agent))));
            } catch (RuntimeException e) {
                answer.completeExceptionally(e);
            }
        });
        return answer;
    }

    private JsonObject awaitPrompt() {
        AwaitFixture.await().untilAsserted(() -> assertEquals(1, server.countRequests("sendMessage")));
        return bodies("sendMessage").getFirst();
    }

    private void tap(String fromId, String data) {
        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, agent,
                new InboundCallback("cb-" + fromId, GROUP, "supergroup", fromId, 1, data));
    }

    private void tapInPrivateChat(String data) {
        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, agent,
                new InboundCallback("cb-private", OWNER, "private", OWNER, PRIVATE_PROMPT_ID, data));
    }

    private static String approvalId(JsonObject prompt) {
        return yes(prompt).substring("a:o:".length());
    }

    private static String yes(JsonObject prompt) {
        return button(prompt, 0);
    }

    private static String no(JsonObject prompt) {
        return button(prompt, 1);
    }

    private static String button(JsonObject prompt, int index) {
        return row(prompt).get(index).getAsJsonObject().get("callback_data").getAsString();
    }

    private static List<String> buttonLabels(JsonObject prompt) {
        var labels = new ArrayList<String>();
        for (var b : row(prompt)) labels.add(b.getAsJsonObject().get("text").getAsString());
        return labels;
    }

    private static JsonArray row(JsonObject prompt) {
        return prompt.getAsJsonObject("reply_markup").getAsJsonArray("inline_keyboard").get(0).getAsJsonArray();
    }

    private List<JsonObject> bodies(String method) {
        return server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase(method))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject())
                .toList();
    }

    private List<String> edits() {
        return bodies("editMessageText").stream().map(b -> b.get("text").getAsString()).toList();
    }

    /** What was deleted, as {@code chat:[messages]}. */
    private List<String> deletions() {
        return bodies("deleteMessages").stream()
                .map(b -> b.get("chat_id").getAsString() + ":" + b.get("message_ids")).toList();
    }

    /** Every Bot API method called, in order. */
    private List<String> methods() {
        return server.requests().stream().map(r -> r.method().toLowerCase(Locale.ROOT)).toList();
    }

    private List<String> acks() {
        return bodies("answerCallbackQuery").stream()
                .map(b -> b.has("text") ? b.get("text").getAsString() : "")
                .toList();
    }

    private static List<String> names(List<ToolDef> defs) {
        return defs.stream().map(d -> d.function().name()).toList();
    }
}
