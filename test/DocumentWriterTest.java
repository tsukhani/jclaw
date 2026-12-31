import com.sun.management.ThreadMXBean;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth;
import play.test.UnitTest;
import services.DocumentWriter;
import services.pdf.FontLibrary;
import utils.HttpFactories;
import utils.SsrfGuard;

import javax.imageio.ImageIO;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * DocumentWriter's three formats: HTML and DOCX by their markup, PDF by what PDFBox reads back from the
 * rendered file (text, link targets, images, fonts and pages).
 */
class DocumentWriterTest extends UnitTest {

    private Path tempDir;

    @BeforeEach
    void setup() throws IOException {
        tempDir = Files.createTempDirectory("docwriter-test");
    }

    @AfterEach
    void cleanup() throws IOException {
        if (tempDir != null && Files.exists(tempDir)) {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder())
                        .forEach(p -> {
                            try { Files.deleteIfExists(p); } catch (IOException _) {}
                        });
            }
        }
    }

    private static final String SIMPLE_MARKDOWN = """
            # Test Document

            This is a **bold** and *italic* test.

            ## Section Two

            - Item one
            - Item two
            - Item three

            Some `inline code` here.

            ```
            code block
            ```
            """;

    // --- HTML ---

    @Test
    void writeHtmlCreatesFile() throws IOException {
        var target = tempDir.resolve("output.html");
        DocumentWriter.writeHtml(target, SIMPLE_MARKDOWN);

        assertTrue(Files.exists(target), "HTML file should exist");
        assertTrue(Files.size(target) > 0, "HTML file should not be empty");
        var content = Files.readString(target);
        assertTrue(content.contains("<!DOCTYPE html>"), "Should contain HTML doctype");
        assertTrue(content.contains("Test Document"), "Should contain heading text");
        assertTrue(content.contains("<strong>bold</strong>"), "Should render bold");
    }

    @Test
    void writeHtmlWithMinimalMarkdown() throws IOException {
        var target = tempDir.resolve("minimal.html");
        DocumentWriter.writeHtml(target, "Hello world");

        assertTrue(Files.exists(target));
        var content = Files.readString(target);
        assertTrue(content.contains("Hello world"));
    }

    // --- DOCX ---

    @Test
    void writeDocxCreatesFile() throws IOException {
        var target = tempDir.resolve("output.docx");
        DocumentWriter.writeDocx(target, SIMPLE_MARKDOWN);

        assertTrue(Files.exists(target), "DOCX file should exist");
        assertTrue(Files.size(target) > 0, "DOCX file should not be empty");
    }

    @Test
    void writeDocxWithTableMarkdown() throws IOException {
        var markdown = """
                # Table Test

                | Name  | Value |
                |-------|-------|
                | Alpha | 1     |
                | Beta  | 2     |
                """;
        var target = tempDir.resolve("table.docx");
        DocumentWriter.writeDocx(target, markdown);

        assertTrue(Files.exists(target), "DOCX with table should exist");
        assertTrue(Files.size(target) > 0, "DOCX with table should not be empty");
    }

    /**
     * JCLAW-1142: the width plumbing runs through the OOXML schema classes (CTTbl, CTRow,
     * CTTc, STTblWidth) that ship in poi-ooxml-full. Tika 3.3.2 pulled that jar transitively
     * and Tika 4.0.0 does not, so it is now declared directly — and an existence-and-size
     * check on the file cannot tell a correct table from a structurally broken one.
     */
    @Test
    void writeDocxTableCarriesGridAndCellWidths() throws IOException {
        var markdown = """
                | Name  | Value |
                |-------|-------|
                | Alpha | 1     |
                | Beta  | 2     |
                """;
        var target = tempDir.resolve("table-widths.docx");
        DocumentWriter.writeDocx(target, markdown);

        // TABLE_TOTAL_WIDTH 9000 split across 2 columns.
        int expectedColWidth = 4500;
        try (var in = Files.newInputStream(target); var doc = new XWPFDocument(in)) {
            var tables = doc.getTables();
            assertEquals(1, tables.size(), "expected exactly one table");
            var table = tables.getFirst();

            assertEquals(3, table.getRows().size(), "header row plus two body rows");

            var grid = table.getCTTbl().getTblGrid();
            assertEquals(2, grid.sizeOfGridColArray(), "one gridCol per column");
            IntStream.range(0, 2).forEach(i -> {
                // getW() is an XmlBeans union type (ST_TwipsMeasure), so it comes back as
                // Object; compare the lexical form rather than casting to a numeric type.
                assertEquals(String.valueOf(expectedColWidth),
                        String.valueOf(grid.getGridColArray(i).getW()), "gridCol " + i + " width");
            });

            String[][] expected = {{"Name", "Value"}, {"Alpha", "1"}, {"Beta", "2"}};
            IntStream.range(0, 3).forEach(r -> {
                var row = table.getRow(r);
                assertEquals(2, row.getTableCells().size(), "row " + r + " cell count");
                IntStream.range(0, 2).forEach(c -> {
                    var cell = row.getCell(c);
                    assertEquals(expected[r][c], cell.getText().trim(),
                            "cell text at r" + r + "c" + c);
                    var tcW = cell.getCTTc().getTcPr().getTcW();
                    assertEquals(String.valueOf(expectedColWidth), String.valueOf(tcW.getW()),
                            "cell width at r" + r + "c" + c);
                    assertEquals(STTblWidth.DXA, tcW.getType(),
                            "cell width type at r" + r + "c" + c);
                });
            });
        }
    }

    // --- PDF (JF-592: rendered over PDFBox; the documents come from PdfCorpus) ---

    private Path workspace() throws IOException {
        return Files.createDirectories(tempDir.resolve("workspace"));
    }

    private PdfProbe renderPdf(String markdown) throws IOException {
        return renderPdf(markdown, FontLibrary.system());
    }

    private PdfProbe renderPdf(String markdown, FontLibrary fonts) throws IOException {
        var target = tempDir.resolve("out/document.pdf");
        DocumentWriter.writePdf(target, markdown, workspace(), fonts);
        return PdfProbe.of(target);
    }

    /** Renders {@code markdown}, failing when the render alone takes longer than {@code limit}, then reads it back. */
    private PdfProbe renderPdfWithin(Duration limit, String markdown) throws IOException {
        var target = tempDir.resolve("out/document.pdf");
        var dir = workspace();
        assertTimeout(limit, () -> DocumentWriter.writePdf(target, markdown, dir, FontLibrary.system()));
        return PdfProbe.of(target);
    }

    private static void writePng(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        var image = new BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        g.setColor(Color.RED);
        g.fillRect(0, 0, 400, 200);
        g.dispose();
        ImageIO.write(image, "png", path.toFile());
    }

    /** The content's left edge: PdfCanvas leaves a 50 pt margin. */
    private static final float CONTENT_LEFT = 50f;

    private static final String SHA_512_OF_EMPTY = "cf83e1357eefb8bdf1542850d66d8007d620e4050b5715dc83f4a921d36ce9ce"
            + "47d0d13c5d85f2b0ff8318d2877eec2f63b931bd47417a81a538327af927da3e";

    /** A one-bit PNG of {@code width} by {@code height} pixels, a few kilobytes however many pixels it holds. */
    private static void writeBlankPng(Path path, int width, int height) throws IOException {
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY), "png", path.toFile());
    }

    private static String dataUri(byte[] bytes) {
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes);
    }

    private static byte[] pngBytes() throws IOException {
        var out = new ByteArrayOutputStream();
        var image = new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    /** A transport answering every request with {@code status}, {@code body} and {@code location}, counting them. */
    private static OkHttpClient transport(AtomicInteger requests, int status, byte[] body, String location) {
        Interceptor canned = chain -> {
            requests.incrementAndGet();
            var response = new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("canned")
                    .body(ResponseBody.create(body, MediaType.get("image/png")));
            if (location != null) response.header("Location", location);
            return response.build();
        };
        return new OkHttpClient.Builder().addInterceptor(canned).build();
    }

    private PdfProbe renderWithRemote(String markdown, OkHttpClient client) {
        return SsrfGuard.callWithHostsForTest(
                Map.of("images.example.com", "93.184.216.34", "www.python.org", "151.101.0.223"),
                () -> HttpFactories.callWith(client, () -> {
                    try {
                        return renderPdf(markdown);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }));
    }

    @Test
    void simpleMarkdownExtractsAsWritten() throws IOException {
        var pdf = renderPdf(SIMPLE_MARKDOWN);

        assertEquals("""
                Test Document
                This is a bold and italic test.
                Section Two
                • Item one
                • Item two
                • Item three
                Some inline code here.
                code block
                """, pdf.text());
        assertEquals(1, pdf.pageCount());
    }

    @Test
    void emptyMarkdownWritesOneBlankPage() throws IOException {
        var pdf = renderPdf("");

        assertEquals("\n", pdf.text(), "PDFTextStripper ends even a page with no text with a line separator");
        assertEquals(1, pdf.pageCount());
    }

    @Test
    void headingsAreDrawnInBoldInTheirOrder() throws IOException {
        var pdf = renderPdf(PdfCorpus.HEADINGS);

        assertEquals("Heading one\nHeading two\nHeading three\nHeading four\nHeading five\nHeading six\n", pdf.text());
        assertEquals(List.of("Helvetica-Bold"), pdf.fonts());
    }

    @Test
    void inlineStylesPickTheirFacesAndLinksBecomeUriAnnotations() throws IOException {
        var pdf = renderPdf(PdfCorpus.INLINE);

        assertEquals("Plain text with bold, italic, bold italic, struck and inline code. A link to example and an "
                + "autolink https://example.org/auto here. A long paragraph that keeps going so the renderer has to "
                + "wrap it across several lines of the page, because nobody writes a report in one short line and the "
                + "wrap point has to fall between words rather than inside one, even when a word is "
                + "aVeryLongIdentifierWithoutAnySpacesThatRunsOnAndOnAndOnAndOnAndOnAndOnAndOnAndOn ToTheMargin.",
                pdf.words());
        assertEquals(List.of("https://example.com/page?q=1", "https://example.org/auto"), pdf.linkUris());
        assertEquals(List.of("Courier", "Helvetica", "Helvetica-Bold", "Helvetica-BoldOblique", "Helvetica-Oblique"),
                pdf.fonts());
    }

    @Test
    void aTokenHundredsOfThousandsOfCharactersLongBreaksInLinearTime() throws IOException {
        var token = "a".repeat(450_000);

        var pdf = renderPdfWithin(Duration.ofSeconds(5), "x " + token + "\n");

        assertEquals("x" + token, pdf.text().replace("\n", ""));
    }

    @Test
    void aScriptOrFileLinkIsNotClickable() throws IOException {
        var pdf = renderPdf("[run](javascript:alert(1)) [local](file:///etc/hosts) [mail](mailto:ops@example.com) "
                + "[page](relative/page.html)");

        assertEquals("run local mail page", pdf.words());
        assertEquals(List.of("uri mailto:ops@example.com", "uri relative/page.html"), pdf.links());
    }

    @Test
    void aLinkWhoseSchemeAControlCharacterHidesOrThatNamesAHostIsNotClickable() throws IOException {
        var pdf = renderPdf("<a href=\"java&#9;script:alert(1)\">tab</a> <a href=\"&#1;javascript:alert(2)\">ctl</a> "
                + "<a href=\"ht&#9;tps://example.com/t\">web</a> [net](//attacker.example/share/x) "
                + "<a href=\"\\\\attacker.example\\share\">unc</a> <a href=\"/\\attacker.example/x\">mixed</a> "
                + "[page](relative/page.html) [guide](/guide#tasks)\n");

        assertEquals("tab ctl web net unc mixed page guide", pdf.words());
        assertEquals(List.of("uri relative/page.html", "uri /guide#tasks"), pdf.links());
    }

    /** Forty one-line paragraphs, more than one page holds, so what follows lands on page 2. */
    private static String filler() {
        return IntStream.rangeClosed(1, 40).mapToObj(i -> "Filler paragraph " + i + ".\n\n").collect(Collectors.joining());
    }

    @Test
    void headingsBecomeAnOutlineNestedByLevel() throws IOException {
        var pdf = renderPdf("# Guide\n\n## Install\n\n### Linux\n\n### macOS\n\n## Use\n\n#### Deep under Use\n\n"
                + filler() + "# Appendix\n\n### Skipped a level\n");

        assertEquals(List.of("1 Guide p1", "2 Install p1", "3 Linux p1", "3 macOS p1", "2 Use p1", "3 Deep under Use p1",
                "1 Appendix p2", "2 Skipped a level p2"), pdf.outline().stream().map(e -> e.replaceFirst("@\\d+$", ""))
                .toList());
    }

    @Test
    void eachOutlineEntryOpensItsPageAtTheTopOfItsHeading() throws IOException {
        var pdf = renderPdf("# Guide\n\nIntro.\n\n## Install\n\n" + filler() + "### Linux\n");

        assertEquals(List.of("1 Guide", "2 Install", "3 Linux"),
                pdf.outline().stream().map(e -> e.replaceFirst(" p\\d+@\\d+$", "")).toList());
        float[] sizes = {22f, 18f, 15f};
        String[] titles = {"Guide", "Install", "Linux"};
        IntStream.range(0, titles.length).forEach(i -> {
            var entry = pdf.outline().get(i);
            var line = pdf.line(titles[i]);
            int top = Integer.parseInt(entry.substring(entry.lastIndexOf('@') + 1));
            assertTrue(entry.endsWith(" p" + line.page() + "@" + top), entry + " opens the page its heading is on");
            // The line box is 1.3 em tall and its text centered in it, so the baseline sits 0.93 em below its top;
            // the destination's top is a whole number of points.
            float belowTop = line.baseline() - (PDRectangle.A4.getHeight() - top);
            assertEquals(0.93f * sizes[i], belowTop, 0.5f, titles[i] + " baseline below its destination's top");
        });
        assertEquals(2, pdf.line("Linux").page());
    }

    @Test
    void fortyThousandSiblingHeadingsEachGetAnOutlineEntry() throws IOException {
        // Well past the chain length at which a recursive walk of the siblings overflows a thread's stack.
        var markdown = new StringBuilder("# Log\n");
        IntStream.rangeClosed(1, 40_000).forEach(i -> markdown.append("## Entry ").append(i).append('\n'));
        var target = tempDir.resolve("out/headings.pdf");

        DocumentWriter.writePdf(target, markdown.toString(), workspace(), FontLibrary.bundledOnly());

        try (var doc = Loader.loadPDF(target.toFile())) {
            var log = doc.getDocumentCatalog().getDocumentOutline().getFirstChild();
            assertEquals("Log", log.getTitle());
            assertNull(log.getNextSibling());
            var titles = new ArrayList<String>();
            for (var entry : log.children()) titles.add(entry.getTitle());
            assertEquals(IntStream.rangeClosed(1, 40_000).mapToObj(i -> "Entry " + i).toList(), titles);
        }
    }

    @Test
    void everyLinkIsClickableAsWrittenAndAFragmentOpensItsHeading() throws IOException {
        var pdf = renderPdf("# Setup\n\nSee [install](INSTALL.md), [guide](/guide#tasks), [site](https://example.com/a?b=1), "
                + "[mail](mailto:ops@example.com), [later](#next-steps) and [gone](#nowhere).\n\n" + filler()
                + "## Next steps\n");

        assertEquals(List.of("1 Setup p1", "2 Next steps p2"),
                pdf.outline().stream().map(e -> e.replaceFirst("@\\d+$", "")).toList());
        var nextSteps = pdf.outline().get(1);
        assertEquals(List.of("uri INSTALL.md", "uri /guide#tasks", "uri https://example.com/a?b=1",
                "uri mailto:ops@example.com", "goto " + nextSteps.substring(nextSteps.lastIndexOf(' ') + 1),
                "uri #nowhere"), pdf.links());
    }

    @Test
    void aFragmentMatchesItsHeadingsGitHubSlugCountingRepeatsInOrder() throws IOException {
        var pdf = renderPdf("""
                [faq](#faq-whats-new-in-v2) [first](#notes) [second](#notes-1) [code](#the-exec_tool-flag)

                ## FAQ: What's new in v2?

                ## Notes

                ## Notes

                ## The `exec_tool` flag
                """);

        assertEquals(List.of("1 FAQ: What's new in v2?", "1 Notes", "1 Notes", "1 The exec_tool flag"),
                pdf.outline().stream().map(e -> e.replaceFirst(" p\\d+@\\d+$", "")).toList());
        var targets = pdf.outline().stream().map(e -> "goto " + e.substring(e.lastIndexOf(' ') + 1)).toList();
        assertEquals(List.of(targets.getFirst(), targets.get(1), targets.get(2), targets.get(3)), pdf.links());
        assertEquals(4, Set.copyOf(targets).size(), "each heading lands at its own place");
    }

    @Test
    void anImageInsideALinkIsClickable() throws IOException {
        var pdf = renderPdf("[![logo](" + dataUri(pngBytes()) + ")](https://example.com/home)\n");

        assertEquals(1, pdf.imageCount());
        assertEquals(List.of("uri https://example.com/home"), pdf.links());
    }

    @Test
    void aLineNeverBreaksInsideACodeSpanOrInsideATokenAtADotHyphenOrSlash() throws IOException {
        var sentence = "Run `git commit -m fix` with **acp.workdir** and **acp.sandbox** set, pass `-m`, and read "
                + "THIRD-PARTY-NOTICES.md and docs/user-guide/tasks.md before you start.";
        var words = List.of(sentence.replace("`", "").replace("**", "").split(" "));
        // Each extra word moves every token about 9 pt along the line, so across the sweep a line ends inside each.
        for (int lead = 0; lead <= 60; lead++) {
            var markdown = "a ".repeat(lead) + sentence;

            var pdf = renderPdf(markdown);

            var expected = new ArrayList<>(Collections.nCopies(lead, "a"));
            expected.addAll(words);
            assertEquals(expected, List.of(pdf.words().split(" ")), "lead " + lead);
            assertTrue(pdf.lines().stream().anyMatch(l -> l.text().contains("git commit -m fix")),
                    "lead " + lead + ": the code span stays on one line in\n" + pdf.text());
        }
    }

    @Test
    void aTokenWiderThanTheLineBreaksAtItsSlashes() throws IOException {
        var path = new StringBuilder("/srv");
        IntStream.rangeClosed(1, 30).forEach(i -> path.append("/segment").append(i));
        path.append("/report-final.txt");

        var pdf = renderPdf("Path: " + path + "\n");

        var lines = pdf.lines().stream().map(PdfProbe.TextLine::text).toList();
        assertEquals(List.of("Path: /srv/segment1/segment2/segment3/segment4/segment5/segment6/segment7/segment8/",
                "segment9/segment10/segment11/segment12/segment13/segment14/segment15/segment16/",
                "segment17/segment18/segment19/segment20/segment21/segment22/segment23/segment24/",
                "segment25/segment26/segment27/segment28/segment29/segment30/report-final.txt"), lines);
    }

    @Test
    void aCodeSpanWiderThanTheLineBreaksAtItsSpacesBeforeItsHyphens() throws IOException {
        var command = "deploy " + "--flag-number-one value ".repeat(8) + "--last";

        var pdf = renderPdf("Then `" + command + "` runs.\n");

        assertEquals(List.of("Then deploy " + "--flag-number-one value ".repeat(3).strip(),
                "--flag-number-one value ".repeat(3).strip(),
                "--flag-number-one value ".repeat(2) + "--last runs."),
                pdf.lines().stream().map(PdfProbe.TextLine::text).toList());
    }

    /** {@code fillers} one-line paragraphs, then a three-line paragraph of "tri" and a five-line one of "penta". */
    private static String widowCase(int fillers) {
        var sb = new StringBuilder();
        IntStream.rangeClosed(1, fillers).forEach(i -> sb.append("Filler ").append(i).append(".\n\n"));
        sb.append("tri ".repeat(100).strip()).append("\n\n");
        sb.append("penta ".repeat(72).strip()).append('\n');
        return sb.toString();
    }

    /** How many lines of {@code word} each page holds, as {@code "p<page>:<lines>"}, pages without one left out. */
    private static List<String> linesPerPage(PdfProbe pdf, String word) {
        var counts = new ArrayList<String>();
        IntStream.rangeClosed(1, pdf.pageCount()).forEach(page -> {
            long n = pdf.lines().stream().filter(l -> l.page() == page && l.text().startsWith(word + " ")).count();
            if (n > 0) counts.add("p" + page + ":" + n);
        });
        return counts;
    }

    @Test
    void aParagraphCrossingAPageKeepsTwoLinesOnEachSideAndAShortOneMovesWhole() throws IOException {
        // Each filler moves both paragraphs 20.9 pt down, so across the sweep the page ends at every line of each.
        for (int fillers = 28; fillers <= 40; fillers++) {
            var pdf = renderPdf(widowCase(fillers));

            assertEquals(List.of(fillers <= 33 ? "p1:3" : "p2:3"), linesPerPage(pdf, "tri"), fillers + " fillers");
            var expected = switch (fillers) {
                case 28 -> List.of("p1:5");
                case 29, 30 -> List.of("p1:3", "p2:2");
                case 31 -> List.of("p1:2", "p2:3");
                default -> List.of("p2:5");
            };
            assertEquals(expected, linesPerPage(pdf, "penta"), fillers + " fillers");
        }
    }

    @Test
    void listsKeepTheirMarkersNumbersAndCheckMarks() throws IOException {
        var pdf = renderPdf(PdfCorpus.LISTS);

        assertEquals("""
                • Bullet one
                • Bullet two
                • Nested bullet A
                • Nested bullet B
                • Third level
                • Bullet three
                1. First
                2. Second
                1. Second point one
                2. Second point two
                3. Third
                ✔ Done task
                Open task
                """, pdf.text());
        assertEquals(List.of("Helvetica", "ZapfDingbats"), pdf.fonts());
    }

    @Test
    void anOrderedListCountsFromItsFirstNumber() throws IOException {
        var pdf = renderPdf("7. Seventh\n8. Eighth\n");

        assertEquals("7. Seventh\n8. Eighth\n", pdf.text());
    }

    @Test
    void aBlockQuoteKeepsItsParagraphs() throws IOException {
        var pdf = renderPdf(PdfCorpus.QUOTE);

        assertEquals("Before the quote. A quoted paragraph that is long enough to wrap onto a second line inside the "
                + "quote's indent, so the bar beside it has to run the full height. A second quoted paragraph. After "
                + "the quote.", pdf.words());
    }

    @Test
    void codeBlocksKeepTheirSpacesAndWrapLongLines() throws IOException {
        var pdf = renderPdf(PdfCorpus.CODE);

        assertEquals("""
                Fenced:
                public class Wide {
                    void method() { String s = "a code line far longer than the page is wide,
                which the renderer has to wrap or clip somewhere"; }
                }
                Indented:
                indented   code    keeps   its   spaces
                second line
                """, pdf.text());
        assertEquals(List.of("Courier", "Helvetica"), pdf.fonts());
    }

    @Test
    void aTableKeepsItsCellsRowByRow() throws IOException {
        var pdf = renderPdf(PdfCorpus.TABLE);

        assertEquals("Name Description Count Alpha A short cell 1 Beta A much longer cell whose text cannot fit on "
                + "one line of its column and has to wrap inside the cell 22 Gamma Third 333", pdf.words());
        assertEquals(List.of("Helvetica", "Helvetica-Bold"), pdf.fonts());
    }

    @Test
    void aThematicBreakAddsNoText() throws IOException {
        assertEquals("Above the rule.\nBelow the rule.\n", renderPdf(PdfCorpus.RULE).text());
    }

    @Test
    void aLongDocumentBreaksAcrossPagesInsideItsTableAndCodeBlock() throws IOException {
        var pdf = renderPdf(PdfCorpus.longDocument());

        var expected = new StringBuilder("Long document");
        IntStream.rangeClosed(1, 40).forEach(i -> {
            expected.append(" Paragraph ").append(i).append(" of the long document, written long enough to take two "
                    + "lines of the page so that forty of them fill more than one page on their own.");
        });
        expected.append(" Row Value");
        IntStream.rangeClosed(1, 60).forEach(i -> expected.append(" Row ").append(i).append(" Value ").append(i));
        IntStream.rangeClosed(1, 80).forEach(i -> expected.append(" line ").append(i).append(" of the code block"));
        assertEquals(expected.toString(), pdf.words());
        assertEquals(6, pdf.pageCount());
    }

    @Test
    void latinGreekAndCyrillicExtractAsWrittenOnEveryHost() throws IOException {
        var markdown = String.join("\n\n", PdfCorpus.LATIN, PdfCorpus.LATIN_EXTENDED, PdfCorpus.CYRILLIC,
                PdfCorpus.GREEK);

        var pdf = renderPdf(markdown, FontLibrary.bundledOnly());

        assertEquals(String.join("\n", PdfCorpus.LATIN, PdfCorpus.LATIN_EXTENDED, PdfCorpus.CYRILLIC,
                PdfCorpus.GREEK) + "\n", pdf.text());
        assertEquals(List.of("AAAAAA+LiberationSans (embedded)", "Helvetica"), pdf.fonts().stream()
                .map(f -> f.replaceFirst("^[A-Z]{6}\\+", "AAAAAA+")).toList());
    }

    @Test
    void chineseExtractsAsWrittenWhereTheHostHasAFont() throws IOException {
        Assumptions.assumeTrue(FontLibrary.system().covers(PdfCorpus.CJK),
                "no font this host has covers Chinese, so the PDF draws a missing-glyph mark instead; "
                        + "aCharacterNoFontHasIsDrawnAsAMissingGlyphMark covers that path");

        assertEquals(PdfCorpus.CJK + "\n", renderPdf(PdfCorpus.CJK).text());
    }

    @Test
    void arabicExtractsAsWrittenWhereTheHostHasAFont() throws IOException {
        Assumptions.assumeTrue(FontLibrary.system().covers(PdfCorpus.ARABIC),
                "no font this host has covers Arabic, so the PDF draws a missing-glyph mark instead");

        assertEquals(PdfCorpus.ARABIC + "\n", renderPdf(PdfCorpus.ARABIC).text());
    }

    @Test
    void latinWordsAndBoldInAnArabicLineExtractAsWrittenWhereTheHostHasAFont() throws IOException {
        Assumptions.assumeTrue(FontLibrary.system().covers(PdfCorpus.ARABIC),
                "no font this host has covers Arabic, so the PDF draws a missing-glyph mark instead");

        assertEquals("أنا قادر على Meridian kickoff أكل الزجاج\n",
                renderPdf("أنا **قادر** على Meridian **kickoff** أكل الزجاج").text());
    }

    @Test
    void aCharacterNoFontHasIsDrawnAsAMissingGlyphMark() throws IOException {
        var pdf = renderPdf("Glass " + PdfCorpus.CJK + " end", FontLibrary.bundledOnly());

        assertEquals("Glass " + "□".repeat(PdfCorpus.CJK.length()) + " end\n", pdf.text());
    }

    /** The first filler count, from 30, at which the heading after the fillers starts page 2, its paragraph with it. */
    private int firstFillersMovingHeading(String paragraph) throws IOException {
        for (int fillers = 30; fillers <= 40; fillers++) {
            var markdown = new StringBuilder();
            IntStream.rangeClosed(1, fillers).forEach(i -> markdown.append("Filler ").append(i).append(".\n\n"));
            var pdf = renderPdf(markdown + "## Kept heading\n\n" + paragraph + "\n");
            var heading = pdf.line("Kept heading");
            int next = pdf.lines().indexOf(heading) + 1;
            assertEquals(heading.page(), pdf.lines().get(next).page(), fillers + " fillers: the heading ends a page alone");
            if (heading.page() == 2) return fillers;
        }
        throw new AssertionError("the heading never moved");
    }

    @Test
    void aHeadingMovesWithItsParagraphOnlyWhenTheLinesItMustKeepDoNotFit() throws IOException {
        // A one-line paragraph keeps one line under the heading; three lines keep all three, five keep two.
        assertEquals(List.of(33, 32, 32), List.of(firstFillersMovingHeading("One line."),
                firstFillersMovingHeading("tri ".repeat(100).strip()), firstFillersMovingHeading("penta ".repeat(72).strip())));
    }

    /** {@code fillers} one-line paragraphs, then {@code rest}. */
    private static String afterFillers(int fillers, String rest) {
        return IntStream.rangeClosed(1, fillers).mapToObj(i -> "Filler " + i + ".\n\n").collect(Collectors.joining())
                + rest;
    }

    /** The pages of the lines whose text is one of {@code texts}, in the order they are drawn. */
    private static List<Integer> pagesOf(PdfProbe pdf, String... texts) {
        return pdf.lines().stream().filter(l -> List.of(texts).contains(l.text())).map(PdfProbe.TextLine::page).toList();
    }

    @Test
    void aHeadingThatWrapsKeepsBothItsLinesWithItsParagraph() throws IOException {
        var heading = "## Handing work to another agent with agent_spawn and its many options";
        var moved = new ArrayList<Integer>();
        for (int fillers = 28; fillers <= 40; fillers++) {
            var pdf = renderPdf(afterFillers(fillers, heading + "\n\nThe paragraph under it.\n"));

            var pages = pagesOf(pdf, "Handing work to another agent with agent_spawn and its", "many options",
                    "The paragraph under it.");
            assertEquals(3, pages.size(), fillers + " fillers:\n" + pdf.text());
            assertEquals(1, Set.copyOf(pages).size(), fillers + " fillers: " + pages);
            if (pages.getFirst() == 2) moved.add(fillers);
        }
        assertEquals(32, moved.getFirst());
    }

    @Test
    void aTableKeepsItsHeaderRowWithItsFirstRowAndAHeadingWithBoth() throws IOException {
        var table = "| Key | Meaning |\n|---|---|\n| one | first row |\n| two | second row |\n";
        for (int fillers = 28; fillers <= 40; fillers++) {
            var pdf = renderPdf(afterFillers(fillers, table));
            var withHeading = renderPdf(afterFillers(fillers, "### Keys\n\n" + table));

            assertEquals(1, Set.copyOf(pagesOf(pdf, "Key Meaning", "one first row")).size(), fillers + " fillers");
            assertEquals(1, Set.copyOf(pagesOf(withHeading, "Keys", "Key Meaning", "one first row")).size(),
                    fillers + " fillers");
        }
    }

    @Test
    void aHeadingKeepsTheImageThatFollowsItOnItsPage() throws IOException {
        writeBlankPng(workspace().resolve("chart.png"), 300, 300);
        var moved = new ArrayList<Integer>();
        for (int fillers = 18; fillers <= 34; fillers++) {
            var pdf = renderPdf(afterFillers(fillers, "## Kept heading\n\n![chart](chart.png)\nCaption line.\n"));

            int page = pdf.line("Kept heading").page();
            assertEquals(List.of(page), pdf.imagePages(), fillers + " fillers");
            if (page == 2) moved.add(fillers);
        }
        assertEquals(23, moved.getFirst());
    }

    @Test
    void aHeadingStaysPutWhenTheImageAfterItCannotShareAPageWithIt() throws IOException {
        writeBlankPng(workspace().resolve("tall.png"), 400, 1400);

        var pdf = renderPdf(afterFillers(5, "## Kept heading\n\n![tall](tall.png)\n"));

        assertEquals(1, pdf.line("Kept heading").page());
        assertEquals(List.of(2), pdf.imagePages());
        assertEquals(2, pdf.pageCount());
    }

    @Test
    void anEmojiNoFontHasIsLeftOutWithoutAMarkOrADoubledSpace() throws IOException {
        var pdf = renderPdf("""
                - \uD83D\uDD0D Search
                - Settings \u2699\uFE0F here
                - \uD83D\uDC4D\uD83C\uDFFD Thanks \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 family
                - Flag \uD83C\uDDF8\uD83C\uDDEC and key 1\uFE0F\u20E3 done
                - Missing script \u4E2D stays marked

                | Action | Meaning |
                |---|---|
                | \u23F9 Stop | ends the run \uD83D\uDE80 |
                """, FontLibrary.bundledOnly());

        assertEquals("""
                \u2022 Search
                \u2022 Settings here
                \u2022 Thanks family
                \u2022 Flag and key 1 done
                \u2022 Missing script \u25A1 stays marked
                Action Meaning
                Stop ends the run
                """, pdf.text());
    }

    @Test
    void anEmojiAFontHasIsDrawn() throws IOException {
        var pdf = renderPdf("Copyright \u00A9 and \u2194 arrows\n", FontLibrary.bundledOnly());

        assertEquals("Copyright \u00A9 and \u2194 arrows\n", pdf.text());
    }

    @Test
    void anImageInTheWorkspaceIsEmbeddedByRelativePath() throws IOException {
        writePng(workspace().resolve("images/chart.png"));

        var pdf = renderPdf(PdfCorpus.IMAGE_RELATIVE);

        assertEquals(1, pdf.imageCount());
        assertEquals("\n", pdf.text());
    }

    @Test
    void anImageOutsideTheWorkspaceByDotDotIsRefusedAndItsAltTextDrawn() throws IOException {
        writePng(tempDir.resolve("outside.png"));

        var pdf = renderPdf(PdfCorpus.IMAGE_DOT_DOT);

        assertEquals(0, pdf.imageCount());
        assertEquals("escape\n", pdf.text());
    }

    @Test
    void aFileUrlIsRefusedEvenForAReadableImage() throws IOException {
        var outside = tempDir.resolve("elsewhere/secret.png");
        writePng(outside);

        var pdf = renderPdf(PdfCorpus.imageFileUrl(outside.toUri().toString()));

        assertEquals(0, pdf.imageCount());
        assertEquals("local\n", pdf.text());
    }

    @Test
    void anAbsolutePathOutsideTheWorkspaceIsRefused() throws IOException {
        var outside = tempDir.resolve("elsewhere/secret.png");
        writePng(outside);

        var pdf = renderPdf("![abs](" + outside + ")\n");

        assertEquals(0, pdf.imageCount());
        assertEquals("abs\n", pdf.text());
    }

    @Test
    void aLinkInTheWorkspacePointingOutsideIsRefused() throws IOException {
        var outside = tempDir.resolve("elsewhere/secret.png");
        writePng(outside);
        Files.createSymbolicLink(workspace().resolve("link.png"), outside);

        var pdf = renderPdf("![linked](link.png)\n");

        assertEquals(0, pdf.imageCount());
        assertEquals("linked\n", pdf.text());
    }

    @Test
    void aDataUriImageIsEmbedded() throws IOException {
        var uri = "data:image/png;base64," + Base64.getEncoder().encodeToString(pngBytes());

        var pdf = renderPdf("![inline](" + uri + ")\n");

        assertEquals(1, pdf.imageCount());
    }

    @Test
    void aWebpWhoseColorProfileClaimsFiftyMegabytesDrawsItsAltTextWithoutAllocatingThat() {
        var claimed = 50_000_000;
        var uri = "data:image/webp;base64," + Base64.getEncoder()
                .encodeToString(ImageFixture.webpWithProfile(claimed, 0));
        var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();

        // Only a platform thread's allocation is counted.
        var allocated = CompletableFuture.supplyAsync(() -> {
            var before = threads.getCurrentThreadAllocatedBytes();
            var pdf = assertDoesNotThrow(() -> renderPdf("![false](" + uri + ")\n"));
            assertEquals("false\n", pdf.text());
            return threads.getCurrentThreadAllocatedBytes() - before;
        }, count -> Thread.ofPlatform().start(count)).join();

        assertTrue(allocated < claimed, "allocated " + allocated + " bytes");
    }

    @Test
    void aBmpThatHoldsAPngOfFalseSizeDrawsItsAltText() throws IOException {
        var pdf = renderPdf("![false](data:image/bmp;base64," + Base64.getEncoder()
                .encodeToString(ImageFixture.bmpHoldingAnImage(5, 50_000_000)) + ")\n");

        assertEquals(0, pdf.imageCount());
        assertEquals("false\n", pdf.text());
    }

    @Test
    void aTiffThatHoldsAJpegLargerThanItselfDrawsItsAltText() throws IOException {
        var tiff = ImageFixture.tiffHolding(ImageFixture.jpeg(32, 32, false), 7, Map.of(273, 200, 278, 10));

        var pdf = renderPdf("![false](data:image/tiff;base64," + Base64.getEncoder().encodeToString(tiff) + ")\n");

        assertEquals(0, pdf.imageCount());
        assertEquals("false\n", pdf.text());
    }

    @Test
    void anOrdinaryBmpOrTiffIsEmbeddedAtItsOwnSize() throws IOException {
        for (var format : List.of("bmp", "tiff")) {
            var out = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB), format, out);

            var pdf = renderPdf("![plain](data:image/" + format + ";base64,"
                    + Base64.getEncoder().encodeToString(out.toByteArray()) + ")\n");

            assertEquals(List.of("30.0x15.0"), pdf.imageSizes(), format);
        }
    }

    @Test
    void aRemoteImageIsFetchedThroughTheGuardedClientAndEmbedded() throws IOException {
        var requests = new AtomicInteger();

        var pdf = renderWithRemote(PdfCorpus.IMAGE_HTTPS, transport(requests, 200, pngBytes(), null));

        assertEquals(1, requests.get());
        assertEquals(1, pdf.imageCount());
        assertEquals("\n", pdf.text());
    }

    @Test
    void aRemoteImageTheHeadingAboveItMeasuresIsFetchedOnce() throws IOException {
        var requests = new AtomicInteger();

        var pdf = renderWithRemote("## Chart\n\n![chart](https://images.example.com/chart.png)\n",
                transport(requests, 200, pngBytes(), null));

        assertEquals(1, requests.get());
        assertEquals(1, pdf.imageCount());
        assertEquals("Chart\n", pdf.text());
    }

    @Test
    void aRemoteImageOnALoopbackAddressIsNeverRequested() throws IOException {
        var requests = new AtomicInteger();

        var pdf = renderWithRemote("![internal](http://127.0.0.1:9000/logo.png)\n",
                transport(requests, 200, pngBytes(), null));

        assertEquals(0, requests.get());
        assertEquals(0, pdf.imageCount());
        assertEquals("internal\n", pdf.text());
    }

    @Test
    void aRedirectToALoopbackAddressIsNotFollowed() {
        var requests = new AtomicInteger();

        var pdf = renderWithRemote("![moved](https://images.example.com/logo.png)\n",
                transport(requests, 302, new byte[0], "http://127.0.0.1:9000/logo.png"));

        assertEquals(1, requests.get());
        assertEquals(0, pdf.imageCount());
        assertEquals("moved\n", pdf.text());
    }

    @Test
    void aRemoteImageOverTheSizeCapIsRefused() throws IOException {
        var requests = new AtomicInteger();
        var oversized = Arrays.copyOf(pngBytes(), 10 * 1024 * 1024 + 1);

        var pdf = renderWithRemote("![huge](https://images.example.com/huge.png)\n",
                transport(requests, 200, oversized, null));

        assertEquals(1, requests.get());
        assertEquals(0, pdf.imageCount());
        assertEquals("huge\n", pdf.text());
    }

    @Test
    void aRemoteImageAtTheSizeCapIsEmbedded() throws IOException {
        var requests = new AtomicInteger();
        var atCap = Arrays.copyOf(pngBytes(), 10 * 1024 * 1024);

        var pdf = renderWithRemote("![cap](https://images.example.com/cap.png)\n", transport(requests, 200, atCap, null));

        assertEquals(1, requests.get());
        assertEquals(1, pdf.imageCount());
    }

    @Test
    void aDocumentFetchesAtMostTwentyRemoteImages() throws IOException {
        var requests = new AtomicInteger();
        var markdown = new StringBuilder();
        IntStream.rangeClosed(1, 21).forEach(i ->
                markdown.append("![i").append(i).append("](https://images.example.com/i").append(i).append(".png)\n\n"));

        var pdf = renderWithRemote(markdown.toString(), transport(requests, 200, pngBytes(), null));

        assertEquals(20, requests.get());
        assertEquals(20, pdf.imageCount());
        assertEquals("i21\n", pdf.text());
    }

    @Test
    void aWorkspaceImageAtTheSizeCapIsEmbeddedAndOneByteOverIsRefused() throws IOException {
        Files.write(workspace().resolve("cap.png"), Arrays.copyOf(pngBytes(), 10 * 1024 * 1024));
        Files.write(workspace().resolve("over.png"), Arrays.copyOf(pngBytes(), 10 * 1024 * 1024 + 1));

        var pdf = renderPdf("![cap](cap.png)\n\n![over](over.png)\n");

        assertEquals(1, pdf.imageCount());
        assertEquals("over\n", pdf.text());
    }

    @Test
    void aDataUriImageAtTheSizeCapIsEmbeddedAndOneByteOverIsRefused() throws IOException {
        var cap = dataUri(Arrays.copyOf(pngBytes(), 10 * 1024 * 1024));
        var over = dataUri(Arrays.copyOf(pngBytes(), 10 * 1024 * 1024 + 1));

        var pdf = renderPdf("![cap](" + cap + ")\n\n![over](" + over + ")\n");

        assertEquals(1, pdf.imageCount());
        assertEquals("over\n", pdf.text());
    }

    @Test
    void anImageAtThePixelCapIsEmbeddedAndOneRowOverIsRefused() throws IOException {
        writeBlankPng(workspace().resolve("cap.png"), 8000, 5000);
        writeBlankPng(workspace().resolve("over.png"), 8000, 5001);

        var pdf = renderPdf("![cap](cap.png)\n\n![over](over.png)\n");

        assertEquals(1, pdf.imageCount());
        assertEquals("over\n", pdf.text());
    }

    @Test
    void anImageInASkillsCredentialsOrSkillStateFolderIsRefused() throws IOException {
        writePng(workspace().resolve("skills/mailer/credentials/key.png"));
        writePng(workspace().resolve("skill-state/mailer/token.png"));
        writePng(workspace().resolve("skills/mailer/logo.png"));

        var pdf = renderPdf("![key](skills/mailer/credentials/key.png) ![state](skill-state/mailer/token.png) "
                + "![logo](skills/mailer/logo.png)\n");

        assertEquals(1, pdf.imageCount());
        assertEquals("key state\n", pdf.text());
    }

    @Test
    void anImageInATableCellIsEmbedded() throws IOException {
        var pdf = renderPdf("| a | b |\n|---|---|\n| ![cell](" + dataUri(pngBytes()) + ") | x |\n");

        assertEquals(1, pdf.imageCount());
        assertEquals(List.of("30.0x15.0"), pdf.imageSizes());
        assertEquals("a b\nx\n", pdf.text());
    }

    @Test
    void anImageInAHeadingIsEmbedded() throws IOException {
        var pdf = renderPdf("# Title ![logo](" + dataUri(pngBytes()) + ")\n");

        assertEquals(1, pdf.imageCount());
        assertEquals("Title\n", pdf.text());
    }

    @Test
    void anHtmlImgBlockIsEmbeddedAtTheWidthItAsks() throws IOException {
        var pdf = renderPdf("<div><img src=\"" + dataUri(pngBytes()) + "\" alt=\"chart\" width=\"200\"></div>\n\nafter\n");

        assertEquals(1, pdf.imageCount());
        assertEquals(List.of("150.0x75.0"), pdf.imageSizes());
        assertEquals("after\n", pdf.text());
    }

    @Test
    void anInlineHtmlImgIsEmbeddedAtTheHeightItAsksBetweenItsParagraphsText() throws IOException {
        var pdf = renderPdf("Before <img src=\"" + dataUri(pngBytes()) + "\" height=\"40px\"> after\n");

        assertEquals(1, pdf.imageCount());
        assertEquals(List.of("60.0x30.0"), pdf.imageSizes());
        assertEquals("Before\nafter\n", pdf.text());
    }

    @Test
    void aRefusedHtmlImgDrawsItsAltText() throws IOException {
        writePng(tempDir.resolve("outside.png"));

        var pdf = renderPdf("<img src=\"../outside.png\" alt=\"escape\">\n");

        assertEquals(0, pdf.imageCount());
        assertEquals("escape\n", pdf.text());
    }

    /** Where the content column's middle falls: A4 is 595.28 pt wide and both margins are equal. */
    private static final float PAGE_MIDDLE = PDRectangle.A4.getWidth() / 2;

    private static void assertCentered(PdfProbe.TextLine line) {
        assertEquals(PAGE_MIDDLE, (line.left() + line.right()) / 2, 0.05f, "centered: " + line);
    }

    @Test
    void theReadmeHeaderDrawsAHeadingAndABoldTaglineCentered() throws IOException {
        writePng(workspace().resolve("combined-logo.png"));

        var pdf = renderPdf("""
                <h1 align="center">JClaw - Java-based Enterprise AI Assistant</h1>

                <p align="center">
                  <img src="combined-logo.png" width="650" alt="JClaw Logo">
                </p>

                <p align="center">
                  <strong>JAVA FIRST. NO BLOAT. PURE POWER.</strong>
                </p>

                Body text after.
                """);

        assertEquals("JClaw - Java-based Enterprise AI Assistant\nJAVA FIRST. NO BLOAT. PURE POWER.\nBody text after.\n",
                pdf.text());
        var title = pdf.line("JClaw - Java-based Enterprise AI Assistant");
        assertEquals("Helvetica-Bold", title.font());
        assertEquals(22f, title.size());
        assertCentered(title);
        var tagline = pdf.line("JAVA FIRST. NO BLOAT. PURE POWER.");
        assertEquals("Helvetica-Bold", tagline.font());
        assertEquals(11f, tagline.size());
        assertCentered(tagline);
        var body = pdf.line("Body text after.");
        assertEquals("Helvetica", body.font());
        assertEquals(CONTENT_LEFT, body.left(), 0.01f);
        assertEquals(List.of("487.5x243.8"), pdf.imageSizes());
        assertEquals(PAGE_MIDDLE - 487.5f / 2, pdf.imageLefts().getFirst(), 0.05f);
        assertEquals(List.of("1 JClaw - Java-based Enterprise AI Assistant p1"),
                pdf.outline().stream().map(e -> e.replaceFirst("@\\d+$", "")).toList());
    }

    @Test
    void inlineHtmlStylesTheTextUpToItsClosingTag() throws IOException {
        var pdf = renderPdf("Press <b>bold</b>, <em>it</em>, <code>x.y</code>, <a href=\"https://example.com/k\">site</a>, "
                + "<kbd>Ctrl</kbd> and <strong>b <i>bi</i></strong> end.<br>Next\n");

        assertEquals("Press bold, it, x.y, site, Ctrl and b bi end.\nNext\n", pdf.text());
        assertEquals(List.of("Press=Helvetica", "bold,=Helvetica-Bold", "it,=Helvetica-Oblique", "x.y,=Courier",
                "site,=Helvetica", "Ctrl=Helvetica", "and=Helvetica", "b=Helvetica-Bold", "bi=Helvetica-BoldOblique",
                "end.=Helvetica"), pdf.lines().getFirst().words());
        assertEquals(List.of("uri https://example.com/k"), pdf.links());
    }

    @Test
    void closingTagsThatMatchNoOpenTagAreIgnoredInLinearTime() throws IOException {
        var pdf = renderPdfWithin(Duration.ofSeconds(5), "a " + "<b>".repeat(70_000) + "x" + "</i>".repeat(70_000) + "\n");

        assertEquals("a x\n", pdf.text());
        assertEquals(List.of("a=Helvetica", "x=Helvetica-Bold"), pdf.lines().getFirst().words());
    }

    @Test
    void anHtmlBlockDrawsItsHeadingsParagraphsBreaksAndLinksAndCentersWhatItsDivCenters() throws IOException {
        var pdf = renderPdf("""
                <div align="center">
                <h2>Centered <code>two</code></h2>
                <p>Line one<br>Line <em>two</em> with <a href="#centered-two">a jump</a></p>
                </div>
                <section><h3>Left heading</h3><span>plain <u>underlined</u> text</span></section>
                """);

        assertEquals("Centered two\nLine one\nLine two with a jump\nLeft heading\nplain underlined text\n", pdf.text());
        var heading = pdf.line("Centered two");
        assertEquals(List.of("Centered=Helvetica-Bold", "two=Courier-Bold"), heading.words());
        assertEquals(18f, heading.size());
        assertCentered(heading);
        assertCentered(pdf.line("Line one"));
        assertCentered(pdf.line("Line two with a jump"));
        var left = pdf.line("Left heading");
        assertEquals(15f, left.size());
        assertEquals(CONTENT_LEFT, left.left(), 0.01f);
        assertEquals(CONTENT_LEFT, pdf.line("plain underlined text").left(), 0.01f);
        var outline = pdf.outline();
        assertEquals(List.of("1 Centered two", "2 Left heading"),
                outline.stream().map(e -> e.replaceFirst(" p\\d+@\\d+$", "")).toList());
        assertEquals(List.of("goto " + outline.getFirst().substring(outline.getFirst().lastIndexOf(' ') + 1)), pdf.links());
    }

    @Test
    void anHtmlBlockFetchesNothingButItsImages() throws IOException {
        var requests = new AtomicInteger();

        var pdf = renderWithRemote("""
                <div>
                <link rel="stylesheet" href="https://images.example.com/site.css">
                <style>p { color: red }</style>
                <script src="https://images.example.com/app.js">alert(1)</script>
                <iframe src="https://images.example.com/frame.html"></iframe>
                <video src="https://images.example.com/clip.mp4"></video>
                <object data="https://images.example.com/thing.svg"></object>
                Shown <img src="https://images.example.com/logo.png" alt="logo">
                </div>
                """, transport(requests, 200, pngBytes(), null));

        assertEquals(1, requests.get());
        assertEquals(1, pdf.imageCount());
        assertEquals("Shown\n", pdf.text());
    }

    @Test
    void anHtmlBlockNestedFiftyThousandDeepDrawsItsText() throws IOException {
        var pdf = renderPdf("<div>" + "<div>".repeat(50_000) + "deep" + "</div>".repeat(50_000) + "</div>\n");

        assertEquals("deep\n", pdf.text());
    }

    @Test
    void aNarrowColumnBesideAnUnbreakableTokenKeepsItsWords() throws IOException {
        var pdf = renderPdf("| Region | SHA-512 |\n|---|---|\n| North | " + SHA_512_OF_EMPTY + " |\n");

        assertEquals("Region SHA-512\nNorth " + SHA_512_OF_EMPTY.substring(0, 73) + "\n"
                + SHA_512_OF_EMPTY.substring(73) + "\n", pdf.text());
    }

    @Test
    void aTableWithMoreColumnsThanThePageHoldsStillRendersEveryCell() throws IOException {
        var letters = "abcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrs";
        var header = new StringBuilder("|");
        var rule = new StringBuilder("|");
        IntStream.range(0, letters.length()).forEach(i -> {
            header.append(' ').append(letters.charAt(i)).append(" |");
            rule.append("---|");
        });

        var pdf = renderPdf(header + "\n" + rule + "\n");

        assertEquals(letters, pdf.words().replace(" ", ""));
        assertEquals(1, pdf.pageCount());
    }

    @Test
    void aDeeplyNestedQuoteOrListKeepsItsLinesWhole() throws IOException {
        var markdown = new StringBuilder("> ".repeat(40)).append("deep text\n\n");
        var expected = new StringBuilder("deep text\n");
        IntStream.range(0, 32).forEach(i -> {
            markdown.repeat("  ", i).append("- level ").append(i).append('\n');
            expected.append("• level ").append(i).append('\n');
        });

        var pdf = renderPdf(markdown.toString());

        assertEquals(expected.toString(), pdf.text());
    }

    // --- Edge cases ---

    @Test
    void writeHtmlCreatesParentDirectories() throws IOException {
        var target = tempDir.resolve("sub/dir/output.html");
        DocumentWriter.writeHtml(target, "# Nested");

        assertTrue(Files.exists(target), "Should create parent directories");
    }

    @Test
    void writeDocxWithEmptyMarkdown() throws IOException {
        var target = tempDir.resolve("empty.docx");
        DocumentWriter.writeDocx(target, "");

        assertTrue(Files.exists(target), "DOCX from empty markdown should still create a file");
    }

    @Test
    void writeDocxWithBlockQuoteVisitsBlockQuoteBranch() throws IOException {
        // Exercises DocxVisitor.visitBlockQuote: the markdown engine emits a BlockQuote node for "> ..." lines.
        var markdown = """
                # Quoted

                > This is a quoted paragraph.
                > Continuation of the quote.

                Normal paragraph after the quote.
                """;
        var target = tempDir.resolve("blockquote.docx");
        DocumentWriter.writeDocx(target, markdown);

        assertTrue(Files.exists(target));
        assertTrue(Files.size(target) > 0, "DOCX with blockquote should not be empty");
    }

    @Test
    void writeDocxWithOrderedListVisitsOrderedListBranch() throws IOException {
        // Exercises DocxVisitor.visitOrderedList.
        var markdown = """
                # Numbered

                1. First item
                2. Second item
                3. Third item
                """;
        var target = tempDir.resolve("ordered-list.docx");
        DocumentWriter.writeDocx(target, markdown);

        assertTrue(Files.exists(target));
        assertTrue(Files.size(target) > 0);
    }

    @Test
    void writeDocxWithBulletListAndCodeFence() throws IOException {
        // Covers visit(BulletList) and visit(FencedCodeBlock).
        var markdown = """
                # Mixed elements

                - Bullet one
                - Bullet two

                ```
                code-fence-line-one
                code-fence-line-two
                ```
                """;
        var target = tempDir.resolve("mixed.docx");
        DocumentWriter.writeDocx(target, markdown);

        assertTrue(Files.exists(target));
        assertTrue(Files.size(target) > 0);
    }
}
