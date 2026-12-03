package services.pdf;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary;
import org.apache.pdfbox.util.Matrix;
import org.jspecify.annotations.Nullable;

import java.awt.Color;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Objects;

/**
 * A4 pages filled top to bottom. Blocks reserve height through {@link #reserve}, which starts a new
 * page when the height does not fit, and draw in the space it returns. Vertical gaps between blocks
 * collapse to the larger one and vanish at the top of a page, as CSS margins do.
 */
final class PdfCanvas {

    static final PDRectangle PAGE = PDRectangle.A4;
    static final float MARGIN = 50f;
    /** The width content keeps however deeply its lists and quotes nest, so nesting squeezes it rather than
     *  pushing it past the right margin. */
    static final float MIN_WIDTH = 120f;

    /** Draws a list item's marker beside the first line of the item, given that line's baseline. */
    @FunctionalInterface
    interface Marker {
        void paint(PdfCanvas canvas, float baseline) throws IOException;
    }

    /** A block quote's bar, drawn page by page from where its first content landed. */
    private static final class Bar {
        final float x;
        final Color color;
        float startY = Float.NaN;

        Bar(float x, Color color) {
            this.x = x;
            this.color = color;
        }
    }

    private final PDDocument doc;
    private @Nullable PDPage page;
    private @Nullable PDPageContentStream stream;
    private float y = PAGE.getHeight() - MARGIN;
    private boolean atTop = true;
    private float pendingGap;
    private float indent;
    private final float right = PAGE.getWidth() - MARGIN;
    private final Deque<Bar> bars = new ArrayDeque<>();
    private @Nullable Marker marker;

    PdfCanvas(PDDocument doc) {
        this.doc = doc;
    }

    float left() {
        return Math.min(MARGIN + indent, right - MIN_WIDTH);
    }

    float width() {
        return right - left();
    }

    void indent(float dx) {
        indent += dx;
    }

    /** The full height a page offers its content. */
    static float pageHeight() {
        return PAGE.getHeight() - 2 * MARGIN;
    }

    /** Asks for at least {@code g} points before the next block. */
    void gap(float g) {
        pendingGap = Math.max(pendingGap, g);
    }

    /** Starts a new page now unless {@code h} points, after the pending gap, fit on this one. */
    void keepTogether(float h) throws IOException {
        if (!atTop && y - pendingGap - h < MARGIN) newPage();
    }

    /** The height left on this page below the pending gap. */
    float remaining() {
        return page == null ? pageHeight() : y - (atTop ? 0 : pendingGap) - MARGIN;
    }

    boolean atTop() {
        return atTop;
    }

    /** Takes {@code h} points of height, on a new page when they do not fit here, and returns their top. */
    float reserve(float h) throws IOException {
        if (page == null) newPage();
        float gapNow = atTop ? 0 : pendingGap;
        if (!atTop && y - gapNow - h < MARGIN) {
            newPage();
            gapNow = 0;
        }
        pendingGap = 0;
        y -= gapNow;
        float top = y;
        for (var bar : bars) {
            if (Float.isNaN(bar.startY)) bar.startY = top;
        }
        y -= h;
        atTop = false;
        return top;
    }

    void newPage() throws IOException {
        closeBars();
        closeStream();
        var next = new PDPage(PAGE);
        doc.addPage(next);
        page = next;
        stream = new PDPageContentStream(doc, next);
        y = PAGE.getHeight() - MARGIN;
        atTop = true;
        pendingGap = 0;
    }

    /** Closes the last page; a document that drew nothing still gets one blank page. */
    void finish() throws IOException {
        if (page == null) newPage();
        closeBars();
        closeStream();
    }

    void pushBar(float x, Color color) {
        bars.push(new Bar(x, color));
    }

    void popBar() throws IOException {
        var bar = bars.pop();
        if (!Float.isNaN(bar.startY)) line(bar.x, bar.startY, bar.x, y, 2.25f, bar.color);
    }

    void marker(Marker m) {
        marker = m;
    }

    boolean hasMarker() {
        return marker != null;
    }

    /** Paints the pending list marker, if any, beside a line whose baseline is {@code baseline}. */
    void paintMarker(float baseline) throws IOException {
        var m = marker;
        marker = null;
        if (m != null) m.paint(this, baseline);
    }

    void fillRect(float x, float bottom, float w, float h, Color color) throws IOException {
        var cs = stream();
        cs.setNonStrokingColor(color);
        cs.addRect(x, bottom, w, h);
        cs.fill();
    }

    void strokeRect(float x, float bottom, float w, float h, float lineWidth, Color color) throws IOException {
        var cs = stream();
        cs.setStrokingColor(color);
        cs.setLineWidth(lineWidth);
        cs.addRect(x, bottom, w, h);
        cs.stroke();
    }

    void line(float x1, float y1, float x2, float y2, float lineWidth, Color color) throws IOException {
        var cs = stream();
        cs.setStrokingColor(color);
        cs.setLineWidth(lineWidth);
        cs.moveTo(x1, y1);
        cs.lineTo(x2, y2);
        cs.stroke();
    }

    /** Draws {@code s} in one face; a fallback face lacking the style's weight or slant gets it simulated. */
    void text(String s, PdfFonts.Face face, Style style, float x, float baseline) throws IOException {
        var cs = stream();
        boolean fakeBold = face.fallback() && style.bold();
        if (fakeBold) {
            cs.setStrokingColor(style.color());
            cs.setLineWidth(style.size() * 0.03f);
        }
        cs.beginText();
        cs.setFont(face.font(), style.size());
        cs.setNonStrokingColor(style.color());
        if (fakeBold) cs.setRenderingMode(RenderingMode.FILL_STROKE);
        float shear = face.fallback() && style.italic() ? 0.2f : 0f;
        cs.setTextMatrix(new Matrix(1, 0, shear, 1, x, baseline));
        cs.showText(s);
        if (fakeBold) cs.setRenderingMode(RenderingMode.FILL);
        cs.endText();
    }

    void image(PDImageXObject image, float x, float bottom, float w, float h) throws IOException {
        stream().drawImage(image, x, bottom, w, h);
    }

    /** A clickable area opening {@code uri}; only web and mail links are made clickable. */
    void link(float x, float bottom, float w, float h, String uri) throws IOException {
        var scheme = uri.toLowerCase(Locale.ROOT);
        if (!scheme.startsWith("http://") && !scheme.startsWith("https://") && !scheme.startsWith("mailto:")) return;
        var annotation = new PDAnnotationLink();
        annotation.setRectangle(new PDRectangle(x, bottom, w, h));
        var border = new PDBorderStyleDictionary();
        border.setWidth(0);
        annotation.setBorderStyle(border);
        var action = new PDActionURI();
        action.setURI(uri);
        annotation.setAction(action);
        currentPage().getAnnotations().add(annotation);
    }

    private PDPage currentPage() throws IOException {
        if (page == null) newPage();
        return Objects.requireNonNull(page);
    }

    private PDPageContentStream stream() throws IOException {
        if (stream == null) newPage();
        return Objects.requireNonNull(stream);
    }

    /** Ends each open bar at the bottom of this page's content; the next reserve restarts it on the next page. */
    private void closeBars() throws IOException {
        if (stream == null) return;
        for (var bar : bars) {
            if (!Float.isNaN(bar.startY)) line(bar.x, bar.startY, bar.x, y, 2.25f, bar.color);
            bar.startY = Float.NaN;
        }
    }

    private void closeStream() throws IOException {
        if (stream != null) {
            stream.close();
            stream = null;
        }
    }
}
