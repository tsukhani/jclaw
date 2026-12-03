import org.apache.pdfbox.Loader;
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
import java.util.TreeSet;

/** What a rendered PDF holds, read back with PDFBox: the text, link targets, images, fonts and pages. */
public record PdfProbe(String text, List<String> linkUris, int imageCount, List<String> fonts, int pageCount) {

    public static PdfProbe of(Path pdf) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            var uris = new ArrayList<String>();
            var fonts = new TreeSet<String>();
            int images = 0;
            for (var page : doc.getPages()) {
                for (var annotation : page.getAnnotations()) {
                    if (annotation instanceof PDAnnotationLink link && link.getAction() instanceof PDActionURI uri) {
                        uris.add(uri.getURI());
                    }
                }
                images += countImages(page.getResources(), fonts, 0);
            }
            var stripper = new PDFTextStripper();
            stripper.setLineSeparator("\n");
            return new PdfProbe(stripper.getText(doc), uris, images, List.copyOf(fonts), doc.getNumberOfPages());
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
}
