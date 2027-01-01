package services;

import agents.MessageHydrator;
import agents.PromptFenceScrubber;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import llm.LlmTypes.FunctionCall;
import models.Message;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import utils.GsonHolder;
import utils.SecretRedactor;
import utils.Strings;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The calls a restart cut off (JF-1768). No row says they ran, so the stop marker of their turn keeps them, and the
 * turns after it are told which they were, or an agent asked again sends the email twice.
 *
 * <p>The wording was measured on the router's two small models, with each cut-off call already done and the person
 * asking again. They did it twice in 35 of 80 replays when the history only named the tool, and in 2 of 80 with this
 * note beside the person's message. Shorter forms repeated the call for its missing output, or did it for a person who
 * had moved on, so change the words only against such a measurement.
 */
public final class CutOffSteps {

    /** Heads the note in the turn's trailing message. */
    public static final String HEADING = "## A step the restart cut off";

    /** How many messages of the person's get the note: a queued one may run before they ask again, then answer yes. */
    static final int USER_MESSAGES = 3;
    private static final int MAX_CALLS = 5;
    private static final int MAX_ARGUMENTS = 1_000;

    private static final String ONE = """
            A restart cut off a reply of yours while this call was running, so its result was never seen:
            """;
    private static final String SEVERAL = """
            A restart cut off replies of yours while these calls were running, so their results were never seen. \
            What follows holds for each of them:
            """;
    private static final String RULES = """

            The user's newest message above decides what you do now:
            - It is about something else, or cancels the request: answer that and nothing more. The cut-off request is \
            closed until the user asks for it again, so do not make this call, look into it or mention it.
            - It asks for the request again, in the same words or others: the user was told to send it again, and does \
            not know that the call may already have worked, in whole or in part. Nobody asked for it to be done twice.
              - If the call only reads, make it again without asking.
              - If it changes or sends something, however small, do not start with this call. Start with one that only \
            reads, to see whether its change is already there, and wait for the answer.
                - Any of it is there: do not make the call again, not even for its missing output. Say what you found, \
            and ask whether to run it again.
                - None of it is there: make the call.
                - You cannot tell: ask first.
            - It tells you to run it again even if it has worked, or says yes to your question whether to: make the \
            call now, without another check or question.
            """;

    private static final TypeToken<List<FunctionCall>> CALLS = new TypeToken<>() {};

    private CutOffSteps() {}

    /** {@code calls} as a stop marker's {@link Message#metadata} keeps them, secrets masked; null for none. */
    static @Nullable String toMetadata(List<FunctionCall> calls) {
        return calls.isEmpty() ? null : GsonHolder.GSON.toJson(calls.stream().map(CutOffSteps::masked).toList());
    }

    /**
     * The note for a turn on {@code history}, oldest row first and the person's newest message last. Empty unless a
     * restart cut a call off within their last {@link #USER_MESSAGES} messages and the agent has not made it since.
     */
    public static String note(List<Message> history) {
        int asked = 0;
        int from = history.size();
        while (from > 0 && asked <= USER_MESSAGES) {
            if (MessageRole.USER.value.equals(history.get(--from).role)) asked++;
        }
        var cutOff = notMadeSince(history.subList(from, history.size()), row -> !UnansweredMessages.isInterruptMarker(row));
        if (cutOff.isEmpty()) return "";
        return "\n" + HEADING + '\n' + (cutOff.size() == 1 ? ONE : SEVERAL) + lines(cutOff) + RULES;
    }

    /** The calls kept by the stop markers in {@code rows} that {@code counts} takes, less each the agent has made since. */
    static Set<FunctionCall> notMadeSince(List<Message> rows, Predicate<Message> counts) {
        var cutOff = new LinkedHashSet<FunctionCall>();
        for (var row : rows) {
            if (ConversationService.MESSAGE_KIND_STOP_MARKER.equals(row.messageKind)) {
                if (counts.test(row)) cutOff.addAll(read(row.metadata));
            } else if (!cutOff.isEmpty() && row.toolCalls != null) {
                for (var made : MessageHydrator.parseToolCalls(row.toolCalls)) {
                    if (made.function() == null) continue;
                    var again = identity(masked(made.function()));
                    cutOff.removeIf(call -> identity(call).equals(again));
                }
            }
        }
        return cutOff;
    }

    /** The newest {@link #MAX_CALLS} of {@code calls}, one to a line. */
    static String lines(Collection<FunctionCall> calls) {
        return calls.stream().skip(Math.max(0, calls.size() - MAX_CALLS))
                .map(call -> "- " + oneLine(call.name()) + ' ' + oneLine(call.arguments()) + '\n')
                .collect(Collectors.joining());
    }

    /** A model or a person wrote {@code text}, perhaps from a page: it may neither open a section nor a line of its own. */
    static String oneLine(@Nullable String text) {
        return Strings.truncate(text == null ? "" : PromptFenceScrubber.scrubForInjection(text, "turn note"),
                MAX_ARGUMENTS).replaceAll("\\R", " ");
    }

    private static FunctionCall masked(FunctionCall call) {
        return new FunctionCall(call.name(), SecretRedactor.redact(call.arguments()));
    }

    /** What makes two calls the same one: {@code exec}'s {@code why} is worded anew each time. */
    private static Object identity(FunctionCall call) {
        try {
            var arguments = GsonHolder.GSON.fromJson(call.arguments(), JsonObject.class);
            if (arguments != null) arguments.remove("why");
            return List.of(String.valueOf(call.name()), arguments == null ? "" : arguments);
        } catch (JsonParseException _) {
            return List.of(String.valueOf(call.name()), call.arguments());
        }
    }

    private static List<FunctionCall> read(@Nullable String json) {
        if (json == null) return List.of();
        try {
            var calls = GsonHolder.GSON.fromJson(json, CALLS);
            return calls == null ? List.of() : calls;
        } catch (JsonParseException _) {
            return List.of();
        }
    }
}
