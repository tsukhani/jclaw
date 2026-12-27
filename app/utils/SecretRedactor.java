package utils;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks credentials in text bound for a log. Agents pass keys on command lines and in tool
 * arguments ({@code curl -H "X-Api-Key: ..."}, {@code ?apikey=...}), and {@link services.EventLogger}
 * writes those to the log file and the event table. The name of the header, parameter or variable
 * is kept, so a masked line still says which credential was used.
 *
 * <p>A pattern finds the name; {@link #valueAfter} then decides where the value ends by following the
 * quoting, since a regex cannot: a quoted value runs to its closing quote at the same escape depth,
 * a value inside a quoted string (a header in {@code -H "..."}) runs to that string's end, and a
 * bare one is a shell word. Where the two readings differ it takes the longer, so it over-masks
 * rather than leave the tail of a value.
 *
 * <p>Best effort by construction: it recognizes a credential by the name beside it or by a
 * well-known format, so a bare secret with neither passes through. A value is never judged by its
 * own shape; a count or a cursor is told apart by its name ({@code tokens}, {@code page_token}).
 *
 * <p>The text is model-controlled, so the work is linear: a pattern's quantifier is bounded or
 * possessive, and each pass reads forward once, for the value and for the quotes before it alike.
 */
public final class SecretRedactor {

    private SecretRedactor() {}

    public static final String MASK = "[redacted]";

    private static final int MAX_DEPTH = 32;
    private static final int LOOK_BACK = 512;

    // A logged tool argument is JSON inside JSON: a quote arrives behind backslashes and, from an
    // HTML-safe serializer, = & ' and the double quote arrive as u003d, u0026, u0027, u0022 escapes.
    private static final String BACKSLASHES = "\\\\{1," + MAX_DEPTH + "}+";
    private static final String QUOTE = "(?:\\\\{0," + MAX_DEPTH + "}+[\"']|" + BACKSLASHES + "u002[27])";
    private static final String EQUALS = "(?:=|" + BACKSLASHES + "u003[dD])";
    private static final String GAP = "\\s{0,64}+";
    /** After a name: the closing quote of a JSON key, then : or =. The value starts where it ends. */
    private static final String SEPARATOR = "(?<kq>" + QUOTE + ")?" + GAP + "(?::|" + EQUALS + ")" + GAP;
    private static final String NAME_TAIL = "[\\w.-]{0,128}+";

    /** How far a value with no quote of its own runs when it is not inside a quoted string either. */
    private enum Bare { WORD, LINE }

    /** {@code keyed}: the pattern has a {@code kq} group, set when the name was a quoted JSON key. */
    private record Named(Pattern name, Bare bare, boolean keyed) {}

    /** A match ends where the value begins. */
    private static final List<Named> NAMED = List.of(
            // Authorization: Bearer ..., Cookie: a=b; c=d
            new Named(Pattern.compile("(?i)\\b(?:authorization|cookie)" + SEPARATOR + "(?:(?:bearer|basic|token|digest)\\s{1,4}+)?"), Bare.LINE, true),
            // a bearer or basic credential with no header beside it; sixteen token characters tell it from prose
            new Named(Pattern.compile("(?i)\\b(?:bearer|basic)\\s{1,4}+(?=[a-z0-9._~+/=-]{16})"), Bare.WORD, false),
            // X-Api-Key: ..., MEDIA_API_KEY=..., "client_secret": "...", "password": "..."
            new Named(Pattern.compile("(?i)(?:api[-_ ]?key|access[-_]?key|private[-_]?key|subscription[-_]?key|secret|password|passwd"
                    + "|passphrase)" + NAME_TAIL + SEPARATOR), Bare.WORD, true),
            // Ansible's other names for a password, ansible_become_pass, ansible_ssh_pass, ansible_sudo_pass: no word
            // above is in them, and a bare _pass would take bypass or compass
            new Named(Pattern.compile("(?i)\\bansible_(?:[a-z]{1,16}+_){0,2}+pass" + SEPARATOR), Bare.WORD, true),
            // X-Functions-Key: ...
            new Named(Pattern.compile("(?i)\\bx-[\\w-]{0,40}?key" + SEPARATOR), Bare.WORD, true),
            // SERVICE_KEY=...
            new Named(Pattern.compile("\\b[A-Z][A-Z0-9]{0,32}+(?:_[A-Z0-9]{1,32}+){0,6}?_KEY" + EQUALS), Bare.WORD, false),
            // credentials=... and "credentials": "..."; "credentials: a, b" in prose lists names, not values
            new Named(Pattern.compile("(?i)credentials?(?:(?<kq>" + QUOTE + ")" + GAP + ":|" + GAP + EQUALS + ")" + GAP), Bare.WORD, true),
            // --password ..., --token ...
            new Named(Pattern.compile("(?i)(?:^|\\s)--(?:password|passwd|passphrase|token|secret|api-?key)(?:\\s{1,4}+|=)"), Bare.WORD, false),
            // sshpass -p ...
            new Named(Pattern.compile("(?i)\\bsshpass\\s{1,4}+-p\\s{0,4}+"), Bare.WORD, false),
            // curl -u user:password
            new Named(Pattern.compile("(?:^|\\s)(?:-u|--user)\\s{1,4}+(?:" + QUOTE + ")?[^\\s:\"'\\\\]{1,128}+:"), Bare.WORD, false));

    /** ?apikey=... in a URL and &password=... in a form body. {@link #endOfParameter} cuts the value at the next field. */
    private static final Named PARAMETER = new Named(Pattern.compile("(?i)(?:[?&]|" + BACKSLASHES + "u0026)"
            + "(?:api[-_]?key|access[-_]?token|auth[-_]?token|token|secret|password|passwd|pass|pwd|auth|jwt|signature|sig|key)"
            + EQUALS), Bare.WORD, false);

    /**
     * A credential name followed by more backslashes than {@link #MAX_DEPTH}, as in JSON nested six levels or more: no
     * quote there can be read, so the rest of the line is masked rather than the value left whole (JF-18).
     */
    private static final Named TOO_DEEP = new Named(Pattern.compile("(?i)(?:api[-_ ]?key|access[-_]?key|private[-_]?key"
            + "|subscription[-_]?key|secret|password|passwd|passphrase|token|credentials?|authorization|cookie|jwt)"
            + NAME_TAIL + "(?=\\\\{" + (MAX_DEPTH + 1) + "})"), Bare.LINE, false);

    /** X-Plex-Token: ..., bot_token=..., GITHUB_TOKEN_2=...; {@link #namesACredential} drops counts and cursors. */
    private static final Named TOKEN = new Named(Pattern.compile("(?i)token(?<tail>" + NAME_TAIL + ")" + SEPARATOR), Bare.WORD, true);
    private static final Pattern COUNT_TAIL = Pattern.compile(
            "(?i)^[-_.]?(?:count|budget|limit|usage|used|type|len|length|size|total|estimate|estimated|window|ratio|rate)s?$");
    private static final Pattern PAGE = Pattern.compile("(?i)(?:^|[^a-z0-9])(?:next[-_]?)?page[-_]?$");

    /** https://user:password@host: percent-encoded, so it ends at the {@code @}. */
    private static final Pattern USERINFO = Pattern.compile("(?<keep>://[^/\\s:@\"'\\\\]{1,256}+:)(?<v>[^@\\s/\"'\\\\]{1,1024}+)(?=@)");

    /** A config write: {"key": "provider.x.apiKey", "value": "..."}. Masked when the key names a credential. */
    private static final Named CONFIG_WRITE = new Named(Pattern.compile(
            "(?i)" + QUOTE + "key" + QUOTE + "\\s{0,4}+:\\s{0,4}+" + QUOTE + "(?<cfg>[^\"'\\\\]{1,128}+)" + QUOTE
                    + "\\s{0,4}+,\\s{0,4}+" + QUOTE + "value" + QUOTE + "\\s{0,4}+:\\s{0,4}+"), Bare.WORD, false);
    private static final Pattern CREDENTIAL_NAME = Pattern.compile("(?i)api[-_]?key|token(?!s)|secret|password|passwd|credential");

    // Formats recognizable with no name beside them. None is named TOKEN: java:S6418 reads that as a hard-coded secret.
    private static final String OPENAI_KEY = "sk-[A-Za-z0-9_-]{20,}+";
    private static final String GITHUB_KEY = "gh[pousr]_[A-Za-z0-9]{20,}+";
    private static final String SLACK_KEY = "xox[abprs]-[A-Za-z0-9-]{10,}+";
    private static final String AWS_KEY_ID = "AKIA[0-9A-Z]{16}";
    // The first segment is bounded because a start can recur inside the run it scans; the later ones cannot hold a start.
    private static final String JWT = "eyJ[A-Za-z0-9_-]{8,512}+\\.[A-Za-z0-9_-]{8,}+\\.[A-Za-z0-9_-]{8,}+";
    // The one format that may follow a letter: a Bot API address holds it as /bot<token>/getMe.
    private static final String TELEGRAM_BOT_KEY = "(?:(?<!\\w)|(?<=/bot))\\d{8,10}:[A-Za-z0-9_-]{35}";
    private static final String PEM_PRIVATE_KEY = "-----BEGIN [A-Z ]{0,40}PRIVATE KEY-----[^-]*+(?:-----END [A-Z ]{0,40}PRIVATE KEY-----)?";

    /** One pass over every format: where two overlap the leftmost takes the whole run, which separate passes would split. */
    private static final Pattern TOKEN_SHAPE = Pattern.compile("(?<!\\w)(?:" + OPENAI_KEY + "|" + GITHUB_KEY + "|" + SLACK_KEY
            + "|" + AWS_KEY_ID + "|" + JWT + ")|" + TELEGRAM_BOT_KEY + "|" + PEM_PRIVATE_KEY);

    /**
     * {@code text} with only the credentials recognizable by their shape masked: a key format such as {@code sk-} or
     * {@code ghp_}, a JWT, a private key, and a password in a URL (JF-361). Unlike {@link #redact}, no value is masked
     * for the name beside it, so prose such as "the password: is set below" in a tool's output stays as it is.
     */
    public static String redactShapes(String text) {
        var userinfo = new Starts();
        var shapes = new Starts();
        shapeStarts(text, userinfo, shapes);
        var out = replaceAt(USERINFO, text, userinfo, m -> m.group("keep") + MASK);
        if (!out.equals(text)) {
            shapes = new Starts();
            shapeStarts(out, new Starts(), shapes);
        }
        return replaceAt(TOKEN_SHAPE, out, shapes, _ -> MASK);
    }

    /** A growing list of positions, ascending as a pass adds them. */
    private static final class Starts {
        private int[] at = new int[8];
        private int count;

        void add(int position) {
            if (count == at.length) at = Arrays.copyOf(at, count * 2);
            at[count++] = position;
        }
    }

    /**
     * Every position where {@link #USERINFO} or {@link #TOKEN_SHAPE} can begin a match, in one pass: each format
     * starts with a fixed prefix, or for a Telegram key with 8 to 10 digits before a colon. The regexes then run only
     * there, since a scan that tries the whole alternation at every position costs 20 ms a megabyte (JF-361).
     */
    private static void shapeStarts(String text, Starts userinfo, Starts shapes) {
        for (int i = 0, n = text.length(); i < n; i++) {
            switch (text.charAt(i)) {
                case ':' -> {
                    if (text.startsWith("//", i + 1)) userinfo.add(i);
                    int digits = 0;
                    while (digits <= 10 && i - digits > 0 && isDigit(text.charAt(i - digits - 1))) digits++;
                    // A longer run cannot match: its start would follow a digit, which neither lookbehind allows.
                    if (digits >= 8 && digits <= 10) shapes.add(i - digits);
                }
                case 's' -> addAtBoundary(text, i, "sk-", shapes);
                case 'g' -> addAtBoundary(text, i, "gh", shapes);
                case 'x' -> addAtBoundary(text, i, "xox", shapes);
                case 'A' -> addAtBoundary(text, i, "AKIA", shapes);
                case 'e' -> addAtBoundary(text, i, "eyJ", shapes);
                case '-' -> {
                    if (text.startsWith("-----BEGIN ", i)) shapes.add(i);
                }
                default -> {
                    // no format starts here
                }
            }
        }
        // Already ascending: a Telegram start lies before its colon, but only digits lie between them and no format
        // starts at a digit. The sort keeps the order if an arm is added that can break it.
        Arrays.sort(shapes.at, 0, shapes.count);
    }

    private static void addAtBoundary(String text, int i, String prefix, Starts shapes) {
        if (text.startsWith(prefix, i) && (i == 0 || !isWordChar(text.charAt(i - 1)))) shapes.add(i);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** {@code \w} as {@link Pattern} reads it without {@code UNICODE_CHARACTER_CLASS}. */
    private static boolean isWordChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || isDigit(c) || c == '_';
    }

    /**
     * {@code text} with each match of {@code pattern} that begins at one of {@code starts} replaced, as
     * {@link Matcher#replaceAll} would replace it when no match can begin elsewhere: leftmost first, and a start
     * inside a replaced run skipped. Transparent bounds let a lookbehind see the text before a start.
     */
    private static String replaceAt(Pattern pattern, String text, Starts starts,
                                    Function<MatchResult, String> replacement) {
        if (starts.count == 0) return text;
        var m = pattern.matcher(text).useTransparentBounds(true).useAnchoringBounds(false);
        StringBuilder out = null;
        int at = 0;
        for (int k = 0; k < starts.count; k++) {
            int start = starts.at[k];
            if (start < at) continue;
            m.region(start, text.length());
            if (!m.lookingAt()) continue;
            if (out == null) out = new StringBuilder(text.length());
            out.append(text, at, start).append(replacement.apply(m));
            at = m.end();
        }
        return out == null ? text : out.append(text, at, text.length()).toString();
    }

    /** {@code text} with every recognized credential's value replaced by {@link #MASK}; unchanged when it holds none. */
    public static String redact(String text) {
        var out = USERINFO.matcher(text).replaceAll(m -> Matcher.quoteReplacement(m.group("keep") + MASK));
        out = maskAfter(out, PARAMETER);
        for (var named : NAMED) {
            out = maskAfter(out, named);
        }
        out = maskAfter(out, TOKEN);
        out = maskAfter(out, CONFIG_WRITE);
        out = maskAfter(out, TOO_DEEP);
        var shapes = new Starts();
        shapeStarts(out, new Starts(), shapes);
        return replaceAt(TOKEN_SHAPE, out, shapes, _ -> MASK);
    }

    private static String maskAfter(String text, Named rule) {
        var m = rule.name().matcher(text).useTransparentBounds(true).useAnchoringBounds(false);
        var quotes = new LineQuotes(text);
        StringBuilder out = null;
        int copied = 0;
        int at = 0;
        while (at <= text.length() && m.region(at, text.length()).find()) {
            at = m.end() > m.start() ? m.end() : m.end() + 1;
            if (rule == TOKEN && !namesACredential(text, m)) continue;
            if (rule == CONFIG_WRITE && !CREDENTIAL_NAME.matcher(m.group("cfg")).find()) continue;
            // A value an earlier pass masked is scanned again: that pass may have stopped short of its end.
            var value = valueAfter(text, rule, m, quotes);
            if (value.to() <= value.from()) continue;
            if (out == null) out = new StringBuilder(text.length());
            out.append(text, copied, value.from()).append(MASK).append(value.closer());
            copied = value.to();
            at = value.to();
        }
        return out == null ? text : out.append(text, copied, text.length()).toString();
    }

    /**
     * {@code tokens} and {@code tokenizer} are other words, {@code tokenCount} and {@code token_budget}
     * are counts, and a page token is a cursor.
     */
    private static boolean namesACredential(String text, MatchResult m) {
        var tail = m.group("tail");
        if (!tail.isEmpty()) {
            char last = text.charAt(m.start() + 4);   // the n of "token" as written
            char next = tail.charAt(0);
            boolean sameWord = Character.isLetter(next) && Character.isLowerCase(next) == Character.isLowerCase(last);
            return !sameWord && !COUNT_TAIL.matcher(tail).find();
        }
        return !PAGE.matcher(text.substring(Math.max(0, m.start() - 16), m.start())).find();
    }

    // ---------------------------------------------------------------- where a value ends

    /** {@code closer}: the quote the mask writes back when the value ran past the one that closed it. */
    private record Value(int from, int to, String closer) {}

    /** The value that follows the name {@code m} matched. {@code quotes} is read forward, so call with rising matches. */
    private static Value valueAfter(String text, Named rule, MatchResult m, LineQuotes quotes) {
        if (rule == TOO_DEEP) return new Value(m.end(), endOfLine(text, m.end()), "");
        var own = quoteAt(text, m.end());
        int from = own == null ? m.end() : m.end() + own.depth() + own.token().length();
        var quote = own == null ? quotes.around(m.end()) : own;
        int parameter = rule == PARAMETER ? m.start() : parameterStart(text, m.start());
        boolean jsonKey = rule.keyed() && m.group("kq") != null;
        if (parameter >= 0) return new Value(from, endOfParameter(text, parameter, from, quote), "");
        if (quote != null) {
            int close = closing(text, from, quote);
            int to = jsonKey ? close : pastShellConcatenation(text, close, quote);
            // The mask took the quote that closed the value: write it back, or the next quote pairs wrongly.
            return new Value(from, to, to > close ? "\\".repeat(quote.depth()) + quote.token() : "");
        }
        if (jsonKey) return new Value(from, endOfJsonValue(text, from), "");
        return new Value(from, rule.bare() == Bare.LINE ? endOfLine(text, from) : endOfWord(text, from), "");
    }

    /** A quote as it is written at one escape depth: the character (or its unicode escape) behind {@code depth} backslashes. */
    private record Quote(String token, int depth) {}

    /** The quote written at {@code at}: its backslashes first, then the character or escape. Null when there is none. */
    private static @Nullable Quote quoteAt(String s, int at) {
        int depth = 0;
        while (at + depth < s.length() && s.charAt(at + depth) == '\\' && depth <= MAX_DEPTH) depth++;
        if (depth > MAX_DEPTH) return null;
        int i = at + depth;
        if (i >= s.length()) return null;
        char c = s.charAt(i);
        if (c == '"' || c == '\'') return new Quote(String.valueOf(c), depth);
        if (depth > 0 && (s.startsWith("u0022", i) || s.startsWith("u0027", i))) return new Quote(s.substring(i, i + 5), depth);
        return null;
    }

    /**
     * A shell joins adjacent quoted stretches into one word: {@code 'it'\''s'} for a quote inside single
     * quotes, {@code "ab""cd"}. The word then goes on past the quote that closed. A double quote that closes
     * a JSON string is followed by neither, so it ends the value.
     */
    private static int pastShellConcatenation(String s, int close, Quote quote) {
        int after = close + quote.depth() + quote.token().length();
        if (close >= s.length() || after >= s.length()) return close;
        boolean single = quote.token().equals("'") || quote.token().equals("u0027");
        int i = after;
        while (i < s.length() && s.charAt(i) == '\\' && i - after <= MAX_DEPTH) i++;
        boolean anotherSingle = i < s.length() && (s.charAt(i) == '\'' || s.startsWith("u0027", i));
        boolean sameAgain = quote.equals(quoteAt(s, after));
        return (single && anotherSingle) || sameAgain ? endOfWord(s, after) : close;
    }

    /**
     * A field ends at the next {@code &}, written plainly or as an escape, in a URL also at {@code #}, and
     * otherwise where its quoting ends. One forward scan: stopping early must not cost a scan to the far quote.
     */
    private static int endOfParameter(String s, int separator, int from, @Nullable Quote quote) {
        boolean url = s.charAt(separator) == '?' || inAQuery(s, separator);
        int i = from;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '&' || (url && c == '#')) return i;
            if (quote != null ? closesAt(s, i, quote) : Character.isWhitespace(c) || c == '"' || c == '\'') return i;
            int next = i + 1;
            if (c == '\\') {
                int run = i;
                while (run < s.length() && s.charAt(run) == '\\' && run - i <= MAX_DEPTH) run++;
                if (s.startsWith("u0026", run)) return i;
                if (quote == null) next = Math.min(s.length(), run + 1);   // an escaped character belongs to a bare word
            }
            i = next;
        }
        return s.length();
    }

    /**
     * The index of the {@code ?} or {@code &} that makes the name at {@code nameAt} a URL or form field, written
     * plainly or as an escape; -1 when the name is not one.
     */
    private static int parameterStart(String s, int nameAt) {
        int i = nameAt;
        while (i > 0 && nameAt - i < 128 && (Character.isLetterOrDigit(s.charAt(i - 1)) || "_.-".indexOf(s.charAt(i - 1)) >= 0)) i--;
        if (i > 0 && (s.charAt(i - 1) == '?' || s.charAt(i - 1) == '&')) return i - 1;
        if (i > 0 && s.charAt(i - 1) == '\\' && s.startsWith("u0026", i)) {
            while (i > 0 && s.charAt(i - 1) == '\\') i--;
            return i;
        }
        return -1;
    }

    /** Whether the text behind {@code at} reaches a {@code ?} before a space or a quote: a URL's query, not a form body. */
    private static boolean inAQuery(String s, int at) {
        for (int i = at - 1; i >= Math.max(0, at - LOOK_BACK); i--) {
            char c = s.charAt(i);
            if (c == '?') return true;
            if (Character.isWhitespace(c) || c == '"' || c == '\'') return false;
        }
        return false;
    }

    /** A number, true, false or null after a JSON key. An earlier mask is stepped over: its own ] is not the end. */
    private static int endOfJsonValue(String s, int from) {
        int i = s.startsWith(MASK, from) ? from + MASK.length() : from;
        while (i < s.length() && ",}]\"'\\".indexOf(s.charAt(i)) < 0 && !Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    /**
     * The index of the quote that closes one opened as {@code quote}: same token, same depth. A quoted value
     * may span lines, so only its quote ends it; with none, it runs to the end of the text.
     */
    private static int closing(String s, int from, Quote quote) {
        for (int i = from; i < s.length(); i++) {
            if (closesAt(s, i, quote)) return i;
        }
        return s.length();
    }

    /** Whether {@code quote} is written starting at {@code i}: exactly its backslashes, not the tail of a longer run. */
    private static boolean closesAt(String s, int i, Quote quote) {
        char c = s.charAt(i);
        if (c != '\\' && c != quote.token().charAt(0)) return false;
        if (i > 0 && s.charAt(i - 1) == '\\') return false;   // inside a longer run: a deeper, embedded quote
        int run = 0;
        while (i + run < s.length() && s.charAt(i + run) == '\\' && run <= quote.depth()) run++;
        return run == quote.depth() && s.startsWith(quote.token(), i + run);
    }

    /**
     * The quotes of the current line, read once as a pass moves forward. A position sits inside a quoted
     * string when the nearest quote before it is an opening one: an odd number of its kind precede it. A JSON
     * key's own two quotes cancel out.
     */
    private static final class LineQuotes {
        private final String s;
        private final Map<Quote, Integer> counts = new HashMap<>();
        private @Nullable Quote nearest;
        private int lineStart;
        private int read;

        LineQuotes(String s) {
            this.s = s;
        }

        /** The quoted string {@code at} sits inside, if any. Call with rising positions. */
        @Nullable Quote around(int at) {
            for (; read < at; read++) {
                char c = s.charAt(read);
                if (c == '\n') {
                    counts.clear();
                    nearest = null;
                    lineStart = read + 1;
                    continue;
                }
                boolean plain = c == '"' || c == '\'';
                boolean escape = c == 'u' && (s.startsWith("u0022", read) || s.startsWith("u0027", read));
                if (!plain && !escape) continue;
                int depth = 0;
                while (read - depth - 1 >= lineStart && s.charAt(read - depth - 1) == '\\' && depth <= MAX_DEPTH) depth++;
                if (escape && depth == 0) continue;
                nearest = new Quote(plain ? String.valueOf(c) : s.substring(read, read + 5), depth);
                counts.merge(nearest, 1, Integer::sum);
            }
            return nearest != null && counts.getOrDefault(nearest, 0) % 2 == 1 ? nearest : null;
        }
    }

    /** A shell word: to the next unquoted whitespace. An escaped character and a quoted stretch belong to it. */
    private static int endOfWord(String s, int from) {
        int i = from;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) break;
            i = switch (c) {
                case '\\' -> Math.min(s.length(), i + 2);
                case '"', '\'' -> Math.min(s.length(), closing(s, i + 1, new Quote(String.valueOf(c), 0)) + 1);
                default -> i + 1;
            };
        }
        return i;
    }

    private static int endOfLine(String s, int from) {
        int end = s.indexOf('\n', from);
        return end < 0 ? s.length() : end;
    }
}
