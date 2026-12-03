import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.state.Concatenate;
import org.apache.pdfbox.contentstream.operator.state.Restore;
import org.apache.pdfbox.contentstream.operator.state.Save;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionGoTo;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * What a rendered PDF holds, read back with PDFBox: the text, link targets, images, the size each image
 * is drawn at ({@code "150.0x75.0"}, in points), its left edge and its page, fonts and pages; the outline as
 * {@code "<level> <title> p<page>@<top>"}; every link annotation as {@code "uri <href>"} or
 * {@code "goto p<page>@<top>"}; and each line of text with its page, font, size and horizontal extent.
 */
public record PdfProbe(String text, List<String> linkUris, int imageCount, List<String> imageSizes,
                       List<Float> imageLefts, List<Integer> imagePages, List<String> fonts, int pageCount,
                       List<String> outline, List<String> links, List<TextLine> lines) {

    /**
     * One line of extracted text: its page (from 1), the font and size of its first character, where its
     * first character starts and its last ends, its baseline measured down from the top of the page, and each
     * word as {@code "<word>=<font of its first character>"}.
     */
    public record TextLine(int page, String text, String font, float size, float left, float right,
                           float baseline, List<String> words) {}

    public static PdfProbe of(Path pdf) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            var uris = new ArrayList<String>();
            var links = new ArrayList<String>();
            var fonts = new TreeSet<String>();
            var sizes = new ImageSizes();
            int images = 0;
            for (var page : doc.getPages()) {
                sizes.page++;
                for (var annotation : page.getAnnotations()) {
                    if (!(annotation instanceof PDAnnotationLink link)) continue;
                    if (link.getAction() instanceof PDActionURI uri) {
                        uris.add(uri.getURI());
                        links.add("uri " + uri.getURI());
                    } else if (link.getAction() instanceof PDActionGoTo goTo) {
                        links.add("goto " + target(doc, goTo.getDestination()));
                    } else {
                        links.add("none");
                    }
                }
                images += countImages(page.getResources(), fonts, 0);
                sizes.processPage(page);
            }
            var outline = new ArrayList<String>();
            outline(doc, doc.getDocumentCatalog().getDocumentOutline(), 1, outline);
            var stripper = new LineStripper();
            stripper.setLineSeparator("\n");
            var text = stripper.getText(doc);
            return new PdfProbe(text, uris, images, List.copyOf(sizes.drawn), List.copyOf(sizes.lefts),
                    List.copyOf(sizes.pages), List.copyOf(fonts), doc.getNumberOfPages(), List.copyOf(outline),
                    List.copyOf(links), List.copyOf(stripper.lines));
        }
    }

    private static void outline(PDDocument doc, PDOutlineNode node, int level, List<String> out) throws IOException {
        if (node == null) return;
        for (var item : node.children()) {
            out.add(level + " " + item.getTitle() + " " + target(doc, item.getDestination()));
            outline(doc, item, level + 1, out);
        }
    }

    private static String target(PDDocument doc, PDDestination destination) {
        if (destination instanceof PDPageXYZDestination xyz) {
            return "p" + (doc.getPages().indexOf(xyz.getPage()) + 1) + "@" + xyz.getTop();
        }
        return String.valueOf(destination);
    }

    private static int countImages(PDResources resources, TreeSet<String> fonts, int depth) throws IOException {
        if (resources == null || depth > 8) return 0;
        for (var name : resources.getFontNames()) {
            var font = resources.getFont(name);
            if (font != null) fonts.add(font.getName() + (font.isEmbedded() ? " (embedded)" : ""));
        }
        int count = 0;
        for (var name : resources.getXObjectNames()) {
            var xobject = resources.getXObject(name);
            if (xobject instanceof PDImageXObject) count++;
            else if (xobject instanceof PDFormXObject form) count += countImages(form.getResources(), fonts, depth + 1);
        }
        return count;
    }

    /** The extracted text with runs of whitespace collapsed to one space, for comparing wording across layouts. */
    public String words() {
        return text.replaceAll("\\s+", " ").strip();
    }

    /** The text of each page, as {@link #text} extracts it page by page. */
    public List<String> pageTexts() {
        var pages = new ArrayList<String>();
        for (int p = 1; p <= pageCount; p++) {
            var sb = new StringBuilder();
            for (var line : lines) {
                if (line.page() == p) sb.append(line.text()).append('\n');
            }
            pages.add(sb.toString());
        }
        return pages;
    }

    /** The first line whose text is {@code text}. */
    public TextLine line(String text) {
        return lines.stream().filter(l -> l.text().equals(text)).findFirst()
                .orElseThrow(() -> new AssertionError("no line \"" + text + "\" in:\n" + this.text));
    }

    /** Collects each line the stripper writes, with the positions of its characters. */
    private static final class LineStripper extends PDFTextStripper {
        final List<TextLine> lines = new ArrayList<>();
        private final StringBuilder text = new StringBuilder();
        private final List<TextPosition> positions = new ArrayList<>();

        @Override
        protected void writeString(String string, List<TextPosition> textPositions) throws IOException {
            text.append(string);
            positions.addAll(textPositions);
            super.writeString(string, textPositions);
        }

        @Override
        protected void writeWordSeparator() throws IOException {
            text.append(' ');
            super.writeWordSeparator();
        }

        @Override
        protected void writeLineSeparator() throws IOException {
            flush();
            super.writeLineSeparator();
        }

        @Override
        protected void writePageEnd() throws IOException {
            flush();
            super.writePageEnd();
        }

        /** The line's words, split at drawn spaces, each with the font of its first character. */
        private static List<String> words(List<TextPosition> positions) {
            var words = new ArrayList<String>();
            var word = new StringBuilder();
            String font = null;
            for (var position : positions) {
                if (position.getUnicode().isBlank()) {
                    if (font != null) words.add(word + "=" + font);
                    word.setLength(0);
                    font = null;
                } else {
                    if (font == null) font = position.getFont().getName();
                    word.append(position.getUnicode());
                }
            }
            if (font != null) words.add(word + "=" + font);
            return List.copyOf(words);
        }

        private void flush() {
            if (!positions.isEmpty()) {
                var first = positions.getFirst();
                var last = positions.getLast();
                lines.add(new TextLine(getCurrentPageNo(), text.toString(), first.getFont().getName(),
                        first.getFontSizeInPt(), first.getXDirAdj(), last.getXDirAdj() + last.getWidthDirAdj(),
                        first.getYDirAdj(), words(positions)));
            }
            text.setLength(0);
            positions.clear();
        }
    }

    /** Records the transformation each image is painted under, whose scale is the image's drawn size. */
    private static final class ImageSizes extends PDFStreamEngine {
        final List<String> drawn = new ArrayList<>();
        final List<Float> lefts = new ArrayList<>();
        final List<Integer> pages = new ArrayList<>();
        int page;

        ImageSizes() {
            addOperator(new Concatenate(this));
            addOperator(new Save(this));
            addOperator(new Restore(this));
        }

        @Override
        protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
            if ("Do".equals(operator.getName()) && !operands.isEmpty() && operands.getFirst() instanceof COSName name
                    && getResources().getXObject(name) instanceof PDImageXObject) {
                var ctm = getGraphicsState().getCurrentTransformationMatrix();
                drawn.add(String.format(Locale.ROOT, "%.1fx%.1f", ctm.getScalingFactorX(), ctm.getScalingFactorY()));
                lefts.add(ctm.getTranslateX());
                pages.add(page);
            } else {
                super.processOperator(operator, operands);
            }
        }
    }
}
