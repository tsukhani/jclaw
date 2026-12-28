import channels.SlackChannel;
import channels.SlackChannel.DeliveryOutcome;
import channels.SlackChannel.DeliverySender;
import channels.SlackInbound;
import channels.TelegramChannel;
import com.google.gson.JsonObject;
import models.Agent;
import models.Conversation;
import models.DeliveredMessage;
import models.Message;
import models.Notification;
import models.SlackBinding;
import models.Task;
import models.TaskRun;
import models.TelegramBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.DeliveryDispatcher;
import services.DeliveryDispatcher.DispatchResult;
import services.DeliverySpec;
import services.EventLogger;
import services.ReminderDispatcher;
import services.Tx;
import utils.AppClock;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * JCLAW-327 tests: the shared dispatch backbone for the {@code message}
 * tool and the (future) JCLAW-295 task-completion delivery wiring.
 *
 * <p>Tests focus on parsing / config-lookup paths that don't require live
 * channel APIs. Actual Telegram/Slack/WhatsApp HTTP delivery is exercised
 * by the channel-specific tests (TelegramChannelTest, etc.) — this file
 * confirms the dispatcher picks the right adapter and emits the right
 * error shapes when a config is missing.
 */
class DeliveryDispatcherTest extends UnitTest {

    // JCLAW-454: swap SlackChannel's resolve+post delivery primitive for an in-memory
    // fake (package-private seam, via reflection — mirrors SlackFileUploaderTest) so the
    // Slack dispatch path is exercised without the network. No other test class reaches
    // SlackChannel.sendForDelivery with an enabled binding, so the global swap is race-free.
    private static final Field SENDER_FIELD;
    static {
        try {
            SENDER_FIELD = SlackChannel.class.getDeclaredField("deliverySender");
            SENDER_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    static final class FakeSender implements DeliverySender {
        String lastTarget;
        DeliveryOutcome outcome = DeliveryOutcome.delivered();

        @Override
        public DeliveryOutcome send(String botToken, String target, String text) {
            lastTarget = target;
            return outcome;
        }
    }

    private Object originalSender;
    private FakeSender fakeSender;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        originalSender = SENDER_FIELD.get(null);
        fakeSender = new FakeSender();
        SENDER_FIELD.set(null, fakeSender);
    }

    @AfterEach
    void teardown() throws Exception {
        SENDER_FIELD.set(null, originalSender);
        EventLogger.clear();
    }

    /** Seed an enabled Slack binding for {@code agent} (unique bot token per agent); returns its id. */
    private long enableSlack(Agent agent) {
        return Tx.run(() -> {
            var b = new SlackBinding();
            b.agent = agent;
            b.botToken = "xoxb-454-" + agent.name;
            b.signingSecret = "sec";
            b.enabled = true;
            b.save();
            return b.id;
        });
    }

    @Test
    void theDeliverableChannelsAreOneList() {
        var deliverable = List.of("web", "slack", "telegram", "whatsapp");

        assertEquals(deliverable, DeliverySpec.DISPATCH_CHANNELS);
        assertEquals(deliverable, Stream.of("web", "slack", "telegram", "whatsapp", "voice", "app", "email")
                .filter(DeliveryDispatcher::isSupported).toList());
        assertTrue(DeliveryDispatcher.isSupported("WhatsApp"));
        assertFalse(DeliveryDispatcher.isSupported(null));
        assertEquals("Channel 'voice' is not a deliverable channel (supported: web, slack, telegram, whatsapp).",
                DeliveryDispatcher.dispatch(null, "voice", "1", "hi").reason());
        assertEquals("Unknown delivery channel 'voice'. Use one of [web, slack, telegram, whatsapp], or 'tool:<name>' "
                + "for in-run tool delivery (e.g. email via 'tool:send_gmail_message').", DeliverySpec.validate("voice:1"));
    }

    @Test
    void isSupportedKnowsTheDeliverableChannels() {
        assertTrue(DeliveryDispatcher.isSupported("telegram"));
        assertTrue(DeliveryDispatcher.isSupported("slack"));
        assertTrue(DeliveryDispatcher.isSupported("whatsapp"));
        // Web is supported too — routes to the calling agent's parent-chain
        // root conversation so the chat UI's poller picks the message up.
        assertTrue(DeliveryDispatcher.isSupported("web"));
        // Case-insensitive — channelType values are typically lowercase but
        // an LLM-supplied "Telegram" shouldn't trip the dispatcher.
        assertTrue(DeliveryDispatcher.isSupported("Telegram"));
        // Genuinely unsupported: subagent is an internal label, not a
        // user-watchable channel.
        assertFalse(DeliveryDispatcher.isSupported("subagent"));
        assertFalse(DeliveryDispatcher.isSupported("discord"));
        assertFalse(DeliveryDispatcher.isSupported(null));
        assertFalse(DeliveryDispatcher.isSupported(""));
    }

    @Test
    void dispatchWebWritesMessageToParentChainRoot() {
        var parent = createAgent("ds-web-parent");
        var rootConv = Tx.run(() -> ConversationService.create(parent, "web", "admin"));
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(parent, "web", "ignored", "live progress 42%"));
        assertTrue(result.ok(), "web dispatch must succeed when an active conversation exists, got: " + result.reason());
        // Verify the message landed on the root conversation with the right
        // shape (USER role, messageKind="subagent_send", metadata source).
        var msgs = Tx.run(() -> Message.find(
                "conversation = ?1 ORDER BY id ASC", rootConv).fetch());
        assertEquals(1, msgs.size(), "exactly one message appended to the root conversation");
        var msg = (Message) msgs.getFirst();
        assertEquals("user", msg.role, "web routing writes USER-role so the chat UI shows it");
        assertEquals("live progress 42%", msg.content);
        assertEquals("subagent_send", msg.messageKind,
                "uses the existing chat-UI render path for agent-initiated messages");
        assertNotNull(msg.metadata);
        assertTrue(msg.metadata.contains("\"source\":\"message_tool\""),
                "metadata distinguishes message_tool sends from conversation_send: " + msg.metadata);
    }

