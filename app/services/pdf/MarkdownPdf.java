package services.pdf;

import com.vladsch.flexmark.ast.AutoLink;
import com.vladsch.flexmark.ast.BlockQuote;
import com.vladsch.flexmark.ast.Code;
import com.vladsch.flexmark.ast.Emphasis;
import com.vladsch.flexmark.ast.FencedCodeBlock;
import com.vladsch.flexmark.ast.HardLineBreak;
import com.vladsch.flexmark.ast.Heading;
import com.vladsch.flexmark.ast.HtmlBlock;
import com.vladsch.flexmark.ast.HtmlBlockBase;
import com.vladsch.flexmark.ast.HtmlEntity;
import com.vladsch.flexmark.ast.HtmlInline;
import com.vladsch.flexmark.ast.Image;
import com.vladsch.flexmark.ast.ImageRef;
import com.vladsch.flexmark.ast.IndentedCodeBlock;
import com.vladsch.flexmark.ast.Link;
import com.vladsch.flexmark.ast.LinkRef;
import com.vladsch.flexmark.ast.ListBlock;
import com.vladsch.flexmark.ast.ListItem;
import com.vladsch.flexmark.ast.MailLink;
import com.vladsch.flexmark.ast.OrderedList;
import com.vladsch.flexmark.ast.Paragraph;
import com.vladsch.flexmark.ast.Reference;
import com.vladsch.flexmark.ast.SoftLineBreak;
import com.vladsch.flexmark.ast.StrongEmphasis;
import com.vladsch.flexmark.ast.Text;
import com.vladsch.flexmark.ast.ThematicBreak;
import com.vladsch.flexmark.ext.gfm.strikethrough.Strikethrough;
import com.vladsch.flexmark.ext.gfm.tasklist.TaskListItem;
import com.vladsch.flexmark.ext.tables.TableBlock;
import com.vladsch.flexmark.ext.tables.TableBody;
import com.vladsch.flexmark.ext.tables.TableCell;
import com.vladsch.flexmark.ext.tables.TableHead;
import com.vladsch.flexmark.ext.tables.TableRow;
import com.vladsch.flexmark.util.ast.Node;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.TextNode;
import org.jspecify.annotations.Nullable;

import java.awt.Color;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Renders a flexmark document to PDF with PDFBox: headings, paragraphs with inline styles and links,
 * lists (nested, numbered and task lists), block quotes, code blocks, tables, rules and images, laid
 * out on A4 pages by {@link PdfCanvas}. Sizes and colors follow the stylesheet the HTML export uses.
 */
public final class MarkdownPdf {

    private static final float BODY_SIZE = 11f;
    private static final float CODE_SIZE = 10f;
    private static final float BODY_LEADING = 1.5f;
    private static final float HEADING_LEADING = 1.3f;
    private static final float CODE_LEADING = 1.4f;
    private static final float CELL_LEADING = 1.4f;
    private static final float[] HEADING_SIZES = {22f, 18f, 15f, 12f, 12f, 12f};
    private static final float PARAGRAPH_GAP = BODY_SIZE * 0.4f;
    private static final float LIST_INDENT = BODY_SIZE * 1.5f;
    private static final float QUOTE_INDENT = 13f;
    private static final float CODE_PAD_X = 8f;
    private static final float CODE_PAD_Y = 6f;
    private static final float CELL_PAD_X = 6f;
    private static final float CELL_PAD_Y = 3f;
    /** CSS pixels to points: an image is drawn at 96 dpi, as a browser would, unless it does not fit the page. */
    private static final float PX_TO_PT = 0.75f;

    private static final Color LINK = new Color(0x05, 0x63, 0xC1);
    private static final Color MUTED = new Color(0x55, 0x55, 0x55);
    private static final Color QUOTE_BAR = new Color(0xBB, 0xBB, 0xBB);
    private static final Color RULE = new Color(0xCC, 0xCC, 0xCC);
    private static final Color CELL_BORDER = new Color(0x88, 0x88, 0x88);
    private static final Color HEADER_BACKGROUND = new Color(0xEE, 0xEE, 0xEE);
    private static final Pattern BR = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern CLOSE_TAG = Pattern.compile("</([A-Za-z][A-Za-z0-9]*)\\s*>");
    /** An HTML width or height in pixels; six digits keep a scaled size finite. */
    private static final Pattern PX = Pattern.compile("(?i)(\\d{1,6}(?:\\.\\d{1,3})?)(?:px)?");

    /** An image, the size it asks for in points before it is fitted to the space it is drawn in, and the link
     *  it sits in. */
    private record Picture(PDImageXObject image, float width, float height, @Nullable String link) {}

    private final PdfFonts fonts;
    private final PdfImages images;
    private final PdfCanvas canvas;
    private Style base = Style.body(BODY_SIZE);

    private MarkdownPdf(PDDocument doc, PdfFonts fonts, @Nullable Path workspace) {
        this.fonts = fonts;
        this.images = new PdfImages(doc, workspace);
        this.canvas = new PdfCanvas(doc);
    }

