package agents;

import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;

/**
 * One image a tool returned, as the model is sent it (JF-828): a JPEG whose long edge is at most
 * {@link ToolImages#MAX_EDGE}, of the tool's whole image or, for one more than twice as tall as wide, of its top
 * part, and the workspace file that holds the tool's original.
 *
 * @param file           the original's path, relative to the agent's workspace
 * @param jpeg           the image as sent
 * @param width          the sent image's width in pixels
 * @param height         the sent image's height in pixels
 * @param originalWidth  the tool's image's width in pixels
 * @param originalHeight the tool's image's height in pixels
 * @param shownHeight    how many of the original's rows, from its top, the sent image shows: {@code originalHeight}
 *                       unless the original was cropped to its top
 */
public record ToolImage(String file, byte[] jpeg, int width, int height, int originalWidth, int originalHeight,
                        int shownHeight) {

    public ToolImage {
        Objects.requireNonNull(file, "file");
        jpeg = jpeg.clone();
    }

    /** An image that shows the whole of the tool's. */
    public ToolImage(String file, byte[] jpeg, int width, int height, int originalWidth, int originalHeight) {
        this(file, jpeg, width, height, originalWidth, originalHeight, originalHeight);
    }

    @Override
    public byte[] jpeg() {
        return jpeg.clone();
    }

    /** True when the sent image shows only the top of the tool's. */
    public boolean cropped() {
        return shownHeight < originalHeight;
    }

    /** True when the sent image has fewer pixels than the part of the tool's it shows. */
    public boolean scaled() {
        return width != originalWidth || height != shownHeight;
    }

    /**
     * What a position in the sent image is multiplied by to land on the same point of the original. A crop keeps the
     * top-left corner, so it changes nothing here.
     */
    public double factor() {
        return Math.max(originalWidth, shownHeight) / (double) Math.max(width, height);
    }

    /** {@link #factor()} as the model reads it, to three decimals. */
    public String factorText() {
        return String.format(Locale.ROOT, "%.3f", factor());
    }

    public String dataUrl() {
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ToolImage(var otherFile, var otherJpeg, var otherWidth, var otherHeight,
                                     var otherOriginalWidth, var otherOriginalHeight, var otherShownHeight)
                && file.equals(otherFile) && Arrays.equals(jpeg, otherJpeg)
                && width == otherWidth && height == otherHeight
                && originalWidth == otherOriginalWidth && originalHeight == otherOriginalHeight
                && shownHeight == otherShownHeight;
    }

    @Override
    public int hashCode() {
        return Objects.hash(file, Arrays.hashCode(jpeg), width, height, originalWidth, originalHeight, shownHeight);
    }

    /** Never the bytes: a logged result must not carry an image (JF-828). */
    @Override
    public String toString() {
        var of = cropped()
                ? "the top %dx%d of %dx%d".formatted(originalWidth, shownHeight, originalWidth, originalHeight)
                : "%dx%d".formatted(originalWidth, originalHeight);
        return "ToolImage[file=%s, %dx%d of %s, %d bytes]".formatted(file, width, height, of, jpeg.length);
    }
}
