import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import agents.ToolRegistry;
import channels.Channel.SendResult;
import channels.ChannelTransport;
import channels.SlackInbound;
import channels.WhatsAppCobaltChannel;
import channels.WhatsAppInbound;
import channels.WhatsAppInboundMessage;
import com.google.gson.JsonObject;
import models.Agent;
import models.Conversation;
import models.SlackBinding;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * JF-889: a Slack or WhatsApp message that waits behind a busy turn keeps its sender's name as the channel's inbound
 * payload carried it, which the Queue panel heads its group with, and a drained batch's run passes its one sender's
 * name on to what it queues. Telegram's inbound twin is in {@code TelegramInboundTurnTest}.
 */
class ChannelQueueSenderNameTest extends UnitTest {

    private static final String SLACK_BOT = "B0889";

    @Test
    void aSlackMessageThatWaitsKeepsItsSendersDisplayNameElseRealNameElseNone() throws Exception {
        var agent = agent("jf889-slack-");
        var channelId = "C0889" + System.nanoTime();
        var binding = slackBinding(agent);
        var convo = busyConversation(agent, "slack", channelId, null);
        try {
            SlackInbound.dispatchEvent(binding, slackEvent(channelId, "U501", profile("Mei Lin", "Mei Lin Tan")));
            SlackInbound.dispatchEvent(binding, slackEvent(channelId, "U502", profile("", "Arjun Nair")));
            SlackInbound.dispatchEvent(binding, slackEvent(channelId, "U503", null));

            assertEquals(Arrays.asList("Mei Lin", "Arjun Nair", null), waitingSenderNames(convo, "slack", 3));
        } finally {
            ConversationQueue.forgetForTest(convo.id);
            Tx.run(() -> {
                SlackBinding b = SlackBinding.findById(binding.id);
                if (b != null) b.delete();
                return null;
            });
        }
    }

    @Test
    void aWhatsAppGroupMessageThatWaitsKeepsItsSendersNameAndOneWithNoneNamesNoOne() throws Exception {
        var agent = agent("jf889-wa-");
        var groupJid = "120363" + System.nanoTime() + "@g.us";
        var binding = whatsAppBinding(agent);
        var convo = busyConversation(agent, "whatsapp", groupJid, WhatsAppInboundMessage.CHAT_GROUP);
        var senderField = WhatsAppCobaltChannel.class.getDeclaredField("textSender");
        senderField.setAccessible(true);
        var liveSender = senderField.get(null);
        senderField.set(null, (WhatsAppCobaltChannel.TextSender) (_, _, _) -> SendResult.OK);
        try {
            WhatsAppInbound.dispatchMessage(binding, groupMessage(groupJid, "15550001111@s.whatsapp.net", "Mei Lin Tan"));
            WhatsAppInbound.dispatchMessage(binding, groupMessage(groupJid, "15550002222@s.whatsapp.net", null));

            assertEquals(Arrays.asList("Mei Lin Tan", null), waitingSenderNames(convo, "whatsapp", 2));
        } finally {
            senderField.set(null, liveSender);
            ConversationQueue.forgetForTest(convo.id);
            Tx.run(() -> {
                WhatsAppBinding b = WhatsAppBinding.findById(binding.id);
                if (b != null) b.delete();
                return null;
            });
        }
    }

    @Test
    void aDrainedBatchFromOneSenderRunsAsThemSoWhatTheRunQueuesCarriesTheirName() throws Exception {
        assertEquals(Arrays.asList("501", "Mei Lin Tan"),
                queuedByDrainedRun(new String[] {"501", "Mei Lin Tan"}, new String[] {"501", "Mei Lin Tan"}));
    }

    @Test
    void aDrainedBatchFromTwoSendersRunsAsNoOneSoWhatTheRunQueuesCarriesNoName() throws Exception {
        assertEquals(Arrays.asList(null, null),
                queuedByDrainedRun(new String[] {"501", "Mei Lin Tan"}, new String[] {"502", "Arjun Nair"}));
    }

    private static final String PROBE = "jf889_queue_probe";

