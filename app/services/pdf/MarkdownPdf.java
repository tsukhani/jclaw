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
import org.jspecify.annotations.Nullable;

import java.awt.Color;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Renders a flexmark document to PDF with PDFBox: headings, paragraphs with inline styles and links,
 * lists (nested, numbered and task lists), block quotes, code blocks, tables, rules and images, laid
 * out on A4 pages by {@link PdfCanvas}. Sizes and colours follow the stylesheet the HTML export uses.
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
    /** CSS pixels to points: an image is drawn at 96 dpi, as a browser would, unless it is wider than the page. */
    private static final float PX_TO_PT = 0.75f;

    private static final Color LINK = new Color(0x05, 0x63, 0xC1);
    private static final Color MUTED = new Color(0x55, 0x55, 0x55);
    private static final Color QUOTE_BAR = new Color(0xBB, 0xBB, 0xBB);
    private static final Color RULE = new Color(0xCC, 0xCC, 0xCC);
    private static final Color CELL_BORDER = new Color(0x88, 0x88, 0x88);
    private static final Color HEADER_BACKGROUND = new Color(0xEE, 0xEE, 0xEE);
    private static final Pattern BR = Pattern.compile("(?i)<br\\s*/?>");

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
        float size = HEADING_SIZES[Math.clamp(h.getLevel(), 1, 6) - 1];
        canvas.gap(size * 0.8f);
        canvas.keepTogether(size * HEADING_LEADING + BODY_SIZE * BODY_LEADING * 2);
        flow(h, Style.body(size).withBold().withColor(base.color()), false, HEADING_LEADING);
        canvas.gap(size * 0.4f);
    }

    private void paragraph(Paragraph p) throws IOException {
        boolean tight = p.getParent() instanceof ListItem item && item.isParagraphInTightListItem(p);
        float gap = tight ? 0 : PARAGRAPH_GAP;
        canvas.gap(gap);
        flow(p, base, true, BODY_LEADING);
        canvas.gap(gap);
    }

    private void htmlBlock(String html) throws IOException {
        var text = Jsoup.parse(html).text().strip();
        if (text.isEmpty()) return;
        canvas.gap(PARAGRAPH_GAP);
        drawText(List.of(new InlineText.Span(text, base)), BODY_LEADING, null);
        canvas.gap(PARAGRAPH_GAP);
    }

    /** Draws a block's inline content; images, when allowed, stand on lines of their own between its text. */
    private void flow(Node block, Style style, boolean allowImages, float leading) throws IOException {
        var items = new ArrayList<Object>();
        inlines(block, style, items, allowImages);
        var spans = new ArrayList<InlineText.Span>();
        for (var item : items) {
            if (item instanceof InlineText.Span span) {
                spans.add(span);
            } else if (item instanceof PDImageXObject image) {
                drawText(spans, leading, null);
                spans.clear();
                image(image);
            }
        }
        drawText(spans, leading, null);
    }

    private void drawText(List<InlineText.Span> spans, float leading, @Nullable Color background) throws IOException {
        if (spans.isEmpty()) return;
        var text = InlineText.of(spans, fonts, false);
        if (text.isEmpty()) return;
        for (var line : text.lines(canvas.width())) {
            float h = line.size() * leading;
            float top = canvas.reserve(h);
            if (background != null) canvas.fillRect(canvas.left(), top - h, canvas.width(), h, background);
            float baseline = baseline(top, h, line.size());
            canvas.paintMarker(baseline);
            text.draw(canvas, line, canvas.left(), canvas.width(), baseline, InlineText.Align.LEFT);
        }
    }

    /** The baseline of a line box of height {@code h} whose text is {@code size} points, centred as CSS centres it. */
    private static float baseline(float top, float h, float size) {
        return top - (h - size) / 2 - size * 0.78f;
    }

    private void inlines(Node parent, Style style, List<Object> out, boolean allowImages) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNext()) {
            switch (child) {
                case Text t -> out.add(new InlineText.Span(t.getChars().unescape(), style));
                case HtmlEntity e -> out.add(new InlineText.Span(e.getChars().unescape(), style));
                case Code c -> out.add(new InlineText.Span(c.getText().toString(), style.asCode(style.size() * 0.9f)));
                case StrongEmphasis _ -> inlines(child, style.withBold(), out, allowImages);
                case Emphasis _ -> inlines(child, style.withItalic(), out, allowImages);
                case Strikethrough _ -> inlines(child, style.withStrike(), out, allowImages);
                case Link l -> inlines(child, style.withLink(l.getUrl().unescape(), LINK), out, allowImages);
                case AutoLink a -> out.add(new InlineText.Span(a.getText().toString(),
                        style.withLink(a.getUrl().unescape(), LINK)));
                case MailLink m -> out.add(new InlineText.Span(m.getText().toString(),
                        style.withLink("mailto:" + m.getText(), LINK)));
                case LinkRef r -> linkRef(r, style, out, allowImages);
                case Image i -> image(i.getUrl().unescape(), plainText(i, i.getText().toString()), style, out, allowImages);
                case ImageRef r -> {
                    var ref = r.isDefined() ? r.getReferenceNode(r.getDocument()) : null;
                    var alt = plainText(r, r.getText().toString());
                    if (ref == null) out.add(new InlineText.Span(alt, style));
                    else image(ref.getUrl().unescape(), alt, style, out, allowImages);
                }
                case SoftLineBreak _ -> out.add(new InlineText.Span(" ", style));
                case HardLineBreak _ -> out.add(new InlineText.Span("\n", style));
                case HtmlInline h -> {
                    if (BR.matcher(h.getChars()).matches()) out.add(new InlineText.Span("\n", style));
                }
                default -> inlines(child, style, out, allowImages);
            }
        }
    }

    private void linkRef(LinkRef r, Style style, List<Object> out, boolean allowImages) {
        var ref = r.isDefined() ? r.getReferenceNode(r.getDocument()) : null;
        if (ref == null) {
            out.add(new InlineText.Span(r.getChars().unescape(), style));
        } else if (r.hasChildren()) {
            inlines(r, style.withLink(ref.getUrl().unescape(), LINK), out, allowImages);
        } else {
            out.add(new InlineText.Span(r.getReference().unescape(), style.withLink(ref.getUrl().unescape(), LINK)));
        }
    }

    /** Places the image when it loads, or its alt text in muted italics when it is refused or unreadable. */
    private void image(String url, String alt, Style style, List<Object> out, boolean allowImages) {
        var loaded = allowImages ? images.load(url) : Optional.<PDImageXObject>empty();
        if (loaded.isPresent()) {
            out.add(loaded.get());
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

    /** Draws an image at 96 dpi, scaled down to the content width and to one page's height. */
    private void image(PDImageXObject image) throws IOException {
        float w = image.getWidth() * PX_TO_PT;
        float h = image.getHeight() * PX_TO_PT;
        float scale = Math.min(1f, Math.min(canvas.width() / w, PdfCanvas.pageHeight() / h));
        w *= scale;
        h *= scale;
        canvas.gap(PARAGRAPH_GAP);
        float top = canvas.reserve(h);
        canvas.paintMarker(top - BODY_SIZE);
        canvas.image(image, canvas.left(), top - h, w, h);
        canvas.gap(PARAGRAPH_GAP);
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

    private record Cell(InlineText text, boolean header, InlineText.Align align) {}

    private void table(TableBlock table) throws IOException {
        var rows = new ArrayList<List<Cell>>();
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
            }
        }
        if (rows.isEmpty() || columns == 0) return;

        var widths = columnWidths(rows, columns, canvas.width());
        canvas.gap(BODY_SIZE * 0.6f);
        for (var row : rows) tableRow(row, widths);
        canvas.gap(BODY_SIZE * 0.6f);
    }

    private Cell cell(TableCell tc, boolean header) {
        var items = new ArrayList<Object>();
        inlines(tc, header ? base.withBold() : base, items, false);
        var spans = new ArrayList<InlineText.Span>();
        for (var item : items) {
            if (item instanceof InlineText.Span span) spans.add(span);
        }
        var align = tc.getAlignment() == null ? InlineText.Align.LEFT : switch (tc.getAlignment()) {
            case CENTER -> InlineText.Align.CENTER;
            case RIGHT -> InlineText.Align.RIGHT;
            case LEFT -> InlineText.Align.LEFT;
        };
        return new Cell(InlineText.of(spans, fonts, false), header, align);
    }

    /** Fills the content width as a 100%-wide auto-layout table does: columns share it by natural width,
     *  and when that overflows, each keeps its longest word and shares what is left. */
    private static float[] columnWidths(List<List<Cell>> rows, int columns, float available) {
        var natural = new float[columns];
        var minimum = new float[columns];
        for (var row : rows) {
            for (int c = 0; c < row.size(); c++) {
                var text = row.get(c).text();
                natural[c] = Math.max(natural[c], text.naturalWidth() + 2 * CELL_PAD_X);
                minimum[c] = Math.max(minimum[c], text.minimumWidth() + 2 * CELL_PAD_X);
            }
        }
        float naturalSum = 0;
        float minimumSum = 0;
        for (int c = 0; c < columns; c++) {
            natural[c] = Math.max(natural[c], 2 * CELL_PAD_X + 1);
            minimum[c] = Math.min(Math.max(minimum[c], 2 * CELL_PAD_X + 1), natural[c]);
            naturalSum += natural[c];
            minimumSum += minimum[c];
        }
        var widths = new float[columns];
        for (int c = 0; c < columns; c++) {
            if (naturalSum <= available) {
                widths[c] = natural[c] * available / naturalSum;
            } else if (minimumSum < available) {
                widths[c] = minimum[c] + (available - minimumSum) * (natural[c] - minimum[c]) / (naturalSum - minimumSum);
            } else {
                widths[c] = minimum[c] * available / minimumSum;
            }
        }
        return widths;
    }

    /** Draws one row, continuing it on the next page when it is taller than the space left. */
    private void tableRow(List<Cell> row, float[] widths) throws IOException {
        var lines = new ArrayList<List<InlineText.Line>>();
        for (int c = 0; c < widths.length; c++) {
            lines.add(c < row.size() ? row.get(c).text().lines(widths[c] - 2 * CELL_PAD_X) : List.of());
        }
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
                    float lh = lines.get(c).get(k).size() * CELL_LEADING;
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
                    float lh = line.size() * CELL_LEADING;
                    float baseline = baseline(lineTop, lh, line.size());
                    if (c == 0 && k == next[c]) canvas.paintMarker(baseline);
                    row.get(c).text().draw(canvas, line, x + CELL_PAD_X, widths[c] - 2 * CELL_PAD_X, baseline,
                            row.get(c).align());
                    lineTop -= lh;
                }
                canvas.strokeRect(x, top - sliceHeight, widths[c], sliceHeight, 0.75f, CELL_BORDER);
                x += widths[c];
                next[c] = ends[c];
            }
            first = false;
        }
    }

    private static boolean remainingLines(List<List<InlineText.Line>> lines, int[] next) {
        for (int c = 0; c < next.length; c++) {
            if (next[c] < lines.get(c).size()) return true;
        }
        return false;
    }

    private static float sliceHeight(List<List<InlineText.Line>> lines, int[] next) {
        float tallest = 0;
        for (int c = 0; c < next.length; c++) {
            float used = 2 * CELL_PAD_Y;
            for (int k = next[c]; k < lines.get(c).size(); k++) {
                used += lines.get(c).get(k).size() * CELL_LEADING;
            }
            tallest = Math.max(tallest, used);
        }
        return Math.max(tallest, BODY_SIZE * CELL_LEADING + 2 * CELL_PAD_Y);
    }
}
