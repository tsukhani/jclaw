package services.compression;

import com.github.javaparser.JavaParser;
import com.github.javaparser.JavaParserAdapter;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.Position;
import com.github.javaparser.Range;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.stmt.BlockStmt;
import org.jspecify.annotations.Nullable;
import play.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Structure-preserving code compressor (JCLAW-463). Keeps the parts a reader (or
 * an LLM) needs to understand a listing — package, imports, type and method
 * signatures, annotations/decorators — and elides the bodies, where the bulk of
 * the tokens (and the redundancy) live.
 *
 * <p>Two paths, mirroring Headroom's {@code CodeStructureHandler}:
 * <ul>
 *   <li><b>Java</b> → JavaParser. Parse the source, find every method and
 *       constructor body via the AST, and replace just that span with a
 *       {@code { /* [body: N chars compressed] *&#47; }} marker. Because we edit
 *       the original string by node <em>range</em> (not by re-serializing the
 *       AST), imports and signatures stay byte-identical and formatting is
 *       preserved. Unparseable Java falls through to the regex path.</li>
 *   <li><b>Everything else</b> (Python, JS/TS, Go, Rust, C#, unknown) → a line-based
 *       regex fallback: keep import/declaration/signature lines, collapse runs of
 *       body lines to a single comment marker.</li>
 * </ul>
 *
 * <p>Pure string→string per the {@link ContentCompressor} SPI: never inflates
 * (returns {@link CompressionResult#unchanged} when it can't shrink the input),
 * the pipeline owns token measurement and the token-level guard.
 */
public final class CodeCompressor implements ContentCompressor {

    public static final String ALGORITHM_NAME = "code-structural";

    private static final String PARSE_FAILED = "[compress] Java parse failed for content %s — using the regex fallback";

    /** Recognized source languages; {@link #UNKNOWN} routes through the generic regex fallback. */
    public enum Language { JAVA, PYTHON, JAVASCRIPT, GO, RUST, CSHARP, UNKNOWN }

    @Override
    public String algorithm() {
        return ALGORITHM_NAME;
    }

    @Override
    public CompressionResult compress(String content) {
        return compress(content, detectLanguage(content));
    }

    /** Explicit-language entry — the per-language test seam. */
    public CompressionResult compress(String code, Language language) {
        if (code == null || code.isBlank()) return CompressionResult.unchanged(code, ALGORITHM_NAME);

        String out = null;
        var degraded = false;
        if (language == Language.JAVA) {
            try {
                out = compressJava(code);
            } catch (ParseProblemException _) {
                // A silent fall-through hid real loss: the regex path keeps far less
                // than the AST path. The handle is the pipeline's ccr_retrieve marker.
                // No trace: the pipeline repeats this every model round, and the exception's
                // message quotes tool output, which play.Logger would write unredacted.
                Logger.warn(PARSE_FAILED, ContentHash.handle(code));
                degraded = true;
            } catch (RuntimeException e) {
                Logger.warn(e, PARSE_FAILED, ContentHash.handle(code));
                degraded = true;
            }
        }
        if (out == null) out = compressByRegex(code, language);

        // Char-level inflation guard; the pipeline re-checks at the token level.
        if (out == null || out.length() >= code.length()) {
            return CompressionResult.unchanged(code, ALGORITHM_NAME);
        }
        return degraded
                ? CompressionResult.degraded(out, ALGORITHM_NAME)
                : CompressionResult.compressed(out, ALGORITHM_NAME);
    }

    // ---------------------------------------------------------------- language

    // Bounded: an alternating group recurses once per repeat, and this runs on nearly every text
    // result, so one 48,000-char line of `final` in a fetched page overflowed the stack.
    private static final Pattern JAVA_HINT = Pattern.compile(
            "(?m)^\\s*(?:package\\s+[\\w.]+;|import\\s+[\\w.]+;"
                    + "|(?:public|private|protected|final|abstract)\\s+(?:final\\s+|abstract\\s+){0,4}"
                    + "(?:class|interface|enum|record)\\s)");
    private static final Pattern PYTHON_HINT = Pattern.compile(
            "(?m)^\\s*(?:def\\s+\\w+\\s*\\(|from\\s+[\\w.]+\\s+import\\s|class\\s+\\w+\\s*[:(])");
    private static final Pattern GO_HINT = Pattern.compile(
            "(?m)^\\s*(?:package\\s+\\w+\\s*$|func\\s++\\w*+\\s*+\\(|func\\s+\\(\\s*\\w)");
    private static final Pattern RUST_HINT = Pattern.compile(
            "(?m)^\\s*(?:fn\\s+\\w+\\s*[(<]|pub\\s+fn\\s|impl\\s+\\w|use\\s+\\w[\\w:]*;)");
    private static final Pattern JS_HINT = Pattern.compile(
            "(?m)^\\s*(?:function\\s+\\w+\\s*\\(|const\\s+\\w+\\s*=|export\\s+(?:default\\s+)?|import\\s++.*\\bfrom\\b)");

    // `public class` is valid C#, so these run ahead of JAVA_HINT: JavaParser takes a bare
    // `using System;` for a compact source file's field and throws at the first dotted one.
    // Not in LANGUAGE_HINTS: they keep C# from the parser and leave what counts as code alone.
    private static final Pattern CSHARP_USING = Pattern.compile(
            "(?m)^\\s*+using\\s++(?:static\\s++)?[\\w.]++\\s*+;");
    private static final Pattern CSHARP_NAMESPACE = Pattern.compile(
            "(?m)^\\s*+namespace[ \\t]++[\\w.]++[ \\t]*+[;{]?+[ \\t]*+$");

    private static final List<Pattern> LANGUAGE_HINTS =
            List.of(JAVA_HINT, PYTHON_HINT, GO_HINT, RUST_HINT, JS_HINT);

    /**
     * Non-blank lines carrying a declaration signal for any recognized language.
     * {@link ContentTypeDetector} requires more than one before routing content
     * here: a single stray declaration line in a prose document is not a listing.
     */
    public static int signalLineCount(String code) {
        if (code == null || code.isBlank()) return 0;
        var count = 0;
        for (var line : code.split("\n", -1)) {
            if (line.isBlank()) continue;
            for (var hint : LANGUAGE_HINTS) {
                if (hint.matcher(line).find()) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    /**
     * Whether content carries a hint {@link #signalLineCount} counts. {@link ContentTypeDetector} asks
     * this rather than {@link #detectLanguage}, which answers {@code CSHARP} for a lone {@code using} line.
     */
    static boolean hasLanguageHint(String code) {
        return LANGUAGE_HINTS.stream().anyMatch(hint -> hint.matcher(code).find());
    }

    public static Language detectLanguage(String code) {
        if (code == null || code.isBlank()) return Language.UNKNOWN;
        if (CSHARP_USING.matcher(code).find() || CSHARP_NAMESPACE.matcher(code).find()) return Language.CSHARP;
        if (JAVA_HINT.matcher(code).find()) return Language.JAVA;
        if (PYTHON_HINT.matcher(code).find()) return Language.PYTHON;
        if (GO_HINT.matcher(code).find()) return Language.GO;
        if (RUST_HINT.matcher(code).find()) return Language.RUST;
        if (JS_HINT.matcher(code).find()) return Language.JAVASCRIPT;
        return Language.UNKNOWN;
    }

    // ---------------------------------------------------------------- Java AST

    /** One method/constructor body, as absolute char offsets into the source. */
    private record BodyRange(int begin, int end, int chars) {}

    // javaparser defaults to JAVA_11: records, sealed types, switch expressions and
    // text blocks all threw, sending 56% of this repo's own files down the lossy regex
    // path (JCLAW-1230). BLEEDING_EDGE tracks the pinned version's newest level.
    private static final ParserConfiguration PARSER_CONFIG =
            new ParserConfiguration().setLanguageLevel(LanguageLevel.BLEEDING_EDGE);

    private static @Nullable String compressJava(String code) {
        // A JavaParser is not safe to share across threads; the configuration is.
        var cu = JavaParserAdapter.of(new JavaParser(PARSER_CONFIG)).parse(code);
        int[] lineStarts = lineStarts(code);
        var ranges = new ArrayList<BodyRange>();
        cu.findAll(MethodDeclaration.class).forEach(m ->
                m.getBody().flatMap(BlockStmt::getRange)
                        .ifPresent(r -> ranges.add(toRange(lineStarts, r))));
        cu.findAll(ConstructorDeclaration.class).forEach(c ->
                c.getBody().getRange().ifPresent(r -> ranges.add(toRange(lineStarts, r))));
        if (ranges.isEmpty()) return null;

        // Keep only outermost bodies: a body nested inside another (a local or
        // anonymous-class method) is already inside the outer span we replace.
        ranges.sort(Comparator.comparingInt(BodyRange::begin));
        var outer = new ArrayList<BodyRange>();
        int coverEnd = -1;
        for (var r : ranges) {
            if (r.begin() > coverEnd) {
                outer.add(r);
                coverEnd = r.end();
            }
        }

        // Apply back-to-front so earlier offsets stay valid.
        outer.sort(Comparator.comparingInt(BodyRange::begin).reversed());
        var sb = new StringBuilder(code);
        for (var r : outer) {
            sb.replace(r.begin(), r.end() + 1,
                    "{ /* [body: " + r.chars() + " chars compressed] */ }");
        }
        return sb.toString();
    }

    private static int[] lineStarts(String code) {
        var starts = new ArrayList<Integer>();
        starts.add(0);
        for (int i = 0; i < code.length(); i++) {
            if (code.charAt(i) == '\n') starts.add(i + 1);
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    private static BodyRange toRange(int[] lineStarts, Range r) {
        int begin = offset(lineStarts, r.begin);
        int end = offset(lineStarts, r.end);
        return new BodyRange(begin, end, end - begin + 1);
    }

    private static int offset(int[] lineStarts, Position p) {
        // JavaParser positions are 1-based for both line and column.
        return lineStarts[p.line - 1] + (p.column - 1);
    }

    // -------------------------------------------------------------- regex path

    // Lines worth keeping: imports/use/include, export/pub-prefixed declarations,
    // and type/function signatures (with optional access modifiers). Everything
    // else is body and gets collapsed.
    private static final Pattern KEEP = Pattern.compile(
            "^(?:"
                    + "package\\b|import\\b|from\\s+[\\w.]+\\s+import\\b|use\\s+|#include|using\\s+"
                    + "|export\\b|pub\\b|@\\w|#\\["
                    + "|(?:public\\s+|private\\s+|protected\\s+|static\\s+|final\\s+|abstract\\s+|async\\s+){0,8}"
                    + "(?:class\\b|interface\\b|enum\\b|struct\\b|trait\\b|impl\\b|record\\b|type\\s+\\w"
                    + "|func\\b|fn\\b|def\\b|function\\b)"
                    + ")");

    // KEEP's modifier run stops at a type keyword, so a C# method went with its body. An access
    // modifier only ever opens a declaration, so such a line is kept whatever it declares; an
    // interface member has none, and is told from a call by its return type. The lookahead
    // rejects the statements of that same shape.
    private static final Pattern CSHARP_DECLARATION = Pattern.compile(
            "^(?:namespace|public|private|protected|internal|static|sealed|abstract|partial|override|virtual|async)\\b");
    private static final String NOT_A_CSHARP_STATEMENT = "(?!(?:return|await|throw|new|yield|else|goto)\\b)";
    // The generic groups backtrack quadratically on a crafted line, and tool output can be a fetched
    // page: 50,000 chars took a second. The longest line in 23 real C# files was 213.
    private static final int MEMBER_MAX_CHARS = 500;
    private static final String CSHARP_GENERICS = "(?:<[^()=;]{0," + MEMBER_MAX_CHARS + "}>)?";
    private static final Pattern CSHARP_INTERFACE_MEMBER = Pattern.compile(
            "^" + NOT_A_CSHARP_STATEMENT
                    + "[\\w.?\\[\\]]++" + CSHARP_GENERICS + " ++\\w++" + CSHARP_GENERICS + "\\([^)]*\\) *;?$");

    private static final String NOT_A_JS_STATEMENT =
            "(?!(?:if|for|while|switch|catch|function|return|do|else|try|with|await|new|typeof|delete|void|throw|yield|super)\\b)";

    // KEEP sees `class` and `function` but no method, so a TS class came out as its name and braces
    // (the live check's model reported "not visible"). `[^()]` in the parameters is what refuses a
    // call taking a callback, `setTimeout(function () {`, which has the same shape as a method.
    private static final String JS_CALLABLE = "[\\w$#]++\\??+(?:<[^()=;]*>)?\\([^()]*+\\)";
    private static final String TS_RETURN_TYPE = "\\s*+:\\s*+[^{=;]++";
    private static final String TS_OPTIONAL_TYPE = "(?::\\s*+[^=]++)?";
    private static final String JS_ARROW_PARAMETERS = "(?:\\([^()]*+\\)|[\\w$]++)";
    private static final List<Pattern> JS_MEMBERS = List.of(
            Pattern.compile("^(?:public|private|protected|readonly|abstract|declare|static)\\b"),
            Pattern.compile("^" + NOT_A_JS_STATEMENT + "(?:(?:async|get|set|override)\\s++)*+" + JS_CALLABLE
                    + "(?:" + TS_RETURN_TYPE + ")?\\s*+\\{$"),
            Pattern.compile("^" + NOT_A_JS_STATEMENT + JS_CALLABLE + TS_RETURN_TYPE + ";$"),
            Pattern.compile("^(?:const|let|var)\\s++[\\w$]++\\s*+" + TS_OPTIONAL_TYPE + "=\\s*+(?:async\\s++)?"
                    + JS_ARROW_PARAMETERS + "\\s*+" + TS_OPTIONAL_TYPE + "=>"));

    private static @Nullable String compressByRegex(String code, Language language) {
        String marker = (language == Language.PYTHON ? "# [...]" : "// [...]");
        var sb = new StringBuilder(code.length());
        boolean eliding = false;
        for (var line : code.split("\n", -1)) {
            if (isStructural(line, language)) {
                if (eliding) {
                    sb.append(marker).append('\n');
                    eliding = false;
                }
                sb.append(line).append('\n');
            } else if (!line.isBlank()) {
                eliding = true; // collapse this run of body lines into one marker
            }
            // blank lines inside a body run are dropped
        }
        if (eliding) sb.append(marker).append('\n');
        return sb.isEmpty() ? null : sb.toString();
    }

    private static boolean isStructural(String line, Language language) {
        var t = line.strip();
        if (t.isEmpty()) return false;
        // Lone structural punctuation: closing/opening braces of kept blocks.
        if (t.equals("}") || t.equals("};") || t.equals("{") || t.equals(")") || t.equals("),")) {
            return true;
        }
        return KEEP.matcher(t).find() || isMember(t, language);
    }

    private static boolean isMember(String line, Language language) {
        if (line.length() > MEMBER_MAX_CHARS) return false;
        return switch (language) {
            case CSHARP -> CSHARP_DECLARATION.matcher(line).find() || CSHARP_INTERFACE_MEMBER.matcher(line).find();
            case JAVASCRIPT -> JS_MEMBERS.stream().anyMatch(member -> member.matcher(line).find());
            case JAVA, PYTHON, GO, RUST, UNKNOWN -> false;
        };
    }
}
