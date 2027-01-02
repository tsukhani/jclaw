import agents.ToolRegistry;
import com.google.gson.JsonObject;
import models.Agent;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.OcrHealthProbe;
import services.OcrInstallHint;
import tools.DocumentsTool;
import tools.FileSystemTools;
import utils.BuiltInSkills;
import utils.TikaHolder;
import utils.ToolErrorTemplates;
import utils.WebExtraction;

import javax.imageio.ImageIO;

import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/**
 * {@link DocumentsTool}: the collision-avoidance path helpers behind {@link DocumentsTool#writeDocument},
 * {@code readDocument}'s OCR handling and the {@code execute} actions, against a real tmp dir.
 * Rendering is covered in DocumentWriterTest.
 */
class DocumentsToolTest extends TransactionalUnitTest {

    private Path tmp;

    @BeforeEach
    void setup() throws Exception {
        tmp = Files.createTempDirectory("docs-tool-test-");
    }

    @AfterEach
    void teardown() throws Exception {
        if (tmp != null) {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception _) {}
                });
            }
        }
    }

    @Test
    void noConflict_returnsDesiredPath() {
        var desired = tmp.resolve("fresh.docx");
        var out = DocumentsTool.resolveNonConflicting(desired);
        assertEquals(desired, out);
    }

    /**
     * Single-collision suffix resolution across the filename shapes the
     * helper has to handle: regular extension, spaces-and-hyphens, no
     * extension, and the dot-file edge case (leading dot is part of the
     * base name, not an extension separator).
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "existingFile_picksFirstFreeSuffix             | report.docx                          | report-1.docx",
            "nameWithSpacesAndHyphens_suffixesBeforeExt    | Shiva Play - ENHANCED VERSION.docx   | Shiva Play - ENHANCED VERSION-1.docx",
            "noExtension_suffixesAtEnd                     | README                               | README-1",
            "hiddenDotFile_treatsLeadingDotAsPartOfBase    | .hidden                              | .hidden-1"
    })
    void resolveNonConflicting_singleCollisionShapes(String label, String fileName, String expected) throws Exception {
        var desired = tmp.resolve(fileName);
        Files.writeString(desired, "x");
        var out = DocumentsTool.resolveNonConflicting(desired);
        assertEquals(tmp.resolve(expected), out);
    }

    @Test
    void multipleExisting_skipsToNextFree() throws Exception {
        Files.writeString(tmp.resolve("report.docx"), "x");
        Files.writeString(tmp.resolve("report-1.docx"), "x");
        Files.writeString(tmp.resolve("report-2.docx"), "x");
        var out = DocumentsTool.resolveNonConflicting(tmp.resolve("report.docx"));
        assertEquals(tmp.resolve("report-3.docx"), out);
    }

    @Test
    void aJsonFileReadsAsWrittenWithItsBracketsAndNesting() throws Exception {
        var json = "{\"name\":\"widget\",\"tags\":[\"a\",\"b\"],\"nested\":{\"ok\":true,\"note\":null}}";
        var file = tmp.resolve("data.json");
        Files.writeString(file, json);

        // Tika's text parser ends what it extracts with a newline of its own, as it does for a .txt.
        assertEquals(json + "\n", DocumentsTool.readDocument(file));
    }

    @ParameterizedTest
    @CsvSource({"xlsx", "xls"})
    void aSpreadsheetsDatesReadWithTheirMonthsAndDaysInFullAsTheSheetShowsThem(String type) throws Exception {
        var file = tmp.resolve("dates." + type);
        var formats = List.of("dddd, mmmm d, yyyy", "[$-F800]dddd\\,\\ mmmm\\ dd\\,\\ yyyy", "mmmm yyyy", "d-mmm-yy", "h:mm AM/PM", "#,##0.00");
        try (var book = WorkbookFactory.create(type.equals("xlsx")); var out = Files.newOutputStream(file)) {
            var row = book.createSheet("Dates").createRow(0);
            IntStream.range(0, formats.size()).forEach(i -> {
                var style = book.createCellStyle();
                style.setDataFormat(book.createDataFormat().getFormat(formats.get(i)));
                var cell = row.createCell(i);
                cell.setCellValue(DateUtil.getExcelDate(LocalDateTime.of(2026, 12, 27, 15, 4)));
                cell.setCellStyle(style);
            });
            book.write(out);
        }

        var read = "Dates\n\tSunday, December 27, 2026\tSunday, December 27, 2026\tDecember 2026\t27-Dec-26\t3:04 PM\t46,383.63";
        assertEquals(read, DocumentsTool.readDocument(file).strip());
        assertEquals(read, WebExtraction.extractWithTika(TikaHolder.TIKA, Files.readAllBytes(file), "",
                "https://docs.example.com/dates." + type), "a fetched spreadsheet");
    }

    // ----- JCLAW-177: Tika TesseractOCRParser integration ---------------------

    @Test
    void readDocument_imageWithText_extractsTextViaTesseract() throws Exception {
        // Skip when the binary isn't installed — the assertion below would
        // otherwise spuriously fail on hosts that haven't run apt-get install
        // tesseract-ocr / brew install tesseract. The companion test below
        // covers the missing-tesseract code path independently.
        var probe = OcrHealthProbe.probe();
        Assumptions.assumeTrue(probe.available(),
                "tesseract not on PATH (" + probe.reason() + ") — skipping OCR happy-path test");

        var img = renderTextPng("OCR Hello World", 800, 200);
        var file = tmp.resolve("ocr-sample.png");
        ImageIO.write(img, "png", file.toFile());

        var result = DocumentsTool.readDocument(file);

        // Tesseract sometimes reads "Hello World" with stray punctuation around
        // it depending on the rendered font's hinting; substring-match is the
        // realistic assertion. A non-blank result that contains "Hello" is
        // already proof OCR fired (a no-op parser would return empty text).
        assertTrue(result.toLowerCase().contains("hello"),
                "Expected OCR to extract 'Hello' from rendered image, got: " + result);
    }

    /** A parser looks for tesseract once, when it is built, so each folder needs a parser of its own (JF-1679). */
    @Test
    void ocrRunsTheTesseractInTheConfiguredFolderAndNoOther() throws Exception {
        var folder = Files.createDirectory(tmp.resolve("tesseract-folder"));
        var program = folder.resolve("tesseract");
        // Tesseract writes what it read to its second argument plus .txt. Tika sends it the picture's name on its input, and
        // fails with "Illegal IOException" when the program has ended before the name is written.
        Files.writeString(program,
                "#!/bin/sh\n[ \"$#\" -gt 1 ] && cat > /dev/null && printf 'read by the configured one' > \"$2.txt\"\nexit 0\n");
        Files.setPosixFilePermissions(program, PosixFilePermissions.fromString("rwx------"));
        var picture = tmp.resolve("sign.png");
        ImageIO.write(renderTextPng("STOP", 400, 200), "png", picture.toFile());

        assertEquals("read by the configured one",
                DocumentsTool.readDocument(picture, TikaHolder.withTesseractIn(folder.toString())).strip());

        var empty = Files.createDirectory(tmp.resolve("no-tesseract-here"));
        assertTrue(DocumentsTool.readDocument(picture, TikaHolder.withTesseractIn(empty.toString()))
                .startsWith("(Document parsed but contained no extractable text: sign.png)"));
    }

    @Test
    void aTesseractFolderThatIsNoneLeavesOcrToThePath() throws Exception {
        var picture = tmp.resolve("sign.png");
        ImageIO.write(renderTextPng("STOP", 400, 200), "png", picture.toFile());
        var onPath = DocumentsTool.readDocument(picture, TikaHolder.withTesseractIn(null));

        assertEquals(onPath, DocumentsTool.readDocument(picture, TikaHolder.withTesseractIn(tmp.resolve("missing").toString())));
        assertEquals(onPath, DocumentsTool.readDocument(picture, TikaHolder.withTesseractIn(" ")));
    }

    @Test
    void readDocument_imageWithNoText_andProbeUnavailable_returnsClearHint() throws Exception {
        // Render a blank PNG so Tika legitimately returns empty text, then
        // force the probe into the "unavailable" state so the diagnostic
        // appends. This exercises the JCLAW-177 error-surfacing path on hosts
        // where tesseract is actually installed (the developer's machine).
        var saved = OcrHealthProbe.lastResult();
        try {
            OcrHealthProbe.setForTest(new OcrHealthProbe.ProbeResult(
                    false, null, "tesseract --version exited 127: command not found"));

            var img = new BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB);
            var g = img.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 20, 20);
            g.dispose();
            var file = tmp.resolve("blank.png");
            ImageIO.write(img, "png", file.toFile());

            var result = DocumentsTool.readDocument(file);

            assertTrue(result.contains("tesseract"),
                    "Expected diagnostic to name 'tesseract', got: " + result);
            // The install command for THIS host, not a list of every platform's. The
            // agent reads this string when OCR silently returns nothing, so on Windows
            // the old brew/apt wording sent it to two package managers that are not there.
            assertTrue(result.contains(OcrInstallHint.current()),
                    "Expected the shared per-OS install hint, got: " + result);
        } finally {
            OcrHealthProbe.setForTest(saved);
        }
    }

    @Test
    void anEmptyParseBeforeTheBootProbeHasRunAnswersAsItWouldAfter() throws Exception {
        // The boot probe runs off the boot thread (JF-270), so a document can arrive before it has.
        var saved = OcrHealthProbe.lastResult();
        try {
            var file = tmp.resolve("blank-early.png");
            ImageIO.write(new BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB), "png", file.toFile());
            OcrHealthProbe.setForTest(null);

            var early = DocumentsTool.readDocument(file);
            var probed = OcrHealthProbe.lastResult();
            OcrHealthProbe.setForTest(probed);

            assertEquals(DocumentsTool.readDocument(file), early);
            assertNotEquals("tesseract probe has not run yet", probed.reason());
        } finally {
            OcrHealthProbe.setForTest(saved);
        }
    }

    @Test
    void readDocument_pdfWithEmbeddedImage_doesNotThrowOnInlineImageExtraction() throws Exception {
        // Regression for the JCLAW-177 follow-up: extractInlineImages=true
        // routes embedded PDF images through Tika's ImageGraphicsEngine, which
        // calls org.apache.pdfbox.tools.imageio.ImageIOUtil. That class lives
        // in the pdfbox-tools artifact; an over-eager exclude in
        // build.gradle.kts previously dropped pdfbox-tools entirely,
        // causing NoClassDefFoundError when an agent fed a scanned PDF to
        // the documents tool. Build a synthetic PDF with one embedded image
        // and assert the extraction completes — no exception, real result.
        var img = renderTextPng("PDF OCR Hello World", 600, 200);
        var pdfPath = tmp.resolve("scanned.pdf");
        try (var pdf = new PDDocument()) {
            var page = new PDPage();
            pdf.addPage(page);
            var pdImg = LosslessFactory
                    .createFromImage(pdf, img);
            try (var cs = new PDPageContentStream(pdf, page)) {
                cs.drawImage(pdImg, 50, 400, 500, 200);
            }
            pdf.save(pdfPath.toFile());
        }

        var result = DocumentsTool.readDocument(pdfPath);

        // Whether OCR'd text comes back depends on tesseract availability —
        // either way, the call must NOT throw NoClassDefFoundError, and the
        // response must be a normal tool string (not a stack trace).
        assertNotNull(result);
        assertFalse(result.contains("NoClassDefFoundError"),
                "PDF inline-image extraction must not throw NoClassDef, got: " + result);
        assertFalse(result.contains("ImageIOUtil"),
                "Diagnostic must not mention ImageIOUtil — that means pdfbox-tools is missing again. Got: " + result);
    }

    @Test
    void readDocument_scannedPdf_whenOcrToggleOff_returnsHardErrorAndSkipsTesseract() throws Exception {
        // Regression: with ocr.tesseract.enabled=false the documents tool was
        // still hitting Tesseract on scanned PDFs. Tika's AutoDetectParser
        // service-loads TesseractOCRParser by default whenever the binary is
        // on PATH, so an empty ParseContext is NOT sufficient — TesseractOCRConfig
        // skipOcr=true plus PDFParserConfig's TextPolicy.EXTRACT are the load-
        // bearing settings.
        //
        // Contract: when the toggle is off and a document yields no extractable
        // text, the tool returns an "Error: ..." string (not a soft hint) so the
        // LLM treats it as a real tool failure and reliably surfaces the cause
        // to the user instead of muddling around an inline note.
        var saved = ConfigService.get("ocr.tesseract.enabled", "true");
        try {
            ConfigService.set("ocr.tesseract.enabled", "false");

            var img = renderTextPng("PDF OCR Hello World", 600, 200);
            var pdfPath = tmp.resolve("scanned-ocr-off.pdf");
            try (var pdf = new PDDocument()) {
                var page = new PDPage();
                pdf.addPage(page);
                var pdImg = LosslessFactory
                        .createFromImage(pdf, img);
                try (var cs = new PDPageContentStream(pdf, page)) {
                    cs.drawImage(pdImg, 50, 400, 500, 200);
                }
                pdf.save(pdfPath.toFile());
            }

            var result = DocumentsTool.readDocument(pdfPath);

            assertFalse(result.toLowerCase().contains("hello"),
                    "OCR must not fire when toggle is off — got OCR'd text: " + result);
            assertTrue(result.startsWith("Error:"),
                    "Expected hard 'Error:' prefix when toggle is off so the LLM surfaces the failure, got: " + result);
            assertTrue(result.contains("OCR is disabled in Settings"),
                    "Expected error to name the toggle so the user knows where to fix it, got: " + result);
        } finally {
            ConfigService.set("ocr.tesseract.enabled", saved);
        }
    }

    @Test
    void readDocument_blankImage_andProbeAvailable_omitsDiagnostic() throws Exception {
        // Mirror image of the above: when probe says tesseract is fine, an
        // empty extraction is a real "no text in this document" — don't
        // muddy the response with a misleading install hint.
        var saved = OcrHealthProbe.lastResult();
        try {
            OcrHealthProbe.setForTest(new OcrHealthProbe.ProbeResult(
                    true, "tesseract 5.5.2 (test stub)", null));

            var img = new BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB);
            var g = img.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 20, 20);
            g.dispose();
            var file = tmp.resolve("blank-with-probe-ok.png");
            ImageIO.write(img, "png", file.toFile());

            var result = DocumentsTool.readDocument(file);

            assertFalse(result.contains("tesseract is unavailable"),
                    "Diagnostic must not appear when probe says tesseract is available, got: " + result);
        } finally {
            OcrHealthProbe.setForTest(saved);
        }
    }

    private static BufferedImage renderTextPng(String text, int w, int h) {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.setColor(Color.BLACK);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 64));
            g.drawString(text, 30, h / 2 + 20);
        } finally {
            g.dispose();
        }
        return img;
    }

    // ----- pre-existing collision-helper coverage -----------------------------

    @Test
    void replaceFinalSegment_flatPath() {
        assertEquals("new.docx",
                DocumentsTool.replaceFinalSegment("old.docx", "new.docx"));
    }

    @Test
    void replaceFinalSegment_nestedPath() {
        assertEquals("reports/q4/new.docx",
                DocumentsTool.replaceFinalSegment("reports/q4/old.docx", "new.docx"));
    }

    // ----- execute() dispatcher branches ------------------------------------

    @Test
    void execute_unknownActionReturnsError() {
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-unknown-action");
        var result = tool.execute(
                "{\"action\":\"nonsenseAction\",\"path\":\"foo.txt\"}", agent);
        assertTrue(result.startsWith("Error"));
        assertTrue(result.contains("Unknown action"));
    }

    @Test
    void execute_writeDocumentWithoutContentReturnsError() {
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-no-content");
        var result = tool.execute(
                "{\"action\":\"writeDocument\",\"path\":\"out.html\",\"content\":\"\"}", agent);
        assertTrue(result.startsWith("Error"));
        assertTrue(result.contains("requires 'content'"), "got: " + result);
    }

    @Test
    void execute_writeDocumentUnknownFormatReturnsError() {
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-bad-format");
        var result = tool.execute(
                "{\"action\":\"writeDocument\",\"path\":\"out.xyz\",\"content\":\"# Hello\"}", agent);
        assertTrue(result.startsWith("Error"));
    }

    @Test
    void execute_writeDocumentExplicitUnsupportedFormatReturnsError() {
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-unsupported-format");
        var result = tool.execute(
                "{\"action\":\"writeDocument\",\"path\":\"out.html\",\"content\":\"# x\",\"format\":\"txt\"}",
                agent);
        assertTrue(result.startsWith("Error"));
        assertTrue(result.contains("Unsupported format"), "got: " + result);
    }

    @Test
    void execute_renderDocumentRequiresSourcePath() {
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-render-no-src");
        var result = tool.execute(
                "{\"action\":\"renderDocument\",\"path\":\"out.html\"}", agent);
        assertTrue(result.startsWith("Error"));
        assertTrue(result.contains("sourcePath"), "got: " + result);
    }

    @Test
    void execute_renderDocumentMissingSourceFileReturnsError() {
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-render-missing");
        var result = tool.execute(
                "{\"action\":\"renderDocument\",\"path\":\"out.html\",\"sourcePath\":\"does-not-exist.md\"}",
                agent);
        assertTrue(result.startsWith("Error"));
        assertTrue(result.contains("not found"), "got: " + result);
    }

    // ----- appendDocument branches -------------------------------------------

    /** The action's name, and the filesystem tool's, which models send to this tool too. */
    private static final List<String> APPEND_ACTIONS = List.of("appendDocument", "appendFile");

    private static String append(String action, String path, String content) {
        var args = new JsonObject();
        args.addProperty("action", action);
        args.addProperty("path", path);
        args.addProperty("content", content);
        return args.toString();
    }

    @Test
    void execute_appendDocumentRequiresContent() {
        var agent = freshAgent("docs-append-no-content");
        for (var action : APPEND_ACTIONS) {
            assertEquals("Error: appendDocument requires 'content' (markdown to append).",
                    new DocumentsTool().execute(append(action, "draft.md", ""), agent), action);
        }
        assertFalse(Files.exists(AgentService.workspacePath(agent.name).resolve("draft.md")));
    }

    @Test
    void execute_appendDocumentRejectsBinaryExtension() {
        // Cannot append text to .docx/.pdf — the LLM gets a redirect to .md.
        var agent = freshAgent("docs-append-binary");
        for (var action : APPEND_ACTIONS) {
            assertEquals("Error: Cannot append text to a binary format (.docx). Use a .md draft file instead: "
                            + "appendDocument(path=\"final.md\", content=...), then renderDocument(sourcePath=\"final.md\", "
                            + "path=\"final.docx\") to produce the final .docx.",
                    new DocumentsTool().execute(append(action, "final.docx", "hi"), agent), action);
        }
        assertFalse(Files.exists(AgentService.workspacePath(agent.name).resolve("final.docx")));
    }

    @Test
    void execute_appendDocumentCreatesDraftWhenMissing() throws Exception {
        var agent = freshAgent("docs-append-create");
        assertEquals("Draft created: drafts/new-draft.md (11 chars). Use appendDocument for more chunks, then renderDocument"
                        + " to produce the final document.",
                new DocumentsTool().execute(append("appendDocument", "drafts/new-draft.md", "first chunk"), agent));
        assertEquals("first chunk",
                Files.readString(AgentService.workspacePath(agent.name).resolve("drafts/new-draft.md")));
    }

    @Test
    void execute_appendDocumentAppendsToExisting() throws Exception {
        var agent = freshAgent("docs-append-extend");
        var draft = AgentService.workspacePath(agent.name).resolve("drafts/chunked.md");
        Files.createDirectories(draft.getParent());
        Files.writeString(draft, "# hé\n");
        assertEquals("Appended 5 chars to drafts/chunked.md (total 11 bytes). Call renderDocument when all chunks are added.",
                new DocumentsTool().execute(append("appendDocument", "drafts/chunked.md", "chunk"), agent));
        assertEquals("# hé\nchunk", Files.readString(draft));
    }

    /** A SKILL.md changes only through a write that bumps its version, which copies installed elsewhere wait for (JF-64). */
    @Test
    void appendingToASkillDefinitionIsRefused() throws Exception {
        var agent = freshAgent("docs-append-skill");
        var skills = AgentService.workspacePath(agent.name).resolve("skills");
        var definition = Files.createDirectories(skills.resolve("x")).resolve("SKILL.md");
        Files.writeString(definition, "---\nname: x\nversion: 1.0.0\n---\nDo it.\n");
        var before = Files.readAllBytes(definition);

        var refusal = ToolErrorTemplates.fsAppendUnsupported();
        for (var action : APPEND_ACTIONS) {
            for (var path : List.of("skills/x/SKILL.md", "skills/not-there/SKILL.md")) {
                var result = new DocumentsTool().executeRich(append(action, path, "More.\n"), agent);
                assertEquals(ToolErrorTemplates.render(refusal), result.text(), action + " " + path);
                assertEquals(ToolRegistry.ToolResult.error(refusal), result, action + " " + path);
            }
        }
        assertArrayEquals(before, Files.readAllBytes(definition));
        assertFalse(Files.exists(skills.resolve("not-there")));
    }

    @Test
    void anAgentAppendsToTheOtherFilesOfItsOwnSkill() throws Exception {
        var agent = freshAgent("docs-append-skill-notes");
        assertEquals("Draft created: skills/x/references/notes.md (5 chars). Use appendDocument for more chunks, then"
                        + " renderDocument to produce the final document.",
                new DocumentsTool().execute(append("appendDocument", "skills/x/references/notes.md", "notes"), agent));
        assertEquals("notes",
                Files.readString(AgentService.workspacePath(agent.name).resolve("skills/x/references/notes.md")));
    }

    @Test
    void appendDocumentCannotWriteIntoSkillCreatorForANonMainAgent() throws Exception {
        var agent = freshAgent("docs-append-built-in");
        var skills = AgentService.workspacePath(agent.name).resolve("skills");
        for (var skill : BuiltInSkills.NAMES) {
            var notes = Files.createDirectories(skills.resolve(skill)).resolve("notes.md");
            Files.writeString(notes, "shipped " + skill);
            for (var file : List.of("notes.md", "SKILL.md", "new.md")) {
                var path = "skills/" + skill + "/" + file;
                var refusal = new FileSystemTools().execute(append("appendFile", path, "x"), agent);
                assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.fsReadOnly(agent.name)), refusal, path);
                for (var action : APPEND_ACTIONS) {
                    assertEquals(refusal, new DocumentsTool().execute(append(action, path, "x"), agent), action + " " + path);
                }
            }
            assertEquals("shipped " + skill, Files.readString(notes));
            assertFalse(Files.exists(skills.resolve(skill).resolve("new.md")), skill);
        }
    }

    @Test
    void theMainAgentAppendsInsideABuiltInSkill() throws Exception {
        Fixtures.deleteDatabase();
        var main = AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1");
        var skill = AgentService.workspacePath(Agent.MAIN_AGENT_NAME).resolve("skills/skill-creator");
        // A skill folder without its SKILL.md makes main's next seed of that skill fail (JF-915).
        var made = !Files.exists(skill);
        var probe = skill.resolve("jf64-probe.md");
        try {
            assertEquals("Draft created: skills/skill-creator/jf64-probe.md (4 chars). Use appendDocument for more chunks, then"
                            + " renderDocument to produce the final document.",
                    new DocumentsTool().execute(append("appendDocument", "skills/skill-creator/jf64-probe.md", "main"), main));
            assertEquals("main", Files.readString(probe));
        } finally {
            Files.deleteIfExists(probe);
            if (made) Files.deleteIfExists(skill);
        }
    }

    /** As the filesystem tool refuses it (JF-361): what a tool showed in a credential's place is not the credential. */
    @Test
    void anAppendThatCarriesACredentialsMaskIsRefusedAndOneToAFileHoldingMasksIsNot() throws Exception {
        var agent = freshAgent("docs-append-mask");
        var draft = AgentService.workspacePath(agent.name).resolve("masking.md");
        Files.writeString(draft, "A key shows as [redacted].\n");

        for (var mask : List.of("KEY=[redacted]", "KEY=[masked: DEMO_API_KEY]")) {
            var refusal = new FileSystemTools().execute(append("appendFile", "masking.md", mask), agent);
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.fsMaskInWrite("'masking.md'")), refusal, mask);
            for (var action : APPEND_ACTIONS) {
                assertEquals(refusal, new DocumentsTool().execute(append(action, "masking.md", mask), agent), action + mask);
            }
        }
        assertEquals("A key shows as [redacted].\n", Files.readString(draft));

        assertEquals("Appended 5 chars to masking.md (total 32 bytes). Call renderDocument when all chunks are added.",
                new DocumentsTool().execute(append("appendDocument", "masking.md", "More."), agent));
    }

    @Test
    void anAppendBelowARegularFileFailsAsTheFilesystemToolsDoes() throws Exception {
        var agent = freshAgent("docs-append-blocked");
        var blocker = AgentService.workspacePath(agent.name).resolve("blocker.txt");
        Files.writeString(blocker, "i am a file");

        var failure = new FileSystemTools().execute(append("appendFile", "blocker.txt/child.md", "x"), agent);
        assertTrue(failure.startsWith("Error: Appending to the file failed: "), failure);
        for (var action : APPEND_ACTIONS) {
            assertEquals(failure, new DocumentsTool().execute(append(action, "blocker.txt/child.md", "x"), agent), action);
        }
        assertEquals("i am a file", Files.readString(blocker));
    }

    @Test
    void execute_pathTraversalReturns400StyleError() {
        // AgentService.acquireWorkspacePath throws SecurityException for ../
        // escapes; execute() maps that to a deterministic error string.
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-traversal");
        var result = tool.execute(
                "{\"action\":\"readDocument\",\"path\":\"../../etc/passwd\"}", agent);
        assertTrue(result.startsWith("Error"));
        assertTrue(result.contains("escapes"), "must surface SecurityException as escape: " + result);
    }

    // ----- output-extension correction ---------------------------------------

    @ParameterizedTest(name = "withFormatExtension[{0}]")
    @CsvSource(delimiter = '|', value = {
            "ReplacesMdToPdf   | report.md  | pdf  | report.pdf",
            "ReplacesPdfToDocx | report.pdf | docx | report.docx",
            "AppendsWhenNoExt  | report     | pdf  | report.pdf",
            "AppendsToDotfile  | .gitignore | pdf  | .gitignore.pdf"
    })
    void withFormatExtension_replacesOrAppends(String label, String fileName, String format, String expected) {
        assertEquals(expected, DocumentsTool.withFormatExtension(fileName, format));
    }

    @Test
    void execute_writeDocumentPdfFormatToMdPathProducesPdfFile() throws Exception {
        // Reproduces the append->render footgun: an explicit pdf format handed a
        // .md target must yield a .pdf file with real PDF bytes, not a .md file
        // whose name lies about its binary contents.
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-ext-correct");
        var result = tool.execute(
                "{\"action\":\"writeDocument\",\"path\":\"report.md\","
                        + "\"format\":\"pdf\",\"content\":\"# Audit\\n\\nBody text.\"}",
                agent);

        assertFalse(result.startsWith("Error"), "write failed: " + result);
        assertTrue(result.contains("report.pdf"), "response must reference the .pdf name: " + result);
        assertFalse(result.contains("report.md"), "response must not reference the .md path: " + result);

        var workspace = AgentService.workspacePath("docs-ext-correct");
        assertTrue(Files.exists(workspace.resolve("report.pdf")), "report.pdf must exist");
        assertFalse(Files.exists(workspace.resolve("report.md")), "report.md must NOT be written");
        var head = Files.readAllBytes(workspace.resolve("report.pdf"));
        var magic = new String(head, 0, 4, StandardCharsets.ISO_8859_1);
        assertEquals("%PDF", magic, "written file must be a real PDF");
    }

    @Test
    void execute_writePdfEmbedsAnImageFromTheAgentsWorkspace() throws Exception {
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-pdf-image");
        var workspace = AgentService.workspacePath("docs-pdf-image");
        var chart = workspace.resolve("charts/q4.png");
        Files.createDirectories(chart.getParent());
        ImageIO.write(renderTextPng("Q4", 200, 100), "png", chart.toFile());

        var result = tool.execute("{\"action\":\"writeDocument\",\"path\":\"report.pdf\","
                + "\"content\":\"# Q4\\n\\n![chart](charts/q4.png)\"}", agent);

        assertFalse(result.startsWith("Error"), "write failed: " + result);
        var pdf = PdfProbe.of(workspace.resolve("report.pdf"));
        assertEquals(1, pdf.imageCount());
        assertEquals("Q4\n", pdf.text());
    }

    // ----- JCLAW-765: executeRich carries the produced document -----------------

    @Test
    void executeRich_writeDocumentCarriesProducedFileAsAttachment() {
        // A written PDF comes back on the rich result as a GeneratedAttachment (real
        // bytes, honest .pdf name + mime) so the run pipeline persists it as a
        // downloadable MessageAttachment — the seam an app uses to fetch a rendered doc.
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-rich-attach");
        var rich = tool.executeRich(
                "{\"action\":\"writeDocument\",\"path\":\"proposal.pdf\",\"content\":\"# Proposal\\n\\nBody.\"}",
                agent);

        assertFalse(rich.text().startsWith("Error"), "write failed: " + rich.text());
        assertEquals(1, rich.attachments().size(), "one produced document expected");
        var att = rich.attachments().getFirst();
        assertEquals("proposal.pdf", att.filename());
        assertEquals("application/pdf", att.mimeType());
        assertTrue(att.bytes().length > 0, "attachment must carry the produced bytes");
        var magic = new String(att.bytes(), 0, 4, StandardCharsets.ISO_8859_1);
        assertEquals("%PDF", magic, "produced attachment must be a real PDF");
    }

    @Test
    void executeRich_readDocumentCarriesNoAttachment() {
        // A non-producing action stays text-only — no spurious attachment on the result.
        var tool = new DocumentsTool();
        var agent = freshAgent("docs-rich-read");
        var rich = tool.executeRich(
                "{\"action\":\"readDocument\",\"path\":\"nope.txt\"}", agent);
        assertTrue(rich.attachments().isEmpty(), "read must not produce an attachment");
    }

    private Agent freshAgent(String name) {
        Fixtures.deleteDatabase();
        // Reset the on-disk workspace too so files (drafts, rendered outputs,
        // appended chunks) from a prior run can't leak into this one.
        // Fixtures.deleteDatabase() only wipes the JPA tables; the workspace
        // root sits on disk and was persisting across runs, producing
        // flakes like execute_appendDocumentCreatesDraftWhenMissing failing
        // on a re-run because new-draft.md already existed from the first
        // run and appendDocument took the "already exists" branch.
        Path workspaceDir = AgentService.workspacePath(name);
        if (Files.exists(workspaceDir)) {
            try (var paths = Files.walk(workspaceDir)) {
                paths.sorted(Comparator.reverseOrder())
                        .forEach(p -> {
                            try {
                                Files.delete(p);
                            } catch (IOException e) {
                                throw new RuntimeException(
                                        "Could not clean workspace dir " + p + ": " + e.getMessage(), e);
                            }
                        });
            } catch (IOException e) {
                throw new RuntimeException(
                        "Could not walk workspace dir " + workspaceDir + ": " + e.getMessage(), e);
            }
        }
        return AgentService.create(name, "openrouter", "gpt-4.1");
    }
}
