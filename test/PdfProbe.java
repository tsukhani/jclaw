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
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * What a rendered PDF holds, read back with PDFBox: the text, link targets, images, the size each image
 * is drawn at ({@code "150.0x75.0"}, in points), fonts and pages.
 */
public record PdfProbe(String text, List<String> linkUris, int imageCount, List<String> imageSizes,
                       List<String> fonts, int pageCount) {

    public static PdfProbe of(Path pdf) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            var uris = new ArrayList<String>();
            var fonts = new TreeSet<String>();
            var sizes = new ImageSizes();
            int images = 0;
            for (var page : doc.getPages()) {
                for (var annotation : page.getAnnotations()) {
                    if (annotation instanceof PDAnnotationLink link && link.getAction() instanceof PDActionURI uri) {
                        uris.add(uri.getURI());
                    }
                }
                images += countImages(page.getResources(), fonts, 0);
                sizes.processPage(page);
            }
            var stripper = new PDFTextStripper();
            stripper.setLineSeparator("\n");
            return new PdfProbe(stripper.getText(doc), uris, images, List.copyOf(sizes.drawn), List.copyOf(fonts),
                    doc.getNumberOfPages());
        }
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

    /** Records the transformation each image is painted under, whose scale is the image's drawn size. */
    private static final class ImageSizes extends PDFStreamEngine {
        final List<String> drawn = new ArrayList<>();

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
            } else {
                super.processOperator(operator, operands);
            }
        }
    }
}
