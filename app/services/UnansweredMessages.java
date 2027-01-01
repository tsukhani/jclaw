package services;

import models.Message;
import models.MessageRole;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.List;

/**
 * The messages a turn answers together (JF-1821). Where new messages interrupt, a person's new one stops the reply to
 * their last one, and the agent answers both, so the turn is told which messages are still open, and which call of the
 * stopped reply may already have worked.
 *
 * <p>The wording was measured on four cloud models and a small local one, beside the clock where a turn has it. Under
 * the line a {@code /stop} leaves, the cloud models answered only the newest message in all 16 replays that wanted every
 * one answered, and under this marker's own line alone in 10 of 16. With this note they answered every one in 13 of 14,
 * and still dropped a message the person took back in 8 of 8. The local model did as well as on messages that had waited,
 * 5 of 7, and 2 of 7 without the messages' text. Without the second note the cloud models sent a sent email again, or
 * wrote a written line twice, in 13 of 16, and with it in none of 36. So change the words only against such a measurement.
 */
public final class UnansweredMessages {

    /** Heads the note in the turn's trailing message. */
    public static final String HEADING = "## Messages not answered yet";
    public static final String STEP_HEADING = "## A step their next message cut off";

    private static final String RULES = """
            The user sent these %d messages one after the other, and none has an answer yet: each came in while you were \
            answering the one before it. Read them as if they had been sent together, as one message, and reply to that:
            """;
    private static final String ONE_STEP = """
            This call of yours was running when the user's next message came in, so its result was never seen:
            """;
    private static final String SEVERAL_STEPS = """
            These calls of yours were running when the user's next message came in, so their results were never seen. \
            What follows holds for each of them:
            """;
    private static final String STEP_RULES = """
            It may already have worked, in whole or in part, and nobody asked for it to be done twice. Before you make \
            it again, make a call that only reads, to see whether its change is already there. If any of it is, do not \
            make the call again. If none of it is, make it. If you cannot tell, ask the user.
            """;

    private UnansweredMessages() {}

    /** Whether {@code row} is what a newer message of the same person's left of the reply it stopped. */
    static boolean isInterruptMarker(Message row) {
        return ConversationService.MESSAGE_KIND_STOP_MARKER.equals(row.messageKind)
                && ConversationService.INTERRUPT_MARKER_CONTENT.equals(row.content);
    }

    /**
     * The note for a turn on {@code history}, oldest row first. Empty unless the person's newest message cut in on the
     * reply to the one before it, and nothing has answered or stopped it since.
     */
    public static String note(List<Message> history) {
        var open = new ArrayDeque<Message>();
        boolean cutIn = true;
        int from = history.size();
        for (; from > 0; from--) {
            var row = history.get(from - 1);
            if (isRequest(row)) {
                if (!cutIn) break;
                open.addFirst(row);
                cutIn = false;
            } else if (isInterruptMarker(row)) {
                cutIn = true;
            } else if (closes(row)) {
                break;
            }
        }
        if (open.size() < 2) return "";
        var note = new StringBuilder("\n").append(HEADING).append('\n').append(RULES.formatted(open.size()));
        int number = 0;
        for (var request : open) note.append(++number).append(". ").append(textOf(request)).append('\n');
        var calls = CutOffSteps.notMadeSince(history.subList(from, history.size()), UnansweredMessages::isInterruptMarker);
        if (!calls.isEmpty()) {
            note.append('\n').append(STEP_HEADING).append('\n').append(calls.size() == 1 ? ONE_STEP : SEVERAL_STEPS)
                    .append(CutOffSteps.lines(calls)).append(STEP_RULES);
        }
        return note.toString();
    }

    /** A kind marks a row that is no message of the person's own: a background notice, a steer, another agent's message. */
    private static boolean isRequest(Message row) {
        return MessageRole.USER.value.equals(row.role) && row.subagentRunId == null && row.messageKind == null;
    }

    /** As {@link ConversationService#isUnanswered} reads a final reply, or a stop marker of any other kind. */
    private static boolean closes(Message row) {
        if (ConversationService.MESSAGE_KIND_STOP_MARKER.equals(row.messageKind)) return true;
        return MessageRole.ASSISTANT.value.equals(row.role) && row.subagentRunId == null && row.messageKind == null
                && row.toolCalls == null && hasText(row.content);
    }

    private static String textOf(Message request) {
        return hasText(request.content) ? CutOffSteps.oneLine(request.content) : "(a file with no text, attached above)";
    }

    private static boolean hasText(@Nullable String content) {
        return content != null && !content.isBlank();
    }
}
