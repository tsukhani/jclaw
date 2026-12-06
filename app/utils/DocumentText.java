package utils;

import org.apache.tika.exception.TikaException;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.ocr.TesseractOCRConfig;
import org.apache.tika.parser.pages.TextPolicy;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.apache.tika.sax.BodyContentHandler;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.nio.file.Path;

/**
 * A document's text as Tika extracts it, for the documents tool and the skill vault converter alike, so the two read a
 * document within the same limits and fail on it the same way.
 */
public final class DocumentText {

    /** A larger document is not read. */
    public static final long MAX_BYTES = 25L * 1024 * 1024;
    /** Text past this many characters is left out. */
    public static final int MAX_CHARS = 2_000_000;

    private DocumentText() {}

    /** The text extracted, and whether it reached {@link #MAX_CHARS} and was cut there. */
    public record Extracted(String text, boolean truncated) {}

    /**
     * The text {@code parser} extracts from {@code path} with {@code context}. A document Tika cannot parse throws, one
     * whose parser needs a class the classpath lacks included, as a {@link TikaException}.
     */
    public static Extracted extract(Path path, Parser parser, ParseContext context)
            throws IOException, TikaException, SAXException {
        var handler = new BodyContentHandler(MAX_CHARS);
        boolean truncated = false;
        try (var in = TikaInputStream.get(path)) {
            parser.parse(in, handler, new Metadata(), context);
        } catch (SAXException e) {
            // Tika signals the character cap with a SAXException of its own, after filling the handler.
            if (!e.getClass().getSimpleName().contains("WriteLimitReached")) throw e;
            truncated = true;
        } catch (LinkageError e) {
            // poi-ooxml-lite holds only the schema classes POI's own tests use; a document that needs another
            // fails with a NoClassDefFoundError, which a caller that catches exceptions would let escape.
            throw new TikaException(e.toString(), e);
        }
        return new Extracted(handler.toString(), truncated);
    }

    /**
     * A context that reads a document's text layer only. Tika's AutoDetectParser would otherwise run Tesseract
     * whenever the binary is on PATH, however empty the context.
     */
    public static ParseContext withoutOcr() {
        var context = new ParseContext();
        var ocr = new TesseractOCRConfig();
        ocr.setSkipOcr(true);
        context.set(TesseractOCRConfig.class, ocr);
        var pdf = new PDFParserConfig();
        pdf.pages().setText(TextPolicy.EXTRACT);
        pdf.setExtractInlineImages(false);
        context.set(PDFParserConfig.class, pdf);
        return context;
    }
}
