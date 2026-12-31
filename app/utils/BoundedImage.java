package utils;

import com.google.errorprone.annotations.MustBeClosed;
import org.jspecify.annotations.Nullable;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * An image decoded from bytes nobody vouches for: one whose decode would take too much memory is refused before it
 * starts, since jclaw.sh ends the JVM on an {@link OutOfMemoryError}, and one larger than its reader needs is
 * subsampled as it is read, then scaled. A refused or unreadable image is an {@link IOException} whose message says
 * why, in words an agent can be shown.
 *
 * @param image       the image, its long edge at most the {@code maxEdge} asked for
 * @param width       the width the file gives
 * @param height      the height the file gives
 * @param shownHeight how many of the file's rows, from the top, {@code image} shows
 */
public record BoundedImage(BufferedImage image, int width, int height, int shownHeight) {

    /** An image of more pixels is refused unread: decoding one takes seconds even subsampled. */
    public static final long MAX_PIXELS = 100_000_000L;
    /** What a TIFF's pixels may take decoded: those of an 8-bit RGB one at the pixel limit. */
    private static final long MAX_TIFF_BYTES = 3 * MAX_PIXELS;
    private static final String BMP = "bmp";
    private static final String TIFF = "tif";

    /** The whole image, any transparency kept. */
    public static BoundedImage whole(byte[] bytes, int maxEdge) throws IOException {
        return read(bytes, maxEdge, false, null);
    }

    /**
     * The image on white, one more than twice as tall as wide cut to its top, twice as tall as wide: a full-page
     * screenshot scaled whole by its long edge reaches the model as a strip too narrow to read (JF-828, operator's
     * decision of 2026-12-08). Wide images are never cut, as computer use acts on the whole screen.
     */
    public static BoundedImage topOnWhite(byte[] bytes, int maxEdge) throws IOException {
        return read(bytes, maxEdge, true, Color.WHITE);
    }

