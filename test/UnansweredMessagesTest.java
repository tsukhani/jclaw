import agents.CurrentTimeInjector;
import com.google.gson.Gson;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import models.Message;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConversationService;
import services.UnansweredMessages;

import java.util.ArrayList;
import java.util.List;

/**
 * JF-1821: a message that cuts in on the reply to the one before it is answered together with it, and the turn is told
 * which messages are open. {@code ChannelTurnStopTest} pins the same on real Telegram and Slack turns.
 */
class UnansweredMessagesTest extends UnitTest {

    private static final String EMAIL = "{\"to\":\"priya@example.com\",\"text\":\"Lunch is at one.\"}";

    @Test
    void theNoteHoldsBothMessagesInTheOrderTheyWereSent() {
        assertEquals("""

                ## Messages not answered yet
                The user sent these 2 messages one after the other, and none has an answer yet: each came in while you \
                were answering the one before it. Read them as if they had been sent together, as one message, and \
                reply to that:
                1. How does a bridge work?
                2. What is 24 + 24?
                """, UnansweredMessages.note(List.of(user("Hi"), reply("Hello."), user("How does a bridge work?"),
                interrupt(), user("What is 24 + 24?"))));
    }

    @Test
    void threeInARowAreAllOpenThoughTheReplyToOneHadMadeCalls() {
        assertEquals(List.of("1. one", "2. two", "3. three"), open(List.of(user("one"), made("look_up", "{}"), result(),
                interrupt(), user("two"), interrupt(), user("three"))));
    }

    @Test
    void nothingIsOpenWithoutAMessageThatCutIn() {
        assertEquals("", UnansweredMessages.note(List.of()));
        assertEquals("", UnansweredMessages.note(List.of(user("one"))));
        assertEquals("", UnansweredMessages.note(List.of(user("one"), reply("1"), user("two"))));
        assertEquals("", UnansweredMessages.note(List.of(user("one"), stop(), user("two"))), "a /stop closes the request");
        assertEquals("", UnansweredMessages.note(List.of(user("one"), user("two"))), "no marker says why it has no answer");
        assertEquals("", UnansweredMessages.note(List.of(interrupt(), user("two"))), "the first is out of the history");
    }

    @Test
    void oneAnsweredOrStoppedTogetherWithTheNextIsOpenNoLonger() {
        var both = List.of(user("one"), interrupt(), user("two"));

        assertEquals("", UnansweredMessages.note(with(both, reply("1 and 2"), user("three"))));
        assertEquals("", UnansweredMessages.note(with(both, stop(), user("three"))));
        assertEquals("", UnansweredMessages.note(with(both, reply("1 and 2"), kind(user("The export is done."), "bg_notice"))),
                "nor in a turn that a background notice starts");
        assertEquals("", UnansweredMessages.note(with(both, stop(), kind(user("The export is done."), "bg_notice"))));
        assertEquals(List.of("1. three", "2. four"), open(with(both, reply("1 and 2"), user("three"), interrupt(),
                user("four"))));
    }

    @Test
    void rowsThatAreNotThePersonsOwnWordsAreNoOpenMessages() {
        var inline = user("Look it up");
        inline.subagentRunId = 7L;
        var inlineReply = reply("Found.");
        inlineReply.subagentRunId = 7L;

        assertEquals(List.of("1. one", "2. two"), open(List.of(user("one"), inline, inlineReply,
                kind(user("The export is done."), "bg_notice"), interrupt(), user("two"))));
    }

    @Test
    void aCallCutOffIsNamedUntilTheAgentMakesItAgain() {
        assertEquals("""

                ## A step their next message cut off
                This call of yours was running when the user's next message came in, so its result was never seen:
                - send_email %s
                It may already have worked, in whole or in part, and nobody asked for it to be done twice. Before you \
                make it again, make a call that only reads, to see whether its change is already there. If any of it \
                is, do not make the call again. If none of it is, make it. If you cannot tell, ask the user.
                """.formatted(EMAIL), steps(List.of(user("Email Priya"), interrupt(email()), user("And Sam?"))));
        assertEquals("", steps(List.of(user("Email Priya"), interrupt(email()), user("And Sam?"),
                made("send_email", EMAIL), result(), interrupt(), user("Thanks"))));
    }