    /**
     * Runs one message per {@code senders} entry ({id, name}) as a drained batch in a Telegram group, whose turn calls
     * a tool that makes a queued message as anything the run queues is made, and returns that message's sender id and
     * name.
     */
    private static List<@Nullable String> queuedByDrainedRun(String[]... senders) throws Exception {
        var queued = new CopyOnWriteArrayList<ConversationQueue.QueuedMessage>();
        var peerId = "-100" + System.nanoTime();
        try (var model = HeldModel.replying(r -> answeredTheProbe(r) ? HeldModel.replyCompletion() : probeCall())) {
            var agent = Tx.run(() -> {
                var created = AgentService.create("jf889-drain-" + System.nanoTime(), model.provider, HeldModel.MODEL);
                created.enabled = true;
                created.save();
                return created;
            });
            var convo = Tx.run(() -> ConversationService.findOrCreate(agent, "telegram", peerId, "supergroup"));
            try {
                ToolRegistryFixture.withTools(List.of(probe(peerId, queued)), () -> {
                    long held = ConversationQueue.tryAcquireOwnership(convo.id,
                            new ConversationQueue.QueuedMessage("running turn", "telegram", peerId, agent), null);
                    assertTrue(held >= 0, "the running turn holds the conversation");
                    var batch = Arrays.stream(senders).map(s -> DangerousActionGate.withSender(s[0], s[1],
                            () -> new ConversationQueue.QueuedMessage("Is the pool open?", "telegram", peerId, agent)))
                            .toList();

                    QueueDrainOrchestrator.runOwned(convo.id, held, batch);

                    assertTrue(await(() -> queued.size() == 1 && !ConversationQueue.isBusy(convo.id)),
                            "the drained run called the probe once and ended");
                });
            } finally {
                ConversationQueue.forgetForTest(convo.id);
            }
        }
        return Arrays.asList(queued.getFirst().senderId(), queued.getFirst().senderName());
    }

    private static ToolRegistry.Tool probe(String peerId, List<ConversationQueue.QueuedMessage> queued) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return PROBE; }
            @Override public String description() { return "Queues a follow-up"; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                queued.add(new ConversationQueue.QueuedMessage("A follow-up", "telegram", peerId, agent));
                return "queued";
            }
        };
    }

    private static boolean answeredTheProbe(JsonObject request) {
        for (var m : request.getAsJsonArray("messages")) {
            if ("tool".equals(m.getAsJsonObject().get("role").getAsString())) return true;
        }
        return false;
    }

    private static String probeCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                  "finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(PROBE);
    }

    private static Agent agent(String prefix) {
        return Tx.run(() -> {
            var created = AgentService.create(prefix + System.nanoTime(), "jf889-no-provider", "gpt-4.1");
            created.enabled = true;
            created.save();
            return created;
        });
    }

    /** The conversation the messages land in, its turn already running, so each one waits. */
    private static Conversation busyConversation(Agent agent, String channel, String peerId, @Nullable String chatType) {
        var convo = Tx.run(() -> ConversationService.findOrCreate(agent, channel, peerId, chatType));
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("running", channel, peerId, agent), new AtomicBoolean()) >= 0);
        return convo;
    }

    private static List<@Nullable String> waitingSenderNames(Conversation convo, String channel, int count)
            throws InterruptedException {
        assertTrue(await(() -> ConversationQueue.snapshot(convo.id, channel).pending().size() == count),
                "every message waits behind the running turn");
        return ConversationQueue.snapshot(convo.id, channel).pending().stream()
                .map(ConversationQueue.PendingView::senderName).toList();
    }

    /** No owner, so any member who mentions the bot in a channel is served; a blank token keeps every send local. */
    private static SlackBinding slackBinding(Agent agent) {
        return Tx.run(() -> {
            SlackBinding stale = SlackBinding.findByBotToken("");
            if (stale != null) stale.delete();
            var b = new SlackBinding();
            b.agent = Agent.findById(agent.id);
            b.botToken = "";
            b.signingSecret = "jf889-signing-secret";
            b.transport = ChannelTransport.HTTP;
            b.botUserId = SLACK_BOT;
            b.enabled = true;
            b.save();
            return b;
        });
    }

    private static JsonObject profile(String displayName, String realName) {
        var profile = new JsonObject();
        profile.addProperty("display_name", displayName);
        profile.addProperty("real_name", realName);
        return profile;
    }

    private static JsonObject slackEvent(String channelId, String userId, @Nullable JsonObject userProfile) {
        var event = new JsonObject();
        event.addProperty("type", "message");
        event.addProperty("channel", channelId);
        event.addProperty("channel_type", "channel");
        event.addProperty("user", userId);
        event.addProperty("text", "<@" + SLACK_BOT + "> is the pool open?");
        event.addProperty("ts", "1765000000." + System.nanoTime());
        if (userProfile != null) event.add("user_profile", userProfile);
        var payload = new JsonObject();
        payload.addProperty("type", "event_callback");
        payload.add("event", event);
        return payload;
    }

    /** WhatsApp-Web with no owner number, whose sends go through the stubbed Cobalt socket. */
    private static WhatsAppBinding whatsAppBinding(Agent agent) {
        return Tx.run(() -> {
            var b = new WhatsAppBinding();
            b.transport = WhatsAppTransport.WHATSAPP_WEB;
            b.agent = Agent.findById(agent.id);
            b.enabled = true;
            b.save();
            return b;
        });
    }

    private static WhatsAppInboundMessage groupMessage(String groupJid, String from, @Nullable String senderName) {
        return new WhatsAppInboundMessage("jf889-" + System.nanoTime(), from, groupJid,
                WhatsAppInboundMessage.CHAT_GROUP, null, WhatsAppInboundMessage.MessageType.TEXT,
                "@bot is the pool open?", null, null, List.of(), true, null, senderName);
    }

    private static boolean await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(50);
        }
        return false;
    }
}
