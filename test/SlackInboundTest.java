import channels.ChannelTransport;
import channels.SlackInbound;
import channels.SlackSocketModeRunner;
import com.google.gson.JsonObject;
import models.Agent;
import models.Conversation;
import models.SlackBinding;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.EventLogger;
import services.Tx;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Two bots in one channel each get their own copy of a message, and a copy sent again to one bot is dropped. */
class SlackInboundTest extends UnitTest {

    private static final String MEMBER = "U0042MEMBER";
    private static final String BYSTANDER_BOT = "U0042BYSTANDER";
    private static final String MENTIONED_BOT = "U0042MENTIONED";

    private final SlackWebApiStandIn bystandersSlack = new SlackWebApiStandIn();
    private final SlackWebApiStandIn mentionedSlack = new SlackWebApiStandIn();
    private final String channel = "C0042" + System.nanoTime();
    private final String ts = "1765000000." + System.nanoTime();
    private HeldModel model;
    private SlackBinding bystander;
    private SlackBinding mentioned;

    @BeforeEach
    void bindTwoBots() throws Exception {
        model = HeldModel.answering();
        bystander = binding(BYSTANDER_BOT, bystandersSlack);
        mentioned = binding(MENTIONED_BOT, mentionedSlack);
    }

    @AfterEach
    void unbindThem() throws Exception {
        Tx.run(() -> SlackBinding.delete("id IN (?1, ?2)", bystander.id, mentioned.id));
        model.close();
        bystandersSlack.close();
        mentionedSlack.close();
    }

    @Test
    void aSecondBindingInTheSameChannelStillReceivesTheEvent() {
        var envelope = envelope("message", "Ev1", "<@" + MENTIONED_BOT + "> is the pool open?");

        assertEquals(List.of(droppedByPolicy(channel)), slackLines(bystander, envelope));
        assertEquals(List.of("Message received from " + MEMBER + " in " + channel), slackLines(mentioned, envelope));

        awaitTheMentionedBotsAnswer();
        assertEquals(1, model.calls.get(), "one bot ran one turn");
        assertEquals(List.of(), bystandersSlack.methods(), "the bot nobody mentioned said nothing");
    }

    @Test
    void anEnvelopeRedeliveredToOneBindingIsDroppedAsADuplicate() {
        var envelope = envelope("message", "Ev1", "is the pool open?");

        assertEquals(List.of(droppedByPolicy(channel)), slackLines(bystander, envelope));
        assertEquals(List.of(droppedByPolicy(channel)), slackLines(mentioned, envelope));
        assertEquals(List.of(duplicate(bystander, channel + ":" + ts)), slackLines(bystander, envelope));
        assertEquals(List.of(duplicate(mentioned, channel + ":" + ts)), slackLines(mentioned, envelope));
    }

    @Test
    void anAppMentionCopyThatArrivesFirstDoesNotCostItsMessageTheTurn() {
        var text = "<@" + MENTIONED_BOT + "> is the pool open?";

        assertEquals(List.of(), slackLines(mentioned, envelope("app_mention", "Ev1", text)));
        assertEquals(List.of("Message received from " + MEMBER + " in " + channel),
                slackLines(mentioned, envelope("message", "Ev2", text)));

        awaitTheMentionedBotsAnswer();
        assertEquals(1, model.calls.get(), "one message ran one turn");
    }

    @Test
    void overSocketModeAMessageIsAnsweredOnceThoughItsAppMentionCopyArrivesFirst() {
        var text = "<@" + MENTIONED_BOT + "> is the pool open?";
        var acks = new ArrayList<String>();

        assertEquals(List.of(), socketLines(acks, "S1", envelope("app_mention", "Ev1", text)));
        assertEquals(List.of("Message received from " + MEMBER + " in " + channel),
                socketLines(acks, "S2", envelope("message", "Ev2", text)));

        awaitTheMentionedBotsAnswer();
        assertEquals(1, model.calls.get(), "one message ran one turn");
        assertEquals(List.of("{\"envelope_id\":\"S1\"}", "{\"envelope_id\":\"S2\"}"), acks);
    }

    @Test
    void anAppMentionCopyThatArrivesAfterItsMessageIsIgnored() {
        slackLines(bystander, envelope("message", "Ev1", "is the pool open?"));

        assertEquals(List.of(), slackLines(bystander, envelope("app_mention", "Ev2", "is the pool open?")));
    }

    @Test
    void anEnvelopeWithoutATsFallsBackToTheEventIdOfItsBinding() {
        assertEventIdIsTheKeyPerBinding("ts", channel);
    }

    @Test
    void anEnvelopeWithoutAChannelFallsBackToTheEventIdOfItsBinding() {
        assertEventIdIsTheKeyPerBinding("channel", null);
    }

