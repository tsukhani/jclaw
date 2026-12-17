package memory;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Whether a user turn is the text of a saved prompt (JF-1220). A prompt reaches chat as text, by the Prompts page's Run
 * (the composer's {@code ?compose=}) or by Copy and paste, and the operator fills in its blanks before sending, so the
 * turn carries no marker and is recognized by the prompt's fixed wording.
 *
 * <p>A prompt's fragments are its lines, cut at anything bracket-shaped: a blank ({@code <URL>}, {@code [topic]},
 * {@code {{name}}}) or text that only looks like one ({@code [timestamp]}), where the sent copy may differ either way.
 * Fragments shorter than {@link #MIN_FRAGMENT} characters are dropped, so a prompt too short to tell from typed text
 * never matches. A turn is the prompt's when it contains, case and spacing aside, at least four fifths of the
 * remaining fragments' characters: a filled-in or lightly edited copy still matches.
 */
public final class SavedPromptText {

    private SavedPromptText() {}

    /** A saved prompt as the match reads it. */
    public record Saved(long id, String title, String content) {}

    static final int MIN_FRAGMENT = 20;

    private static final Pattern FRAGMENT_BREAK =
            Pattern.compile("<[^<>\\n]{1,80}>|\\[[^\\[\\]\\n]{1,80}]|\\{\\{[^{}\\n]{1,80}}}|\\n");
    private static final Pattern SPACE = Pattern.compile("\\s+");

    /** The first of {@code prompts} whose text {@code turnText} is. */
    public static Optional<Saved> sentFrom(String turnText, List<Saved> prompts) {
        var text = normalize(turnText);
        return prompts.stream().filter(p -> isCopyOf(text, p.content())).findFirst();
    }

    static boolean isCopyOf(String normalizedTurn, String promptContent) {
        long total = 0;
        long found = 0;
        for (var fragment : fragments(promptContent)) {
            total += fragment.length();
            if (normalizedTurn.contains(fragment)) found += fragment.length();
        }
        return total > 0 && found * 5 >= total * 4;
    }

    static List<String> fragments(String promptContent) {
        return FRAGMENT_BREAK.splitAsStream(promptContent)
                .map(SavedPromptText::normalize)
                .filter(f -> f.length() >= MIN_FRAGMENT)
                .toList();
    }

    static String normalize(String s) {
        return SPACE.matcher(s.strip()).replaceAll(" ").toLowerCase(Locale.ROOT);
    }
}
