import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The fixed markdown documents JF-592 compared Flying Saucer's PDF export with its PDFBox
 * replacement on, kept so {@code DocumentWriterTest} checks the same documents.
 */
public final class PdfCorpus {

    private PdfCorpus() {}

    public static final String HEADINGS = """
            # Heading one
            ## Heading two
            ### Heading three
            #### Heading four
            ##### Heading five
            ###### Heading six
            """;

    public static final String INLINE = """
            Plain text with **bold**, *italic*, ***bold italic***, ~~struck~~ and `inline code`.

            A [link to example](https://example.com/page?q=1) and an autolink https://example.org/auto here.

            A long paragraph that keeps going so the renderer has to wrap it across several lines of the \
            page, because nobody writes a report in one short line and the wrap point has to fall between \
            words rather than inside one, even when a word is aVeryLongIdentifierWithoutAnySpacesThatRunsOnAndOnAndOnAndOnAndOnAndOnAndOnAndOnToTheMargin.
            """;

    public static final String LISTS = """
            - Bullet one
            - Bullet two
              - Nested bullet A
              - Nested bullet B
                - Third level
            - Bullet three

            1. First
            2. Second
               1. Second point one
               2. Second point two
            3. Third

            - [x] Done task
            - [ ] Open task
            """;

    public static final String QUOTE = """
            Before the quote.

            > A quoted paragraph that is long enough to wrap onto a second line inside the quote's indent, \
            so the bar beside it has to run the full height.
            >
            > A second quoted paragraph.

            After the quote.
            """;

    public static final String CODE = """
            Fenced:

            ```java
            public class Wide {
                void method() { String s = "a code line far longer than the page is wide, which the renderer has to wrap or clip somewhere"; }
            }
            ```

            Indented:

                indented   code    keeps   its   spaces
                second line
            """;

    public static final String TABLE = """
            | Name | Description | Count |
            |------|-------------|-------|
            | Alpha | A short cell | 1 |
            | Beta | A much longer cell whose text cannot fit on one line of its column and has to wrap inside the cell | 22 |
            | Gamma | Third | 333 |
            """;

    public static final String RULE = """
            Above the rule.

            ---

            Below the rule.
            """;

    /** Latin with accents, Latin beyond WinAnsi, Cyrillic, Greek, CJK and Arabic, one line each. */
    public static final String LATIN = "Ça déjà vu — naïve façade, Zürich, São Paulo";
    public static final String LATIN_EXTENDED = "Łódź, Kraków, Dvořák";
    public static final String CYRILLIC = "Съешь же ещё этих мягких французских булок";
    public static final String GREEK = "Ξεσκεπάζω την ψυχοφθόρα βδελυγμία";
    public static final String CJK = "我能吞下玻璃而不伤身体";
    public static final String ARABIC = "أنا قادر على أكل الزجاج";

    public static final String SCRIPTS = String.join("\n\n", LATIN, LATIN_EXTENDED, CYRILLIC, GREEK, CJK, ARABIC) + "\n";

    /** One image by workspace-relative path; the file is written by the caller. */
    public static final String IMAGE_RELATIVE = "![chart](images/chart.png)\n";
    public static final String IMAGE_HTTPS = "![python](https://www.python.org/static/img/python-logo.png)\n";
    public static final String IMAGE_DOT_DOT = "![escape](../outside.png)\n";

    public static String imageFileUrl(String fileUrl) {
        return "![local](" + fileUrl + ")\n";
    }

    /** A document of 40 paragraphs, a 60-row table and an 80-line code block: several pages, with the table and
     *  the code block each long enough to break across one. */
    public static String longDocument() {
        var paragraphs = IntStream.rangeClosed(1, 40)
                .mapToObj(i -> "Paragraph " + i + " of the long document, written long enough to take two lines "
                        + "of the page so that forty of them fill more than one page on their own.")
                .collect(Collectors.joining("\n\n"));
        var rows = IntStream.rangeClosed(1, 60)
                .mapToObj(i -> "| Row " + i + " | Value " + i + " |")
                .collect(Collectors.joining("\n"));
        var code = IntStream.rangeClosed(1, 80)
                .mapToObj(i -> "line " + i + " of the code block")
                .collect(Collectors.joining("\n"));
        return "# Long document\n\n" + paragraphs + "\n\n| Row | Value |\n|-----|-------|\n" + rows
                + "\n\n```\n" + code + "\n```\n";
    }

    /** Every fixed document by name, the image ones aside since they need files placed first. */
    public static Map<String, String> fixed() {
        var docs = new LinkedHashMap<String, String>();
        docs.put("headings", HEADINGS);
        docs.put("inline", INLINE);
        docs.put("lists", LISTS);
        docs.put("quote", QUOTE);
        docs.put("code", CODE);
        docs.put("table", TABLE);
        docs.put("rule", RULE);
        docs.put("scripts", SCRIPTS);
        docs.put("long", longDocument());
        return docs;
    }
}
