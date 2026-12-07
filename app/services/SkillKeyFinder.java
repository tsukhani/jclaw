package services;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import utils.SecretRedactor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Where the keys in a skill's text file are, for the vault converter (JF-410), which replaces each one in a document or
 * script by its {@code $NAME}: the runs {@link SecretRedactor#redact} masks, and the text of an XML element named for
 * a credential, less those that hold no value (a
 * {@code $NAME} reference, a placeholder such as {@code <your-api-key>}, or code that reads one, such as
 * {@code os.environ["X"]}), each with the name written beside it and the name its shape suggests. The redactor is
 * built to over-mask a log, so this is what keeps a document's examples and a script's own variables from being read
 * as keys. Each reader takes {@code xml}, whether the text is an XML file's, where an element's text of several words
 * is one value.
 */
final class SkillKeyFinder {

    private SkillKeyFinder() {}

    /** A key at {@code [start, end)} of the text, on line {@code line} (1-based). */
    record Found(int start, int end, String value, @Nullable String beside, @Nullable String shape, int line) {}

    private static final String MASK = SecretRedactor.MASK;
    private static final Pattern REFERENCE = Pattern.compile(
            "\\$\\{?[A-Za-z_]\\w*+}?|%[A-Za-z_]\\w*+%|\\$env:[A-Za-z_]\\w*+|\\{\\{.*}}|\\{[^{}]*}|<[^<>]*>|\\[[^\\[\\]]*]");
    private static final String PLACEHOLDER_WORDS =
            "(?i)your|example|placeholder|changeme|change[-_]me|dummy|sample|replace|insert|redacted|xxxx|\\*\\*\\*|\\.\\.\\.|…|\\$\\{";
    private static final Pattern PLACEHOLDER = Pattern.compile(PLACEHOLDER_WORDS + "|<|>");
    /**
     * In an element's text a bare {@code <} or {@code >} is part of the value: a placeholder there is written whole, as
     * a CDATA section's {@code <your-key>} is.
     */
    private static final Pattern PLACEHOLDER_IN_ELEMENT = Pattern.compile(PLACEHOLDER_WORDS);
    private static final Pattern CODE = Pattern.compile(
            "(?i)environ|getenv|process\\.env|\\bENV\\[|\\$ENV\\{|System\\.get|\\.get\\(|\\(|\\{.*}|^f[\"']|^args\\.|^self\\.|^this\\.|^config\\.|^opts?\\.|^options\\.");
    /** Quotes and brackets around a value, and the punctuation of the sentence it ends. */
    private static final Pattern LEADING_EDGE = Pattern.compile("^[\"'`(\\[]++");
    private static final Pattern TRAILING_EDGE = Pattern.compile("[\"'`)\\],.;:!?]++$");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z_]*+(?:\\.[A-Za-z_]++)*+");
    /** What may follow a value at the end of its line: closing quotes and brackets, and a sentence's stop. */
    private static final Pattern LINE_END = Pattern.compile("[\\s\"'`)}\\],;.]*+");
    /**
     * An XML element's start tag, as Maven's {@code <password>} is: the redactor masks a value only after a name and a
     * colon or an equals sign, so it masks no element's text. A namespace's prefix is not the name.
     */
    private static final Pattern START_TAG = Pattern.compile("<((?:[A-Za-z_][\\w.-]{0,63}+:)?+([A-Za-z_][\\w.-]{0,127}+))"
            + "(?:\\s[^<>]*+)?+>");
    private static final String QUOTES = "\"'`";
    private static final String CDATA_START = "<![CDATA[";
    private static final String CDATA_END = "]]>";
    /** A host name, as a declaration's example hosts give it: {@code public-api.gamma.app}, {@code nas.lan:5001}. */
    private static final Pattern HOST = Pattern.compile("(?:[a-z0-9-]{1,63}+\\.)++[a-z]{2,24}+(?::\\d{1,5}+)?");
    private static final Pattern BESIDE = Pattern.compile("([A-Za-z_][\\w.-]{0,127}+)$");
    /** A URL, as a {@code token_uri} gives one: an endpoint, unless a run in it reads as a key, as a webhook's does. */
    private static final Pattern URL = Pattern.compile("(?i)[a-z][a-z0-9+.-]{1,31}+://\\S++");
    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^A-Za-z0-9]++");
    /** An address in running text, ending before a quote, a bracket or a space. */
    private static final Pattern URL_IN_TEXT = Pattern.compile("(?i)(?<![\\w.+-])[a-z][a-z0-9+.-]{1,31}+://[^\\s\"'`<>()\\[\\]{}]++");
    /** The name of the header a key goes in, as an API spec gives it: {@code X-API-Key}. */
    private static final Pattern HEADER_NAME = Pattern.compile("(?i)x(?:-[a-z]++)++");
    private static final Set<String> NO_NAME = Set.of("AUTHORIZATION", "COOKIE", "BEARER", "BASIC", "U", "USER", "P");
    private static final int MIN_TOKEN_RUN = 8;

    private static final List<Shape> SHAPES = List.of(
            new Shape(Pattern.compile("sk-ant-[A-Za-z0-9_-]{20,}+"), "ANTHROPIC_API_KEY"),
            new Shape(Pattern.compile("sk-[A-Za-z0-9_-]{20,}+"), "OPENAI_API_KEY"),
            new Shape(Pattern.compile("gh[pousr]_[A-Za-z0-9]{20,}+"), "GITHUB_TOKEN"),
            new Shape(Pattern.compile("xox[abprs]-[A-Za-z0-9-]{10,}+"), "SLACK_TOKEN"),
            new Shape(Pattern.compile("AKIA[0-9A-Z]{16}"), "AWS_ACCESS_KEY_ID"),
            new Shape(Pattern.compile("eyJ[A-Za-z0-9_-]{8,}+\\.[A-Za-z0-9_-]{8,}+\\.[A-Za-z0-9_-]{8,}+"), "JWT"),
            new Shape(Pattern.compile("\\d{8,10}:[A-Za-z0-9_-]{35}"), "TELEGRAM_BOT_TOKEN"),
            new Shape(Pattern.compile("-----BEGIN [A-Z ]{0,40}PRIVATE KEY-----[\\s\\S]*"), "PRIVATE_KEY"));

    private record Shape(Pattern pattern, String name) {}

    /** The keys in {@code text}, in order; empty when it holds none. Positions in {@code ignore} are never reported. */
    static List<Found> find(String text, @Nullable Span ignore, boolean xml) {
        var spans = withWebhooks(text, maskedSpans(text, xml));
        if (spans.isEmpty()) return List.of();
        var out = new ArrayList<Found>();
        for (var span : spans) {
            if (ignore != null && span.start() < ignore.end() && span.end() > ignore.start()) continue;
            var value = text.substring(span.start(), span.end());
            var beside = beside(text, span);
            if (span.exact() && !isAValue(value, beside, span.bounded())) continue;
            out.add(new Found(span.start(), span.end(), value, beside, shapeName(text, span.start(), value),
                    lineOf(text, span.start())));
        }
        return out;
    }

    /**
     * {@code masked} with each address written beside a webhook's name that carries a token, as
     * {@code SLACK_WEBHOOK_URL=} gives one: the address is the credential, and the redactor masks none, since its
     * token is a run it has no shape for.
     */
    private static List<Span> withWebhooks(String text, List<Span> masked) {
        List<Span> out = null;
        var m = URL_IN_TEXT.matcher(text);
        while (m.find()) {
            int start = m.start();
            int end = m.end();
            while (end > start && ".,;:!?".indexOf(text.charAt(end - 1)) >= 0) end--;
            int stop = end;
            if (!namesAWebhook(besideName(text, start)) || !carriesAToken(text.substring(start, end))
                    || masked.stream().anyMatch(s -> s.start() < stop && s.end() > start)) {
                continue;
            }
            if (out == null) out = new ArrayList<>(masked);
            out.add(new Span(start, end));
        }
        if (out == null) return masked;
        out.sort(Comparator.comparingInt(Span::start));
        return out;
    }

    /**
     * A range of the text: {@code [start, end)}. Not {@code exact} when it is a whole line the redactor changed but
     * whose masks could not be placed: all of it is then taken as the key. {@code bounded} when it is an XML element's
     * whole text, which the element's tags end where the value ends, {@code element} then being the name the element
     * gives it as a name reaching SKILL.md, or null when it gives none.
     */
    record Span(int start, int end, boolean exact, boolean bounded, @Nullable String element) {

        Span(int start, int end) {
            this(start, end, true, false, null);
        }

        Span(int start, int end, boolean exact) {
            this(start, end, exact, false, null);
        }
    }

    /**
     * The runs {@link SecretRedactor#redact} replaces, found by lining its output up with {@code text}: each mask
     * stands where the text holds a value, and what lies between two masks is copied unchanged. A text that already
     * holds the mask, or that cannot be lined up, is read as one run per masked line, so a key is never missed. The
     * text of an XML element named for a credential is a run too.
     */
    static List<Span> maskedSpans(String text, boolean xml) {
        var redacted = SecretRedactor.redact(text);
        List<Span> masked;
        if (redacted.equals(text)) {
            masked = List.of();
        } else {
            var aligned = text.contains(MASK) ? null : align(text, redacted);
            masked = aligned != null ? aligned : maskedLines(text);
        }
        return withElements(text, masked, xml);
    }

    /**
     * {@code masked} with the text of each XML element named for a credential, as {@code <password>} and
     * {@code <db.password>} are; a plist's {@code <key>} names the value after it and is none. Outside an XML file the
     * text counts only as one word with no quote at either end: there the element is a document's example, whose words
     * describe the value, or a script's string literals, between which its code builds the value, as
     * {@code '<password>' + pw + '</password>'} does.
     */
    private static List<Span> withElements(String text, List<Span> masked, boolean xml) {
        if (!text.contains("</")) return masked;
        List<Span> out = null;
        var credential = new HashMap<String, Boolean>();
        var cdataEnds = new CdataEnds(text);
        var m = START_TAG.matcher(text);
        while (m.find()) {
            var local = m.group(2);
            if (!credential.computeIfAbsent(local, SkillKeyFinder::namesACredential)) continue;
            var run = elementText(text, m.end(), m.group(1), cdataEnds);
            if (run == null || !xml && !oneWordOutsideQuotes(text.substring(run.start(), run.end()))
                    || masked.stream().anyMatch(s -> s.start() < run.end() && s.end() > run.start())) {
                continue;
            }
            if (out == null) out = new ArrayList<>(masked);
            var name = SkillValueFiles.name(local);
            var element = name.isEmpty() || NO_NAME.contains(name) ? null : name;
            out.add(new Span(run.start(), run.end(), true, true, element));
        }
        if (out == null) return masked;
        out.sort(Comparator.comparingInt(Span::start));
        return out;
    }

    /**
     * The text of the element {@code qname} whose start tag ends at {@code at}, less the space around it and unwrapped
     * from a CDATA section; null when it is empty, holds another element or is not closed. Plain text runs to the next
     * {@code <}, since a {@code >} in it is a character of the value.
     */
    private static @Nullable Span elementText(String text, int at, String qname, CdataEnds cdataEnds) {
        int start = skipSpace(text, at);
        int end;
        int close;
        if (text.startsWith(CDATA_START, start)) {
            start += CDATA_START.length();
            end = cdataEnds.from(start);
            if (end < 0) return null;
            close = skipSpace(text, end + CDATA_END.length());
        } else {
            end = text.indexOf('<', start);
            close = end;
        }
        if (end < 0 || !text.startsWith("</" + qname, close)) return null;
        int gt = skipSpace(text, close + 2 + qname.length());
        if (gt >= text.length() || text.charAt(gt) != '>') return null;
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) end--;
        while (start < end && Character.isWhitespace(text.charAt(start))) start++;
        return start == end ? null : new Span(start, end);
    }

    /**
     * The first {@code ]]>} at or after a position, asked in rising order: a search resumes from the last one's find,
     * so a file of CDATA sections that never close is read once, not once per section.
     */
    private static final class CdataEnds {
        private final String text;
        /** -2 before the first search; -1 once no {@code ]]>} is left. */
        private int found = -2;

        CdataEnds(String text) {
            this.text = text;
        }

        int from(int at) {
            if (found != -1 && found < at) found = text.indexOf(CDATA_END, at);
            return found;
        }
    }

    private static boolean oneWordOutsideQuotes(String run) {
        return run.chars().noneMatch(Character::isWhitespace) && QUOTES.indexOf(run.charAt(0)) < 0
                && QUOTES.indexOf(run.charAt(run.length() - 1)) < 0;
    }

    private static int skipSpace(String text, int at) {
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
        return at;
    }

    /**
     * Whether an element's name says its text is a credential: the redactor masks a value written beside the name and
     * leaves the name, as for password and api_key but not key or maxTokens, the name is not itself a value, and its
     * last word is a credential's, since passwordMaxAge and tokenUri only say something about one. The redactor's own
     * count and cursor exemptions cover token names alone.
     */
    private static boolean namesACredential(String name) {
        var words = SkillValueFiles.name(name).split("_");
        return SkillSecrets.looksLikeCredential(words[words.length - 1]) && !SkillValueFiles.keyHoldsAValue(name)
                && SecretRedactor.redact(name + "=x1").equals(name + "=" + MASK);
    }

    /** The name a run is a value of: its element's, for an element's text, else the one written before it. */
    private static @Nullable String beside(String text, Span span) {
        return span.bounded() ? span.element() : besideName(text, span.start());
    }

    private static @Nullable List<Span> align(String text, String redacted) {
        var parts = redacted.split(Pattern.quote(MASK), -1);
        if (!text.startsWith(parts[0])) return null;
        var spans = new ArrayList<Span>();
        int at = parts[0].length();
        for (int i = 1; i < parts.length; i++) {
            var between = parts[i];
            int end;
            if (i == parts.length - 1) {
                end = text.length() - between.length();
                if (!text.endsWith(between) || end <= at) return null;
            } else {
                if (between.isEmpty()) return null;
                end = text.indexOf(between, at + 1);
                if (end < 0) return null;
            }
            spans.add(new Span(at, end));
            at = end + between.length();
        }
        return spans;
    }

    /** The masked runs of each line the redactor changes, or the whole line, less its leading space, as one run. */
    private static List<Span> maskedLines(String text) {
        var out = new ArrayList<Span>();
        int start = 0;
        while (start <= text.length()) {
            int nl = text.indexOf('\n', start);
            int end = nl < 0 ? text.length() : nl;
            var line = text.substring(start, end);
            var redacted = SecretRedactor.redact(line);
            if (!redacted.equals(line)) {
                var aligned = line.contains(MASK) ? null : align(line, redacted);
                if (aligned != null) {
                    for (var span : aligned) out.add(new Span(start + span.start(), start + span.end()));
                } else {
                    int lead = 0;
                    while (lead < line.length() && Character.isWhitespace(line.charAt(lead))) lead++;
                    out.add(new Span(start + lead, end, false));
                }
            }
            if (nl < 0) break;
            start = nl + 1;
        }
        return out;
    }

    /**
     * Whether the redactor masks anything in {@code text} that is not a reference or a placeholder. In a file of values
     * that is a value, whatever its shape: there a password of plain words is as much a value as a key.
     */
    static boolean flagsAValue(String text, boolean xml) {
        for (var span : maskedSpans(text, xml)) {
            if (!holdsNothing(stripEdges(text.substring(span.start(), span.end())), span.bounded())) return true;
        }
        return false;
    }

    /**
     * Whether a masked run holds a value rather than a reference to one, a placeholder, code, or what a spec or a
     * config of endpoints names beside a key's name: a URL, a header's name, or a JSON or YAML structure. A run with a
     * key's shape is a value unless it is plainly a placeholder, and so is a URL whose name {@code beside} it says it
     * is a credential, as a webhook's does when the URL carries a token. A run starting with a brace or a bracket is
     * structure only when it parses as such, since a password can start with one. {@code bounded}: the run is an XML
     * element's whole text.
     */
    static boolean isAValue(String raw, @Nullable String beside, boolean bounded) {
        var v = stripEdges(raw);
        if (holdsNothing(v, bounded)) return false;
        boolean shaped = !SecretRedactor.redactShapes(v).equals(v);
        if (shaped) return true;
        var trimmed = raw.strip();
        if (isStructure(trimmed) || HEADER_NAME.matcher(v).matches()) return false;
        if (URL.matcher(v).matches()) return holdsAKeyRun(v) || namesASecret(beside, v);
        // A key is one word; a run with a space in it is the prose a header's mask runs on into, but an XML file's
        // element text ends where its tags do, so there a passphrase of several words is one.
        if ((!bounded && v.chars().anyMatch(Character::isWhitespace)) || CODE.matcher(v).find()
                || HOST.matcher(v).matches()) {
            return false;
        }
        // A bare word with no digit is a variable or a word of prose, not a key: token=token, password: required.
        return !(IDENTIFIER.matcher(v).matches() && v.chars().noneMatch(Character::isDigit));
    }

    /** A JSON object or array, or a YAML flow collection, which Gson's lenient reading also takes. */
    private static boolean isStructure(String trimmed) {
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return false;
        try {
            var parsed = JsonParser.parseString(trimmed);
            return parsed.isJsonObject() || parsed.isJsonArray();
        } catch (JsonParseException _) {
            return false;
        }
    }

    /**
     * Whether the name beside {@code url} says the address is a credential: a webhook's, when the address carries a
     * token, or one whose last part is a credential's word, as {@code slack_token} is, while {@code token_uri} and
     * {@code auth_endpoint} name endpoints.
     */
    private static boolean namesASecret(@Nullable String beside, String url) {
        if (beside == null) return false;
        var parts = beside.split("_");
        return namesAWebhook(beside) && carriesAToken(url) || SkillSecrets.looksLikeCredential(parts[parts.length - 1]);
    }

    /**
     * Whether a URL's path or query holds a run of 8 or more letters and digits mixing both, as a webhook's does
     * (Slack's {@code T0AB12CD3}): a docs link such as {@code /messaging/webhooks} or an API's {@code /bot} holds none.
     */
    private static boolean carriesAToken(String url) {
        int scheme = url.indexOf("://");
        int path = url.indexOf('/', scheme < 0 ? 0 : scheme + 3);
        if (path < 0) return false;
        for (var run : NOT_ALPHANUMERIC.split(url.substring(path))) {
            if (run.length() >= MIN_TOKEN_RUN && run.chars().anyMatch(Character::isLetter)
                    && run.chars().anyMatch(Character::isDigit)) {
                return true;
            }
        }
        return false;
    }

    private static boolean namesAWebhook(@Nullable String beside) {
        if (beside == null) return false;
        for (var part : beside.split("_")) {
            if (part.contains("WEBHOOK") || part.equals("HOOK")) return true;
        }
        return false;
    }

    /**
     * Whether a flat file of values holds a value the redactor masks beside a name ending in a credential's word, as
     * {@code password} or {@code db_token} do, whatever its shape: a password of plain words or holding a space
     * counts. A name such as {@code password_hint} or {@code token_uri} says something about a key, and a placeholder,
     * a reference or a label repeating its own name ({@code "password": "Password"}) holds none.
     */
    static boolean flagsACredential(String text, boolean xml) {
        for (var span : maskedSpans(text, xml)) {
            var v = stripEdges(text.substring(span.start(), span.end()));
            var beside = beside(text, span);
            if (holdsNothing(v, span.bounded()) || beside == null || SkillValueFiles.name(v).equals(beside)) continue;
            var parts = beside.split("_");
            if (SkillSecrets.looksLikeCredential(parts[parts.length - 1])) return true;
        }
        return false;
    }

    /** Whether {@code v} holds a run of 20 or more letters and digits mixing both, as a webhook URL's token does. */
    static boolean holdsAKeyRun(String v) {
        for (var part : NOT_ALPHANUMERIC.split(v)) {
            if (part.length() >= 20 && part.chars().anyMatch(Character::isLetter) && part.chars().anyMatch(Character::isDigit)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the redactor masks a run in {@code text} that {@link #find} leaves only because it is one word with no
     * digit, as a password of plain words is: such a run may be a value JClaw does not replace, so a check names its
     * file. It must end its line, as a value written out does, since a label in prose runs on into more words
     * ({@code secret: using it}); a reference, a placeholder and code are none, and so is a label that repeats its
     * own name, as {@code "password": "Password"} does in a file of a page's labels; an element's text ends where its
     * tags do. Positions in {@code ignore} are never read.
     */
    static boolean leavesAWord(String text, @Nullable Span ignore, boolean xml) {
        for (var span : maskedSpans(text, xml)) {
            if (!span.exact() || ignore != null && span.start() < ignore.end() && span.end() > ignore.start()) continue;
            var raw = text.substring(span.start(), span.end());
            var v = stripEdges(raw);
            int lineEnd = text.indexOf('\n', span.end());
            var rest = text.substring(span.end(), lineEnd < 0 ? text.length() : lineEnd);
            var beside = beside(text, span);
            boolean bounded = span.bounded();
            if (!holdsNothing(v, bounded) && !isAValue(raw, beside, bounded) && IDENTIFIER.matcher(v).matches()
                    && !CODE.matcher(v).find() && (bounded || LINE_END.matcher(rest).matches())
                    && !SkillValueFiles.name(v).equals(beside)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a value a values file gives is one, rather than a reference, a placeholder or a run such as xxxx. */
    static boolean holdsAValue(String raw) {
        return !holdsNothing(stripEdges(raw), false);
    }

    private static String stripEdges(String raw) {
        return TRAILING_EDGE.matcher(LEADING_EDGE.matcher(raw.strip()).replaceAll("")).replaceAll("");
    }

    /** A reference to a value, a placeholder for one, or a run such as {@code xxxx} that no value is. */
    private static boolean holdsNothing(String v, boolean bounded) {
        var placeholder = bounded ? PLACEHOLDER_IN_ELEMENT : PLACEHOLDER;
        return v.isEmpty() || REFERENCE.matcher(v).matches() || placeholder.matcher(v).find()
                || v.chars().distinct().count() <= 2;
    }

    /**
     * The name written just before the value, as {@code SLACK_BOT_TOKEN=} or {@code "api_key": "} give it, past the
     * quotes, the separator and an auth scheme; null when there is none, it names only a header, or it is itself a
     * value, as a token written where a dict's key goes is: a name reaches SKILL.md.
     */
    static @Nullable String besideName(String text, int start) {
        int i = start;
        int lineStart = text.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
        var before = text.substring(Math.max(lineStart, start - 160), i);
        var trimmed = before.replaceFirst("(?i)(?:bearer|basic|token|digest)\\s++$", "")
                .replaceFirst("[\\s\"'`:=\\\\]++$", "");
        var m = BESIDE.matcher(trimmed);
        if (!m.find() || SkillValueFiles.keyHoldsAValue(m.group(1))) return null;
        var name = SkillValueFiles.name(m.group(1).replaceFirst("^-++", ""));
        return name.isEmpty() || NO_NAME.contains(name) ? null : name;
    }

    /** The name a value's shape gives it, {@code xoxb-…} giving SLACK_TOKEN; a URL's password is PASSWORD. */
    static @Nullable String shapeName(String text, int start, String value) {
        var v = value.strip();
        for (var shape : SHAPES) {
            if (shape.pattern().matcher(v).matches()) return shape.name();
        }
        if (start > 3 && text.lastIndexOf("://", start) > text.lastIndexOf('\n', start) && text.startsWith("@", start + value.length())) {
            return "PASSWORD";
        }
        return null;
    }

    private static int lineOf(String text, int at) {
        int line = 1;
        for (int i = 0; i < at; i++) {
            if (text.charAt(i) == '\n') line++;
        }
        return line;
    }

    /** {@code text} with each found key replaced by {@code $NAME}, {@code names} holding each one's name in order. */
    static String replace(String text, List<Found> found, List<String> names) {
        var out = new StringBuilder(text.length());
        int at = 0;
        for (int i = 0; i < found.size(); i++) {
            var f = found.get(i);
            out.append(text, at, f.start()).append('$').append(names.get(i));
            at = f.end();
        }
        return out.append(text, at, text.length()).toString();
    }
}
