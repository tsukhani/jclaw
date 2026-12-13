package services.evals;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * One eval case: a user turn, why it is in the suite, and the checks its response
 * must satisfy (JCLAW-875).
 *
 * <p>{@code id} is the identity reports and regression comparisons key on, so
 * renaming a case discards its history — add a case rather than rename one.
 * {@code rubric} is the human-readable pass criterion; the {@code checks} are the
 * machine-readable one, and the loader requires both so a case cannot enter the
 * suite without stating what it is for.
 *
 * @param steer a request capture steers into the turn as round one's tool calls are recorded; null for a plain turn
 */
public record EvalCase(String id, String input, String rubric, List<EvalCheck> checks, @Nullable Steer steer) {

    public EvalCase {
        checks = checks == null ? List.of() : List.copyOf(checks);
    }

    public EvalCase(String id, String input, String rubric, List<EvalCheck> checks) {
        this(id, input, rubric, checks, null);
    }

    /**
     * A request the operator would steer into the running reply from Chat's Queue panel (JF-205), which capture steers
     * into the case's turn as round one's tool calls are recorded, so it joins at the turn's next model call (JF-912).
     *
     * @param form  {@code ask}, which joins framed as a question to answer before carrying on with the task, or
     *              {@code redirect}, which joins as written
     * @param input the request's text
     */
    public record Steer(String form, String input) {

        /** The forms the queue steers with, by the wire name {@code ConversationQueue.SteerForm} gives each. */
        public static final Set<String> FORMS = Set.of("ask", "redirect");
    }
}
