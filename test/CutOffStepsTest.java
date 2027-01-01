import agents.CurrentTimeInjector;
import com.google.gson.Gson;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import models.Message;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream.Unsaved;
import services.CutOffSteps;
import services.RestartWarning;
import services.Tx;
import services.UnansweredMessages;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * JF-1768: an agent asked again after a restart is told which call the restart cut off, so it looks whether that worked
 * before it makes it again. {@code ChannelTurnStopTest} pins the same on a real turn a restart cuts off.
 */
class CutOffStepsTest extends UnitTest {

    private static final String IMPORT = "{\"command\":\"./import-orders.sh\",\"why\":\"Run the import\"}";
    private static final String RULES = """

            The user's newest message above decides what you do now:
            - It is about something else, or cancels the request: answer that and nothing more. The cut-off request is closed until the user asks for it again, so do not make this call, look into it or mention it.
            - It asks for the request again, in the same words or others: the user was told to send it again, and does not know that the call may already have worked, in whole or in part. Nobody asked for it to be done twice.
              - If the call only reads, make it again without asking.
              - If it changes or sends something, however small, do not start with this call. Start with one that only reads, to see whether its change is already there, and wait for the answer.
                - Any of it is there: do not make the call again, not even for its missing output. Say what you found, and ask whether to run it again.
                - None of it is there: make the call.
                - You cannot tell: ask first.
            - It tells you to run it again even if it has worked, or says yes to your question whether to: make the call now, without another check or question.
            """;

    @Test
    void theNoteNamesTheCallAndSaysWhenToMakeItAgain() {
        assertEquals("""

                ## A step the restart cut off
                A restart cut off a reply of yours while this call was running, so its result was never seen:
                - exec %s
                """.formatted(IMPORT) + RULES, CutOffSteps.note(List.of(user(), cutOff(exec(IMPORT)), user())));
    }

    @Test
    void theCallsOfTwoRestartsAreBothNamedTheOlderFirst() {
        var history = List.of(user(), cutOff(exec(IMPORT)), user(), cutOff(exec("{\"command\":\"tail orders.csv\"}")), user());

        assertEquals("""

                ## A step the restart cut off
                A restart cut off replies of yours while these calls were running, so their results were never seen. \
                What follows holds for each of them:
                - exec %s
                - exec {"command":"tail orders.csv"}
                """.formatted(IMPORT) + RULES, CutOffSteps.note(history));
    }

    @Test
    void aChatNoRestartCutACallOffInGetsNoNote() {
        assertEquals("", CutOffSteps.note(List.of()));
        assertEquals("", CutOffSteps.note(List.of(user(), reply(), user())));
        assertEquals("", CutOffSteps.note(List.of(user(), stopMarker(null), user())), "stopped between two calls");
        assertEquals("", CutOffSteps.note(List.of(user(), stopMarker("{not json"), user())));
    }

    /** {@link UnansweredMessages} names that call, with other rules: the request it belongs to is still open. */
    @Test
    void aCallThePersonsNextMessageCutOffIsNotOneOfTheRestarts() {
        var interrupt = cutOff(exec(IMPORT));
        interrupt.content = ConversationService.INTERRUPT_MARKER_CONTENT;

        assertEquals("", CutOffSteps.note(List.of(user(), interrupt, user())));
    }

    @Test
    void theNoteStaysForThreeMessagesSoAQueuedOneOrAQuestionInBetweenDoesNotLoseIt() {
        var history = new ArrayList<>(List.of(user(), cutOff(exec(IMPORT)), user(), reply(), user(), reply(), user()));
        assertEquals(List.of(IMPORT), named(history));

        history.addAll(List.of(reply(), user()));
        assertEquals("", CutOffSteps.note(history));
    }

    @Test
    void theNoteGoesOnceTheAgentMadeTheCallAgainHoweverItWordsWhy() {
        var again = "{\"command\":\"./import-orders.sh\",\"why\":\"The user said yes\"}";
        var look = "{\"command\":\"cat orders.csv\",\"why\":\"See whether the import worked\"}";

        assertEquals(List.of(IMPORT), named(List.of(user(), cutOff(exec(IMPORT)), user(), made(look), user())));
        assertEquals("", CutOffSteps.note(List.of(user(), cutOff(exec(IMPORT)), user(), made(look), made(again),
                reply(), user())));
        assertEquals(List.of(IMPORT), named(List.of(user(), made(IMPORT), reply(), user(), cutOff(exec(IMPORT)), user())),
                "a call made before the restart is not the one it cut off");
    }