    /**
     * Renders {@code document} to {@code out}. An image path resolves inside {@code workspace}, and with
     * no workspace only remote and {@code data:} images are read.
     *
     * @param library the fonts that draw text the standard 14 fonts cannot encode
     */
    public static void write(Node document, OutputStream out, @Nullable Path workspace, FontLibrary library)
            throws IOException {
        try (var doc = new PDDocument()) {
            var fonts = new PdfFonts(doc, library);
            try {
                var renderer = new MarkdownPdf(doc, fonts, workspace);
                renderer.children(document);
                renderer.canvas.finish();
                doc.save(out);
            } finally {
                fonts.release();
            }
        }
    }

    private void children(Node parent) throws IOException {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) block(child);
    }

    private void block(Node node) throws IOException {
        switch (node) {
            case Heading h -> heading(h);
            case Paragraph p -> paragraph(p);
            case ListBlock l -> list(l);
            case FencedCodeBlock f -> codeBlock(f.getContentChars().toString());
            case IndentedCodeBlock i -> codeBlock(i.getContentChars().toString());
            case BlockQuote q -> quote(q);
            case ThematicBreak _ -> rule();
            case TableBlock t -> table(t);
            case HtmlBlock h -> htmlBlock(h.getChars().toString());
            case HtmlBlockBase _, Reference _ -> { /* comments and link definitions draw nothing */ }
            default -> children(node);
        }
    }

    private void heading(Heading h) throws IOException {
        int level = Math.clamp(h.getLevel(), 1, 6);
        var items = new ArrayList<Object>();
        inlines(h, headingStyle(level), items);
        heading(level, items, InlineText.Align.LEFT, keptBelow(h.getNext()));
    }

    private record Kept(float gap, float height) {}

    /**
     * What a heading keeps below it so it never ends a page alone: the gap the next block opens with, and as much of
     * that block as it may not leave behind. For a paragraph, or a list's first item, that is its first picture, or
     * the lines of the text before it that {@link #drawText} keeps together; for a table, its header rows and first
     * body row; before anything else, two body lines.
     */
    private Kept keptBelow(@Nullable Node next) {
        var twoLines = new Kept(PARAGRAPH_GAP, 2 * BODY_SIZE * BODY_LEADING);
        if (next == null) return twoLines;
        return switch (next) {
            case Paragraph p -> new Kept(PARAGRAPH_GAP, keptLines(p, canvas.width()));
            case ListBlock l when l.getFirstChild() instanceof ListItem item && item.getFirstChild() instanceof Paragraph p ->
                    new Kept(PARAGRAPH_GAP, keptLines(p, canvas.width() - LIST_INDENT));
            case TableBlock t -> {
                var layout = tableLayout(t);
                yield layout == null ? twoLines : new Kept(BODY_SIZE * 0.6f, leadHeight(layout));
            }
            default -> twoLines;
        };
    }

    /**
     * The height a paragraph laid out {@code width} wide may not leave behind at a page break. Measuring loads its
     * images, which {@link PdfImages} keeps, so drawing them later fetches and decodes nothing again.
     */
    private float keptLines(Paragraph paragraph, float width) {
        var items = new ArrayList<Object>();
        inlines(paragraph, base, items);
        var spans = new ArrayList<InlineText.Span>();
        for (var item : items) {
            if (item instanceof InlineText.Span span) {
                spans.add(span);
            } else if (item instanceof Picture picture) {
                var text = InlineText.of(spans, fonts, false);
                if (!text.isEmpty()) return keptLines(text.lines(width));
                return picture.height() * fitScale(picture, width);
            }
        }
        return keptLines(InlineText.of(spans, fonts, false).lines(width));
    }

    private static float keptLines(List<InlineText.Line> lines) {
        if (lines.isEmpty()) return 2 * BODY_SIZE * BODY_LEADING;
        int kept = lines.size() <= 3 ? lines.size() : 2;
        float height = 0;
        for (int k = 0; k < kept; k++) height += lines.get(k).size() * BODY_LEADING;
        return height;
    }

    private static List<InlineText.Span> spans(List<Object> items) {
        return items.stream().filter(InlineText.Span.class::isInstance).map(InlineText.Span.class::cast).toList();
    }

    private Style headingStyle(int level) {
        return Style.body(HEADING_SIZES[level - 1]).withBold().withColor(base.color());
    }

    /**
     * Draws a heading's text and pictures, recording it for the outline and for {@code #fragment} links, on the
     * next page unless all its lines and what it keeps {@code below} fit on this one.
     */
    private void heading(int level, List<Object> items, InlineText.Align align, Kept below) throws IOException {
        float size = HEADING_SIZES[level - 1];
        float height = 0;
        for (var line : InlineText.of(spans(items), fonts, false).lines(canvas.width())) {
            height += line.size() * HEADING_LEADING;
        }
        float own = Math.max(height, size * HEADING_LEADING) + Math.max(size * 0.4f, below.gap());
        // A block too tall to share any page with the heading strands it wherever it goes; moving it only adds a page.
        float kept = own + below.height() <= PdfCanvas.pageHeight() ? below.height() : 2 * BODY_SIZE * BODY_LEADING;
        canvas.gap(size * 0.8f);
        canvas.keepTogether(own + kept);
        canvas.heading(title(items), level);
        place(items, HEADING_LEADING, align);
        canvas.headingDone();
        canvas.gap(size * 0.4f);
    }

    /** The text a heading shows, whitespace collapsed, for its outline entry and its slug. */
    private static String title(List<Object> items) {
        var sb = new StringBuilder();
        for (var item : items) {
            if (item instanceof InlineText.Span span) sb.append(span.text());
        }
        return sb.toString().replaceAll("\\s+", " ").strip();
    }

    private void paragraph(Paragraph p) throws IOException {
        boolean tight = p.getParent() instanceof ListItem item && item.isParagraphInTightListItem(p);
        float gap = tight ? 0 : PARAGRAPH_GAP;
        canvas.gap(gap);
        flow(p, base, BODY_LEADING);
        canvas.gap(gap);
    }

    private static final class HtmlFlow {
        final List<Object> items = new ArrayList<>();
        int level;
        InlineText.Align align = InlineText.Align.LEFT;

        /** Adds an item; the first one an anonymous paragraph gets sets its alignment from where it sits. */
        void add(Object item, InlineText.Align context) {
            if (items.isEmpty() && level == 0) align = context;
            items.add(item);
        }
    }

    /**
     * Draws a raw HTML block: h1 to h6, p, br, strong and b, em and i, code, a with an href, img, and
     * {@code align="center"} on p, div and the headings. Any other element draws its text, a block element
     * set off by spaces; no CSS is read and nothing but an img's source is fetched.
     */
    private void htmlBlock(String html) throws IOException {
        var flow = new HtmlFlow();
        // jsoup nests elements at most 512 deep (Parser.getMaxDepth), which bounds htmlChildren's recursion.
        htmlChildren(Jsoup.parseBodyFragment(html).body(), base, InlineText.Align.LEFT, flow);
        flushHtml(flow);
    }

    private void htmlChildren(Element parent, Style style, InlineText.Align align, HtmlFlow flow) throws IOException {
        for (var node : parent.childNodes()) {
            if (node instanceof TextNode t) flow.add(new InlineText.Span(t.text(), style), align);
            else if (node instanceof Element e) htmlElement(e, style, align, flow);
        }
    }

    private void htmlElement(Element e, Style style, InlineText.Align align, HtmlFlow flow) throws IOException {
        var name = e.normalName();
        switch (name) {
            case "h1", "h2", "h3", "h4", "h5", "h6" -> {
                flushHtml(flow);
                flow.level = name.charAt(1) - '0';
                flow.align = alignOf(e, align);
                htmlChildren(e, headingStyle(flow.level), flow.align, flow);
                flushHtml(flow);
            }
            case "p", "div" -> {
                flushHtml(flow);
                htmlChildren(e, style, alignOf(e, align), flow);
                flushHtml(flow);
            }
            case "br" -> flow.add(new InlineText.Span("\n", style), align);
            case "strong", "b" -> htmlChildren(e, style.withBold(), align, flow);
            case "em", "i" -> htmlChildren(e, style.withItalic(), align, flow);
            case "code" -> htmlChildren(e, style.asCode(style.size() * 0.9f), align, flow);
            case "a" -> htmlChildren(e, e.attr("href").isBlank() ? style : style.withLink(e.attr("href"), LINK), align, flow);
            case "img" -> {
                var pictures = new ArrayList<Object>();
                htmlImage(e, style, pictures);
                for (var picture : pictures) flow.add(picture, align);
            }
            default -> {
                if (e.isBlock()) flow.add(new InlineText.Span(" ", style), align);
                htmlChildren(e, style, align, flow);
                if (e.isBlock()) flow.add(new InlineText.Span(" ", style), align);
            }
        }
    }

    private static InlineText.Align alignOf(Element e, InlineText.Align inherited) {
        var align = e.attr("align").strip();
        if (align.isEmpty()) return inherited;
        return align.equalsIgnoreCase("center") ? InlineText.Align.CENTER : InlineText.Align.LEFT;
    }

    /**
     * Draws what the flow holds as a heading or a paragraph, a trailing line break left out as a browser leaves it.
     * A paragraph of nothing but line breaks, such as a lone {@code <br>}, draws one empty line for each.
     */
    private void flushHtml(HtmlFlow flow) throws IOException {
        var items = new ArrayList<>(flow.items);
        int level = flow.level;
        var align = flow.align;
        flow.items.clear();
        flow.level = 0;
        flow.align = InlineText.Align.LEFT;
        boolean visible = items.stream().anyMatch(item -> item instanceof Picture
                || item instanceof InlineText.Span span && !span.text().isBlank());
        if (!visible) {
            long breaks = items.stream().filter(item -> item instanceof InlineText.Span span
                    && span.text().equals("\n")).count();
            if (level == 0 && breaks > 0) canvas.reserve(breaks * BODY_SIZE * BODY_LEADING);
            return;
        }
        while (items.getLast() instanceof InlineText.Span span && span.text().isBlank()) items.removeLast();
        if (level > 0) {
            heading(level, items, align, keptBelow(null));
        } else {
            canvas.gap(PARAGRAPH_GAP);
            place(items, BODY_LEADING, align);
            canvas.gap(PARAGRAPH_GAP);
        }
    }

    private void htmlImage(Element img, Style style, List<Object> out) {
        image(img.attr("src"), img.attr("alt"), px(img.attr("width")), px(img.attr("height")), style, out);
    }

    /** A width or height attribute in pixels ({@code 200} or {@code 200px}), or 0 when it gives none. */
    private static float px(String attribute) {
        var m = PX.matcher(attribute.strip());
        return m.matches() ? Float.parseFloat(m.group(1)) : 0f;
    }

    private void flow(Node block, Style style, float leading) throws IOException {
        var items = new ArrayList<Object>();
        inlines(block, style, items);
        place(items, leading, InlineText.Align.LEFT);
    }

    /** Draws text spans and pictures in order, each picture on lines of its own between the text. */
    private void place(List<Object> items, float leading, InlineText.Align align) throws IOException {
        var spans = new ArrayList<InlineText.Span>();
        for (var item : items) {
            if (item instanceof InlineText.Span span) {
                spans.add(span);
            } else if (item instanceof Picture picture) {
                drawText(spans, leading, align);
                spans.clear();
                image(picture, align);
            }
        }
        drawText(spans, leading, align);
    }

    /**
     * Draws the spans' lines, keeping at least two on each side of a page break: a paragraph that would leave
     * one line behind or carry one over breaks a line earlier, or moves whole when it has three lines or fewer.
     */
    private void drawText(List<InlineText.Span> spans, float leading, InlineText.Align align) throws IOException {
        if (spans.isEmpty()) return;
        var text = InlineText.of(spans, fonts, false);
        if (text.isEmpty()) return;
        var lines = text.lines(canvas.width());
        int next = 0;
        while (next < lines.size()) {
            int rest = lines.size() - next;
            int count = rest;
            int fit = fitting(lines, next, leading);
            if (fit < rest) {
                count = Math.min(fit, rest - 2);
                if (count < 2) {
                    if (!canvas.atTop()) {
                        canvas.newPage();
                        continue;
                    }
                    count = Math.max(fit, 1);
                }
            }
            for (int k = next; k < next + count; k++) drawLine(text, lines.get(k), leading, align);
            next += count;
            if (next < lines.size()) canvas.newPage();
        }
    }

    /** How many lines from {@code from} fit in the height left on this page, a hair short of exact so that
     *  {@link PdfCanvas#reserve} never disagrees and breaks the page among them. */
    private int fitting(List<InlineText.Line> lines, int from, float leading) {
        float left = canvas.remaining() - 0.01f;
        int n = 0;
        for (int k = from; k < lines.size(); k++) {
            left -= lines.get(k).size() * leading;
            if (left < 0) break;
            n++;
        }
        return n;
    }

    private void drawLine(InlineText text, InlineText.Line line, float leading, InlineText.Align align)
            throws IOException {
        float h = line.size() * leading;
        float top = canvas.reserve(h);
        float baseline = baseline(top, h, line.size());
        canvas.paintMarker(baseline);
        text.draw(canvas, line, canvas.left(), canvas.width(), baseline, align);
    }

    /** The baseline of a line box of height {@code h} whose text is {@code size} points, centered as CSS centers it. */
    private static float baseline(float top, float h, float size) {
        return top - (h - size) / 2 - size * 0.78f;
    }

    private void inlines(Node parent, Style style, List<Object> out) {
        var open = new OpenTags();
        var current = style;
        for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
            switch (child) {
                case Text t -> out.add(new InlineText.Span(t.getChars().unescape(), current));
                case HtmlEntity e -> out.add(new InlineText.Span(e.getChars().unescape(), current));
                case Code c -> out.add(new InlineText.Span(c.getText().toString(), current.asCode(current.size() * 0.9f)));
                case StrongEmphasis _ -> inlines(child, current.withBold(), out);
                case Emphasis _ -> inlines(child, current.withItalic(), out);
                case Strikethrough _ -> inlines(child, current.withStrike(), out);
                case Link l -> inlines(child, current.withLink(l.getUrl().unescape(), LINK), out);
                case AutoLink a -> out.add(new InlineText.Span(a.getText().toString(),
                        current.withLink(a.getUrl().unescape(), LINK)));
                case MailLink m -> out.add(new InlineText.Span(m.getText().toString(),
                        current.withLink("mailto:" + m.getText(), LINK)));
                case LinkRef r -> linkRef(r, current, out);
                case Image i -> image(i.getUrl().unescape(), plainText(i, i.getText().toString()), 0f, 0f, current, out);
                case ImageRef r -> {
                    var ref = r.isDefined() ? r.getReferenceNode(r.getDocument()) : null;
                    var alt = plainText(r, r.getText().toString());
                    if (ref == null) out.add(new InlineText.Span(alt, current));
                    else image(ref.getUrl().unescape(), alt, 0f, 0f, current, out);
                }
                case SoftLineBreak _ -> out.add(new InlineText.Span(" ", current));
                case HardLineBreak _ -> out.add(new InlineText.Span("\n", current));
                case HtmlInline h -> current = inlineHtml(h.getChars().toString(), current, open, out);
                default -> inlines(child, current, out);
            }
        }
    }

    /**
     * Applies one inline HTML tag: br and img add what they draw; strong, b, em, i, code and a with an href
     * style the text up to their closing tag, which restores the style before them. Any other tag is ignored,
     * its text drawn as it stands.
     */
    private Style inlineHtml(String tag, Style current, OpenTags open, List<Object> out) {
        var close = CLOSE_TAG.matcher(tag);
        if (close.matches()) {
            var before = open.close(close.group(1).toLowerCase(Locale.ROOT));
            return before == null ? current : before;
        }
        if (BR.matcher(tag).matches()) {
            out.add(new InlineText.Span("\n", current));
            return current;
        }
        var element = Jsoup.parseBodyFragment(tag).body().firstElementChild();
        if (element == null) return current;
        var name = element.normalName();
        var styled = switch (name) {
            case "strong", "b" -> current.withBold();
            case "em", "i" -> current.withItalic();
            case "code" -> current.asCode(current.size() * 0.9f);
            case "a" -> element.attr("href").isBlank() ? current : current.withLink(element.attr("href"), LINK);
            default -> null;
        };
        if (styled == null) {
            if (name.equals("img")) htmlImage(element, current, out);
            return current;
        }
        open.push(name, current);
        return styled;
    }

    /** The inline tags open in one paragraph, innermost first, counted by name so a closing tag matching none costs
     *  no scan of the stack. */
    private static final class OpenTags {
        private final Deque<Map.Entry<String, Style>> stack = new ArrayDeque<>();
        private final Map<String, Integer> counts = new HashMap<>();

        void push(String name, Style before) {
            stack.addFirst(Map.entry(name, before));
            counts.merge(name, 1, Integer::sum);
        }

        /** Closes the innermost open {@code name} and every tag opened inside it, returning the style before it, or
         *  null when none is open. */
        @Nullable Style close(String name) {
            if (!counts.containsKey(name)) return null;
            while (true) {
                var entry = stack.removeFirst();
                counts.computeIfPresent(entry.getKey(), (_, n) -> n == 1 ? null : n - 1);
                if (entry.getKey().equals(name)) return entry.getValue();
            }
        }
    }

    private void linkRef(LinkRef r, Style style, List<Object> out) {
        var ref = r.isDefined() ? r.getReferenceNode(r.getDocument()) : null;
        if (ref == null) {
            out.add(new InlineText.Span(r.getChars().unescape(), style));
        } else if (r.hasChildren()) {
            inlines(r, style.withLink(ref.getUrl().unescape(), LINK), out);
        } else {
            out.add(new InlineText.Span(r.getReference().unescape(), style.withLink(ref.getUrl().unescape(), LINK)));
        }
    }

    /**
     * Places the image when it loads, or its alt text in muted italics when it is refused or unreadable. A
     * positive {@code widthPx} or {@code heightPx} sizes it as an HTML img's attributes do, the other side
     * kept in proportion.
     */
    private void image(String url, String alt, float widthPx, float heightPx, Style style, List<Object> out) {
        var loaded = images.load(url);
        if (loaded.isPresent()) {
            var image = loaded.orElseThrow();
            float w = image.getWidth();
            float h = image.getHeight();
            if (widthPx > 0 && heightPx > 0) {
                w = widthPx;
                h = heightPx;
            } else if (widthPx > 0) {
                h *= widthPx / w;
                w = widthPx;
            } else if (heightPx > 0) {
                w *= heightPx / h;
                h = heightPx;
            }
            out.add(new Picture(image, w * PX_TO_PT, h * PX_TO_PT, style.link()));
        } else if (!alt.isBlank()) {
            out.add(new InlineText.Span(alt, style.withItalic().withColor(MUTED)));
        }
    }

    private static String plainText(Node node, String fallback) {
        var sb = new StringBuilder();
        for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
            sb.append(child instanceof Text t ? t.getChars().unescape() : plainText(child, ""));
        }
        return sb.isEmpty() ? fallback : sb.toString();
    }

    /** Draws a picture at its size, scaled down to the content width and to one page's height. */
    private void image(Picture picture, InlineText.Align align) throws IOException {
        float scale = fitScale(picture, canvas.width());
        float w = picture.width() * scale;
        float h = picture.height() * scale;
        canvas.gap(PARAGRAPH_GAP);
        float top = canvas.reserve(h);
        canvas.paintMarker(top - BODY_SIZE);
        float x = switch (align) {
            case LEFT -> canvas.left();
            case CENTER -> canvas.left() + (canvas.width() - w) / 2;
            case RIGHT -> canvas.left() + canvas.width() - w;
        };
        canvas.image(picture.image(), x, top - h, w, h);
        var link = picture.link();
        if (link != null) canvas.link(x, top - h, w, h, link);
        canvas.gap(PARAGRAPH_GAP);
    }

    private static float fitScale(Picture picture, float width) {
        return Math.min(1f, Math.min(width / picture.width(), PdfCanvas.pageHeight() / picture.height()));
    }

    private void list(ListBlock list) throws IOException {
        canvas.gap(PARAGRAPH_GAP);
        int number = list instanceof OrderedList ordered ? ordered.getStartNumber() : 1;
        for (Node child = list.getFirstChild(); child != null; child = child.getNext()) {
            if (!(child instanceof ListItem item)) continue;
            canvas.indent(LIST_INDENT);
            float markerRight = canvas.left();
            float size = base.size();
            var color = base.color();
            if (item instanceof TaskListItem task) {
                boolean done = task.isItemDoneMarker();
                canvas.marker((c, baseline) -> checkbox(c, markerRight, baseline, size, color, done));
            } else if (list instanceof OrderedList) {
                var label = number++ + ".";
                canvas.marker((c, baseline) -> marker(c, label, markerRight - 4f, baseline, true));
            } else {
                canvas.marker((c, baseline) -> marker(c, "•", markerRight - 10f, baseline, false));
            }
            if (list.isLoose()) canvas.gap(PARAGRAPH_GAP);
            children(item);
            if (canvas.hasMarker()) {
                float h = size * BODY_LEADING;
                canvas.paintMarker(baseline(canvas.reserve(h), h, size));
            }
            canvas.indent(-LIST_INDENT);
        }
        canvas.gap(PARAGRAPH_GAP);
    }

    private void marker(PdfCanvas c, String label, float x, float baseline, boolean alignRight) throws IOException {
        var text = InlineText.of(List.of(new InlineText.Span(label, base)), fonts, false);
        var line = text.lines(Float.MAX_VALUE).getFirst();
        float left = alignRight ? x - line.width() : x;
        text.draw(c, line, left, line.width(), baseline, InlineText.Align.LEFT);
    }

    private void checkbox(PdfCanvas c, float right, float baseline, float size, Color color, boolean done)
            throws IOException {
        float side = size * 0.75f;
        float x = right - side - 5f;
        c.strokeRect(x, baseline - size * 0.05f, side, side, 0.75f, color);
        if (done) {
            var face = new PdfFonts.Face(fonts.dingbats(), false);
            c.text("✔", face, Style.body(side).withColor(color), x + side * 0.1f, baseline + side * 0.12f);
        }
    }

    private void codeBlock(String content) throws IOException {
        var code = content.endsWith("\n") ? content.substring(0, content.length() - 1) : content;
        var style = base.asCodeBlock(CODE_SIZE);
        var text = InlineText.of(List.of(new InlineText.Span(code, style)), fonts, true);
        float lineHeight = CODE_SIZE * CODE_LEADING;
        float inner = canvas.width() - 2 * CODE_PAD_X;
        canvas.gap(PARAGRAPH_GAP);
        canvas.keepTogether(CODE_PAD_Y + lineHeight);
        float top = canvas.reserve(CODE_PAD_Y);
        canvas.fillRect(canvas.left(), top - CODE_PAD_Y, canvas.width(), CODE_PAD_Y, InlineText.CODE_BACKGROUND);
        for (var line : text.lines(inner)) {
            top = canvas.reserve(lineHeight);
            canvas.fillRect(canvas.left(), top - lineHeight, canvas.width(), lineHeight, InlineText.CODE_BACKGROUND);
            float baseline = baseline(top, lineHeight, CODE_SIZE);
            canvas.paintMarker(baseline);
            text.draw(canvas, line, canvas.left() + CODE_PAD_X, inner, baseline, InlineText.Align.LEFT);
        }
        top = canvas.reserve(CODE_PAD_Y);
        canvas.fillRect(canvas.left(), top - CODE_PAD_Y, canvas.width(), CODE_PAD_Y, InlineText.CODE_BACKGROUND);
        canvas.gap(PARAGRAPH_GAP);
    }

    private void quote(BlockQuote q) throws IOException {
        canvas.gap(BODY_SIZE * 0.6f);
        canvas.pushBar(canvas.left() + 1.125f, QUOTE_BAR);
        canvas.indent(QUOTE_INDENT);
        var outer = base;
        base = base.withColor(MUTED);
        try {
            children(q);
        } finally {
            base = outer;
            canvas.indent(-QUOTE_INDENT);
        }
        canvas.popBar();
        canvas.gap(BODY_SIZE * 0.6f);
    }

    private void rule() throws IOException {
        canvas.gap(BODY_SIZE);
        float top = canvas.reserve(1f);
        canvas.line(canvas.left(), top - 0.5f, canvas.left() + canvas.width(), top - 0.5f, 0.75f, RULE);
        canvas.gap(BODY_SIZE);
    }

    /** A table cell: its text runs ({@link InlineText}) and pictures ({@link Picture}), in order. */
    private record Cell(List<Object> parts, boolean header, InlineText.Align align) {}

    /** One line of a cell: a line of its text, or a picture on a line of its own. */
    private sealed interface CellLine permits TextLine, ImageLine {
        float height();
    }

    private record TextLine(InlineText text, InlineText.Line line) implements CellLine {
        @Override
        public float height() {
            return line.size() * CELL_LEADING;
        }
    }

    private record ImageLine(Picture picture, float width, float height) implements CellLine {}

    private record TableLayout(List<List<Cell>> rows, int headRows, float[] widths) {}

    private void table(TableBlock table) throws IOException {
        var layout = tableLayout(table);
        if (layout == null) return;
        canvas.gap(BODY_SIZE * 0.6f);
        if (layout.headRows() > 0 && layout.rows().size() > layout.headRows()) canvas.keepTogether(leadHeight(layout));
        for (var row : layout.rows()) tableRow(row, layout.widths());
        canvas.gap(BODY_SIZE * 0.6f);
    }

    private @Nullable TableLayout tableLayout(TableBlock table) {
        var rows = new ArrayList<List<Cell>>();
        int headRows = 0;
        int columns = 0;
        for (Node section = table.getFirstChild(); section != null; section = section.getNext()) {
            if (!(section instanceof TableHead) && !(section instanceof TableBody)) continue;
            boolean header = section instanceof TableHead;
            for (Node row = section.getFirstChild(); row != null; row = row.getNext()) {
                if (!(row instanceof TableRow)) continue;
                var cells = new ArrayList<Cell>();
                for (Node cell = row.getFirstChild(); cell != null; cell = cell.getNext()) {
                    if (cell instanceof TableCell tc) cells.add(cell(tc, header));
                }
                columns = Math.max(columns, cells.size());
                rows.add(cells);
                if (header) headRows++;
            }
        }
        if (rows.isEmpty() || columns == 0) return null;
        return new TableLayout(rows, headRows, columnWidths(rows, columns, canvas.width()));
    }

    /**
     * The height of the head rows and the first body row, which the head is kept with as {@link #tableRow} keeps a
     * row whole that fits on a page; a first row that does not fit under the head counts one line.
     */
    private static float leadHeight(TableLayout layout) {
        float head = 0;
        for (int r = 0; r < layout.headRows(); r++) head += rowHeight(rowLines(layout.rows().get(r), layout.widths()));
        if (layout.rows().size() == layout.headRows()) return head;
        float first = rowHeight(rowLines(layout.rows().get(layout.headRows()), layout.widths()));
        return head + (head + first <= PdfCanvas.pageHeight() ? first : BODY_SIZE * CELL_LEADING + 2 * CELL_PAD_Y);
    }

    private static List<List<CellLine>> rowLines(List<Cell> row, float[] widths) {
        return IntStream.range(0, widths.length)
                .mapToObj(c -> c < row.size() ? cellLines(row.get(c), widths[c] - 2 * CELL_PAD_X) : List.<CellLine>of())
                .toList();
    }

    private static float rowHeight(List<List<CellLine>> lines) {
        return sliceHeight(lines, new int[lines.size()]);
    }

    private Cell cell(TableCell tc, boolean header) {
        var items = new ArrayList<Object>();
        inlines(tc, header ? base.withBold() : base, items);
        var parts = new ArrayList<Object>();
        var spans = new ArrayList<InlineText.Span>();
        for (var item : items) {
            if (item instanceof InlineText.Span span) {
                spans.add(span);
            } else {
                parts.add(InlineText.of(spans, fonts, false));
                spans.clear();
                parts.add(item);
            }
        }
        parts.add(InlineText.of(spans, fonts, false));
        var align = tc.getAlignment() == null ? InlineText.Align.LEFT : switch (tc.getAlignment()) {
            case CENTER -> InlineText.Align.CENTER;
            case RIGHT -> InlineText.Align.RIGHT;
            case LEFT -> InlineText.Align.LEFT;
        };
        return new Cell(List.copyOf(parts), header, align);
    }

    /** Fills the content width as a 100%-wide auto-layout table does: columns share it by natural width,
     *  and when that overflows, each keeps its longest word and shares what is left. */
    private static float[] columnWidths(List<List<Cell>> rows, int columns, float available) {
        var natural = new float[columns];
        var minimum = new float[columns];
        for (var row : rows) {
            IntStream.range(0, row.size()).forEach(c -> {
                for (var part : row.get(c).parts()) {
                    natural[c] = Math.max(natural[c], width(part, false) + 2 * CELL_PAD_X);
                    minimum[c] = Math.max(minimum[c], width(part, true) + 2 * CELL_PAD_X);
                }
            });
        }
        float naturalSum = 0;
        float minimumSum = 0;
        for (int c = 0; c < columns; c++) {
            natural[c] = Math.max(natural[c], 2 * CELL_PAD_X + 1);
            minimum[c] = Math.clamp(minimum[c], 2 * CELL_PAD_X + 1, natural[c]);
            naturalSum += natural[c];
            minimumSum += minimum[c];
        }
        if (minimumSum >= available) return squeeze(minimum, available);
        var widths = new float[columns];
        for (int c = 0; c < columns; c++) {
            widths[c] = naturalSum <= available
                    ? natural[c] * available / naturalSum
                    : minimum[c] + (available - minimumSum) * (natural[c] - minimum[c]) / (naturalSum - minimumSum);
        }
        return widths;
    }

    /** A part's width unbroken, or at its narrowest; a picture keeps its own width either way. */
    private static float width(Object part, boolean narrowest) {
        return switch (part) {
            case InlineText text -> narrowest ? text.minimumWidth() : text.naturalWidth();
            case Picture picture -> picture.width();
            default -> 0f;
        };
    }

    /**
     * Widths for columns whose longest words alone overflow {@code available}: each column keeps its minimum
     * up to one cap, set so the columns fill the width, so a narrow column stays whole and only the widest
     * columns break their words.
     */
    private static float[] squeeze(float[] minimum, float available) {
        var sorted = minimum.clone();
        Arrays.sort(sorted);
        float cap = Float.MAX_VALUE;
        float used = 0;
        for (int i = 0; i < sorted.length; i++) {
            float share = (available - used) / (sorted.length - i);
            if (sorted[i] > share) {
                cap = share;
                break;
            }
            used += sorted[i];
        }
        var widths = new float[minimum.length];
        for (int c = 0; c < minimum.length; c++) widths[c] = Math.min(minimum[c], cap);
        return widths;
    }

    /** The cell's lines at {@code width}, a picture scaled down to that width and to one page's height. */
    private static List<CellLine> cellLines(Cell cell, float width) {
        var out = new ArrayList<CellLine>();
        for (var part : cell.parts()) {
            if (part instanceof InlineText text) {
                out.addAll(text.lines(width).stream().map(line -> new TextLine(text, line)).toList());
            } else if (part instanceof Picture picture) {
                float scale = Math.clamp(Math.min(width / picture.width(),
                        (PdfCanvas.pageHeight() - 2 * CELL_PAD_Y) / picture.height()), 0f, 1f);
                out.add(new ImageLine(picture, picture.width() * scale, picture.height() * scale));
            }
        }
        return out;
    }

    /** Draws one row, continuing it on the next page when it is taller than the space left. */
    private void tableRow(List<Cell> row, float[] widths) throws IOException {
        var lines = rowLines(row, widths);
        var next = new int[widths.length];
        boolean first = true;
        while (first || remainingLines(lines, next)) {
            float needed = sliceHeight(lines, next);
            if (needed > canvas.remaining() && !canvas.atTop()
                    && (needed <= PdfCanvas.pageHeight() || canvas.remaining() < BODY_SIZE * CELL_LEADING + 2 * CELL_PAD_Y)) {
                canvas.newPage();
            }
            float height = Math.min(needed, Math.max(canvas.remaining(), BODY_SIZE * CELL_LEADING + 2 * CELL_PAD_Y));
            var ends = new int[widths.length];
            float sliceHeight = 0;
            for (int c = 0; c < widths.length; c++) {
                float used = 2 * CELL_PAD_Y;
                int k = next[c];
                while (k < lines.get(c).size()) {
                    float lh = lines.get(c).get(k).height();
                    if (used + lh > height && k > next[c]) break;
                    used += lh;
                    k++;
                }
                ends[c] = k;
                sliceHeight = Math.max(sliceHeight, used);
            }
            sliceHeight = Math.max(sliceHeight, BODY_SIZE * CELL_LEADING + 2 * CELL_PAD_Y);
            float top = canvas.reserve(sliceHeight);
            float x = canvas.left();
            for (int c = 0; c < widths.length; c++) {
                boolean header = c < row.size() && row.get(c).header();
                if (header) canvas.fillRect(x, top - sliceHeight, widths[c], sliceHeight, HEADER_BACKGROUND);
                float lineTop = top - CELL_PAD_Y;
                for (int k = next[c]; k < ends[c]; k++) {
                    var line = lines.get(c).get(k);
                    cellLine(row.get(c), line, x + CELL_PAD_X, widths[c] - 2 * CELL_PAD_X, lineTop,
                            c == 0 && k == next[c]);
                    lineTop -= line.height();
                }
                canvas.strokeRect(x, top - sliceHeight, widths[c], sliceHeight, 0.75f, CELL_BORDER);
                x += widths[c];
                next[c] = ends[c];
            }
            first = false;
        }
    }

    private void cellLine(Cell cell, CellLine line, float left, float width, float top, boolean first)
            throws IOException {
        switch (line) {
            case TextLine t -> {
                float baseline = baseline(top, t.height(), t.line().size());
                if (first) canvas.paintMarker(baseline);
                t.text().draw(canvas, t.line(), left, width, baseline, cell.align());
            }
            case ImageLine i -> {
                if (first) canvas.paintMarker(top - BODY_SIZE);
                float x = switch (cell.align()) {
                    case LEFT -> left;
                    case CENTER -> left + (width - i.width()) / 2;
                    case RIGHT -> left + width - i.width();
                };
                canvas.image(i.picture().image(), x, top - i.height(), i.width(), i.height());
                var link = i.picture().link();
                if (link != null) canvas.link(x, top - i.height(), i.width(), i.height(), link);
            }
        }
    }

    private static boolean remainingLines(List<List<CellLine>> lines, int[] next) {
        for (int c = 0; c < next.length; c++) {
            if (next[c] < lines.get(c).size()) return true;
        }
        return false;
    }

    private static float sliceHeight(List<List<CellLine>> lines, int[] next) {
        float tallest = 0;
        for (int c = 0; c < next.length; c++) {
            float used = 2 * CELL_PAD_Y;
            for (int k = next[c]; k < lines.get(c).size(); k++) {
                used += lines.get(c).get(k).height();
            }
            tallest = Math.max(tallest, used);
        }
        return Math.max(tallest, BODY_SIZE * CELL_LEADING + 2 * CELL_PAD_Y);
    }
}
