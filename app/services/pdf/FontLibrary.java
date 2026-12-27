package services.pdf;

import org.apache.fontbox.ttf.OTFParser;
import org.apache.fontbox.ttf.OpenTypeFont;
import org.apache.fontbox.ttf.TrueTypeCollection;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The Unicode fonts PDF export falls back to for text the standard 14 fonts cannot encode: first
 * Liberation Sans, which ships inside the PDFBox jar, then a short list of known system fonts.
 * Each font's character map is read once per JVM, and only when an earlier font lacks a glyph; what
 * stays on the heap is the set of characters it covers, not the map.
 */
public final class FontLibrary {

    private static final String BUNDLED_FONT = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";

    /** File names, lowercase, of system fonts worth embedding, in the order they are tried. All have TrueType
     *  outlines; PDFBox cannot embed a font with PostScript (CFF) outlines, such as Noto Sans CJK. */
    private static final List<String> SYSTEM_FONT_NAMES = List.of(
            "arial unicode.ttf", "arialuni.ttf",
            "dejavusans.ttf",
            "notosans-regular.ttf", "notosansarabic-regular.ttf", "notosanshebrew-regular.ttf",
            "notosansthai-regular.ttf", "notosansdevanagari-regular.ttf",
            "droidsansfallbackfull.ttf", "droidsansfallback.ttf",
            "wqy-zenhei.ttc", "wqy-microhei.ttc", "uming.ttc",
            "stheiti light.ttc", "stheiti medium.ttc",
            "msyh.ttc", "simsun.ttc", "malgun.ttf", "msgothic.ttc", "tahoma.ttf", "segoeui.ttf");

    private static final int FONT_DIR_DEPTH = 4;

    private static final class SystemHolder {
        static final FontLibrary INSTANCE = new FontLibrary(true);
    }

    private static final class BundledHolder {
        static final FontLibrary INSTANCE = new FontLibrary(false);
    }

    private static final Candidate BUNDLED = Candidate.bundled();

    private final boolean searchSystem;
    private volatile @Nullable List<Candidate> systemCandidates;

    private FontLibrary(boolean searchSystem) {
        this.searchSystem = searchSystem;
    }

    /** The bundled font, then the system fonts this host has. */
    public static FontLibrary system() {
        return SystemHolder.INSTANCE;
    }

    /** The bundled font alone: what every host has, whatever fonts it installed. */
    public static FontLibrary bundledOnly() {
        return BundledHolder.INSTANCE;
    }

    /** Whether some font in this library has a glyph for every character of {@code text}. */
    public boolean covers(String text) {
        return text.codePoints().allMatch(cp -> Character.isWhitespace(cp) || covering(cp) != null);
    }

    /** The first font with a glyph for {@code codePoint}, or null when none has one. */
    @Nullable Candidate covering(int codePoint) {
        if (BUNDLED.covers(codePoint)) return BUNDLED;
        for (var candidate : systemCandidates()) {
            if (candidate.covers(codePoint)) return candidate;
        }
        return null;
    }

    static Candidate bundled() {
        return BUNDLED;
    }

    private List<Candidate> systemCandidates() {
        if (!searchSystem) return List.of();
        var found = systemCandidates;
        if (found == null) {
            synchronized (this) {
                found = systemCandidates;
                if (found == null) {
                    found = findSystemFonts();
                    systemCandidates = found;
                }
            }
        }
        return found;
    }