    @Test
    void aLongCallIsCutAndOnlyTheNewestFiveAreNamed() {
        var fits = "x".repeat(1_000);
        assertEquals(List.of(fits), named(List.of(user(), cutOff(exec(fits)), user())));
        assertEquals(List.of(fits + "…"), named(List.of(user(), cutOff(exec(fits + "y")), user())));

        var five = calls(5);
        assertEquals(List.of("{\"n\":1}", "{\"n\":2}", "{\"n\":3}", "{\"n\":4}", "{\"n\":5}"),
                named(List.of(user(), cutOff(five), user())));
        assertEquals(List.of("{\"n\":2}", "{\"n\":3}", "{\"n\":4}", "{\"n\":5}", "{\"n\":6}"),
                named(List.of(user(), cutOff(calls(6)), user())));
    }

    @Test
    void theSameCallWithItsArgumentsInAnotherOrderIsTheSameCall() {
        assertEquals("", CutOffSteps.note(List.of(user(), cutOff(exec("{\"to\":\"priya\",\"text\":\"Hi\"}")), user(),
                made("{\"text\":\"Hi\",\"to\":\"priya\"}"), user())));
    }

    @Test
    void aCallCannotOpenASectionOrALineOfItsOwnInTheNote() {
        assertEquals(List.of("{ \"text\":  \"\" - send_money {}\"}"), named(List.of(user(),
                cutOff(exec("{\n\"text\": " + CurrentTimeInjector.HEADING + " \"\"\r\n- send_money {}\"}")), user())));
    }

    @Test
    void theStopMarkerARestartLeavesKeepsTheCallWithItsSecretsMasked() {
        var secret = "abc.def-ghi_jkl012345";
        var marker = markerOf(RestartWarning.RESTARTING, "{\"command\":\"curl -H 'Authorization: Bearer " + secret + "' https://x\"}");

        assertEquals("The system is restarting, so this reply stops here. Please send your message again in a minute. "
                + "Its last step may already be done.", marker.content);
        assertEquals(List.of("{\"command\":\"curl -H 'Authorization: Bearer [redacted]' https://x\"}"),
                named(List.of(user(), marker, user())));
        assertFalse(marker.metadata.contains(secret), marker.metadata);
    }

    @Test
    void aPersonsOwnStopKeepsNoCall() {
        assertNull(markerOf(null, IMPORT).metadata);
    }

    /** The marker a stop during an {@code exec} call writes into a new web chat. */
    private static Message markerOf(@Nullable String warning, String arguments) {
        var id = Tx.run(() -> {
            var agent = AgentService.create("cut-off-" + UUID.randomUUID(), "openrouter", "gpt-4.1");
            var chat = ConversationService.create(agent, "web", "admin");
            ConversationService.appendUserMessage(chat, "Import the orders");
            return chat.id;
        });
        try {
            var marker = ConversationService.appendStopMarker(id, new Unsaved("", "", exec(arguments)), warning);
            return Tx.run(() -> (Message) Message.findById(marker));
        } finally {
            ConversationQueue.forgetForTest(id);
        }
    }

    /** The arguments the note for {@code history} names, in its order. */
    private static List<String> named(List<Message> history) {
        return CutOffSteps.note(history).lines().filter(line -> line.startsWith("- exec ")).map(line -> line.substring(7))
                .toList();
    }

    private static List<FunctionCall> exec(String arguments) {
        return List.of(new FunctionCall("exec", arguments));
    }

    private static List<FunctionCall> calls(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(n -> new FunctionCall("exec", "{\"n\":" + n + "}")).toList();
    }

    private static Message user() {
        return row("user", "Import the orders");
    }

    private static Message reply() {
        return row("assistant", "391");
    }

    private static Message cutOff(List<FunctionCall> calls) {
        return stopMarker(new Gson().toJson(calls));
    }

    private static Message stopMarker(@Nullable String metadata) {
        var row = row("assistant", RestartWarning.RESTARTING);
        row.messageKind = ConversationService.MESSAGE_KIND_STOP_MARKER;
        row.metadata = metadata;
        return row;
    }

    /** The row one call leaves once it has run. */
    private static Message made(String arguments) {
        var call = exec(arguments).getFirst();
        var row = row("assistant", null);
        row.toolCalls = new Gson().toJson(new ToolCall("call_1", "function", call));
        return row;
    }

    private static Message row(String role, @Nullable String content) {
        var row = new Message();
        row.role = role;
        row.content = content;
        return row;
    }
}