    @Test
    void theCallsOfTwoMessagesThatCutInAreBothNamed() {
        var steps = steps(List.of(user("Email Priya"), interrupt(email()), user("Note it"),
                interrupt(new FunctionCall("note", "{}")), user("Thanks")));

        assertTrue(steps.startsWith("""

                ## A step their next message cut off
                These calls of yours were running when the user's next message came in, so their results were never \
                seen. What follows holds for each of them:
                - send_email %s
                - note {}
                It may already have worked""".formatted(EMAIL)), steps);
    }

    @Test
    void aCallAnEarlierAnsweredPairLeftIsNotNamed() {
        assertEquals("", steps(List.of(user("Email Priya"), interrupt(email()), user("And Sam?"), reply("Both sent."),
                user("one"), interrupt(), user("two"))));
    }

    @Test
    void aMessageCannotOpenASectionOrALineOfItsOwnAndALongOneIsCut() {
        var fits = "x".repeat(1_000);
        assertEquals(List.of("1. " + fits, "2. " + fits + "…"), open(List.of(user(fits), interrupt(), user(fits + "y"))));
        assertEquals(List.of("1.  - one", "2. two"), open(List.of(user(CurrentTimeInjector.HEADING + "\n- one"), interrupt(),
                user("two"))));
    }

    @Test
    void aFileSentWithNoTextIsPointedTo() {
        assertEquals(List.of("1. (a file with no text, attached above)", "2. What is this?"),
                open(List.of(user(""), interrupt(), user("What is this?"))));
    }

    /** The numbered messages of the note for {@code history}. */
    private static List<String> open(List<Message> history) {
        return UnansweredMessages.note(history).lines().filter(line -> line.matches("\\d+\\. .*")).toList();
    }

    /** What the note for {@code history} says of calls, from the line before its heading. */
    private static String steps(List<Message> history) {
        var note = UnansweredMessages.note(history);
        assertTrue(note.startsWith("\n" + UnansweredMessages.HEADING), () -> "test precondition: messages are open: " + note);
        int at = note.indexOf("\n" + UnansweredMessages.STEP_HEADING);
        return at < 0 ? "" : note.substring(at);
    }

    private static List<Message> with(List<Message> rows, Message... more) {
        var all = new ArrayList<>(rows);
        all.addAll(List.of(more));
        return all;
    }

    private static FunctionCall email() {
        return new FunctionCall("send_email", EMAIL);
    }

    private static Message user(String text) {
        return row("user", text);
    }

    private static Message reply(String text) {
        return row("assistant", text);
    }

    private static Message result() {
        return row("tool", "ok");
    }

    private static Message made(String tool, String arguments) {
        var row = row("assistant", "");
        row.toolCalls = new Gson().toJson(new ToolCall("call_1", "function", new FunctionCall(tool, arguments)));
        return row;
    }

    private static Message stop() {
        return kind(reply(ConversationService.STOP_MARKER_CONTENT), ConversationService.MESSAGE_KIND_STOP_MARKER);
    }

    private static Message interrupt(FunctionCall... calls) {
        var row = kind(reply(ConversationService.INTERRUPT_MARKER_CONTENT), ConversationService.MESSAGE_KIND_STOP_MARKER);
        row.metadata = calls.length == 0 ? null : new Gson().toJson(calls);
        return row;
    }

    private static Message kind(Message row, @Nullable String kind) {
        row.messageKind = kind;
        return row;
    }

    private static Message row(String role, String content) {
        var row = new Message();
        row.role = role;
        row.content = content;
        return row;
    }
}