    /** Lists the font folders by file name only; no font is opened until a character needs one. */
    private static List<Candidate> findSystemFonts() {
        var home = System.getProperty("user.home", "");
        var dirs = new ArrayList<>(List.of(
                Path.of("/System/Library/Fonts"), Path.of("/Library/Fonts"), Path.of(home, "Library", "Fonts"),
                Path.of("/usr/share/fonts"), Path.of("/usr/local/share/fonts"),
                Path.of(home, ".fonts"), Path.of(home, ".local", "share", "fonts")));
        var windows = System.getenv("WINDIR");
        if (windows != null) dirs.add(Path.of(windows, "Fonts"));

        Map<String, Path> byName = new HashMap<>();
        for (var dir : dirs) {
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> walk = Files.walk(dir, FONT_DIR_DEPTH)) {
                walk.forEach(p -> {
                    var name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (SYSTEM_FONT_NAMES.contains(name)) byName.putIfAbsent(name, p);
                });
            } catch (IOException | UncheckedIOException _) {
                // An unreadable font folder only narrows the fallback list.
            }
        }
        var candidates = new ArrayList<Candidate>();
        for (var name : SYSTEM_FONT_NAMES) {
            var path = byName.get(name);
            if (path != null) candidates.add(Candidate.file(path));
        }
        return List.copyOf(candidates);
    }

    /** One font file, or the bundled font, with its character map read on first use. */
    static final class Candidate {
        private final @Nullable Path file;
        private final byte @Nullable [] bytes;
        private boolean probed;
        private @Nullable BitSet coverage;
        private @Nullable String collectionFace;

        private Candidate(@Nullable Path file, byte @Nullable [] bytes) {
            this.file = file;
            this.bytes = bytes;
        }

        static Candidate file(Path file) {
            return new Candidate(file, null);
        }

        static Candidate bundled() {
            try (InputStream in = FontLibrary.class.getResourceAsStream(BUNDLED_FONT)) {
                return new Candidate(null, in == null ? null : in.readAllBytes());
            } catch (IOException _) {
                return new Candidate(null, null);
            }
        }

        boolean covers(int codePoint) {
            var covered = coverage();
            return covered != null && covered.get(codePoint);
        }

        private synchronized @Nullable BitSet coverage() {
            if (!probed) {
                probed = true;
                try {
                    probe();
                } catch (IOException | RuntimeException _) {
                    coverage = null;
                }
            }
            return coverage;
        }

        private void probe() throws IOException {
            if (bytes != null) {
                try (var ttf = new OTFParser().parse(new RandomAccessReadBuffer(bytes))) {
                    if (embeddable(ttf)) coverage = coverage(ttf);
                }
                return;
            }
            if (file == null) return;
            if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".ttc")) {
                try (var collection = new TrueTypeCollection(file.toFile())) {
                    collection.processAllFonts(ttf -> {
                        if (coverage == null && embeddable(ttf)) {
                            coverage = coverage(ttf);
                            collectionFace = ttf.getName();
                        }
                    });
                }
                return;
            }
            try (var ttf = new OTFParser().parse(new RandomAccessReadBufferedFile(file.toFile()))) {
                if (embeddable(ttf)) coverage = coverage(ttf);
            }
        }

        /** The characters {@code ttf} maps to a glyph: tens of kilobytes, where the parsed map holds megabytes. */
        private static BitSet coverage(TrueTypeFont ttf) throws IOException {
            var cmap = ttf.getUnicodeCmapLookup();
            var covered = new BitSet();
            int glyphs = ttf.getNumberOfGlyphs();
            for (int gid = 1; gid < glyphs; gid++) {
                var codes = cmap.getCharCodes(gid);
                if (codes == null) continue;
                for (int cp : codes) {
                    if (cp >= 0 && cp <= Character.MAX_CODE_POINT) covered.set(cp);
                }
            }
            return covered;
        }

        /** TrueType outlines, and an fsType that allows embedding a subset. */
        private static boolean embeddable(TrueTypeFont ttf) throws IOException {
            if (ttf instanceof OpenTypeFont otf && otf.isPostScript()) return false;
            if (!ttf.getTableMap().containsKey("glyf")) return false;
            var os2 = ttf.getOS2Windows();
            if (os2 == null) return true;
            int fsType = os2.getFsType();
            boolean restricted = (fsType & 0x000F) == 0x0002;
            boolean noSubsetting = (fsType & 0x0100) != 0;
            boolean bitmapOnly = (fsType & 0x0200) != 0;
            return !restricted && !noSubsetting && !bitmapOnly;
        }

        /** Embeds this font into {@code doc} as a subset; a collection it opens is added to {@code open}, to be
         *  closed after the document is saved. */
        PDType0Font load(PDDocument doc, List<Closeable> open) throws IOException {
            coverage();
            if (bytes != null) return PDType0Font.load(doc, new ByteArrayInputStream(bytes));
            if (file == null) throw new IOException("no font source");
            if (collectionFace == null) return PDType0Font.load(doc, file.toFile());
            var collection = new TrueTypeCollection(file.toFile());
            open.add(collection);
            var ttf = collection.getFontByName(collectionFace);
            if (ttf == null) throw new IOException("font " + collectionFace + " left " + file);
            return PDType0Font.load(doc, ttf, true);
        }

        @Override
        public String toString() {
            return file != null ? file.toString() : "LiberationSans-Regular (bundled)";
        }
    }
}