    @Test
    void anEnvelopeWithNoTsAndNoEventIdIsNeverADuplicate() {
        var envelope = without("ts", envelope("message", "Ev1", "is the pool open?"));
        envelope.remove("event_id");

        assertEquals(List.of(droppedByPolicy(channel)), slackLines(bystander, envelope));
        assertEquals(List.of(droppedByPolicy(channel)), slackLines(bystander, envelope));
    }

    private void assertEventIdIsTheKeyPerBinding(String missing, @Nullable String loggedChannel) {
        var eventId = "Ev" + System.nanoTime();
        var envelope = without(missing, envelope("message", eventId, "is the pool open?"));
        var nextEnvelope = without(missing, envelope("message", eventId + "N", "is the pool open?"));

        assertEquals(List.of(droppedByPolicy(loggedChannel)), slackLines(bystander, envelope));
        assertEquals(List.of(droppedByPolicy(loggedChannel)), slackLines(mentioned, envelope));
        assertEquals(List.of(duplicate(bystander, eventId)), slackLines(bystander, envelope));
        assertEquals(List.of(duplicate(mentioned, eventId)), slackLines(mentioned, envelope));
        assertEquals(List.of(droppedByPolicy(loggedChannel)), slackLines(bystander, nextEnvelope));
    }

    /** What dispatching {@code envelope} to {@code binding} logged about Slack on the ingress thread. */
    private static List<String> slackLines(SlackBinding binding, JsonObject envelope) {
        return slackLines(() -> SlackInbound.dispatchEvent(binding, envelope));
    }

    /** What the mentioned bot's socket logged about Slack as the frame {@code envelopeId} brought it {@code payload}. */
    private List<String> socketLines(List<String> acks, String envelopeId, JsonObject payload) {
        var frame = new JsonObject();
        frame.addProperty("type", "events_api");
        frame.addProperty("envelope_id", envelopeId);
        frame.add("payload", payload);
        return slackLines(() -> SlackSocketModeRunner.routeMessage(mentioned.id, acks::add, frame.toString()));
    }

    private static List<String> slackLines(Runnable ingress) {
        return EventLogger.captureForTest(ingress).stream()
                .filter(e -> "slack".equals(e.channel())).map(EventLogger.Captured::message).toList();
    }

    private static String droppedByPolicy(@Nullable String loggedChannel) {
        return "Message from " + MEMBER + " in " + loggedChannel + " (channel) dropped by access policy (main=false)";
    }

    private static String duplicate(SlackBinding binding, String identity) {
        return "Duplicate Slack event slack:" + binding.id + ":" + identity + " dropped";
    }

    private void awaitTheMentionedBotsAnswer() {
        AwaitFixture.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertTrue(
                mentionedSlack.texts().contains(HeldModel.REPLY),
                () -> "the mentioned bot never answered: " + mentionedSlack.texts()));
        awaitTurnEnd(mentioned);
    }

    private void awaitTurnEnd(SlackBinding binding) {
        Long conversationId = Tx.run(() -> {
            Conversation found = Conversation.find("agent.id = ?1 AND channelType = ?2 AND peerId = ?3",
                    binding.agent.id, "slack", channel).first();
            return found.id;
        });
        AwaitFixture.await().atMost(Duration.ofSeconds(30)).until(() -> !ConversationQueue.isBusy(conversationId));
    }

    /** A bot with no owner, so any member who mentions it in a channel is served. */
    private SlackBinding binding(String botUserId, SlackWebApiStandIn slack) {
        return Tx.run(() -> {
            var agent = AgentService.create("jf42-slack-" + System.nanoTime(), model.provider, HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            var b = new SlackBinding();
            b.agent = Agent.findById(agent.id);
            b.botToken = slack.install("jf42-bot-token-" + System.nanoTime());
            b.signingSecret = "jf42-signing-secret";
            b.transport = ChannelTransport.HTTP;
            b.botUserId = botUserId;
            b.teamId = "T0042";
            b.enabled = true;
            b.save();
            return b;
        });
    }

    private static JsonObject without(String field, JsonObject envelope) {
        envelope.getAsJsonObject("event").remove(field);
        return envelope;
    }

    /** Names its sender, so no {@code users.info} lookup runs. */
    private JsonObject envelope(String type, String eventId, String text) {
        var profile = new JsonObject();
        profile.addProperty("display_name", "Mei Lin");
        var event = new JsonObject();
        event.addProperty("type", type);
        event.addProperty("channel", channel);
        event.addProperty("channel_type", "channel");
        event.addProperty("user", MEMBER);
        event.addProperty("text", text);
        event.addProperty("ts", ts);
        event.add("user_profile", profile);
        var payload = new JsonObject();
        payload.addProperty("type", "event_callback");
        payload.addProperty("event_id", eventId);
        payload.add("event", event);
        return payload;
    }
}