    private static BoundedImage read(byte[] bytes, int maxEdge, boolean topOnly, @Nullable Color background)
            throws IOException {
        try (var in = new ByteStream(bytes)) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new IOException("it is not in a format JClaw reads (JPEG, PNG, GIF, BMP, TIFF or WebP)");
            }
            var reader = readers.next();
            try {
                in.tellsLength = TIFF.equals(reader.getFormatName());
                reader.setInput(in, true, true);
                var size = checkedSize(reader, bytes);
                var shownHeight = topOnly ? (int) Math.min(size.height, 2L * size.width) : size.height;
                var param = reader.getDefaultReadParam();
                if (shownHeight < size.height) param.setSourceRegion(new Rectangle(0, 0, size.width, shownHeight));
                var step = subsampling(Math.max(size.width, shownHeight), maxEdge);
                if (step > 1) param.setSourceSubsampling(step, step, 0, 0);
                BufferedImage decoded;
                try {
                    decoded = reader.read(0, param);
                } catch (IOException | RuntimeException e) {
                    throw notReadable(e);
                }
                return new BoundedImage(scaled(decoded, size.width, shownHeight, maxEdge, background), size.width,
                        size.height, shownHeight);
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * The size the file gives, refused when a decode would take too much memory. A BMP or TIFF is judged by more than
     * its width and height, as its reader allocates by more: files of 124 and 264 bytes, both of a few pixels, took
     * 2 GB each (JF-1794).
     */
    private static Dimension checkedSize(ImageReader reader, byte[] bytes) throws IOException {
        Dimension size;
        try {
            size = new Dimension(reader.getWidth(0), reader.getHeight(0));
        } catch (IOException | RuntimeException e) {
            throw notReadable(e);
        }
        // The whole image counts, even when only its top is shown: an interlaced PNG's passes and a progressive JPEG's
        // scans span every row, so a crop bounds no decode of a small file claiming a huge size.
        var pixels = (long) size.width * size.height;
        if (size.width <= 0 || size.height <= 0 || pixels > MAX_PIXELS) {
            throw new IOException("its size, %dx%d pixels, is out of range".formatted(size.width, size.height));
        }
        var format = reader.getFormatName();
        if (BMP.equals(format) && holdsAnImage(bytes)) {
            throw new IOException("it is a BMP that holds a JPEG or PNG, which JClaw does not read");
        }
        if (TIFF.equals(format) && takesTooMuch(reader, pixels)) {
            throw new IOException("its pixels take too much memory to decode");
        }
        return size;
    }

    /** Whether a BMP is in the BI_JPEG (4) or BI_PNG (5) form, whose reader allocates the byte size it declares. */
    private static boolean holdsAnImage(byte[] bmp) {
        var header = ByteBuffer.wrap(bmp).order(ByteOrder.LITTLE_ENDIAN);
        // The 12-byte header of OS/2 1.x has no compression field.
        if (header.getInt(14) == 12) return false;
        var compression = header.getInt(30);
        return compression == 4 || compression == 5;
    }

    /** Whether a TIFF is too large by its samples or its tiles, which are decoded whole however far past the image. */
    private static boolean takesTooMuch(ImageReader tiff, long pixels) throws IOException {
        try {
            var tile = tiff.isImageTiled(0) ? (long) tiff.getTileWidth(0) * tiff.getTileHeight(0) : 0;
            var samples = tiff.getRawImageType(0).getSampleModel();
            var bytesPerPixel = (long) samples.getNumBands() * DataBuffer.getDataTypeSize(samples.getDataType()) / 8;
            return Math.max(pixels, tile) > MAX_TIFF_BYTES / bytesPerPixel;
        } catch (IOException | RuntimeException e) {
            throw notReadable(e);
        }
    }

    /** A corrupt stream fails inside a decoder with its own wording, checked or not; the model gets one reason. */
    private static IOException notReadable(Exception cause) {
        return new IOException("its data is not a readable image", cause);
    }

    /**
     * The file's bytes, their count told to the TIFF reader alone: it then refuses a strip longer than the file, which
     * it would otherwise allocate, while the WebP reader would refuse a large image of few colors for its short file.
     */
    private static final class ByteStream extends MemoryCacheImageInputStream {
        private final long size;
        private boolean tellsLength;

        @MustBeClosed
        ByteStream(byte[] bytes) {
            super(new ByteArrayInputStream(bytes));
            size = bytes.length;
        }

        @Override
        public long length() {
            return tellsLength ? size : -1;
        }
    }

    /**
     * How many source pixels a read keeps one of, each way, for an image whose long edge is {@code longEdge}. Never so
     * many that less than twice {@code maxEdge} is left: keeping every Nth pixel drops whole strokes of small text,
     * while the scale that follows averages every pixel when it halves, leaving only its last step, of at most 2x, to
     * read each output pixel's nearest four.
     */
    public static int subsampling(int longEdge, int maxEdge) {
        return Math.max(1, longEdge / (2 * maxEdge));
    }

    /** {@code decoded}, subsampled or not, at the size {@code width} x {@code height} has within {@code maxEdge}. */
    private static BufferedImage scaled(BufferedImage decoded, int width, int height, int maxEdge,
                                        @Nullable Color background) {
        var longEdge = Math.max(width, height);
        if (longEdge <= maxEdge && background == null) return decoded;
        var scale = longEdge > maxEdge ? maxEdge / (double) longEdge : 1;
        var w = Math.max(1, (int) Math.round(width * scale));
        var h = Math.max(1, (int) Math.round(height * scale));
        // One bilinear draw reads only the four source pixels nearest each output pixel, so a step of more than 2x
        // skips thin strokes: the image is halved first, each halving from an even span so it averages every 2x2
        // block, until at most twice the target is left.
        var image = decoded;
        while (image.getWidth() > 2 * w || image.getHeight() > 2 * h) {
            var halfWidth = Math.max(w, image.getWidth() / 2);
            var halfHeight = Math.max(h, image.getHeight() / 2);
            var even = image.getSubimage(0, 0, Math.min(image.getWidth(), 2 * halfWidth),
                    Math.min(image.getHeight(), 2 * halfHeight));
            image = drawn(even, halfWidth, halfHeight, background);
        }
        return drawn(image, w, h, background);
    }

    /** {@code source} stretched to {@code width} x {@code height} on {@code background}, or as transparent as it is. */
    private static BufferedImage drawn(BufferedImage source, int width, int height, @Nullable Color background) {
        var keepsAlpha = background == null && source.getColorModel().hasAlpha();
        var canvas = new BufferedImage(width, height,
                keepsAlpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        var g = canvas.createGraphics();
        try {
            if (background != null) {
                g.setColor(background);
                g.fillRect(0, 0, width, height);
            }
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        return canvas;
    }
}
