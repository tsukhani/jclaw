package utils;

import com.google.errorprone.annotations.MustBeClosed;
import org.jspecify.annotations.Nullable;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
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
    private static final String WEBP = "webp";
    /** The WebP chunks "VP8X", the header that has flags, and "ICCP", the color profile, as little-endian ints. */
    private static final int VP8X = 0x58385056;
    private static final int ICCP = 0x50434349;
    /** The chunks that hold pixels, "VP8 " and "VP8L", and "ANMF", a frame of an animation, which holds one of them. */
    private static final int VP8 = 0x20385056;
    private static final int VP8L = 0x4C385056;
    private static final int ANMF = 0x464D4E41;

    /** The whole image at its own size, any transparency kept. */
    public static BoundedImage whole(byte[] bytes) throws IOException {
        // No image within the pixel limit has a longer edge than it.
        return whole(bytes, (int) MAX_PIXELS);
    }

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
            var reader = readerOf(in);
            if (reader == null) {
                throw new IOException("it is not in a format JClaw reads (JPEG, PNG, GIF, BMP, TIFF or WebP)");
            }
            try {
                in.tellsLength = TIFF.equals(reader.getFormatName());
                reader.setInput(in, true, true);
                var size = checkedSize(reader, in, bytes);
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
     * The JDK's reader of the image, or another when it has none. Two readers take a TIFF or a BMP, the JDK's and that
     * of jai-imageio-core, either can come first, and the checks here hold for the JDK's: the other one read a tile
     * its file did not hold, and took 76 MB to give the size of a 400-byte file (JF-1794).
     */
    private static @Nullable ImageReader readerOf(ImageInputStream in) {
        ImageReader first = null;
        for (var readers = ImageIO.getImageReaders(in); readers.hasNext(); ) {
            var reader = readers.next();
            if (reader.getClass().getModule().equals(ImageIO.class.getModule())) return reader;
            if (first == null) first = reader;
        }
        return first;
    }

    /**
     * The size that the file {@code in} is at the start of gives, read from its header alone, or null when it is in no
     * format JClaw reads. Any code that asks an image it did not make for its size asks here, not a reader: a WebP's
     * takes the bytes a color profile declares before it answers, and a 188-byte file that declared 2 GB ended the JVM
     * (JF-1794).
     */
    public static @Nullable Dimension declaredSize(ImageInputStream in) throws IOException {
        var reader = readerOf(in);
        if (reader == null) return null;
        try {
            reader.setInput(in, true, true);
            return declaredSize(reader, in);
        } finally {
            reader.dispose();
        }
    }

    private static Dimension declaredSize(ImageReader reader, ImageInputStream in) throws IOException {
        if (WEBP.equalsIgnoreCase(reader.getFormatName()) && overstatesProfile(in)) {
            throw new IOException("its color profile declares more data than the file holds");
        }
        return new Dimension(reader.getWidth(0), reader.getHeight(0));
    }

    /**
     * Whether a WebP's color profile declares more bytes than its chunk, or its chunk more than the file holds. Its
     * reader looks for a profile only where the header's flag says there is one, and takes the first.
     */
    private static boolean overstatesProfile(ImageInputStream in) throws IOException {
        var start = in.getStreamPosition();
        var order = in.getByteOrder();
        try {
            in.setByteOrder(ByteOrder.LITTLE_ENDIAN);
            in.seek(start + 12);
            if (in.readInt() != VP8X) return false;
            in.seek(start + 20);
            if ((in.readUnsignedByte() & 0x20) == 0) return false;
            var at = start + 12;
            in.seek(at);
            while (in.readInt() != ICCP) {
                var length = in.readUnsignedInt();
                at += 8 + length + (length & 1);
                in.seek(at);
            }
            var length = in.readUnsignedInt();
            in.setByteOrder(ByteOrder.BIG_ENDIAN);
            if (in.readUnsignedInt() > length) return true;
            in.seek(at + 8 + length - 1);
            return in.read() < 0;
        } catch (EOFException _) {
            return false;
        } finally {
            in.setByteOrder(order);
            in.seek(start);
        }
    }

    /**
     * The size the file gives, refused when a decode would take too much memory. A BMP or TIFF is judged by more than
     * its width and height, as its reader allocates by more: files of 124 and 264 bytes, both of a few pixels, took
     * 2 GB each (JF-1794).
     */
    private static Dimension checkedSize(ImageReader reader, ImageInputStream in, byte[] bytes) throws IOException {
        Dimension size;
        try {
            size = declaredSize(reader, in);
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
        if (WEBP.equalsIgnoreCase(format) && holdsALargerFrame(bytes, 12, bytes.length, size)) {
            throw new IOException("it holds a picture larger than the size it gives");
        }
        if (TIFF.equals(format) && takesTooMuch(reader, pixels)) {
            throw new IOException("its pixels take too much memory to decode");
        }
        if (TIFF.equals(format) && holdsALargerJpeg(reader, in, size)) {
            throw new IOException("it holds a JPEG larger than its place in the image");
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

    /**
     * Whether the chunks of a WebP from {@code from} to {@code to} hold a picture larger than {@code size}, the image's or
     * a frame's. Its decoder takes memory by the size the picture itself declares, however little of it is there, so one
     * whose size is cut off counts as larger.
     */
    private static boolean holdsALargerFrame(byte[] webp, long from, long to, Dimension size) {
        var file = ByteBuffer.wrap(webp).order(ByteOrder.LITTLE_ENDIAN);
        var at = from;
        while (at < to) {
            // A chunk is its name, its length and its data. The reader takes one that starts in a frame, wherever it ends.
            if (at + 8 > to) return from != 12;
            var chunk = file.getInt((int) at);
            var length = Integer.toUnsignedLong(file.getInt((int) at + 4));
            var data = (int) at + 8;
            var next = data + length + (length & 1);
            var larger = switch (chunk) {
                case VP8 -> data + 10 > webp.length
                        || exceeds(file.getShort(data + 6) & 0x3FFF, file.getShort(data + 8) & 0x3FFF, size);
                case VP8L -> {
                    if (data + 5 > webp.length) yield true;
                    var sides = file.getInt(data + 1);
                    yield exceeds((sides & 0x3FFF) + 1, (sides >>> 14 & 0x3FFF) + 1, size);
                }
                // A frame's place, size and time take 16 bytes, and none holds another, so this goes one level down.
                case ANMF -> from == 12 && (length < 24 || data + 24 > webp.length
                        || holdsALargerFrame(webp, data + 16L, Math.min(next, to), frameSize(file, data, size)));
                default -> false;
            };
            if (larger) return true;
            at = next;
        }
        return false;
    }

    /**
     * What a frame's picture may take: the size the frame gives, as the reader takes the image's from the first frame and
     * a later one may be larger, or the image's where the header does not say that the file is an animation.
     */
    private static Dimension frameSize(ByteBuffer webp, int frame, Dimension image) {
        var animated = webp.getInt(12) == VP8X && (webp.get(20) & 2) != 0;
        return animated
                ? new Dimension((webp.getInt(frame + 6) & 0xFFFFFF) + 1, (webp.getInt(frame + 9) & 0xFFFFFF) + 1)
                : image;
    }

    private static boolean exceeds(int width, int height, Dimension size) {
        return width > size.width || height > size.height;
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

    private static boolean holdsALargerJpeg(ImageReader tiff, ImageInputStream in, Dimension size) throws IOException {
        try {
            return TiffJpegs.exceedTheirPlace(tiff, in, size);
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

        @Override
        public byte readByte() throws IOException {
            var read = super.read();
            if (read < 0) throw new EndOfFile();
            return (byte) read;
        }
    }

    /**
     * The end of the file, with no stack trace. A WebP reader takes each byte it finds missing as a zero and asks for
     * the next, 131,000 times in an ordinary 512x512 image of one color, so the JDK's exception, trace and all, took a
     * core 15 seconds over 34 bytes that declared 1000x1000 pixels (JF-1794).
     */
    private static final class EndOfFile extends EOFException {
        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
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
