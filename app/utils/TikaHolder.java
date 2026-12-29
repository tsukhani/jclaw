package utils;

import org.apache.tika.Tika;
import org.apache.tika.config.ServiceLoader;
import org.apache.tika.detect.DefaultDetector;
import org.apache.tika.exception.TikaConfigException;
import org.apache.tika.exception.TikaException;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaTypeRegistry;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.DefaultParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.ocr.TesseractOCRParser;
import org.jspecify.annotations.Nullable;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;
import play.Logger;
import play.Play;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Shared Apache Tika instances for the entire application. Both Tika
 * (MIME sniffing) and AutoDetectParser (document text extraction) are
 * thread-safe for concurrent reuse, and both perform expensive
 * ServiceLoader-driven parser-registry discovery in their constructors —
 * a single process-wide instance avoids re-walking the classpath on every
 * call site.
 */
public final class TikaHolder {

    /** Directory holding the tesseract binary; empty means "find it on PATH". */
    public static final String OCR_PATH_KEY = "ocr.tesseract.path";

    /**
     * Parsers whose backing library build.gradle.kts drops on license grounds — junrar
     * (UnRar License) and jackcess, see JCLAW-452. The parser classes still ship inside
     * tika-parser-pkg-module and tika-parser-microsoft-module, which are kept for zip/7z and
     * Office, so Tika finds them by ServiceLoader and cannot instantiate them. Tika 4 deleted
     * LoadErrorHandler, making that failure a hardcoded WARN plus stack trace, and naming them
     * here is the only way to keep it out of the log: Tika consults this list before
     * instantiating, so an unexpected load failure still warns (JCLAW-1142).
     */
    private static final List<String> LICENSE_EXCLUDED_PARSERS = List.of(
            "org.apache.tika.parser.pkg.RarParser",
            "org.apache.tika.parser.microsoft.JackcessParser");

    /**
     * Tika 4.3's JsonParser writes each scalar as a "key: value" line, which drops the brackets and nesting an agent
     * reading a .json needs. Without it JSON falls back to the text parser and reads as written (TIKA-5067).
     */
    private static final List<String> STRUCTURE_LOSING_PARSERS = List.of("org.apache.tika.parser.json.JsonParser");

    public static final AutoDetectParser PARSER = parser(
            Play.configuration == null ? null : Play.configuration.getProperty(OCR_PATH_KEY));

    /** Built from PARSER — a bare {@code new Tika()} would walk the parser registry again. */
    public static final Tika TIKA = new Tika(new DefaultDetector(), PARSER);

    private TikaHolder() {}

    /**
     * A parser whose OCR runs the tesseract in {@code tesseractFolder}, or the one on PATH when that is blank or no
     * folder. Tika looks for the program once, as the parser is built, and runs it from the parser's own configuration
     * alone: a folder named in a {@link ParseContext} changes neither (JF-1679).
     */
    public static AutoDetectParser parser(@Nullable String tesseractFolder) {
        var parsers = new DefaultParser(MediaTypeRegistry.getDefaultRegistry(), new ServiceLoader(), excludedParsers());
        if (tesseractFolder != null && !tesseractFolder.isBlank()) useTesseractIn(tesseractFolder.trim(), parsers);
        return new EnglishDatesParser(parsers);
    }

    private static void useTesseractIn(String folder, DefaultParser parsers) {
        // Checked first: Tika refuses a path that is no folder only after it has taken it, and would run OCR from there.
        if (!new File(folder).isDirectory()) {
            Logger.warn("OCR: %s=%s is not a folder; looking for tesseract on the PATH instead", OCR_PATH_KEY, folder);
            return;
        }
        for (var parser : parsers.getAllComponentParsers()) {
            if (parser instanceof TesseractOCRParser ocr) {
                try {
                    ocr.getDefaultConfig().setTesseractPath(folder);
                    ocr.initialize();
                } catch (TikaConfigException e) {
                    Logger.warn("OCR: %s=%s could not be applied: %s", OCR_PATH_KEY, folder, e.getMessage());
                }
            }
        }
    }

    /**
     * Tika formats a spreadsheet's cells in the context's locale, or in the JVM's when it names none: under
     * {@code Locale.ROOT} a cell the sheet shows as "December 2026" reads "Dec 2026". Here rather than in each context,
     * because {@link Tika#parseToString} takes none.
     */
    private static final class EnglishDatesParser extends AutoDetectParser {

        EnglishDatesParser(Parser parser) {
            super(parser);
        }

        @Override
        public void parse(TikaInputStream stream, ContentHandler handler, Metadata metadata, ParseContext context)
                throws IOException, SAXException, TikaException {
            if (context.get(Locale.class) == null) context.set(Locale.class, Locale.ENGLISH);
            super.parse(stream, handler, metadata, context);
        }
    }

    @SuppressWarnings("unchecked")
    private static Collection<Class<? extends Parser>> excludedParsers() {
        var out = new ArrayList<Class<? extends Parser>>();
        for (var name : Stream.concat(LICENSE_EXCLUDED_PARSERS.stream(), STRUCTURE_LOSING_PARSERS.stream()).toList()) {
            try {
                // initialize=false: running the class initializer would need the excluded jar.
                out.add((Class<? extends Parser>) Class.forName(
                        name, false, TikaHolder.class.getClassLoader()));
            } catch (ClassNotFoundException _) {
                // The whole parser module is gone, so there is nothing to suppress.
            }
        }
        return out;
    }
}
