package services.pdf;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.jspecify.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The fonts one document draws with. WinAnsi text takes the standard 14 font for its style, which is
 * referenced and not embedded; any other character takes the first {@link FontLibrary} font with a
 * glyph for it, embedded as a subset.
 */
final class PdfFonts {

    /** Drawn where no font has a glyph: the bundled font's white square. */
    static final int MISSING_GLYPH = 0x25A1;

    /** A font chosen for one character; {@code fallback} marks a font that lacks the style's weight and slant,
     *  which the drawing simulates. */
    record Face(PDFont font, boolean fallback) {}

    private enum Standard { REGULAR, BOLD, ITALIC, BOLD_ITALIC }

    private final PDDocument doc;
    private final FontLibrary library;
    private final Map<Standard, PDType1Font> sans = new EnumMap<>(Standard.class);
    private final Map<Standard, PDType1Font> mono = new EnumMap<>(Standard.class);
    private @Nullable PDType1Font dingbats;
    private final Map<Integer, Boolean> winAnsi = new HashMap<>();
    private final Map<FontLibrary.Candidate, Optional<Face>> embedded = new HashMap<>();
    private final Map<PDFont, Map<Integer, Float>> widths = new HashMap<>();
    private final List<Closeable> open = new ArrayList<>();

    PdfFonts(PDDocument doc, FontLibrary library) {
        this.doc = doc;
        this.library = library;
    }

    /** The face that draws {@code codePoint} in {@code style}, or null when no font has a glyph for it. */
    @Nullable Face face(int codePoint, Style style) {
        var standard = standard(style);
        if (encodes(standard, codePoint)) return new Face(standard, false);
        var candidate = library.covering(codePoint);
        return candidate == null ? null : embed(candidate);
    }

    /** Whether some font can draw {@code codePoint}, whatever the style. */
    boolean drawable(int codePoint) {
        return library.covering(codePoint) != null;
    }

    /** The face that draws the mark for a character no font has: the bundled font, or the standard font should
     *  that fail to load. */
    Face missingFace(Style style) {
        var face = FontLibrary.bundled().covers(MISSING_GLYPH) ? embed(FontLibrary.bundled()) : null;
        return face != null ? face : new Face(standard(style), false);
    }

    /** The character {@link #missingFace} draws: {@link #MISSING_GLYPH}, or {@code ?} from a standard font. */
    static int missingGlyph(Face face) {
        return face.fallback() ? MISSING_GLYPH : '?';
    }

    PDType1Font dingbats() {
        if (dingbats == null) dingbats = new PDType1Font(Standard14Fonts.FontName.ZAPF_DINGBATS);
        return dingbats;
    }

    /** Advance width of {@code codePoint} in {@code face} at {@code size} points. */
    float advance(Face face, int codePoint, float size) {
        var cache = widths.computeIfAbsent(face.font(), _ -> new HashMap<>());
        Float units = cache.get(codePoint);
        if (units == null) {
            try {
                units = face.font().getStringWidth(Character.toString(codePoint));
            } catch (IOException | IllegalArgumentException _) {
                units = 0f;
            }
            cache.put(codePoint, units);
        }
        return units / 1000f * size;
    }

    PDType1Font standard(Style style) {
        Standard key;
        if (style.bold()) key = style.italic() ? Standard.BOLD_ITALIC : Standard.BOLD;
        else key = style.italic() ? Standard.ITALIC : Standard.REGULAR;
        var family = style.family() == Style.Family.MONO ? mono : sans;
        return family.computeIfAbsent(key, k -> new PDType1Font(name(style.family(), k)));
    }

    private static Standard14Fonts.FontName name(Style.Family family, Standard key) {
        return switch (family) {
            case SANS -> switch (key) {
                case REGULAR -> Standard14Fonts.FontName.HELVETICA;
                case BOLD -> Standard14Fonts.FontName.HELVETICA_BOLD;
                case ITALIC -> Standard14Fonts.FontName.HELVETICA_OBLIQUE;
                case BOLD_ITALIC -> Standard14Fonts.FontName.HELVETICA_BOLD_OBLIQUE;
            };
            case MONO -> switch (key) {
                case REGULAR -> Standard14Fonts.FontName.COURIER;
                case BOLD -> Standard14Fonts.FontName.COURIER_BOLD;
                case ITALIC -> Standard14Fonts.FontName.COURIER_OBLIQUE;
                case BOLD_ITALIC -> Standard14Fonts.FontName.COURIER_BOLD_OBLIQUE;
            };
        };
    }

    /** Every Latin standard 14 font carries the whole WinAnsi set, so one answer serves them all. */
    private boolean encodes(PDType1Font font, int codePoint) {
        return winAnsi.computeIfAbsent(codePoint, cp -> {
            try {
                font.encode(Character.toString(cp));
                return true;
            } catch (IOException | IllegalArgumentException _) {
                return false;
            }
        });
    }

    private @Nullable Face embed(FontLibrary.Candidate candidate) {
        return embedded.computeIfAbsent(candidate, c -> {
            try {
                return Optional.of(new Face(c.load(doc, open), true));
            } catch (IOException | RuntimeException _) {
                return Optional.empty();
            }
        }).orElse(null);
    }

    /** Closes the font collections the document read glyphs from; call once the document is saved. */
    void release() {
        for (var c : open) {
            try {
                c.close();
            } catch (IOException _) {
                // Closing a read-only font file has nothing to recover.
            }
        }
        open.clear();
    }
}
