package services;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import utils.SecretRedactor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Where the keys in a skill's text file are, for the vault converter (JF-410), which replaces each one in a document or
 * script by its {@code $NAME}: the runs {@link SecretRedactor#redact} masks, an armored PGP private key, which it
 * misses, and an XML value an element's name, an attribute or a plist's key names for a credential, less those that
 * hold no value (a {@code $NAME} reference, a placeholder such as {@code <your-api-key>}, or code that reads one, such
 * as {@code os.environ["X"]}), each with the name written beside it and the name its shape suggests. The redactor is
 * built to over-mask a log, so this is what keeps a document's examples and a script's own variables from being read
 * as keys. Each reader takes the {@link Source} the text comes from, which decides how an element's text reads.
 */
final class SkillKeyFinder {

    private SkillKeyFinder() {}

    /**
     * What a text is, for an element's text: in an XML file all of it is the value, whatever its words; elsewhere a
     * value is one word, since a document's element describes the value in several, a script's tags sit in string
     * literals with its code between them, and in a data file not known as XML several words may be either.
     */
    enum Source {
        XML,
        /** A script, whose element text starting or ending with a quote is its code between two literals. */
        CODE,
        /** SKILL.md, Markdown and other prose. */
        DOCUMENT,
        /**
         * Any other file, as a template, a SOAP request with no prolog or an XML translation is: several words there
         * get a check.
         */
        DATA,
        /**
         * A file of {@code [section]}s, as an INI file or an Ansible inventory is, read as {@link #DATA} but for the
         * values an inventory's host line sets, which end where Ansible's split of the line ends them.
         */
        OPTIONS
    }

    /** A key at {@code [start, end)} of the text, on line {@code line} (1-based). */
    record Found(int start, int end, String value, @Nullable String beside, @Nullable String shape, int line) {}

    private static final String MASK = SecretRedactor.MASK;
    /** What a key is named when neither the name beside it nor its shape names it. */
    static final String UNNAMED = "SECRET";
    private static final String SHELL_VARIABLE = "\\$\\{?[A-Za-z_]\\w*+}?";
    private static final String MSBUILD_PROPERTY = "\\$\\([A-Za-z_][\\w.]*+\\)?+";
    private static final String WINDOWS_VARIABLE = "%[A-Za-z_]\\w*+%";
    private static final String POWERSHELL_VARIABLE = "\\$env:[A-Za-z_]\\w*+";
    private static final String OPENSSL_VARIABLE = "\\$ENV::[A-Za-z_]\\w*+";
    private static final String TEMPLATE_FIELD = "\\{\\{.*}}|\\{[^{}]*}";
    private static final String BRACKETED_PLACEHOLDER = "<[^<>]*>|\\[[^\\[\\]]*]";
    private static final String FORMAT_SPECIFIER = "%(?:\\d++\\$)?+[-+ 0#]*+\\d*+(?:\\.\\d++)?+[A-Za-z]";
    private static final String DRIVE = "[A-Za-z]:";
    private static final String FOLDERS_AND_FILE = "(?:[\\w.~-]*+[/\\\\])++[\\w.-]++";
    /**
     * Where a value goes rather than a value: a variable, MSBuild's {@code $(DbPassword)}, whose closing parenthesis
     * {@link #stripEdges} cuts, a template's field, a format specifier such as {@code %1$s} or {@code %-12s}, or a
     * placeholder in brackets.
     */
    private static final Pattern REFERENCE = Pattern.compile(SHELL_VARIABLE + "|" + MSBUILD_PROPERTY + "|"
            + WINDOWS_VARIABLE + "|" + POWERSHELL_VARIABLE + "|" + TEMPLATE_FIELD + "|" + BRACKETED_PLACEHOLDER + "|"
            + FORMAT_SPECIFIER);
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
    private static final String TAG_NAME = "((?:[A-Za-z_][\\w.-]{0,63}+:)?+([A-Za-z_][\\w.-]{0,127}+))";
    private static final String TAG_ESCAPED_DOUBLE = "\\\\\"(?:[^\"\\\\<]|\\\\[^\"<])*+\\\\\"";
    private static final String TAG_ESCAPED_SINGLE = "\\\\'(?:[^'\\\\<]|\\\\[^'<])*+\\\\'";
    private static final String TAG_BACKTICK_QUOTED = "`\"(?:[^\"`<]|`[^\"<])*+`\"";
    private static final String TAG_VALUE = "\"[^\"<]*+\"|'[^'<]*+'|" + TAG_ESCAPED_DOUBLE + "|" + TAG_ESCAPED_SINGLE
            + "|" + TAG_BACKTICK_QUOTED;
    /**
     * An XML element's start tag, as Maven's {@code <password>} is: the redactor masks a value only after a name and a
     * colon or an equals sign, so it masks no element's text. A namespace's prefix is not the name. XML allows a
     * {@code >} in a quoted attribute's value, as a generated password may hold one, so the tag runs past it, in the
     * escaped quotes {@link #ATTRIBUTE} reads too; a quote no {@code =} opens, as an unquoted {@code realm=Bob's} has,
     * is a character of the tag.
     */
    private static final Pattern START_TAG = Pattern.compile(
            "<" + TAG_NAME + "(\\s(?:[^<>\"'=]++|=\\s*+(?:" + TAG_VALUE + ")|[=\"'])*+)?+>");
    private static final String ESCAPED_DOUBLE_TEXT = "(?:[^\"\\\\]|\\\\[^\"])*+";
    private static final String ESCAPED_SINGLE_TEXT = "(?:[^'\\\\]|\\\\[^'])*+";
    private static final String BACKTICK_QUOTED_TEXT = "(?:[^\"`]|`[^\"])*+";
    /**
     * An attribute, its value in quotes or in the escaped quotes of a script's string, as Java's {@code \"} and
     * PowerShell's {@code `"} are; there any other escape, as a backslash's {@code \\}, is part of the value. A quote
     * written twice, as a C# verbatim string escapes one, is not read (JF-1334): XML's {@code key=""} is an empty
     * value.
     */
    private static final Pattern ATTRIBUTE = Pattern.compile("([A-Za-z_][\\w.:-]{0,127}+)\\s*+=\\s*+(?:\"([^\"]*+)\""
            + "|'([^']*+)'|\\\\\"(" + ESCAPED_DOUBLE_TEXT + ")\\\\\"|\\\\'(" + ESCAPED_SINGLE_TEXT + ")\\\\'|`\"("
            + BACKTICK_QUOTED_TEXT + ")`\")");
    private static final String KEY = "key";
    private static final String NAME = "name";
    private static final String VALUE = "value";
    /**
     * The elements whose text a {@code name} attribute names as a value, not a label: a {@code <property>}, as
     * Hibernate's and Log4j's are, and Jetty's {@code <Set>}, {@code <Arg>} and {@code <Put>}.
     */
    private static final Set<String> VALUE_ELEMENTS = Set.of("property", "set", "arg", "put");
    /** A web form's controls, whose value is mostly a button's label, as a reset_password button's Reset is. */
    private static final Set<String> FORM_CONTROLS = Set.of("input", "button");
    private static final String PLIST_KEY = "key";
    /** A number or a date holds no secret, and another vocabulary's {@code <key>} names a {@code <description>}. */
    private static final Set<String> PLIST_VALUES = Set.of("string", "data");
    /**
     * A plist key that is a name. A strings file keys each translation by its source text, as
     * {@code Enter your password}, so the value after any other key is a label.
     */
    private static final Pattern PLIST_KEY_NAME = Pattern.compile("[A-Za-z_][\\w.:-]{0,127}+");
    private static final String RESOURCE_TYPES_A_TO_I = "anim|animator|array|attr|bool|color|dimen|drawable|font|fraction"
            + "|id|integer";
    private static final String RESOURCE_TYPES_L_TO_X = "layout|menu|mipmap|plurals|raw|string|style|xml";
    /**
     * An Android resource reference, as a manifest's {@code @string/google_maps_key} or
     * {@code @android:string/untitled} gives one: it names where a value is.
     */
    private static final Pattern RESOURCE_REFERENCE = Pattern.compile("@(?:[A-Za-z_][\\w.]*+:)?+(?:"
            + RESOURCE_TYPES_A_TO_I + "|" + RESOURCE_TYPES_L_TO_X + ")/[A-Za-z_][\\w.]*+");
    private static final String QUOTES = "\"'`";
    /** A script's code between the literals holding its tags, as {@code '+token+'} and PHP's {@code ".$pass."} are. */
    private static final Pattern CONCATENATION = Pattern.compile("(?s)[\"'`]\\s*+[+.&].*[+.&]\\s*+[\"'`]");
    /**
     * A file path, from the root, the current folder, a drive or a variable, as an OpenSSL config's
     * {@code $dir/private/ca.key.pem}, {@code ${dir}/…}, {@code $ENV::HOME/…}, {@code %CA_HOME%\…} or
     * {@code /root/ca/private/ca.key.pem} is.
     */
    private static final Pattern PATH = Pattern.compile("(?:" + SHELL_VARIABLE + "|" + OPENSSL_VARIABLE + "|"
            + WINDOWS_VARIABLE + "|" + DRIVE + ")?" + FOLDERS_AND_FILE);
    private static final Pattern KEY_EXTENSION =
            Pattern.compile("(?i)\\.(?:pem|key|crt|cer|der|p12|pfx|jks|keystore|p8|pk8|ppk)$");
    private static final Pattern SSH_FOLDER = Pattern.compile("(?i)(?:^|[/\\\\])\\.ssh[/\\\\]");
    private static final Pattern SSH_KEY_NAME =
            Pattern.compile("(?i)(?:^|[/\\\\])id_(?:rsa|dsa|ecdsa|ed25519)(?:_sk)?+$");
    private static final String COMMENT_START = "<!--";
    private static final String COMMENT_END = "-->";
    private static final String INSTRUCTION_START = "<?";
    private static final String INSTRUCTION_END = "?>";
    private static final String CDATA_START = "<![CDATA[";
    private static final String CDATA_END = "]]>";
    /** A corpus's element for a word of its text, and a key's in an API's response: only a key's shape tells them apart. */
    private static final String BARE_TOKEN = "token";
    /** Words before TOKEN in the name of a page's cursor: nextToken, NextContinuationToken, syncToken. */
    private static final Set<String> CURSOR_WORDS = Set.of("NEXT", "PREV", "PREVIOUS", "PAGE", "CONTINUATION", "CURSOR",
            "SYNC", "RESUMPTION");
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
    private static final String PGP_PRIVATE_KEY_BEGIN = "-----BEGIN PGP PRIVATE KEY BLOCK-----";
    /** The end of an armor line the body must still follow, so never the end of the input. */
    private static final String ARMOR_LINE_BREAK = "[ \\t]*+\\r?\\n";
    private static final String ARMOR_LINE_END = "[ \\t]*+(?:\\r?\\n|\\z)";
    private static final String ARMOR_HEADER = "[ \\t]*+[A-Za-z][A-Za-z0-9-]*+:[^\\r\\n]*+" + ARMOR_LINE_BREAK;
    private static final String ARMOR_BODY_LINE = "[ \\t]*+[A-Za-z0-9+/]++={0,2}+" + ARMOR_LINE_END;
    private static final String ARMOR_CHECKSUM = "[ \\t]*+=[A-Za-z0-9+/]{4}" + ARMOR_LINE_END;
    /**
     * GnuPG's armored private key (RFC 4880 6.2), which the redactor's private-key shape misses, as it needs
     * {@code PRIVATE KEY-----}: armor headers, a blank line, radix-64 lines and a checksum, each line maybe indented, as
     * in a YAML block. The END line is optional, as the redactor's is for a PEM key, so a block cut short still counts.
     */
    private static final Pattern PGP_PRIVATE_KEY = Pattern.compile(PGP_PRIVATE_KEY_BEGIN + ARMOR_LINE_BREAK + "(?:"
            + ARMOR_HEADER + ")*+(?:" + ARMOR_LINE_BREAK + ")?+(?<body>(?:" + ARMOR_BODY_LINE + ")++)(?:" + ARMOR_CHECKSUM
            + ")?+(?:[ \\t]*+-----END PGP PRIVATE KEY BLOCK-----)?+");
    /**
     * One of GnuPG's armor lines: a body shorter, as {@code xxxx} is, is a placeholder, as is one or two characters
     * repeated.
     */
    private static final int MIN_ARMOR_BODY = 64;

    private static final List<Shape> SHAPES = List.of(
            new Shape(Pattern.compile("sk-ant-[A-Za-z0-9_-]{20,}+"), "ANTHROPIC_API_KEY"),
            new Shape(Pattern.compile("sk-[A-Za-z0-9_-]{20,}+"), "OPENAI_API_KEY"),
            new Shape(Pattern.compile("gh[pousr]_[A-Za-z0-9]{20,}+"), "GITHUB_TOKEN"),
            new Shape(Pattern.compile("xox[abprs]-[A-Za-z0-9-]{10,}+"), "SLACK_TOKEN"),
            new Shape(Pattern.compile("AKIA[0-9A-Z]{16}"), "AWS_ACCESS_KEY_ID"),
            new Shape(Pattern.compile("eyJ[A-Za-z0-9_-]{8,}+\\.[A-Za-z0-9_-]{8,}+\\.[A-Za-z0-9_-]{8,}+"), "JWT"),
            new Shape(Pattern.compile("\\d{8,10}:[A-Za-z0-9_-]{35}"), "TELEGRAM_BOT_TOKEN"),
            new Shape(Pattern.compile(Pattern.quote(PGP_PRIVATE_KEY_BEGIN) + "[\\s\\S]*"), "PGP_PRIVATE_KEY"),
            new Shape(Pattern.compile("-----BEGIN [A-Z ]{0,40}PRIVATE KEY-----[\\s\\S]*"), "PRIVATE_KEY"));

    private record Shape(Pattern pattern, String name) {}

    /** The keys in {@code text}, in order; empty when it holds none. Positions in {@code ignore} are never reported. */
    static List<Found> find(String text, @Nullable Span ignore, Source source) {
        var masked = withWebhooks(text, maskedSpans(text, source));
        var armored = pgpPrivateKeys(text).stream().map(k -> namedByItsElement(k, masked)).toList();
        var spans = withArmoredKeys(masked, armored);
        if (spans.isEmpty()) return List.of();
        var armoredKeys = Set.copyOf(armored);
        var lines = new Lines(text);
        var out = new ArrayList<Found>();
        for (var span : spans) {
            if (span.phrase() || ignore != null && span.start() < ignore.end() && span.end() > ignore.start()) continue;
            var value = valueOf(text, span);
            var beside = beside(text, span);
            // An armored body is radix-64, so a placeholder word isAValue looks for, as "your", can be a run in the key.
            if (span.exact() && !armoredKeys.contains(span) && !isAValue(value, beside, span.bounded())) continue;
            var raw = text.substring(span.start(), span.end());
            out.add(new Found(span.start(), span.end(), value, beside, shapeName(text, span.start(), raw, lines),
                    lines.lineOf(span.start())));
        }
        return out;
    }

    /**
     * A text's line breaks and {@code ://} separators, found once: reading back from each value to them took time
     * quadratic in the values a file holds (JF-795).
     */
    private static final class Lines {
        private final int[] breaks;
        private final int[] schemes;

        Lines(String text) {
            breaks = positions(text, "\n");
            schemes = positions(text, "://");
        }

        private static int[] positions(String text, String of) {
            return IntStream.iterate(text.indexOf(of), i -> i >= 0, i -> text.indexOf(of, i + 1)).toArray();
        }

        /** The 1-based line the position {@code at} is on. */
        int lineOf(int at) {
            return 1 + below(breaks, at);
        }

        /** The last line break at or before {@code at}, or -1, as {@code text.lastIndexOf('\n', at)} gives it. */
        int lastBreak(int at) {
            return lastAtOrBefore(breaks, at);
        }

        /** The first line break at or after {@code at}, or -1, as {@code text.indexOf('\n', at)} gives it. */
        int nextBreak(int at) {
            int i = below(breaks, at);
            return i < breaks.length ? breaks[i] : -1;
        }

        /** The last {@code ://} starting at or before {@code at}, or -1, as {@code text.lastIndexOf("://", at)} gives it. */
        int lastScheme(int at) {
            return lastAtOrBefore(schemes, at);
        }

        private static int below(int[] positions, int at) {
            int i = Arrays.binarySearch(positions, at);
            return i >= 0 ? i : -i - 1;
        }

        private static int lastAtOrBefore(int[] positions, int at) {
            int i = Arrays.binarySearch(positions, at);
            int atOrBefore = i >= 0 ? i + 1 : -i - 1;
            return atOrBefore == 0 ? -1 : positions[atOrBefore - 1];
        }
    }

    /**
     * Whether a range of {@code sorted}, ordered by start and none overlapping another, overlaps {@code [start, end)}.
     * Their ends then ascend too, so only the first to end past {@code start} can be the first to overlap it.
     */
    private static <T> boolean overlapsAny(List<T> sorted, ToIntFunction<T> startOf, ToIntFunction<T> endOf, int start,
                                           int end) {
        int first = firstEndingAfter(sorted, endOf, start);
        return first < sorted.size() && startOf.applyAsInt(sorted.get(first)) < end;
    }

    /** The spans of {@code sorted}, as {@link #overlapsAny} takes them, that overlap {@code [start, end)}, in order. */
    private static List<Span> overlapping(List<Span> sorted, int start, int end) {
        int from = firstEndingAfter(sorted, Span::end, start);
        int to = from;
        while (to < sorted.size() && sorted.get(to).start() < end) to++;
        return sorted.subList(from, to);
    }

    private static <T> int firstEndingAfter(List<T> sorted, ToIntFunction<T> endOf, int at) {
        int low = 0;
        int high = sorted.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (endOf.applyAsInt(sorted.get(mid)) > at) high = mid;
            else low = mid + 1;
        }
        return low;
    }

    /** Each armored PGP private key block in {@code text} whose body is no placeholder, less the space after it. */
    private static List<Span> pgpPrivateKeys(String text) {
        if (!text.contains(PGP_PRIVATE_KEY_BEGIN)) return List.of();
        var out = new ArrayList<Span>();
        var m = PGP_PRIVATE_KEY.matcher(text);
        while (m.find()) {
            var body = m.group("body").chars().filter(c -> c != '=' && !Character.isWhitespace(c)).toArray();
            if (body.length < MIN_ARMOR_BODY || Arrays.stream(body).distinct().count() <= 2) continue;
            int end = m.end();
            while (Character.isWhitespace(text.charAt(end - 1))) end--;
            out.add(new Span(m.start(), end));
        }
        return out;
    }

    /** Whether {@code v} holds an armored PGP private key, a value whatever placeholder word its radix-64 spells. */
    static boolean holdsAnArmoredKey(String v) {
        return !pgpPrivateKeys(v).isEmpty();
    }

    /**
     * The armored key {@code k}, named by the XML element or host variable holding it, as {@code <signingKey>} can:
     * {@link #withArmoredKeys} drops that element's run, which carried the name.
     */
    private static Span namedByItsElement(Span k, List<Span> masked) {
        return overlapping(masked, k.start(), k.end()).stream().filter(s -> s.bounded() && s.element() != null)
                .findFirst().map(s -> new Span(k.start(), k.end(), true, true, false, s.element(), null)).orElse(k);
    }

    /** {@code spans} with each armored key taking its whole block, in place of any run the redactor masked in it. */
    private static List<Span> withArmoredKeys(List<Span> spans, List<Span> armored) {
        if (armored.isEmpty()) return spans;
        var out = new ArrayList<>(armored);
        out.addAll(spans.stream().filter(s -> !overlapsAny(armored, Span::start, Span::end, s.start(), s.end())).toList());
        out.sort(Comparator.comparingInt(Span::start));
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
            if (!namesAWebhook(besideName(text, start)) || !carriesAToken(text.substring(start, end))
                    || overlapsAny(masked, Span::start, Span::end, start, end)) {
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
     * whole text, which the element's tags end where the value ends, an attribute's, which its quotes end, or the value
     * an inventory's host line sets for a credential, which Ansible's split of the line ends, {@code element} then
     * being the name the element, the attribute naming it or the variable gives it as a name reaching SKILL.md, or null
     * when it gives none. {@code phrase} when an element's text is several words in a data file not known as XML: no
     * value JClaw replaces, but one a check names. {@code value}: the value an element's text holds when comments,
     * instructions or CDATA sections in it are not part of it, else null.
     */
    record Span(int start, int end, boolean exact, boolean bounded, boolean phrase, @Nullable String element,
                @Nullable String value) {

        Span(int start, int end) {
            this(start, end, true, false, false, null, null);
        }

        Span(int start, int end, boolean exact) {
            this(start, end, exact, false, false, null, null);
        }
    }

    /** The value a span holds: the text it covers, or for an element's text holding markup, the text around it. */
    private static String valueOf(String text, Span span) {
        return span.value() != null ? span.value() : text.substring(span.start(), span.end());
    }

    /**
     * The runs {@link SecretRedactor#redact} replaces, found by lining its output up with {@code text}: each mask
     * stands where the text holds a value, and what lies between two masks is copied unchanged. A text that already
     * holds the mask, or that cannot be lined up, is read as one run per masked line, so a key is never missed. An
     * XML value named for a credential is a run too.
     */
    static List<Span> maskedSpans(String text, Source source) {
        var redacted = SecretRedactor.redact(text);
        List<Span> masked;
        if (redacted.equals(text)) {
            masked = List.of();
        } else {
            var aligned = text.contains(MASK) ? null : align(text, redacted);
            masked = aligned != null ? aligned : maskedLines(text);
            if (source == Source.OPTIONS) masked = withHostVariables(text, masked);
        }
        return withElements(text, masked, source);
    }

    /**
     * {@code masked} with each run that is the whole value a host line's variable named for a credential sets bounded,
     * as the quoted {@code correct horse battery} of {@code web1 ansible_password="correct horse battery"} is: Ansible
     * reads the quotes' whole text as the value, so its words are the value's, not prose the mask ran into. The name
     * must be a credential's, as an element's must, since the redactor also masks the phrase beside
     * {@code password_policy} or {@code vault_token_hint}, which bounded would read as a passphrase.
     */
    private static List<Span> withHostVariables(String text, List<Span> masked) {
        var out = new ArrayList<Span>(masked.size());
        var lines = new Lines(text);
        int lineStart = -1;
        int valuesFrom = 0;
        Map<Integer, SkillValueFiles.HostVariable> variables = null;
        for (var span : masked) {
            int start = lines.lastBreak(Math.max(0, span.start() - 1)) + 1;
            if (start != lineStart) {
                lineStart = start;
                int end = lines.nextBreak(span.start());
                var line = text.substring(start, end < 0 ? text.length() : end);
                int lead = 0;
                while (lead < line.length() && Character.isWhitespace(line.charAt(lead))) lead++;
                valuesFrom = start + lead;
                var onLine = SkillValueFiles.hostVariables(line.strip());
                // By where each value starts, so a line setting thousands is not searched once per value.
                variables = onLine == null ? null : onLine.stream().collect(Collectors.toUnmodifiableMap(
                        SkillValueFiles.HostVariable::start, v -> v, (first, later) -> first));
            }
            var at = !span.exact() || variables == null ? null : variables.get(span.start() - valuesFrom);
            var variable = at != null && valuesFrom + at.end() == span.end() ? at : null;
            out.add(variable != null && namesACredential(variable.name())
                    ? new Span(span.start(), span.end(), true, true, false, nameOf(variable.name()), null)
                    : span);
        }
        return out;
    }

    /**
     * {@code masked} with each XML value named for a credential, as {@link #named} finds one. How the value reads
     * depends on the {@code source}, as {@link #reading} says.
     */
    private static List<Span> withElements(String text, List<Span> masked, Source source) {
        if (text.indexOf('<') < 0) return masked;
        // By start: the spans never overlap and none is empty, so a run overlaps only the one starting before it, if
        // that one ends inside it, and those starting inside it; and a span with the run's range is the only one.
        TreeMap<Integer, Span> taken = null;
        boolean added = false;
        var credential = new HashMap<String, Boolean>();
        var ends = new Ends(text);
        var m = START_TAG.matcher(text);
        while (m.find()) {
            var named = named(text, m, ends, credential);
            if (named == null) continue;
            var run = named.run();
            if (taken == null) {
                taken = masked.stream().collect(Collectors.toMap(Span::start, s -> s, (a, b) -> a, TreeMap::new));
            }
            // An element inside another's text, in a CDATA section or a comment, is part of that value: replace and
            // coversAll walk the spans in order, so none may overlap another. An attribute's value the redactor
            // masks whole, by a key's shape, is the one exception: masked, it would be named by the word before it,
            // the attribute's own "value". It takes the attribute's name instead, whatever its words, since its shape
            // already makes it a key.
            var before = taken.lowerEntry(run.start());
            var after = taken.ceilingKey(run.start());
            boolean overlaps = before != null && before.getValue().end() > run.start()
                    || after != null && after < run.end();
            var same = taken.get(run.start());
            var renamed = named.attribute() && same != null && same.end() == run.end() ? same : null;
            if (overlaps && renamed == null) continue;
            var value = valueOf(text, run);
            var reading = reading(value, source);
            if (renamed == null && (reading == Reading.NONE
                    || (named.label() || named.name().equalsIgnoreCase(BARE_TOKEN)) && !readsAsAKey(value))) {
                continue;
            }
            taken.put(run.start(), new Span(run.start(), run.end(), true, true,
                    reading == Reading.PHRASE && renamed == null, nameOf(named.name()), run.value()));
            added = true;
        }
        return taken == null || !added ? masked : new ArrayList<>(taken.values());
    }

    /**
     * A value an XML start tag names, and the name it gives it. {@code attribute}: the value is a {@code value}
     * attribute's. {@code label}: it is a form control's, the text of an element other than one of
     * {@link #VALUE_ELEMENTS} that a {@code name} attribute names, or the value after a plist key that is no name, a
     * value only when it reads as a key.
     */
    private record Named(String name, Span run, boolean attribute, boolean label) {}

    /**
     * The value the start tag {@code tag} names for a credential; null when it names none or the value is empty. An
     * element named for one, as {@code <password>} and {@code <db.password>} are, holds its text, or with none its
     * {@code value} attribute's, as log4net's {@code <password value="…"/>} does. Otherwise a {@code key} or
     * {@code name} attribute names the {@code value} attribute's text, a {@code name} when the {@code key} beside it
     * names no credential, as Spring's {@code <property name="password" value="…"/>} and .NET's
     * {@code <add key="ApiKey" value="…"/>} do; with no {@code value} attribute a {@code key} names its element's
     * text, as a Properties file's {@code <entry key="db.password">} does, and a {@code name} a {@code <property>}'s,
     * as Hibernate's does, or Jetty's {@code <Set>}'s, {@code <Arg>}'s or {@code <Put>}'s. Any other element's name,
     * XAML's {@code x:Key} among them, names a resource whose text is mostly a label, as Android's
     * {@code <string name="prompt_password">Password</string>} is, though it may hold a key, as
     * {@code <string name="maps_api_key">} can. A plist's {@code <key>} names the value after it, as
     * {@link #plistValue} reads it.
     */
    private static @Nullable Named named(String text, Matcher tag, Ends ends, Map<String, Boolean> credential) {
        var local = tag.group(2);
        var attributes = tag.group(3) == null ? Map.<String, Span>of() : attributes(text, tag);
        var value = attributes.get(VALUE);
        if (isCredential(local, credential)) {
            var run = elementText(text, tag.end(), tag.group(1), ends);
            if (run != null) return new Named(local, run, false, false);
            return value == null ? null : attributeValue(text, value, local, false);
        }
        var byKey = credentialName(text, attributes.get(KEY), credential);
        var name = byKey != null ? byKey : credentialName(text, attributes.get(NAME), credential);
        if (name == null) return plistValue(text, tag, ends, credential);
        if (value != null) {
            return attributeValue(text, value, name, FORM_CONTROLS.contains(local.toLowerCase(Locale.ROOT)));
        }
        var run = elementText(text, tag.end(), tag.group(1), ends);
        if (run == null) return null;
        return new Named(name, run, false, byKey == null && !VALUE_ELEMENTS.contains(local.toLowerCase(Locale.ROOT)));
    }

    /**
     * The value the start tag {@code key}, when it is a plist's {@code <key>}, names for a credential, as
     * {@code <key>apiToken</key>} does: the text of the {@code <string>} or {@code <data>} element right after it,
     * space and comments aside, a label when the key is no name. Null when the key names none, or no such element
     * follows it, as a flag's {@code <true/>} does, so the next key's value is never read as this one's.
     */
    private static @Nullable Named plistValue(String text, Matcher key, Ends ends, Map<String, Boolean> credential) {
        if (!key.group(1).equals(PLIST_KEY)) return null;
        var keyElement = element(text, key.end(), PLIST_KEY, ends);
        if (keyElement == null) return null;
        var name = valueOf(text, keyElement.run()).strip();
        if (!isCredential(name, credential)) return null;
        int at = skipSpaceAndMarkup(text, keyElement.past(), ends);
        if (at < 0) return null;
        var tag = START_TAG.matcher(text).region(at, text.length());
        if (!tag.lookingAt() || !PLIST_VALUES.contains(tag.group(1))) return null;
        var run = elementText(text, tag.end(), tag.group(1), ends);
        return run == null ? null : new Named(name, run, false, !PLIST_KEY_NAME.matcher(name).matches());
    }

    private static @Nullable String credentialName(String text, @Nullable Span naming,
                                                   Map<String, Boolean> credential) {
        if (naming == null) return null;
        var name = text.substring(naming.start(), naming.end()).strip();
        return isCredential(name, credential) ? name : null;
    }

    private static @Nullable Named attributeValue(String text, Span value, String name, boolean label) {
        int start = value.start();
        int end = value.end();
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) end--;
        while (start < end && Character.isWhitespace(text.charAt(start))) start++;
        return start == end ? null : new Named(name, new Span(start, end), true, label);
    }

    private static boolean isCredential(String name, Map<String, Boolean> credential) {
        return Boolean.TRUE.equals(credential.computeIfAbsent(name, SkillKeyFinder::namesACredential));
    }

    /**
     * Where the value of the {@code tag}'s first {@code key}, {@code name} and {@code value} attribute is, by name. A
     * namespace's prefix is not the name, as Android's {@code android:name} and {@code android:value} write them, but a
     * prefixed {@code key}, as XAML's {@code x:Key}, names a resource, not a Properties entry, so it counts as a
     * {@code name}.
     */
    private static Map<String, Span> attributes(String text, Matcher tag) {
        var out = new HashMap<String, Span>();
        var a = ATTRIBUTE.matcher(text).region(tag.start(3), tag.end(3));
        while (a.find()) {
            var qualified = a.group(1);
            int colon = qualified.lastIndexOf(':');
            var local = qualified.substring(colon + 1).toLowerCase(Locale.ROOT);
            var attribute = colon >= 0 && local.equals(KEY) ? NAME : local;
            int group = IntStream.rangeClosed(2, a.groupCount()).filter(g -> a.start(g) >= 0).findFirst().orElseThrow();
            if (attribute.equals(KEY) || attribute.equals(NAME) || attribute.equals(VALUE)) {
                out.putIfAbsent(attribute, new Span(a.start(group), a.end(group)));
            }
        }
        return out;
    }

    /** The name an XML name or a variable called {@code local} gives its value in SKILL.md; null when it gives none. */
    private static @Nullable String nameOf(String local) {
        var name = SkillValueFiles.name(local);
        return name.isEmpty() || NO_NAME.contains(name) ? null : name;
    }

    /**
     * Whether a bare {@code <token>}'s text, or a label's, reads as a key: one word holding a digit or a key's shape,
     * since a corpus's {@code <token>} holds a word of its text, as {@code New York}, {@code don't} or {@code said}.
     */
    private static boolean readsAsAKey(String v) {
        return v.chars().noneMatch(Character::isWhitespace)
                && (v.chars().anyMatch(Character::isDigit) || !SecretRedactor.redactShapes(v).equals(v));
    }

    /** What an element's text is: a value, several words a check names, or nothing JClaw reads. */
    private enum Reading { VALUE, PHRASE, NONE }

    /**
     * How an element's text {@code run} reads in a text from {@code source}: in an XML file as a value whatever its
     * words; elsewhere as one only when it is one word, which in a script has no quote at either end and in any other
     * file is not a script's concatenation shown there. Several words in a data file are a phrase.
     */
    private static Reading reading(String run, Source source) {
        boolean oneWord = run.chars().noneMatch(Character::isWhitespace);
        return switch (source) {
            case XML -> Reading.VALUE;
            case CODE -> oneWord && QUOTES.indexOf(run.charAt(0)) < 0
                    && QUOTES.indexOf(run.charAt(run.length() - 1)) < 0 ? Reading.VALUE : Reading.NONE;
            case DOCUMENT -> oneWord && !CONCATENATION.matcher(run).matches() ? Reading.VALUE : Reading.NONE;
            case DATA, OPTIONS -> {
                if (CONCATENATION.matcher(run).matches()) yield Reading.NONE;
                yield oneWord ? Reading.VALUE : Reading.PHRASE;
            }
        };
    }

    /**
     * The text of the element {@code qname} whose start tag ends at {@code at}, less the space, comments and
     * processing instructions around it and unwrapped when it is one CDATA section; null when it is empty, holds
     * another element or is not closed. Plain text runs to the next {@code <} that opens no comment, instruction or
     * CDATA section, since a {@code >} in it is a character of the value; markup inside it is kept in the run, which
     * the value surrounds, and the span's value is the text without it.
     */
    private static @Nullable Span elementText(String text, int at, String qname, Ends ends) {
        var element = element(text, at, qname, ends);
        return element == null ? null : element.run();
    }

    /** An element's text, as {@link #elementText} reads it, and where its end tag ends. */
    private record Element(Span run, int past) {}

    private static @Nullable Element element(String text, int at, String qname, Ends ends) {
        int start = skipSpaceAndMarkup(text, at, ends);
        if (start < 0) return null;
        var body = bodyFrom(text, start, ends);
        if (body == null) return null;
        int end = body.end();
        int close = body.close();
        if (!text.startsWith("</" + qname, close)) return null;
        int gt = skipSpace(text, close + 2 + qname.length());
        if (gt >= text.length() || text.charAt(gt) != '>') return null;
        boolean unwrapped = body.sections() == 1 && !body.plain();
        if (unwrapped) {
            start += CDATA_START.length();
            end -= CDATA_END.length();
        }
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) end--;
        while (start < end && Character.isWhitespace(text.charAt(start))) start++;
        if (start == end) return null;
        // Unwrapped, the text is a CDATA section's, whose < is a character; otherwise each < in it opens markup.
        var run = text.substring(start, end);
        var value = unwrapped || run.indexOf('<') < 0 ? null : withoutMarkup(run);
        if (value != null && value.isBlank()) return null;
        return new Element(new Span(start, end, true, false, false, null, value), gt + 1);
    }

    /**
     * An element's text from where it starts: {@code end} past its last plain text or CDATA section, {@code close} at
     * the {@code <} after it that opens no comment, instruction or CDATA section, how many CDATA sections it holds,
     * and whether it holds plain text.
     */
    private record Body(int end, int close, int sections, boolean plain) {}

    /**
     * The element text from {@code start}; null when no {@code <} ends it, or a comment, instruction or CDATA section
     * in it never closes.
     */
    private static @Nullable Body bodyFrom(String text, int start, Ends ends) {
        int end = start;
        int close = start;
        int sections = 0;
        boolean plain = false;
        while (true) {
            int lt = text.indexOf('<', close);
            if (lt < 0) return null;
            if (!text.substring(close, lt).isBlank()) {
                end = lt;
                plain = true;
            }
            if (text.startsWith(CDATA_START, lt)) {
                int cdataEnd = ends.of(CDATA_END, lt + CDATA_START.length());
                if (cdataEnd < 0) return null;
                close = cdataEnd + CDATA_END.length();
                end = close;
                sections++;
                continue;
            }
            int past = pastMarkup(text, lt, ends);
            if (past < 0) return null;
            if (past == lt) return new Body(end, lt, sections, plain);
            close = past;
        }
    }

    /** {@code run} without its comments and instructions, each CDATA section's text unwrapped; each one closes in it. */
    private static String withoutMarkup(String run) {
        var out = new StringBuilder(run.length());
        int i = 0;
        while (i < run.length()) {
            if (run.startsWith(CDATA_START, i)) {
                int e = run.indexOf(CDATA_END, i + CDATA_START.length());
                if (e < 0) break;
                out.append(run, i + CDATA_START.length(), e);
                i = e + CDATA_END.length();
            } else if (run.startsWith(COMMENT_START, i) || run.startsWith(INSTRUCTION_START, i)) {
                boolean comment = run.startsWith(COMMENT_START, i);
                var marker = comment ? COMMENT_END : INSTRUCTION_END;
                int e = run.indexOf(marker, i + (comment ? COMMENT_START : INSTRUCTION_START).length());
                if (e < 0) break;
                i = e + marker.length();
            } else {
                out.append(run.charAt(i++));
            }
        }
        return out.toString();
    }

    /** Past the space, comments and processing instructions from {@code at}; -1 when one of them never closes. */
    private static int skipSpaceAndMarkup(String text, int at, Ends ends) {
        int i = skipSpace(text, at);
        while (true) {
            int past = pastMarkup(text, i, ends);
            if (past <= i) return past;
            i = skipSpace(text, past);
        }
    }

    /**
     * Past the comment or processing instruction at {@code at}; {@code at} when none starts there, -1 when it never
     * closes.
     */
    private static int pastMarkup(String text, int at, Ends ends) {
        String endMarker;
        int from;
        if (text.startsWith(COMMENT_START, at)) {
            endMarker = COMMENT_END;
            from = at + COMMENT_START.length();
        } else if (text.startsWith(INSTRUCTION_START, at)) {
            endMarker = INSTRUCTION_END;
            from = at + INSTRUCTION_START.length();
        } else {
            return at;
        }
        int end = ends.of(endMarker, from);
        return end < 0 ? -1 : end + endMarker.length();
    }

    /**
     * The first {@code ]]>}, {@code -->} or {@code ?>} at or after a position, each remembered with the position it
     * was asked from: a later ask from between that position and its find is answered without a search, so a file of
     * sections that never close is read once per marker, not once per element.
     */
    private static final class Ends {
        private final String text;
        private final Map<String, int[]> asked = new HashMap<>();

        Ends(String text) {
            this.text = text;
        }

        int of(String marker, int at) {
            var last = asked.get(marker);
            if (last != null && last[0] <= at && (last[1] < 0 || at <= last[1])) return last[1];
            int found = text.indexOf(marker, at);
            asked.put(marker, new int[]{at, found});
            return found;
        }
    }

    private static int skipSpace(String text, int at) {
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
        return at;
    }

    /**
     * Whether a name an element or an attribute gives says its value is a credential: the redactor masks a value
     * written beside the name and leaves the name, as for password and api_key but not key or maxTokens, the name is
     * not itself a value, and its last word is a credential's, since passwordMaxAge and tokenUri only say something
     * about one. A page's cursor, as S3's NextContinuationToken or nextToken is, names where a listing goes on: the
     * redactor drops only a page token, by the word before it.
     */
    private static boolean namesACredential(String name) {
        var words = SkillValueFiles.name(name).split("_");
        var last = words[words.length - 1];
        if (last.equals("TOKEN") && Arrays.stream(words, 0, words.length - 1).anyMatch(CURSOR_WORDS::contains)) {
            return false;
        }
        return SkillSecrets.looksLikeCredential(last) && !SkillValueFiles.keyHoldsAValue(name)
                && SecretRedactor.redact(name + "=x1").equals(name + "=" + MASK);
    }

    /** The name a run is a value of: its element's or attribute's, for an XML value, else the one written before it. */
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
    static boolean flagsAValue(String text, Source source) {
        for (var span : maskedSpans(text, source)) {
            if (span.phrase()) continue;
            if (!holdsNothing(stripEdges(valueOf(text, span)), span.bounded())) return true;
        }
        return false;
    }

    /**
     * Whether a masked run holds a value rather than a reference to one, a placeholder, code, or what a spec or a
     * config of endpoints names beside a key's name: a URL, a header's name, or a JSON or YAML structure. A run with a
     * key's shape is a value unless it is plainly a placeholder, and so is a URL whose name {@code beside} it says it
     * is a credential, as a webhook's does when the URL carries a token. A run starting with a brace or a bracket is
     * structure only when it parses as such, since a password can start with one. {@code bounded}: the run is an XML
     * element's or attribute's whole text, or the whole value a host line's variable sets.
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
        // element text ends where its tags do, and a host line's quoted value at its quote, so there a passphrase of
        // several words is one.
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
     * a reference or a label repeating its own name ({@code "password": "Password"}) holds none. A value one of
     * {@code found} covers is not read, since JClaw replaces it.
     */
    static boolean flagsACredential(String text, Source source, List<Found> found) {
        for (var span : maskedSpans(text, source)) {
            if (overlapsAny(found, Found::start, Found::end, span.start(), span.end())) continue;
            var v = stripEdges(valueOf(text, span));
            var beside = beside(text, span);
            if (span.phrase() || holdsNothing(v, span.bounded()) || beside == null
                    || SkillValueFiles.name(v).equals(beside)) {
                continue;
            }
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
     * tags do, and a data file's element of several words is named too, as is an element's value {@link #find} leaves
     * for any other reason, as {@code Pa(ss)w0rd} or Spring's {@code #{vault.pw}}: it may be an expression, which a
     * rewrite would break. Positions in {@code ignore} are never read.
     */
    static boolean leavesAWord(String text, @Nullable Span ignore, Source source) {
        var masked = maskedSpans(text, source);
        if (masked.isEmpty()) return false;
        var lines = new Lines(text);
        for (var span : masked) {
            if (!span.exact() || ignore != null && span.start() < ignore.end() && span.end() > ignore.start()) continue;
            var raw = valueOf(text, span);
            var v = stripEdges(raw);
            if (span.phrase()) {
                if (!holdsNothing(v, true) && !CODE.matcher(v).find()) return true;
                continue;
            }
            var beside = beside(text, span);
            boolean bounded = span.bounded();
            if (holdsNothing(v, bounded) || isAValue(raw, beside, bounded) || SkillValueFiles.name(v).equals(beside)) {
                continue;
            }
            if (bounded || IDENTIFIER.matcher(v).matches() && !CODE.matcher(v).find()
                    && endsItsLine(text, span.end(), lines)) {
                return true;
            }
        }
        return false;
    }

    /** Whether only {@link #LINE_END}'s quotes, brackets and stops follow {@code at} on its line. */
    private static boolean endsItsLine(String text, int at, Lines lines) {
        int lineEnd = lines.nextBreak(at);
        return LINE_END.matcher(text).region(at, lineEnd < 0 ? text.length() : lineEnd).matches();
    }

    /** Whether a value a values file gives is one, rather than a reference, a placeholder or a run such as xxxx. */
    static boolean holdsAValue(String raw) {
        return !holdsNothing(stripEdges(raw), false);
    }

    private static String stripEdges(String raw) {
        return TRAILING_EDGE.matcher(LEADING_EDGE.matcher(raw.strip()).replaceAll("")).replaceAll("");
    }

    /**
     * A reference to a value, a path to a key's file, a placeholder for one, or a run such as {@code xxxx} that no
     * value is. A {@code bounded} value, as an XML value is, may also be an Android resource reference.
     */
    private static boolean holdsNothing(String v, boolean bounded) {
        var placeholder = bounded ? PLACEHOLDER_IN_ELEMENT : PLACEHOLDER;
        return v.isEmpty() || REFERENCE.matcher(v).matches() || bounded && RESOURCE_REFERENCE.matcher(v).matches()
                || namesKeyFile(v) && PATH.matcher(v).matches()
                || placeholder.matcher(v).find() || v.chars().distinct().count() <= 2;
    }

    /**
     * A key's or a certificate's file: a path naming one names where a key lives, not the key. Only the extension, the
     * {@code .ssh} folder or an SSH key's own name, as {@code ~/.ssh/id_ed25519} gives it, tells such a path from a
     * password holding a slash, as {@code $Xk9/aB3q7Zp} is.
     */
    private static boolean namesKeyFile(String v) {
        return KEY_EXTENSION.matcher(v).find() || SSH_FOLDER.matcher(v).find() || SSH_KEY_NAME.matcher(v).find();
    }

    /**
     * The name written just before the value, as {@code SLACK_BOT_TOKEN=} or {@code "api_key": "} give it, past the
     * quotes, the separator and an auth scheme; null when there is none, it names only a header, or it is itself a
     * value, as a token written where a dict's key goes is: a name reaches SKILL.md.
     */
    static @Nullable String besideName(String text, int start) {
        // The line's start is looked for in the window alone: a file on one line would be reread for each value.
        var window = text.substring(Math.max(0, start - 160), start);
        var before = window.substring(window.lastIndexOf('\n') + 1);
        var trimmed = before.replaceFirst("(?i)(?:bearer|basic|token|digest)\\s++$", "")
                .replaceFirst("[\\s\"'`:=\\\\]++$", "");
        var m = BESIDE.matcher(trimmed);
        if (!m.find() || SkillValueFiles.keyHoldsAValue(m.group(1))) return null;
        var name = SkillValueFiles.name(m.group(1).replaceFirst("^-++", ""));
        return name.isEmpty() || NO_NAME.contains(name) ? null : name;
    }

    /** The name a value's shape gives it, {@code xoxb-…} giving SLACK_TOKEN; a URL's password is PASSWORD. */
    private static @Nullable String shapeName(String text, int start, String value, Lines lines) {
        var shape = shapeOf(value);
        if (shape != null) return shape;
        if (start > 3 && text.startsWith("@", start + value.length()) && lines.lastScheme(start) > lines.lastBreak(start)) {
            return "PASSWORD";
        }
        return null;
    }

    /** The name the shape of {@code value}, the whole of it, gives it, {@code ghp_…} giving GITHUB_TOKEN; else null. */
    static @Nullable String shapeOf(String value) {
        var v = value.strip();
        return SHAPES.stream().filter(s -> s.pattern().matcher(v).matches()).map(Shape::name).findFirst().orElse(null);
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