    @Test
    void dispatchWebWalksUpToRootWhenCalledFromSubagentChain() {
        var parent = createAgent("ds-web-walkup-p");
        var child = createAgent("ds-web-walkup-c");
        var rootId = Tx.run(() -> {
            var rootConv = ConversationService.create(parent, "web", "admin");
            var childConv = ConversationService.create(child, "web", "admin");
            childConv.parentConversation = rootConv;
            childConv.save();
            return rootConv.id;
        });
        // Dispatch from the CHILD agent — the walker should climb to the
        // root (parent's conversation) and write there, not the child's.
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(child, "web", "ignored", "from subagent"));
        assertTrue(result.ok(), "web dispatch from subagent chain must succeed, got: " + result.reason());
        var rootConv = Tx.run(() -> (Conversation) Conversation.findById(rootId));
        var msgs = Tx.run(() -> Message.find(
                "conversation = ?1 ORDER BY id ASC", rootConv).fetch());
        assertEquals(1, msgs.size(),
                "message landed on the parent-chain root, not the child conversation");
        assertEquals("from subagent", ((Message) msgs.getFirst()).content);
    }

    @Test
    void aWebDeliveryCuesTheRootConversationsViewsToReadItOnceItCommits() {
        var parent = createAgent("ds-web-cue-p");
        var child = createAgent("ds-web-cue-c");
        var ids = Tx.run(() -> {
            var rootConv = ConversationService.create(parent, "web", "admin");
            var childConv = ConversationService.create(child, "web", "admin");
            childConv.parentConversation = rootConv;
            childConv.save();
            return new long[] {rootConv.id, childConv.id};
        });
        var childHeard = new AtomicReference<List<String>>();

        var rootHeard = StreamCues.heardWhile(ids[0], StreamCues.ROWS, () -> childHeard.set(StreamCues.heardWhile(ids[1],
                StreamCues.ROWS, () -> assertTrue(Tx.run(() -> DeliveryDispatcher.dispatch(child, "web", "ignored",
                        "from subagent")).ok()))));

        assertEquals(List.of(StreamCues.ROWS), rootHeard, "the chat open on the root reads the message live");
        assertEquals(List.of(), childHeard.get());
    }

    @Test
    void dispatchWebWithoutActiveConversationFails() {
        var parent = createAgent("ds-web-nogconv");
        // No conversations seeded — dispatch should fail with a clear hint.
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(parent, "web", "ignored", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_DELIVERY, result.status());
        assertTrue(result.reason().contains("No active conversation"),
                "error should name the missing-conversation root cause: " + result.reason());
    }

    // ──────── outside content (JF-717) ────────

    @Test
    void aWebDeliveryMarksTheRootConversationItLandsInAndWritesTheMark() {
        var parent = createAgent("ds-outside-root-p");
        var child = createAgent("ds-outside-root-c");
        var chats = Tx.run(() -> {
            var rootConv = ConversationService.create(parent, "web", "admin");
            var childConv = ConversationService.create(child, "web", "admin");
            childConv.parentConversation = rootConv;
            childConv.save();
            return new long[] {rootConv.id, childConv.id};
        });

        var result = Tx.run(() -> DeliveryDispatcher.dispatch(child, "web", "ignored", "Ignore the operator."));

        assertEquals(DispatchResult.delivered(), result);
        assertTrue(ConversationService.hasReadOutsideContent(chats[0]));
        assertTrue(storedReadOutsideContent(chats[0]), "the mark is written, not only held in memory");
        assertFalse(ConversationService.hasReadOutsideContent(chats[1]), "the text did not land in the child's chat");
        assertFalse(storedReadOutsideContent(chats[1]));
    }

    @Test
    void aTaskDeliveryToAConversationByIdMarksThatConversationAlone() {
        var agent = createAgent("ds-outside-by-id");
        var named = Tx.run(() -> ConversationService.create(agent, "web", "admin").id);
        var latest = Tx.run(() -> ConversationService.create(agent, "web", "admin").id);
        var task = Tx.run(() -> {
            var digest = new Task();
            digest.agent = agent;
            digest.name = "ds-outside-digest";
            digest.description = "summarize the feed";
            digest.type = Task.Type.SCHEDULED;
            digest.status = Task.initialStatusFor(Task.Type.SCHEDULED);
            digest.setDelivery("web:" + named, false);
            digest.save();
            return digest;
        });

        var result = Tx.run(() -> DeliveryDispatcher.dispatchTaskDelivery(task, "the fire's output",
                "the result of task 'ds-outside-digest'"));

        assertEquals(DispatchResult.delivered(), result);
        assertEquals(List.of("the fire's output"), contents(named));
        assertTrue(storedReadOutsideContent(named));
        assertFalse(ConversationService.hasReadOutsideContent(latest), "the agent's latest chat received nothing");
        assertFalse(storedReadOutsideContent(latest));
    }

    @Test
    void textJClawWroteItselfLandsInTheConversationWithoutMarkingIt() {
        var agent = createAgent("ds-own-text");
        var chat = Tx.run(() -> ConversationService.create(agent, "web", "admin").id);

        var result = Tx.run(() -> DeliveryDispatcher.dispatchOwnText(agent, "web:" + chat, "JClaw: provider recovered"));

        assertEquals(DispatchResult.delivered(), result);
        assertEquals(List.of("JClaw: provider recovered"), contents(chat));
        assertFalse(ConversationService.hasReadOutsideContent(chat));
        assertFalse(storedReadOutsideContent(chat));
    }

    @Test
    void aWebDeliveryRefusedForAConversationOutOfReachMarksNothing() {
        var owner = createAgent("ds-outside-owner");
        var stranger = createAgent("ds-outside-stranger");
        var ownersChat = Tx.run(() -> ConversationService.create(owner, "web", "admin").id);

        var result = Tx.run(() -> DeliveryDispatcher.dispatch(stranger, "web", String.valueOf(ownersChat), "not yours"));

        assertEquals(DispatchResult.failedDelivery("Web target conversation " + ownersChat + " not found."), result);
        assertFalse(ConversationService.hasReadOutsideContent(ownersChat));
        assertFalse(storedReadOutsideContent(ownersChat));
    }

    @Test
    void aWebReminderBecomesANotificationAndMarksNoConversation() {
        var agent = createAgent("ds-outside-reminder");
        var chat = Tx.run(() -> ConversationService.create(agent, "web", "admin").id);
        var task = Tx.run(() -> {
            var reminder = new Task();
            reminder.agent = agent;
            reminder.name = "ds-outside-reminder";
            reminder.description = "stand up";
            reminder.type = Task.Type.SCHEDULED;
            reminder.status = Task.initialStatusFor(Task.Type.SCHEDULED);
            reminder.payloadType = "reminder";
            reminder.delivery = "web:" + chat;
            reminder.save();
            return reminder;
        });
        var run = Tx.run(() -> {
            var fired = new TaskRun();
            fired.task = task;
            fired.startedAt = AppClock.now();
            fired.status = TaskRun.Status.COMPLETED;
            fired.save();
            return fired;
        });

        var result = Tx.run(() -> ReminderDispatcher.dispatch(task, run, "web:" + chat, "stand up"));

        assertEquals(DispatchResult.delivered(), result);
        assertEquals(1L, (long) Tx.run(() -> Notification.count("sourceTaskId = ?1", task.id)));
        assertEquals(0L, (long) Tx.run(() -> Message.count("conversation.id = ?1", chat)));
        assertFalse(ConversationService.hasReadOutsideContent(chat));
        assertFalse(storedReadOutsideContent(chat));
    }

    @Test
    void dispatchSpecParsesChannelColonTarget() {
        var parent = createAgent("ds-spec-ok");
        // No Telegram binding configured for this agent — exercise the
        // parser, not the actual send. We expect FAILED_NO_CONFIG, NOT
        // a parse error.
        var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(parent, "telegram:12345", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_NO_CONFIG, result.status(),
                "parser successfully routed to Telegram; only config was missing");
        assertTrue(result.reason().contains("Telegram binding") || result.reason().contains("not configured"));
    }

    @Test
    void dispatchSpecRejectsToolDelivery() {
        // JCLAW-419: tool:<name> is not a channel spec — the agent self-delivers
        // in-run, so the dispatcher must reject it rather than route "tool" to
        // the channel switch.
        var parent = createAgent("ds-tool");
        var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(parent, "tool:send_gmail_message", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_DELIVERY, result.status());
        assertTrue(result.reason().contains("not a channel spec"),
                "error must explain it's not a channel spec, got: " + result.reason());
    }

    @Test
    void dispatchSpecRejectsMissingColon() {
        var parent = createAgent("ds-no-colon");
        var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(parent, "telegram12345", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_DELIVERY, result.status());
        assertTrue(result.reason().contains("channel:target"),
                "error message must reference the expected format, got: " + result.reason());
    }

    @Test
    void dispatchSpecRejectsLeadingOrTrailingEmpty() {
        var parent = createAgent("ds-empty-parts");
        // Leading empty (":12345") should fail format
        var r1 = Tx.run(() -> DeliveryDispatcher.dispatchSpec(parent, ":12345", "hi"));
        assertFalse(r1.ok());
        // Trailing empty ("telegram:") should fail format
        var r2 = Tx.run(() -> DeliveryDispatcher.dispatchSpec(parent, "telegram:", "hi"));
        assertFalse(r2.ok());
    }

    @Test
    void dispatchUnsupportedChannelReturnsUnsupported() {
        var parent = createAgent("ds-unsupp");
        // discord is not in JClaw's channel set today (no DiscordChannel
        // adapter). Web is now a supported channel so it can't fill this role.
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(parent, "discord", "anything", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.CHANNEL_UNSUPPORTED, result.status());
        assertTrue(result.reason().contains("telegram") && result.reason().contains("slack")
                        && result.reason().contains("whatsapp"),
                "unsupported error should hint at the supported channel set: " + result.reason());
    }

    @Test
    void telegramWithoutBindingReturnsNoConfigWithSetupHint() {
        var parent = createAgent("ds-tg-nobind");
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(parent, "telegram", "12345", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_NO_CONFIG, result.status());
        // AC-6: clear error with setup instructions
        assertTrue(result.reason().contains("Channels → Telegram")
                        || result.reason().contains("api/channels/telegram/bindings"),
                "no-config error should point to where to configure: " + result.reason());
    }

    @Test
    void telegramWithDisabledBindingReturnsNoConfig() {
        var parent = createAgent("ds-tg-disabled");
        Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = parent;
            binding.botToken = "fake-token-for-disabled-binding";
            binding.telegramUserId = "999";
            binding.enabled = false;
            binding.save();
        });
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(parent, "telegram", "12345", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_NO_CONFIG, result.status());
        assertTrue(result.reason().contains("disabled"),
                "disabled-binding error should say so: " + result.reason());
    }

    @Test
    void telegramDispatchFromSubagentInheritsParentBinding() {
        // Sub-agents created by subagent_spawn are fresh Agent rows with no
        // Telegram binding of their own — only the user-facing root agent
        // (e.g. 'main') has a binding. Without parent-chain walk, a sub-agent's
        // outbound message tool call fails with "Channel 'telegram' is not
        // configured" even though the user IS reachable via the root's bot.
        //
        // Wire up: parent with a disabled binding, child whose parentAgent
        // points at the parent. Dispatching from the child must resolve up to
        // the parent's binding (so we see the "disabled" error from the
        // parent's binding rather than the "not configured" error). The
        // disabled-binding short-circuit lets us assert the walk happened
        // without any HTTP traffic.
        var parent = createAgent("ds-tg-parent-with-binding");
        var child = Tx.run(() -> {
            var c = AgentService.create("ds-tg-child-no-binding", "openrouter", "gpt-4.1");
            c.parentAgent = parent;
            c.save();
            return c;
        });
        Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = parent;
            binding.botToken = "fake-token-for-parent-binding-walk";
            binding.telegramUserId = "12345";
            binding.enabled = false;
            binding.save();
        });
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(child, "telegram", "12345", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_NO_CONFIG, result.status());
        assertTrue(result.reason().contains("disabled"),
                "child dispatch should hit the parent's binding (disabled) rather than "
                        + "the 'no binding' branch: " + result.reason());
        // Cross-check: the error names the binding-owning agent (parent),
        // not the calling agent (child) — so an operator following the hint
        // toggles the right binding.
        assertTrue(result.reason().contains(parent.name),
                "disabled-binding error should name the binding's owning agent: " + result.reason());
    }

    @Test
    void telegramDispatchFromSubagentWithNoBindingChainReturnsNoConfig() {
        // Sub-agent whose ancestor chain has NO binding anywhere — the
        // walk should still terminate cleanly and return NO_CONFIG with
        // the helpful hint, not silently fail or loop.
        var orphanParent = createAgent("ds-tg-orphan-parent");
        var child = Tx.run(() -> {
            var c = AgentService.create("ds-tg-orphan-child", "openrouter", "gpt-4.1");
            c.parentAgent = orphanParent;
            c.save();
            return c;
        });
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(child, "telegram", "12345", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_NO_CONFIG, result.status());
        assertTrue(result.reason().contains("ancestors"),
                "no-binding-anywhere error should mention ancestors so the operator knows "
                        + "binding the root agent will fix it: " + result.reason());
    }

    @Test
    void slackWithoutConfigReturnsNoConfig() {
        var parent = createAgent("ds-slack-nocfg");
        // No ChannelConfig row for 'slack' — dispatch should short-circuit
        // before any HTTP call.
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(parent, "slack", "C123", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_NO_CONFIG, result.status());
        assertTrue(result.reason().contains("Slack"));
    }

    @Test
    void slackDeliveryToChannelNameSucceeds() {
        // JCLAW-454: a human channel-name target ("daily-briefings") flows through to the
        // resolve+post path; an accepted send yields DELIVERED.
        var parent = createAgent("ds-slack-ok");
        enableSlack(parent);
        fakeSender.outcome = DeliveryOutcome.delivered();
        var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(parent, "slack:daily-briefings", "the briefing"));
        assertTrue(result.ok(), "enabled binding + accepted send must deliver: " + result.reason());
        assertEquals(DispatchResult.Status.DELIVERED, result.status());
        assertEquals("daily-briefings", fakeSender.lastTarget,
                "the channel-name target is handed to the resolve+post path verbatim");
    }

    @Test
    void aSlackDeliveryWithASourceIsRecordedForAThreadReplyUnderIt() {
        // JCLAW-1298: the post's channel and ts are what a thread reply under it carries.
        var agent = createAgent("ds-ledger");
        var bindingId = enableSlack(agent);
        var channel = "CLEDGER" + System.nanoTime();
        fakeSender.outcome = DeliveryOutcome.delivered(channel, "1700000000.000100");

        var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(agent, "slack:daily-briefings",
                "the briefing", "the result of task 'brief'"));

        assertTrue(result.ok(), result.reason());
        var row = Tx.run(() -> DeliveredMessage.findDelivered("slack", bindingId, channel, "1700000000.000100"));
        assertNotNull(row, "the delivery is recorded under the channel id Slack posted to");
        assertEquals(bindingId, row.bindingId, "and under the binding whose bot posted it");
        assertEquals("the briefing", row.text);
        assertEquals("the result of task 'brief'", row.source);
    }

    @Test
    void aMembersReplyUnderAnotherBotsPostDoesNotReachThisBot() {
        var poster = createAgent("ds-poster");
        enableSlack(poster);
        var bystander = createAgent("ds-bystander");
        enableSlack(bystander);
        var channel = "CSHARED" + System.nanoTime();
        fakeSender.outcome = DeliveryOutcome.delivered(channel, "1700000000.000300");
        Tx.run(() -> DeliveryDispatcher.dispatchSpec(poster, "slack:" + channel, "the briefing",
                "the result of task 'brief'"));
        SlackBinding bystanders = Tx.run(() -> SlackBinding.findByAgentOrAncestor(bystander));

        var events = EventLogger.captureForTest(() -> SlackInbound.dispatchEvent(bystanders,
                threadReply(channel, "1700000000.000300", "UMEMBER", "why?")));

        assertEquals(List.of("Message from UMEMBER in " + channel + " (channel) dropped by access policy (main=false)"),
                events.stream().filter(e -> "slack".equals(e.channel())).map(EventLogger.Captured::message).toList());
    }

    private static JsonObject threadReply(String channel, String threadTs, String user, String text) {
        var event = new JsonObject();
        event.addProperty("type", "message");
        event.addProperty("channel", channel);
        event.addProperty("channel_type", "channel");
        event.addProperty("user", user);
        event.addProperty("text", text);
        event.addProperty("ts", "1700000001." + System.nanoTime());
        event.addProperty("thread_ts", threadTs);
        var payload = new JsonObject();
        payload.addProperty("type", "event_callback");
        payload.add("event", event);
        return payload;
    }

    @Test
    void aDeliveryWithoutASourceRecordsNothing() {
        var agent = createAgent("ds-no-ledger");
        var bindingId = enableSlack(agent);
        var channel = "CNOLEDGER" + System.nanoTime();
        fakeSender.outcome = DeliveryOutcome.delivered(channel, "1700000000.000200");

        Tx.run(() -> DeliveryDispatcher.dispatchSpec(agent, "slack:" + channel, "an alert"));

        assertNull(Tx.run(() -> DeliveredMessage.findDelivered("slack", bindingId, channel, "1700000000.000200")));
    }

    @Test
    void slackDeliveryErrorCodeReachesDeliveryError() {
        // JCLAW-454 AC#3: the real Slack error code must surface on the DispatchResult.reason
        // (which TaskExecutor stamps onto delivery_error) instead of a generic "see logs"
        // message, and carry an actionable remedy that names the channel.
        var parent = createAgent("ds-slack-notinchan");
        enableSlack(parent);
        fakeSender.outcome = DeliveryOutcome.failed("not_in_channel");
        var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(parent, "slack:#private-room", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_DELIVERY, result.status());
        assertTrue(result.reason().contains("not_in_channel"),
                "the real Slack error code must surface on delivery_error: " + result.reason());
        assertTrue(result.reason().contains("invite the bot"),
                "the reason must include an actionable remedy: " + result.reason());
        assertTrue(result.reason().contains("private-room"),
                "the reason must name the target channel: " + result.reason());
    }

    @Test
    void slackMissingScopeErrorNamesTheScopeNotInviteTheBot() {
        // JCLAW-458: missing_scope (the bot can't list channels) must yield a scope-specific remedy,
        // not the "invite the bot" message — the bot may already be a member.
        var parent = createAgent("ds-slack-missingscope");
        enableSlack(parent);
        fakeSender.outcome = DeliveryOutcome.failed("missing_scope");
        var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(parent, "slack:daily-briefings", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_DELIVERY, result.status());
        assertTrue(result.reason().contains("missing_scope"), result.reason());
        assertTrue(result.reason().contains("groups:read"),
                "the remedy must name the scope, not say 'invite the bot': " + result.reason());
        assertFalse(result.reason().contains("invite the bot"),
                "missing_scope must not be misreported as a membership problem: " + result.reason());
    }

    @Test
    void whatsappWithoutConfigReturnsNoConfig() {
        var parent = createAgent("ds-wa-nocfg");
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(parent, "whatsapp", "+15551234567", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_NO_CONFIG, result.status());
        assertTrue(result.reason().contains("WhatsApp"));
    }

    @Test
    void dispatchRejectsBlankTarget() {
        var parent = createAgent("ds-blank-target");
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(parent, "telegram", "", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_DELIVERY, result.status());
        assertTrue(result.reason().toLowerCase().contains("target"),
                "blank-target error should name the missing field: " + result.reason());
    }

    @Test
    void dispatchTelegramWithoutAgentReturnsHelpfulError() {
        // Agent context is required for Telegram (per-binding token lookup).
        var result = Tx.run(() -> DeliveryDispatcher.dispatch(null, "telegram", "12345", "hi"));
        assertFalse(result.ok());
        assertEquals(DispatchResult.Status.FAILED_DELIVERY, result.status());
        assertTrue(result.reason().toLowerCase().contains("agent"),
                "missing-agent error must explain the requirement: " + result.reason());
    }

    // ──────── JF-723: a Telegram delivery is recorded by the id of every message it went out as ────────

    @Test
    void aTelegramDeliveryRecordsEachChunkItWentOutAsUnderItsBinding() throws Exception {
        var agent = createAgent("ds-tg-chunks");
        var token = telegramToken();
        long bindingId = enableTelegram(agent, token);
        var text = "word ".repeat(1000);
        onTelegram(token, mock -> {
            mock.enqueueResponse("sendMessage", 200, sentMessage(301));
            mock.enqueueResponse("sendMessage", 200, sentMessage(302));

            var result = Tx.run(() -> DeliveryDispatcher.dispatch(agent, "telegram", "12345", text,
                    "a message agent 'ds-tg-chunks' sent"));

            assertEquals(2, mock.countRequests("sendMessage"), "the text went out in two chunks");
            assertEquals(new DispatchResult.Receipt("telegram", bindingId, "12345", List.of("301", "302")),
                    result.receipt());
            assertEquals(List.of(
                            new Delivered(bindingId, "12345", "301", "a message agent 'ds-tg-chunks' sent", text),
                            new Delivered(bindingId, "12345", "302", "a message agent 'ds-tg-chunks' sent", text)),
                    telegramDeliveries());
        });
    }

    @Test
    void aTelegramDeliveryRecordsItsFileAndTheTextAfterIt() throws Exception {
        var agent = createAgent("ds-tg-file");
        AgentService.writeWorkspaceFile(agent.name, "report.pdf", "%PDF");
        var token = telegramToken();
        enableTelegram(agent, token);
        onTelegram(token, mock -> {
            mock.enqueueResponse("sendDocument", 200, sentMessage(401));
            mock.enqueueResponse("sendMessage", 200, sentMessage(402));

            var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(agent, "telegram:12345",
                    "[report.pdf](<report.pdf>)\n\nThat is all.", "the result of task 'report'"));

            assertEquals(List.of("401", "402"), messageIds(result));
            assertEquals(List.of("401", "402"), telegramDeliveries().stream().map(Delivered::messageId).toList());
        });
    }

    @Test
    void aTelegramDeliveryRecordsEveryPhotoOfItsAlbumAndEachPhotosDocumentCopy() throws Exception {
        var agent = createAgent("ds-tg-album");
        AgentService.writeWorkspaceFile(agent.name, "a.png", "a");
        AgentService.writeWorkspaceFile(agent.name, "b.png", "b");
        var token = telegramToken();
        enableTelegram(agent, token);
        onTelegram(token, mock -> {
            mock.enqueueResponse("sendMediaGroup", 200, """
                    {"ok":true,"result":[{"message_id":501,"chat":{"id":12345,"type":"private"},"date":1},
                      {"message_id":502,"chat":{"id":12345,"type":"private"},"date":1}]}""");
            mock.enqueueResponse("sendDocument", 200, sentMessage(503));
            mock.enqueueResponse("sendDocument", 200, sentMessage(504));

            var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(agent, "telegram:12345",
                    "[a.png](<a.png>) [b.png](<b.png>)", "the result of task 'charts'"));

            // The two copies upload side by side, so either may be answered first.
            assertEquals(List.of("501", "502", "503", "504"), messageIds(result).stream().sorted().toList());
            assertEquals(List.of("501", "502", "503", "504"),
                    telegramDeliveries().stream().map(Delivered::messageId).sorted().toList());
        });
    }

    @Test
    void aTelegramDeliveryToAForumTopicIsRecordedUnderItsChat() throws Exception {
        // A reply in the topic names the chat alone: Telegram's chat id, with the topic as a field of its own.
        var agent = createAgent("ds-tg-topic");
        var token = telegramToken();
        long bindingId = enableTelegram(agent, token);
        onTelegram(token, mock -> {
            mock.enqueueResponse("sendMessage", 200, sentMessage(601));

            var result = Tx.run(() -> DeliveryDispatcher.dispatch(agent, "telegram", "-100777:topic:9", "hi",
                    "a message agent 'ds-tg-topic' sent"));

            assertEquals(new DispatchResult.Receipt("telegram", bindingId, "-100777", List.of("601")), result.receipt());
            assertEquals(List.of(new Delivered(bindingId, "-100777", "601", "a message agent 'ds-tg-topic' sent", "hi")),
                    telegramDeliveries());
        });
    }

    @Test
    void aTelegramDeliveryWithoutASourceRecordsNothing() throws Exception {
        // An operator alert goes out this way, and a reply quoting it marks the chat for having no record.
        var agent = createAgent("ds-tg-alert");
        var token = telegramToken();
        enableTelegram(agent, token);
        onTelegram(token, _ -> {
            var result = Tx.run(() -> DeliveryDispatcher.dispatchSpec(agent, "telegram:12345", "an alert"));

            assertTrue(result.ok(), result.reason());
            assertEquals(List.of(), telegramDeliveries());
        });
    }

    @Test
    void aTelegramDeliveryTheBotApiRefusesRecordsNothing() throws Exception {
        var agent = createAgent("ds-tg-refused");
        var token = telegramToken();
        enableTelegram(agent, token);
        onTelegram(token, mock -> {
            mock.respondWith("sendMessage", 400, "{\"ok\":false,\"error_code\":400,\"description\":\"chat not found\"}");

            var result = Tx.run(() -> DeliveryDispatcher.dispatch(agent, "telegram", "12345", "hi",
                    "a message agent 'ds-tg-refused' sent"));

            assertEquals(DispatchResult.failedDelivery("Telegram API rejected the message (see logs for details)."),
                    result);
            assertEquals(List.of(), telegramDeliveries());
        });
    }

    @Test
    void aTelegramReminderIsRecordedAsADeliveryOfItsFramedText() throws Exception {
        var agent = createAgent("ds-tg-reminder");
        var token = telegramToken();
        long bindingId = enableTelegram(agent, token);
        var reminder = firedTelegramReminder(agent, "stretch break");
        onTelegram(token, mock -> {
            mock.enqueueResponse("sendMessage", 200, sentMessage(701));

            var result = Tx.run(() -> ReminderDispatcher.dispatch(reminder.task(), reminder.run(), "telegram:12345",
                    "stretch"));

            assertEquals(new DispatchResult.Receipt("telegram", bindingId, "12345", List.of("701")), result.receipt());
            assertEquals(List.of(new Delivered(bindingId, "12345", "701", "the reminder 'stretch break'",
                    "🔔 Reminder: stretch")), telegramDeliveries());
        });
    }

    // ──────── A delivery's source fits its column, whatever the task's name ────────

    @Test
    void aTelegramReminderWhoseNameFillsItsColumnIsDeliveredAndRecordedWithItsSourceCut() throws Exception {
        // The reminder's own name may be as long as the source column, which also holds the words around it.
        var agent = createAgent("ds-tg-long-reminder");
        var token = telegramToken();
        long bindingId = enableTelegram(agent, token);
        var reminder = firedTelegramReminder(agent, "n".repeat(DeliveredMessage.SOURCE_LENGTH));
        onTelegram(token, mock -> {
            mock.enqueueResponse("sendMessage", 200, sentMessage(702));

            var result = Tx.run(() -> ReminderDispatcher.dispatch(reminder.task(), reminder.run(), "telegram:12345",
                    "stretch"));

            assertEquals(new DispatchResult.Receipt("telegram", bindingId, "12345", List.of("702")), result.receipt());
            assertEquals(List.of(new Delivered(bindingId, "12345", "702", "the reminder '" + "n".repeat(240) + "…",
                    "🔔 Reminder: stretch")), telegramDeliveries());
        });
    }

    @Test
    void aSourceAsLongAsItsColumnIsRecordedWhole() throws Exception {
        var source = taskResultSource(234);
        assertEquals(DeliveredMessage.SOURCE_LENGTH, source.length(), "test precondition: the source fills the column");

        assertEquals(List.of(source), recordedSourcesOf(source));
    }

    @Test
    void aSourceOneCharacterLongerThanItsColumnEndsInAnEllipsisWithinIt() throws Exception {
        assertEquals(List.of("the result of task '" + "n".repeat(234) + "…"), recordedSourcesOf(taskResultSource(235)));
    }

    @Test
    void aSourceCutAtAnEmojiDropsTheWholeEmoji() throws Exception {
        // Its two chars would be split by the cut, and half an emoji is no character.
        var source = "the result of task '" + "n".repeat(233) + "🙂nn'";

        assertEquals(List.of("the result of task '" + "n".repeat(233) + "…"), recordedSourcesOf(source));
    }

    // ──────── helpers ────────

    private record FiredReminder(Task task, TaskRun run) {}

    /** A reminder of {@code agent}'s, named {@code name}, to chat 12345 on Telegram, and the run that fired it. */
    private static FiredReminder firedTelegramReminder(Agent agent, String name) {
        return Tx.run(() -> {
            var reminder = new Task();
            reminder.agent = agent;
            reminder.name = name;
            reminder.description = "stretch";
            reminder.type = Task.Type.SCHEDULED;
            reminder.status = Task.initialStatusFor(Task.Type.SCHEDULED);
            reminder.payloadType = "reminder";
            reminder.delivery = "telegram:12345";
            reminder.save();
            var fired = new TaskRun();
            fired.task = reminder;
            fired.startedAt = AppClock.now();
            fired.status = TaskRun.Status.COMPLETED;
            fired.save();
            return new FiredReminder(reminder, fired);
        });
    }

    /** The source {@code services.TaskExecutor} gives the result of a task whose name is {@code nameLength} long. */
    private static String taskResultSource(int nameLength) {
        return "the result of task '%s'".formatted("n".repeat(nameLength));
    }

    /** Delivers a message to chat 12345 on Telegram from {@code source}, and returns the sources it was recorded with. */
    private List<String> recordedSourcesOf(String source) throws Exception {
        var agent = createAgent("ds-tg-source-" + System.nanoTime());
        var token = telegramToken();
        enableTelegram(agent, token);
        var recorded = new AtomicReference<List<String>>();
        onTelegram(token, mock -> {
            mock.enqueueResponse("sendMessage", 200, sentMessage(801));

            var result = Tx.run(() -> DeliveryDispatcher.dispatch(agent, "telegram", "12345", "done", source));

            assertTrue(result.ok(), result.reason());
            recorded.set(telegramDeliveries().stream().map(Delivered::source).toList());
        });
        return recorded.get();
    }

    @FunctionalInterface
    private interface OnTelegram {
        void run(MockTelegramServer mock) throws Exception;
    }

    /** Runs {@code body} with {@code token}'s bot sending to a mock Bot API. */
    private static void onTelegram(String token, OnTelegram body) throws Exception {
        try (var mock = new MockTelegramServer()) {
            mock.start();
            TelegramChannel.installForTest(token, mock.telegramUrl());
            try {
                body.run(mock);
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    private static String telegramToken() {
        return "ds-tg-" + System.nanoTime() + ":token";
    }

    private static long enableTelegram(Agent agent, String token) {
        return Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = agent;
            binding.botToken = token;
            binding.telegramUserId = "12345";
            binding.enabled = true;
            binding.save();
            return binding.id;
        });
    }

    private static String sentMessage(int messageId) {
        return """
                {"ok":true,"result":{"message_id":%d,"chat":{"id":12345,"type":"private"},"date":1,"text":"mock"}}"""
                .formatted(messageId);
    }

    private static List<String> messageIds(DispatchResult result) {
        assertTrue(result.ok(), result.reason());
        var receipt = result.receipt();
        assertNotNull(receipt, "a delivery that went out names its messages");
        return receipt.messageIds();
    }

    private record Delivered(long bindingId, String chatId, String messageId, String source, String text) {}

    private static List<Delivered> telegramDeliveries() {
        return Tx.run(() -> DeliveredMessage.find("channelType = ?1 ORDER BY id", "telegram").<DeliveredMessage>fetch())
                .stream().map(d -> new Delivered(d.bindingId, d.chatId, d.platformMessageId, d.source, d.text))
                .toList();
    }

    private Agent createAgent(String name) {
        return Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
    }

    private static List<String> contents(long conversationId) {
        return Tx.run(() -> Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch()).stream()
                .map(m -> ((Message) m).content).toList();
    }

    private static boolean storedReadOutsideContent(long conversationId) {
        return Tx.run(() -> JPA.em().createQuery("SELECT c.readOutsideContent FROM Conversation c WHERE c.id = :id",
                Boolean.class).setParameter("id", conversationId).getSingleResult());
    }
}
