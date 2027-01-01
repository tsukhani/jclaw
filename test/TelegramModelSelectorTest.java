import channels.InboundCallback;
import channels.TelegramCallbackDispatcher;
import channels.TelegramChannel;
import channels.TelegramModelCallback;
import channels.TelegramModelKeyboard;
import channels.TelegramModelSelector;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.ProviderLabels;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.TelegramBinding;
import models.TelegramTopicBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import slash.Commands;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JCLAW-109: wire-level integration coverage for the Telegram
 * inline-keyboard model selector. Drives the real {@link TelegramCallbackDispatcher}
 * and {@link TelegramModelSelector} entry points against the embedded
 * {@link MockTelegramServer}, asserting that the right Bot API calls land
 * on the wire for each step of the drill-down flow (summary → browse →
 * provider → select).
 */
class TelegramModelSelectorTest extends TransactionalUnitTest {

    private static final String BOT_TOKEN = "mock-bot-token";
    private static final String CHAT_ID = "77777";
    private static final String FORUM = "-1001808";
    private static final int TOPIC = 7;
    private static final String OWN_BOT_TOKEN = "own-bot-token";

    private MockTelegramServer server;
    private Agent agent;
    private Conversation conversation;
    private final Set<String> displayNameKeys = new HashSet<>();

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        // ConfigService has an in-memory cache (TTL-based) that outlives
        // deleteDatabase. Clear it between tests so provider.*.enabled
        // values written by one test don't leak into the next.
        ConfigService.clearCache();
        server = new MockTelegramServer();
        server.start();
        TelegramChannel.installForTest(BOT_TOKEN, server.telegramUrl());
        seedProvider("openrouter",
                "{\"id\":\"gpt-4.1\",\"name\":\"GPT 4.1\",\"contextWindow\":128000,\"maxTokens\":8192}");
        seedProvider("ollama-cloud",
                "{\"id\":\"kimi-k2\",\"contextWindow\":200000,\"supportsVision\":true}");
        agent = AgentService.create("selector-agent", "openrouter", "gpt-4.1");
        // A Telegram binding is needed so TelegramModelSelector can resolve
        // the bot token for the /model summary send path.
        Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = agent;
            binding.botToken = BOT_TOKEN;
            binding.telegramUserId = "tg-user-1";
            binding.enabled = true;
            binding.save();
        });
        conversation = Tx.run(() ->
                ConversationService.findOrCreate(agent, "telegram", CHAT_ID));
    }

    @AfterEach
    void teardown() {
        if (server != null) server.close();
        TelegramChannel.clearForTest(BOT_TOKEN);
        // The rows outlive the class as the cache does, and a later class may read either.
        displayNameKeys.forEach(ConfigService::delete);
        ConfigService.clearCache();
    }

    // ── /model summary send path ──────────────────────────────────────

    @Test
    void sendSummaryEmitsMessageWithInlineKeyboard() {
        boolean ok = TelegramModelSelector.sendSummary(agent, conversation);
        assertTrue(ok, "summary send should succeed against the mock");
        assertEquals(1, server.countRequests("sendMessage"),
                "summary is one sendMessage request");
        var body = server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .findFirst().orElseThrow().body();
        assertTrue(body.contains("reply_markup"), "keyboard present: " + body);
        assertTrue(body.contains("Model Configuration"), "header present: " + body);
        assertTrue(body.contains("Current model:"), "current-model line present: " + body);
        assertTrue(body.contains("Select a provider"), "provider prompt present: " + body);
        // The new flow drops the "Browse providers" intermediate step — providers
        // are buttons in the initial bubble. Cancel sits in its own bottom row.
        assertFalse(body.contains("Browse providers"), "no browse-providers button: " + body);
        assertTrue(body.contains("Cancel"), "cancel button present: " + body);
    }

    // ── Keyboard scope suppression at the send site (JCLAW-387 C2) ────

    /** Stamp the conversation's chat type so keyboardScopeAllows can evaluate it. */
    private void setConversationChatType(String chatType) {
        Tx.run(() -> {
            var conv = (Conversation) Conversation.findById(conversation.id);
            conv.chatType = chatType;
            conv.save();
        });
        conversation = Tx.run(() -> (Conversation) Conversation.findById(conversation.id));
    }

    @Test
    void sendSummaryRendersKeyboardWhenScopeAllowsChatType() {
        // scope=group + a supergroup conversation → keyboard permitted.
        setConversationChatType("supergroup");
        ConfigService.set("telegram.keyboardScope", "group");
        try {
            boolean ok = TelegramModelSelector.sendSummary(agent, conversation);
            assertTrue(ok, "send should succeed when the keyboard is allowed");
            var body = firstRequestBody("sendMessage");
            assertTrue(body.contains("reply_markup"),
                    "keyboard must be rendered when scope permits the chat type: " + body);
            assertFalse(body.contains("Inline keyboards are disabled"),
                    "no suppression notice when the keyboard is allowed: " + body);
        } finally {
            ConfigService.delete("telegram.keyboardScope");
        }
    }

    @Test
    void sendSummarySuppressesKeyboardWhenScopeDisallowsChatType() {
        // scope=dm but the conversation is a group → keyboard suppressed; a plain
        // text notice goes out instead (no reply_markup).
        setConversationChatType("group");
        ConfigService.set("telegram.keyboardScope", "dm");
        try {
            boolean ok = TelegramModelSelector.sendSummary(agent, conversation);
            assertTrue(ok, "send should still succeed via the plain-text path");
            assertEquals(1, server.countRequests("sendMessage"),
                    "exactly one sendMessage (the plain notice)");
            var body = firstRequestBody("sendMessage");
            assertFalse(body.contains("reply_markup"),
                    "no inline keyboard when scope disallows the chat type: " + body);
            assertTrue(body.contains("Inline keyboards are disabled"),
                    "a plain notice must explain the suppression: " + body);
        } finally {
            ConfigService.delete("telegram.keyboardScope");
        }
    }

    @Test
    void sendSummaryScopeOffSuppressesEvenForDm() {
        // scope=off → no chat type gets a keyboard, including a DM.
        setConversationChatType("private");
        ConfigService.set("telegram.keyboardScope", "off");
        try {
            TelegramModelSelector.sendSummary(agent, conversation);
            var body = firstRequestBody("sendMessage");
            assertFalse(body.contains("reply_markup"),
                    "scope=off must suppress the keyboard even in a DM: " + body);
            assertTrue(body.contains("Inline keyboards are disabled"), body);
        } finally {
            ConfigService.delete("telegram.keyboardScope");
        }
    }

    @Test
    void sendSummaryDefaultScopeAllRendersKeyboardRegardlessOfChatType() {
        // Default (no telegram.keyboardScope set → "all"): the keyboard renders
        // for any chat type, including a group — confirming default behavior is
        // unchanged by the suppression guard.
        ConfigService.delete("telegram.keyboardScope");
        setConversationChatType("group");
        boolean ok = TelegramModelSelector.sendSummary(agent, conversation);
        assertTrue(ok);
        var body = firstRequestBody("sendMessage");
        assertTrue(body.contains("reply_markup"),
                "default scope 'all' must render the keyboard for any chat type: " + body);
        assertFalse(body.contains("Inline keyboards are disabled"), body);
    }

    // ── Browse flow ───────────────────────────────────────────────────

    @Test
    void browseCallbackEditsToProvidersList() {
        var payload = TelegramModelCallback.encodeBrowse(conversation.id);
        var cb = new InboundCallback("cbid-1", CHAT_ID, "private", "tg-user-1", 100, payload);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, cb);

        assertEquals(1, server.countRequests("answerCallbackQuery"),
                "must ack the callback");
        assertEquals(1, server.countRequests("editMessageText"),
                "must edit the message to the providers list");
        var editBody = firstRequestBody("editMessageText");
        assertTrue(editBody.contains("Model Configuration"), "header: " + editBody);
        assertTrue(editBody.contains("Select a provider"), "prompt: " + editBody);
        // Display labels — registry IDs ("openrouter", "ollama-cloud") map to
        // human-readable names ("OpenRouter", "Ollama Cloud") on the buttons.
        assertTrue(editBody.contains("OpenRouter"), "openrouter labeled: " + editBody);
        assertTrue(editBody.contains("Ollama Cloud"), "ollama-cloud labeled: " + editBody);
    }

    @Test
    void providerPageCallbackEditsToModelsList() {
        int openrouterIdx = providerIndex("openrouter");
        var payload = TelegramModelCallback.encodeProviderPage(conversation.id, openrouterIdx, 0);
        var cb = new InboundCallback("cbid-2", CHAT_ID, "private", "tg-user-1", 101, payload);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, cb);

        assertEquals(1, server.countRequests("editMessageText"));
        var body = firstRequestBody("editMessageText");
        assertTrue(body.contains("OpenRouter"), "provider label in header: " + body);
        assertTrue(body.contains("Select a model"), "model prompt: " + body);
        assertTrue(body.contains("GPT 4.1"), "model label: " + body);
    }

    // ── Select + write override ───────────────────────────────────────

    @Test
    void selectCallbackWritesOverrideAndConfirms() {
        // ConfigService insertion order is not guaranteed across providers, so
        // look up the current index for the target provider. Model index 0 =
        // kimi-k2 (the only model seeded for ollama-cloud).
        int ollamaIdx = providerIndex("ollama-cloud");
        var payload = TelegramModelCallback.encodeSelect(conversation.id, ollamaIdx, 0);
        var cb = new InboundCallback("cbid-3", CHAT_ID, "private", "tg-user-1", 102, payload);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, cb);

        var reloaded = Tx.run(() -> (Conversation) Conversation.findById(conversation.id));
        assertEquals("ollama-cloud", reloaded.modelProviderOverride);
        assertEquals("kimi-k2", reloaded.modelIdOverride);

        assertEquals(1, server.countRequests("editMessageText"));
        var body = firstRequestBody("editMessageText");
        assertTrue(body.contains("Switched this conversation"),
                "confirms the switch: " + body);
        assertTrue(body.contains("ollama-cloud/kimi-k2"),
                "names the new model: " + body);
    }

    // ── Forum topics (JF-1808) ────────────────────────────────────────

    /** The conversation {@code runsOn} holds in the topic, whose key carries the thread id after the chat id. */
    private Conversation topicConversation(Agent runsOn) {
        return Tx.run(() -> {
            var conv = ConversationService.findOrCreate(runsOn, "telegram", FORUM + ":topic:" + TOPIC);
            conv.chatType = "supergroup";
            conv.save();
            return conv;
        });
    }

    /** An agent on another model that the bot's topic mapping names, with no bot of its own. */
    private Agent agentMappedToTheTopic() {
        var mapped = AgentService.create("topic-agent", "ollama-cloud", "kimi-k2");
        Tx.run(() -> {
            var topic = new TelegramTopicBinding();
            topic.binding = TelegramBinding.findByAgent(agent);
            topic.chatId = FORUM;
            topic.threadId = TOPIC;
            topic.agent = mapped;
            topic.save();
        });
        return mapped;
    }

    private void assertSentToTheTopic(JsonObject message) {
        assertEquals(FORUM, message.get("chat_id").getAsString());
        assertEquals(TOPIC, message.get("message_thread_id").getAsInt());
    }

    private JsonObject firstRequest(String methodName) {
        return JsonParser.parseString(firstRequestBody(methodName)).getAsJsonObject();
    }

    @Test
    void inATopicTheMenuGoesToTheChatAndItsThread() {
        assertTrue(TelegramModelSelector.sendSummary(agent, topicConversation(agent)));

        var message = firstRequest("sendMessage");
        assertSentToTheTopic(message);
        assertTrue(message.has("reply_markup"), "the menu's buttons are there: " + message);
    }

    @Test
    void inATopicTheKeyboardsOffNoticeGoesToTheChatAndItsThread() {
        ConfigService.set("telegram.keyboardScope", "dm");
        try {
            assertTrue(TelegramModelSelector.sendSummary(agent, topicConversation(agent)));

            var message = firstRequest("sendMessage");
            assertSentToTheTopic(message);
            assertFalse(message.has("reply_markup"), "no buttons where keyboards are off: " + message);
        } finally {
            ConfigService.delete("telegram.keyboardScope");
        }
    }

    @Test
    void aMappedTopicsMenuGoesOutThroughTheTopicsBotWhenItsAgentHasNone() {
        var mapped = agentMappedToTheTopic();

        assertTrue(TelegramModelSelector.sendSummary(mapped, topicConversation(mapped)));

        assertSentToTheTopic(firstRequest("sendMessage"));
    }

    @Test
    void aMappedTopicsMenuGoesOutThroughTheTopicsBotWhenItsAgentHasItsOwn() {
        var mapped = agentMappedToTheTopic();
        Tx.run(() -> {
            var own = new TelegramBinding();
            own.agent = mapped;
            own.botToken = OWN_BOT_TOKEN;
            own.telegramUserId = "tg-user-1";
            own.enabled = true;
            own.save();
        });
        TelegramChannel.installForTest(OWN_BOT_TOKEN, server.telegramUrl());
        try {
            assertTrue(TelegramModelSelector.sendSummary(mapped, topicConversation(mapped)));

            assertEquals(List.of("/bot" + BOT_TOKEN + "/sendmessage"),
                    server.requests().stream().map(r -> r.path().toLowerCase(Locale.ROOT)).toList(),
                    "the agent's own bot may not be in the topic's group");
        } finally {
            TelegramChannel.clearForTest(OWN_BOT_TOKEN);
        }
    }

    @Test
    void aPressInAMappedTopicShowsTheModelOfTheAgentTheTopicRunsOn() {
        var conv = topicConversation(agentMappedToTheTopic());

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, new InboundCallback(
                "cbid-t1", FORUM, "supergroup", "tg-user-1", 201, TelegramModelCallback.encodeBrowse(conv.id)));

        assertFalse(firstRequest("answerCallbackQuery").has("text"), "the press is accepted without a message");
        var edit = firstRequest("editMessageText");
        assertEquals(FORUM, edit.get("chat_id").getAsString());
        assertTrue(edit.get("text").getAsString().contains("Current model: <code>kimi-k2</code>"), edit.toString());
    }

    @Test
    void aSelectInATopicSwitchesTheTopicsConversation() {
        var conv = topicConversation(agent);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, new InboundCallback("cbid-t2", FORUM, "supergroup",
                "tg-user-1", 202, TelegramModelCallback.encodeSelect(conv.id, providerIndex("ollama-cloud"), 0)));

        var reloaded = Tx.run(() -> (Conversation) Conversation.findById(conv.id));
        assertEquals("ollama-cloud", reloaded.modelProviderOverride);
        assertEquals("kimi-k2", reloaded.modelIdOverride);
    }

    @Test
    void aSelectInAMappedTopicNamesTheDefaultOfTheAgentTheTopicRunsOn() {
        var conv = topicConversation(agentMappedToTheTopic());

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, new InboundCallback("cbid-t4", FORUM, "supergroup",
                "tg-user-1", 205, TelegramModelCallback.encodeSelect(conv.id, providerIndex("openrouter"), 0)));

        var reloaded = Tx.run(() -> (Conversation) Conversation.findById(conv.id));
        assertEquals("openrouter", reloaded.modelProviderOverride);
        assertEquals("gpt-4.1", reloaded.modelIdOverride);
        assertEquals("""
                Switched this conversation to <code>openrouter/gpt-4.1</code>.
                Agent default (ollama-cloud/kimi-k2) is unchanged. \
                Use <code>/model reset</code> to revert this conversation.""", sentText("editMessageText"));
    }

    @Test
    void theModelsPagesOfAMappedTopicMarkTheModelOfTheAgentTheTopicRunsOn() {
        var conv = topicConversation(agentMappedToTheTopic());

        assertEquals(List.of("✓ kimi-k2", "◀ Back", "× Cancel"), modelsPageOpenedInTheTopic(conv, "ollama-cloud"));
        assertEquals(List.of("GPT 4.1", "◀ Back", "× Cancel"), modelsPageOpenedInTheTopic(conv, "openrouter"));
    }

    /** The buttons the message shows once the owner has pressed {@code provider}'s button in the topic. */
    private List<String> modelsPageOpenedInTheTopic(Conversation conv, String provider) {
        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, new InboundCallback("cbid-t5", FORUM, "supergroup",
                "tg-user-1", 206, TelegramModelCallback.encodeProviderPage(conv.id, providerIndex(provider), 0)));

        var edit = server.requests().stream().filter(r -> r.method().equalsIgnoreCase("editMessageText"))
                .toList().getLast();
        return JsonParser.parseString(edit.body()).getAsJsonObject().getAsJsonObject("reply_markup")
                .getAsJsonArray("inline_keyboard").asList().stream()
                .flatMap(row -> row.getAsJsonArray().asList().stream())
                .map(button -> button.getAsJsonObject().get("text").getAsString()).toList();
    }

    @Test
    void aPressFromAnotherChatOnATopicsButtonIsRefused() {
        var conv = topicConversation(agent);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, new InboundCallback("cbid-t3", "-1009999", "supergroup",
                "tg-user-1", 203, TelegramModelCallback.encodeSelect(conv.id, providerIndex("ollama-cloud"), 0)));

        assertEquals("This button belongs to a different chat.",
                firstRequest("answerCallbackQuery").get("text").getAsString());
        assertEquals(0, server.countRequests("editMessageText"));
        assertNull(Tx.run(() -> (Conversation) Conversation.findById(conv.id)).modelProviderOverride);
    }

    @Test
    void aPressNamingAConversationWithNoTelegramPeerIsRefused() {
        var web = Tx.run(() -> ConversationService.create(agent, "web", null));

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, new InboundCallback("cbid-w1", CHAT_ID, "private",
                "tg-user-1", 204, TelegramModelCallback.encodeBrowse(web.id)));

        assertEquals("This button belongs to a different chat.",
                firstRequest("answerCallbackQuery").get("text").getAsString());
        assertEquals(0, server.countRequests("editMessageText"));
    }

    // ── Validation and stale-index alerts ─────────────────────────────

    @Test
    void selectWithStaleProviderIndexShowsAlertAndSkipsWrite() {
        // Provider index 99 doesn't exist — the registry has only two.
        var payload = TelegramModelCallback.encodeSelect(conversation.id, 99, 0);
        var cb = new InboundCallback("cbid-4", CHAT_ID, "private", "tg-user-1", 103, payload);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, cb);

        var ackBody = firstRequestBody("answerCallbackQuery");
        assertTrue(ackBody.contains("show_alert"), "alert flag set: " + ackBody);
        assertTrue(ackBody.contains("no longer in the provider config"),
                "user-facing error text: " + ackBody);
        // No edit fired — message stays as-is so the user can re-run /model.
        assertEquals(0, server.countRequests("editMessageText"));

        var reloaded = Tx.run(() -> (Conversation) Conversation.findById(conversation.id));
        assertNull(reloaded.modelProviderOverride, "no write on stale index");
    }

    @Test
    void callbackForDeletedConversationShowsAlert() {
        var payload = TelegramModelCallback.encodeSelect(99_999L, 0, 0);
        var cb = new InboundCallback("cbid-5", CHAT_ID, "private", "tg-user-1", 104, payload);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, cb);

        var ackBody = firstRequestBody("answerCallbackQuery");
        assertTrue(ackBody.contains("no longer exists"),
                "deleted-conversation message: " + ackBody);
        assertTrue(ackBody.contains("show_alert"), "alert flag: " + ackBody);
        assertEquals(0, server.countRequests("editMessageText"));
    }

    @Test
    void malformedCallbackDataShowsGenericAlert() {
        var cb = new InboundCallback("cbid-6", CHAT_ID, "private", "tg-user-1", 105, "m:garbage");

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, cb);

        var ackBody = firstRequestBody("answerCallbackQuery");
        assertTrue(ackBody.contains("no longer available"),
                "generic alert for malformed: " + ackBody);
    }

    // ── Back ──────────────────────────────────────────────────────────

    @Test
    void backCallbackReturnsToProvidersList() {
        // BACK is now an alias for BROWSE — old buttons in chat history
        // bridge to the new providers-list state instead of the dead
        // "summary with Browse providers button" UI.
        var payload = TelegramModelCallback.encodeBack(conversation.id);
        var cb = new InboundCallback("cbid-8", CHAT_ID, "private", "tg-user-1", 107, payload);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, cb);

        var body = firstRequestBody("editMessageText");
        assertTrue(body.contains("Model Configuration"), "header restored: " + body);
        assertTrue(body.contains("Select a provider"), "prompt restored: " + body);
    }

    @Test
    void cancelCallbackClearsKeyboardAndShowsCancelledText() {
        var payload = TelegramModelCallback.encodeCancel(conversation.id);
        var cb = new InboundCallback("cbid-9", CHAT_ID, "private", "tg-user-1", 108, payload);

        TelegramCallbackDispatcher.dispatch(BOT_TOKEN, cb);

        assertEquals(1, server.countRequests("answerCallbackQuery"),
                "must ack the callback");
        var body = firstRequestBody("editMessageText");
        assertTrue(body.contains("Canceled"), "cancellation text: " + body);
        // No keyboard on the edit — the bubble becomes a plain note.
        assertFalse(body.contains("reply_markup"),
                "keyboard should be cleared on cancel: " + body);
    }

    // ── Keyboard layout sanity ────────────────────────────────────────

    @Test
    void providersKeyboardHidesDisabledProviders() {
        // The load-test harness ships loadtest-mock with its enabled flag
        // flipped off when idle; it only turns on for the duration of a
        // run. The user-visible filter keys off that flag, so a disabled
        // provider is hidden regardless of whether its config is present.
        seedProvider("loadtest-mock",
                "{\"id\":\"mock-model\",\"contextWindow\":1000}");
        ConfigService.set("provider.loadtest-mock.enabled", "false");

        var keyboard = TelegramModelKeyboard.providersKeyboard(conversation.id);
        var rows = keyboard.getKeyboard();
        for (var row : rows) {
            for (var btn : row) {
                assertFalse(btn.getText().contains("loadtest-mock"),
                        "disabled loadtest-mock provider must not appear in the keyboard: " + btn.getText());
            }
        }
        // 2-per-row grid: 2 visible providers fit in one grid row, plus the
        // bottom Cancel row = 2 total rows.
        assertEquals(2, rows.size(), "1 grid row + 1 cancel row: " + rows.size());
    }

    @Test
    void providersKeyboardHidesNormalProviderWhenOperatorDisablesIt() {
        // JCLAW-110: the enable/disable toggle extends the existing filter
        // to user-configured providers. When an operator toggles a normal
        // provider off from Settings, it disappears from /model just like
        // loadtest-mock does when idle.
        ConfigService.set("provider.openrouter.enabled", "false");
        ProviderRegistry.refresh();

        var keyboard = TelegramModelKeyboard.providersKeyboard(conversation.id);
        for (var row : keyboard.getKeyboard()) {
            for (var btn : row) {
                assertFalse(btn.getText().contains("OpenRouter"),
                        "operator-disabled openrouter must not appear in the keyboard: " + btn.getText());
            }
        }
    }

    @Test
    void providersKeyboardShowsExplicitlyEnabledProvider() {
        // Inverse: if loadtest-mock is flipped on (e.g. during an active
        // run), it IS visible. The filter is driven by the enabled flag,
        // not a hardcoded name block-list, so operators can deliberately
        // surface internal providers when appropriate.
        seedProvider("loadtest-mock",
                "{\"id\":\"mock-model\",\"contextWindow\":1000}");
        ConfigService.set("provider.loadtest-mock.enabled", "true");

        var keyboard = TelegramModelKeyboard.providersKeyboard(conversation.id);
        boolean loadtestSeen = false;
        for (var row : keyboard.getKeyboard()) {
            for (var btn : row) {
                // A provider with no display name and no label JClaw ships
                // shows its own name. The button text now
                // includes a "(N)" model-count suffix, so check for substring.
                if (btn.getText().contains("loadtest-mock")) loadtestSeen = true;
            }
        }
        assertTrue(loadtestSeen, "explicitly-enabled loadtest-mock must appear");
    }

    // ── Provider labels (JF-1291) ─────────────────────────────────────

    @Test
    void theProviderKeyboardNamesVllmAndLlamaCppByTheirLabels() {
        seedProvider("vllm", "{\"id\":\"qwen3\",\"contextWindow\":32000}");
        seedProvider("llama-cpp", "{\"id\":\"gemma\",\"contextWindow\":32000}");

        assertEquals(List.of("Ollama Cloud (1)", "OpenRouter (1)", "llama.cpp (1)", "vLLM (1)", "× Cancel"),
                providerButtons(null));
    }

    @Test
    void theModelSummaryNamesVllmByItsLabel() {
        pointConversationAt("vllm");

        Commands.execute(Commands.Command.MODEL, agent, "telegram", CHAT_ID, conversation);

        assertEquals("Provider: vLLM  <i>(conversation override)</i>", providerLine(sentText("sendMessage")));
    }

    @Test
    void theModelsPageHeaderNamesVllmByItsLabel() {
        pointConversationAt("vllm");

        openProviderPage("vllm");

        assertEquals("⚙️ <b>Model Configuration</b>\n\nProvider: <b>vLLM</b> (1–1 of 1)\nSelect a model:",
                sentText("editMessageText"));
    }

    @Test
    void thePageOfAProviderWithNoModelsNamesItByItsLabel() {
        seedProvider("vllm", "");

        openProviderPage("vllm");

        assertEquals("⚙️ <b>Model Configuration</b>\n\nProvider: <b>vLLM</b>\n<i>No models configured for this provider.</i>",
                sentText("editMessageText"));
    }

    @Test
    void everyBuiltInLabelIsShownAndNoneIsWrittenAgainInTheKeyboard() throws Exception {
        var source = Files.readString(Path.of("app/channels/TelegramModelKeyboard.java"));
        ProviderLabels.BUILT_IN.forEach((name, label) -> {
            assertEquals(label, TelegramModelKeyboard.providerLabel(name));
            assertFalse(source.contains('"' + name + '"'), "TelegramModelKeyboard repeats the name " + name);
            assertFalse(source.contains('"' + label + '"'), "TelegramModelKeyboard repeats the label " + label);
        });
    }

    @ParameterizedTest
    @CsvSource({"groq,Groq", "anthropic,Anthropic", "router,Model Router"})
    void theTelegramOnlyLabelsStayAsTheyAre(String name, String label) {
        assertEquals(label, TelegramModelKeyboard.providerLabel(name));
    }

    @ParameterizedTest
    @CsvSource({
            "vllm,       'Team GPU',   'Team GPU'",
            "groq,       'Fast Lane',  'Fast Lane'",
            "bigco,      'Big Co',     'Big Co'",
            "bigco,      '  Big Co  ', 'Big Co'",
            "vllm,       '  ',         'vLLM'"
    })
    void aDisplayNameComesFirstTrimmedAndABlankOneCountsAsUnset(String name, String displayName, String label) {
        setDisplayName(name, displayName);

        assertEquals(label, TelegramModelKeyboard.providerLabel(name));
    }

    @Test
    void aProviderWithNoLabelShowsItsOwnNameAndNoProviderShowsNothing() {
        assertEquals("bigco", TelegramModelKeyboard.providerLabel("bigco"));
        assertEquals("", TelegramModelKeyboard.providerLabel(null));
    }

    @Test
    void aDisplayNameLabelsThePickerButtonAsWrittenAndIsEscapedInTheMessages() {
        pointConversationAt("vllm");
        setDisplayName("vllm", "A <b> & C");

        assertEquals(List.of("Ollama Cloud (1)", "OpenRouter (1)", "× Cancel", "✓ A <b> & C (1)"),
                providerButtons("vllm"));
        assertEquals("Provider: A &lt;b&gt; &amp; C  <i>(conversation override)</i>",
                providerLine(TelegramModelSelector.summaryText(agent, conversation)));
        openProviderPage("vllm");
        assertEquals("Provider: <b>A &lt;b&gt; &amp; C</b> (1–1 of 1)", providerLine(sentText("editMessageText")));
    }

    @Test
    void modelsKeyboardPaginatesWhenMultiPage() {
        // 15 models with the new MODELS_PER_PAGE=8, 2-col grid:
        // page 0 = 8 models in 4 grid rows + 1 pagination row + 1 back/cancel
        // row = 6 rows total.
        var bigProvider = IntStream.rangeClosed(1, 15)
                .mapToObj(i -> "{\"id\":\"m" + i + "\",\"contextWindow\":1000}")
                .collect(Collectors.joining(","));
        ConfigService.set("provider.bigco.baseUrl", "http://127.0.0.1:9999/v1");
        ConfigService.set("provider.bigco.apiKey", "sk-test");
        ConfigService.set("provider.bigco.models", "[" + bigProvider + "]");
        ProviderRegistry.refresh();

        // The keyboard uses userVisibleProviders — look up bigco's index
        // from the same filtered source so our test's expected index
        // matches what the keyboard renders.
        var providers = TelegramModelSelector.userVisibleProviders();
        int bigcoIdx = -1;
        for (int i = 0; i < providers.size(); i++) {
            if ("bigco".equals(providers.get(i).name())) { bigcoIdx = i; break; }
        }
        assertTrue(bigcoIdx >= 0, "bigco should be in the user-visible list");

        var keyboard = TelegramModelKeyboard.modelsKeyboard(conversation.id, bigcoIdx, 0);
        assertEquals(6, keyboard.getKeyboard().size(),
                "first page has 4 model rows + pagination + back/cancel: "
                        + keyboard.getKeyboard().size());
    }

    // ── Per-model checkmark (JCLAW-387 A4) ────────────────────────────

    @Test
    void modelsKeyboardMarksCurrentModelOnly() {
        // openrouter was seeded with a single model, gpt-4.1 (label "GPT 4.1").
        // Mark it as the conversation's current model and assert exactly that
        // button carries the ✓ and no other button does.
        int openrouterIdx = providerIndex("openrouter");
        var keyboard = TelegramModelKeyboard.modelsKeyboard(
                conversation.id, openrouterIdx, 0, "gpt-4.1");

        int checks = 0;
        boolean currentMarked = false;
        for (var row : keyboard.getKeyboard()) {
            for (var btn : row) {
                if (btn.getText().startsWith("✓ ")) {
                    checks++;
                    if (btn.getText().contains("GPT 4.1")) currentMarked = true;
                }
            }
        }
        assertTrue(currentMarked, "the current model's button must carry a leading ✓");
        assertEquals(1, checks, "exactly one button is marked");
        // Nav buttons (Back / Cancel) must stay unmarked.
        var lastRow = keyboard.getKeyboard().getLast();
        for (var btn : lastRow) {
            assertFalse(btn.getText().startsWith("✓ "),
                    "nav button must not be marked: " + btn.getText());
        }
    }

    @Test
    void modelsKeyboardMarksNothingWhenCurrentModelNotOnPage() {
        // Guard: when the conversation's current model id isn't among the
        // listed page's models, no button is marked. Use a multi-model
        // provider and a current id that lives on a later page.
        var manyModels = IntStream.rangeClosed(1, 12)
                .mapToObj(i -> "{\"id\":\"m" + i + "\",\"contextWindow\":1000}")
                .collect(Collectors.joining(","));
        ConfigService.set("provider.bigco.baseUrl", "http://127.0.0.1:9999/v1");
        ConfigService.set("provider.bigco.apiKey", "sk-test");
        ConfigService.set("provider.bigco.models", "[" + manyModels + "]");
        ProviderRegistry.refresh();

        var providers = TelegramModelSelector.userVisibleProviders();
        int bigcoIdx = -1;
        for (int i = 0; i < providers.size(); i++) {
            if ("bigco".equals(providers.get(i).name())) { bigcoIdx = i; break; }
        }
        assertTrue(bigcoIdx >= 0, "bigco should be in the user-visible list");

        // m12 is on page 1 (page size 8); render page 0 and assert nothing marked.
        var keyboard = TelegramModelKeyboard.modelsKeyboard(
                conversation.id, bigcoIdx, 0, "m12");
        for (var row : keyboard.getKeyboard()) {
            for (var btn : row) {
                assertFalse(btn.getText().startsWith("✓ "),
                        "no button should be marked when the current model is off-page: "
                                + btn.getText());
            }
        }
    }

    @Test
    void modelsKeyboardLeavesNoCheckmarkWhenCurrentModelNull() {
        // Backwards-compatible 3-arg overload (and a null current id) render
        // no checkmark — same fail-open contract as providersKeyboard(long).
        int openrouterIdx = providerIndex("openrouter");
        var keyboard = TelegramModelKeyboard.modelsKeyboard(conversation.id, openrouterIdx, 0);
        for (var row : keyboard.getKeyboard()) {
            for (var btn : row) {
                assertFalse(btn.getText().startsWith("✓ "),
                        "no checkmark without a current model id: " + btn.getText());
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private void setDisplayName(String provider, String displayName) {
        var key = "provider." + provider + ConfigService.PROVIDER_DISPLAY_NAME_SUFFIX;
        displayNameKeys.add(key);
        ConfigService.set(key, displayName);
    }

    /** Seed {@code provider} with one model and switch the test's conversation to it. */
    private void pointConversationAt(String provider) {
        seedProvider(provider, "{\"id\":\"qwen3\",\"contextWindow\":32000}");
        ConversationService.setModelOverride(conversation, provider, "qwen3");
    }

    private void openProviderPage(String provider) {
        var payload = TelegramModelCallback.encodeProviderPage(conversation.id, providerIndex(provider), 0);
        TelegramCallbackDispatcher.dispatch(BOT_TOKEN,
                new InboundCallback("cbid-label", CHAT_ID, "private", "tg-user-1", 109, payload));
    }

    /** The provider keyboard's button texts, sorted: the registry's order is not the seeding order. */
    private List<String> providerButtons(String currentProvider) {
        return TelegramModelKeyboard.providersKeyboard(conversation.id, currentProvider).getKeyboard().stream()
                .flatMap(List::stream).map(InlineKeyboardButton::getText).sorted().toList();
    }

    private String sentText(String methodName) {
        return JsonParser.parseString(firstRequestBody(methodName)).getAsJsonObject().get("text").getAsString();
    }

    private static String providerLine(String text) {
        return text.lines().filter(line -> line.startsWith("Provider: ")).collect(Collectors.joining("\n"));
    }

    private String firstRequestBody(String methodName) {
        return server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase(methodName))
                .findFirst().orElseThrow().body();
    }

    /** Find the current provider index for a given provider name. ProviderRegistry
     *  ordering isn't seed-order — ConfigService.listAll determines it — so every
     *  test that needs an index should resolve it live. */
    private static int providerIndex(String name) {
        var providers = ProviderRegistry.listAll();
        for (int i = 0; i < providers.size(); i++) {
            if (name.equals(providers.get(i).config().name())) return i;
        }
        throw new IllegalStateException("provider '" + name + "' not in registry");
    }

    private static void seedProvider(String provider, String modelJson) {
        ConfigService.set("provider." + provider + ".baseUrl",
                "http://127.0.0.1:9999/v1");
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[" + modelJson + "]");
        ProviderRegistry.refresh();
    }
}
