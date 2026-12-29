package utils;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.function.IntFunction;

/**
 * Small string helpers shared across services and channel code.
 *
 * <p>Intentionally narrow: add a method here only when the same pattern
 * appears in 2+ callers. General-purpose string utility classes have a way
 * of accreting every pet helper someone writes — the bar for this class is
 * "I found duplicate inline logic."
 */
public final class Strings {

    private Strings() {}

    /**
     * Standard cap, in characters, for an error- or response-body excerpt kept
     * for a log line or surfaced in a failure message. Every "truncate an
     * upstream error body before we log/return it" site shares this bound so the
     * amount of foreign payload we retain is decided in one place.
     */
    public static final int ERROR_SNIPPET_MAX_CHARS = 500;

    /**
     * A regex character class's body, for use inside {@code [...]}: every control, tab included, and Unicode's line
     * and paragraph separators.
     */
    public static final String LINE_BREAK_CHARS = "\\p{Cc}\\p{Zl}\\p{Zp}";

    /**
     * Return {@code s} unchanged if it fits in {@code maxLen} characters, or a
     * truncated version suffixed with {@code "…"} otherwise. Returns {@code ""}
     * for null input. Does not validate {@code maxLen} — a non-positive value
     * produces just {@code "…"} or similar; callers that need stricter bounds
     * should guard upstream.
     *
     * <p>Use cases: log-preview clipping for long user messages, error-body
     * excerpts in HTTP failure paths, any "show a snippet, full data lives
     * elsewhere" rendering.
     */
    public static String truncate(@Nullable String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "…";
    }

    /**
     * Redact {@code secret} from {@code body} (every occurrence becomes
     * {@code "<redacted>"}) and truncate the result to
     * {@link #ERROR_SNIPPET_MAX_CHARS}. Returns {@code ""} for a null/empty body
     * and skips redaction when {@code secret} is null/empty. Shared by the LLM
     * error-body sanitizers (JCLAW-811) so both redact identically before an
     * error snippet reaches event logs or the UI.
     */
    public static String redactAndTruncate(@Nullable String body, @Nullable String secret) {
        if (body == null || body.isEmpty()) return "";
        var scrubbed = (secret == null || secret.isEmpty()) ? body : body.replace(secret, "<redacted>");
        return truncate(scrubbed, ERROR_SNIPPET_MAX_CHARS);
    }

    /** First value that is non-null and not blank, or null if none qualify. */
    public static @Nullable String firstNonBlank(@Nullable String... values) {
        return Arrays.stream(values).filter(v -> v != null && !v.isBlank()).findFirst().orElse(null);
    }

    /**
     * The first non-blank value, or {@code fallback} when every candidate is blank.
     * The non-null counterpart to {@link #firstNonBlank(String...)}, for the common
     * "config, else built-in default" shape where the default is a literal.
     */
    public static String firstNonBlankOr(String fallback, @Nullable String... values) {
        var found = firstNonBlank(values);
        return found != null ? found : fallback;
    }

    /**
     * {@code text}'s first {@code head} characters and those from {@code tailStart} on, with {@code marker}, given the
     * number of characters left out, between them. Neither cut splits a surrogate pair: the head gives up a high
     * surrogate and the tail a low one. The caller keeps {@code 0 <= head <= tailStart <= text.length()}.
     */
    public static String cutMiddle(String text, int head, int tailStart,
                                            IntFunction<String> marker) {
        int headEnd = head > 0 && Character.isHighSurrogate(text.charAt(head - 1)) ? head - 1 : head;
        int tail = tailStart < text.length() && Character.isLowSurrogate(text.charAt(tailStart))
                ? tailStart + 1 : tailStart;
        return text.substring(0, headEnd) + marker.apply(tail - headEnd) + text.substring(tail);
    }

    /** Strip a single trailing '/', if present. Assumes non-null input. */
    public static String trimTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /** {@code s} without the run of {@code chars} it ends in; as a pattern this rereads every run it does not end in. */
    public static String trimTrailing(String s, String chars) {
        int end = s.length();
        while (end > 0 && chars.indexOf(s.charAt(end - 1)) >= 0) end--;
        return s.substring(0, end);
    }
}
