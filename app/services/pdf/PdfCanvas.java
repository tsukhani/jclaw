package services.pdf;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionGoTo;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode;
import org.apache.pdfbox.util.Matrix;
import org.jspecify.annotations.Nullable;

import java.awt.Color;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A4 pages filled top to bottom. Blocks reserve height through {@link #reserve}, which starts a new
 * page when the height does not fit, and draw in the space it returns. Vertical gaps between blocks
 * collapse to the larger one and vanish at the top of a page, as CSS margins do. Headings are recorded
 * where they land, and {@link #finish} turns them into the document outline and the targets of
 * {@code #fragment} links.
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

    /** A heading where it landed: the top of its first line on {@code page}. */
    private record Anchor(String title, int level, PDPage page, float top) {}

    /** A {@code #fragment} link, resolved once every heading has landed. */
    private record Jump(PDAnnotationLink annotation, String href) {}

    /** A scheme an annotation may open; any other, such as javascript: or file:, draws as text only. */
    private static final Pattern CLICKABLE = Pattern.compile("(?i)(?:https?|mailto|tel|ftp):.*", Pattern.DOTALL);
    /** RFC 3986's scheme, so an href without one is relative. */
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");
    /** {@code //host}, or with the backslashes a WHATWG parser reads as slashes: resolved against a PDF opened from
     *  disk, it names a {@code file://host} share. */
    private static final Pattern HOST_REFERENCE = Pattern.compile("^[/\\\\]{2}");
    /** A WHATWG parser drops tabs, newlines and leading C0 controls, so one could hide a scheme from {@link #SCHEME}. */
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x1F\\x7F]");

    private final PDDocument doc;
    private @Nullable PDPage current;
    private @Nullable PDPageContentStream stream;
    private float y = PAGE.getHeight() - MARGIN;
    private boolean atTop = true;
    private float pendingGap;
    private float indent;
    private final float right = PAGE.getWidth() - MARGIN;
    private final Deque<Bar> bars = new ArrayDeque<>();
    private @Nullable Marker marker;
    private @Nullable String pendingTitle;
    private int pendingLevel;
    private final List<Anchor> anchors = new ArrayList<>();
    private final List<Jump> jumps = new ArrayList<>();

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
        if (current == null) return pageHeight();
        return y - (atTop ? 0 : pendingGap) - MARGIN;
    }

    boolean atTop() {
        return atTop;
    }

    /** Takes {@code h} points of height, on a new page when they do not fit here, and returns their top. */
    float reserve(float h) throws IOException {
        if (current == null) newPage();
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
        if (pendingTitle != null) {
            anchors.add(new Anchor(pendingTitle, pendingLevel, Objects.requireNonNull(current), top));
            pendingTitle = null;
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
        current = next;
        stream = new PDPageContentStream(doc, next);
        y = PAGE.getHeight() - MARGIN;
        atTop = true;
        pendingGap = 0;
    }

    /**
     * Closes the last page, a document that drew nothing still getting one blank page, then builds the
     * outline from the headings and points each {@code #fragment} link at its heading.
     */
    void finish() throws IOException {
        if (current == null) newPage();
        closeBars();
        closeStream();
        outline();
        resolveJumps();
    }

    /** Records the next height reserved as where a heading of {@code level} titled {@code title} starts. */
    void heading(String title, int level) {
        pendingTitle = title.isBlank() ? null : title.strip();
        pendingLevel = level;
    }

    /** Forgets a heading that drew nothing, so it does not claim the next block's place. */
    void headingDone() {
        pendingTitle = null;
    }

    /** Nests each heading under the closest earlier heading of a higher level, as the headings nest. */
    private void outline() {
        if (anchors.isEmpty()) return;
        var root = new PDDocumentOutline();
        // Attached first: PDFBox walks a filled outline's sibling chain recursively when it is attached, and a long
        // chain overflows the stack.
        doc.getDocumentCatalog().setDocumentOutline(root);
        var open = new ArrayDeque<Map.Entry<Integer, PDOutlineNode>>();
        for (var anchor : anchors) {
            while (!open.isEmpty() && open.peekFirst().getKey() >= anchor.level()) open.removeFirst();
            PDOutlineNode parent = open.isEmpty() ? root : open.peekFirst().getValue();
            var item = new PDOutlineItem();
            item.setTitle(anchor.title());
            item.setDestination(destination(anchor));
            parent.addLast(item);
            open.addFirst(Map.entry(anchor.level(), item));
        }
        openAll(root);
    }

    private static void openAll(PDOutlineNode node) {
        for (var child : node.children()) {
            if (child.hasChildren()) {
                openAll(child);
                child.openNode();
            }
        }
        node.openNode();
    }

    private static PDPageXYZDestination destination(Anchor anchor) {
        var destination = new PDPageXYZDestination();
        destination.setPage(anchor.page());
        destination.setLeft(0);
        destination.setTop(Math.round(anchor.top()));
        return destination;
    }

    /** Points each {@code #fragment} link at the heading whose GitHub-style slug it names, or opens it as written. */
    private void resolveJumps() {
        var slugs = new HashMap<String, Anchor>();
        var seen = new HashMap<String, Integer>();
        for (var anchor : anchors) slugs.putIfAbsent(uniqueSlug(slug(anchor.title()), seen), anchor);
        for (var jump : jumps) {
            var fragment = decode(jump.href().substring(1));
            var target = slugs.get(fragment);
            if (target == null) target = slugs.get(fragment.toLowerCase(Locale.ROOT));
            if (target != null) {
                var action = new PDActionGoTo();
                action.setDestination(destination(target));
                jump.annotation().setAction(action);
            } else {
                jump.annotation().setAction(uri(jump.href()));
            }
        }
    }

    /** GitHub's heading anchor: lowercased, punctuation and symbols dropped, each space a hyphen. */
    static String slug(String title) {
        var out = new StringBuilder();
        title.toLowerCase(Locale.ROOT).codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            if (cp == ' ') {
                out.append('-');
            } else if (cp == '-' || Character.isLetterOrDigit(cp) || type == Character.NON_SPACING_MARK
                    || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK
                    || type == Character.CONNECTOR_PUNCTUATION || type == Character.LETTER_NUMBER
                    || type == Character.OTHER_NUMBER) {
                out.appendCodePoint(cp);
            }
        });
        return out.toString();
    }

    /** A repeated slug takes {@code -1}, {@code -2} and so on, in document order, as GitHub numbers them. */
    private static String uniqueSlug(String base, Map<String, Integer> seen) {
        var result = base;
        while (seen.containsKey(result)) {
            int n = seen.merge(base, 1, Integer::sum);
            result = base + "-" + n;
        }
        seen.put(result, 0);
        return result;
    }

    private static String decode(String fragment) {
        try {
            return URLDecoder.decode(fragment.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException _) {
            return fragment;
        }
    }

    private static PDActionURI uri(String href) {
        var action = new PDActionURI();
        action.setURI(href);
        return action;
    }

    void pushBar(float x, Color color) {
        bars.addFirst(new Bar(x, color));
    }

    void popBar() throws IOException {
        var bar = bars.removeFirst();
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

    /**
     * A clickable area opening {@code href} as written: a web, mail, phone or FTP address, or a relative
     * one that names no host. A {@code #fragment} opens the heading it names when {@link #finish} finds one.
     * Any other scheme, a {@code //host} reference and an href holding a control character are left unclickable.
     */
    void link(float x, float bottom, float w, float h, String href) throws IOException {
        var target = href.strip();
        if (!clickable(target)) return;
        boolean fragment = target.startsWith("#") && target.length() > 1;
        var annotation = new PDAnnotationLink();
        annotation.setRectangle(new PDRectangle(x, bottom, w, h));
        var border = new PDBorderStyleDictionary();
        border.setWidth(0);
        annotation.setBorderStyle(border);
        if (fragment) jumps.add(new Jump(annotation, target));
        else annotation.setAction(uri(target));
        currentPage().getAnnotations().add(annotation);
    }

    private static boolean clickable(String target) {
        if (target.isEmpty() || CONTROL.matcher(target).find()) return false;
        if (SCHEME.matcher(target).find()) return CLICKABLE.matcher(target).matches();
        return !HOST_REFERENCE.matcher(target).find();
    }

    private PDPage currentPage() throws IOException {
        if (current == null) newPage();
        return Objects.requireNonNull(current);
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
