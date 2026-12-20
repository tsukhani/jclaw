import channels.TelegramReactionNotifier;
import channels.TelegramReactionNotifier.ReactionDelta;
import models.Agent;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.Tx;

import java.util.List;

/**
 * JCLAW-1228: the sender-trust decision on the inbound Telegram reaction path, and the label
 * the reactor-derived event text carries. Reaction parsing, the notify policy and the
 * polling/webhook wiring stay in {@code TelegramPollingRunnerTest} and
 * {@code TelegramPollingRunnerDispatchTest}; this class owns the owner and main gates.
 */
class TelegramReactionNotifierTest extends UnitTest {

    private static final String OWNER = "4242";
    private static final String STRANGER = "9999";

    private static ReactionDelta delta(String chatType, String reactorId) {
        return new ReactionDelta("100", chatType, 7, reactorId, "@guest",
                List.of("👍"), List.of());
    }

    @Test
    void onlyTheOwnerMayReactInAPrivateChat() {
        assertTrue(TelegramReactionNotifier.reactorAllowed(OWNER, delta("private", OWNER)),
                "the owner's own DM reaction is the case the notifier exists for");
        assertFalse(TelegramReactionNotifier.reactorAllowed(OWNER, delta("private", STRANGER)),
                "a stranger's DM reaction would otherwise run a turn over the owner's history");
        assertFalse(TelegramReactionNotifier.reactorAllowed(OWNER, delta("private", null)),
                "an anonymous / channel actor is not the owner");
    }

    @Test
    void groupReactionsStayWithTheNotifyPolicy() {
        // A group's peer id is the shared chat rather than the owner's DM, so reactor identity
        // is not the gate there — shouldNotifyReaction still decides.
        assertTrue(TelegramReactionNotifier.reactorAllowed(OWNER, delta("group", STRANGER)));
        assertTrue(TelegramReactionNotifier.reactorAllowed(OWNER, delta("supergroup", STRANGER)));
    }

    @Test
    void aStrangersPrivateReactionNeverReachesTheAgent() {
        var agent = new Agent();
        agent.name = "jclaw1228-reaction-" + System.nanoTime();

        var logged = EventLogger.captureForTest(() -> TelegramReactionNotifier.handleReaction(
                agent, "1228:tok", OWNER, delta("private", STRANGER)));

        assertEquals(0L, events(logged, agent.name, "Reaction notification"),
                "a stranger's private reaction must not dispatch a turn");
        // The gate runs before the notify policy is read, so this count is 1 whatever the
        // policy is — it proves the zero above is the gate and not a suppressed policy.
        assertEquals(1L, events(logged, agent.name, "Dropped private-chat reaction"),
                "the drop is recorded for the operator");
    }

    @Test
    void aGroupReactionNeverReachesTheMainAgent() {
        var main = new Agent();
        main.name = Agent.MAIN_AGENT_NAME;
        Tx.run(() -> { ConfigService.set("telegram.reactions.notify", "all"); return null; });
        try {
            var logged = EventLogger.captureForTest(() -> {
                TelegramReactionNotifier.handleReaction(main, "1070:tok", OWNER, delta("group", STRANGER));
                TelegramReactionNotifier.handleReaction(main, "1070:tok", OWNER, delta("supergroup", OWNER));
            });

            assertEquals(0L, events(logged, main.name, "Reaction notification"),
                    "under notify=all a group reaction would otherwise run a turn of main");
            assertEquals(List.of("Dropped a group-chat reaction: the Main Agent takes part in no group",
                            "Dropped a supergroup-chat reaction: the Main Agent takes part in no group"),
                    logged.stream().filter(e -> main.name.equals(e.agentId()) && e.message().startsWith("Dropped"))
                            .map(EventLogger.Captured::message).toList());
        } finally {
            Tx.run(() -> { ConfigService.delete("telegram.reactions.notify"); return null; });
        }
    }

    @Test
    void reactorDerivedTextIsNotLabeledSystem() {
        var text = TelegramReactionNotifier.reactionEventText(delta("private", STRANGER));
        assertFalse(text.startsWith("[system]"),
                "a reactor-chosen display name must not be handed to the model as a system line: " + text);
        assertTrue(text.startsWith("[reaction] @guest reacted"), text);
    }

    private static long events(List<EventLogger.Captured> logged, String agentName, String fragment) {
        return logged.stream().filter(e -> agentName.equals(e.agentId()) && e.message().contains(fragment)).count();
    }
}
