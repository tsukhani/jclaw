package services.pdf;

import org.jspecify.annotations.Nullable;

import java.awt.Color;

/** How a run of text is drawn. */
record Style(Family family, boolean bold, boolean italic, float size, Color color,
             boolean strike, boolean underline, @Nullable String link, boolean codeBackground) {

    enum Family { SANS, MONO }

    static final Color TEXT = new Color(0x22, 0x22, 0x22);

    static Style body(float size) {
        return new Style(Family.SANS, false, false, size, TEXT, false, false, null, false);
    }

    Style withBold() { return new Style(family, true, italic, size, color, strike, underline, link, codeBackground); }

    Style withItalic() { return new Style(family, bold, true, size, color, strike, underline, link, codeBackground); }

    Style withStrike() { return new Style(family, bold, italic, size, color, true, underline, link, codeBackground); }

    Style withColor(Color c) { return new Style(family, bold, italic, size, c, strike, underline, link, codeBackground); }

    Style withLink(String uri, Color c) { return new Style(family, bold, italic, size, c, strike, true, uri, codeBackground); }

    Style asCode(float codeSize) { return new Style(Family.MONO, bold, italic, codeSize, color, strike, underline, link, true); }

    Style asCodeBlock(float codeSize) { return new Style(Family.MONO, false, false, codeSize, color, false, false, null, false); }
}
