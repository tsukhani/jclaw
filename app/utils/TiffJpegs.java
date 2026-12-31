package utils;

import org.jspecify.annotations.Nullable;

import javax.imageio.ImageReader;
import javax.imageio.plugins.tiff.BaselineTIFFTagSet;
import javax.imageio.plugins.tiff.TIFFDirectory;
import javax.imageio.plugins.tiff.TIFFField;
import javax.imageio.stream.ImageInputStream;

import java.awt.Dimension;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The JPEGs a TIFF keeps its pixels in, judged before one is decoded: the decoder takes memory by the size a JPEG
 * declares, outside the heap, whatever the TIFF says, and a 659-byte TIFF of 10x10 pixels took 734 MB (JF-1794). The
 * rules follow the JDK's TIFF reader, and a layout whose sizes do not follow plainly counts as larger, since the
 * decoder might still find one.
 */
final class TiffJpegs {

    /** More than the segments an encoder writes ahead of a JPEG's size inside a TIFF, whose color profile is a tag. */
    private static final int MAX_SEGMENTS = 100;
    private static final int START = 0xFFD8;
    private static final int END = 0xFFD9;

    private TiffJpegs() {}

    /** Whether a JPEG in the TIFF of {@code size} declares more than the strip or tile it fills. */
    static boolean exceedTheirPlace(ImageReader tiff, ImageInputStream in, Dimension size) throws IOException {
        var tags = TIFFDirectory.createFromMetadata(tiff.getImageMetadata(0));
        var compression = tags.getTIFFField(BaselineTIFFTagSet.TAG_COMPRESSION);
        if (compression == null) return false;
        var tiled = tiff.isImageTiled(0);
        // An encoder may pad a JPEG to whole blocks, of up to 16 pixels a side.
        var width = 15 + (tiled ? tiff.getTileWidth(0) : size.width);
        var height = 15 + (tiled ? tiff.getTileHeight(0) : Math.min(tiff.getTileHeight(0), size.height));
        var order = in.getByteOrder();
        in.mark();
        try {
            in.setByteOrder(ByteOrder.BIG_ENDIAN);
            return switch (compression.getAsInt(0)) {
                case BaselineTIFFTagSet.COMPRESSION_JPEG -> exceed(tags, in, width, height);
                case BaselineTIFFTagSet.COMPRESSION_OLD_JPEG -> oldFormExceeds(tags, in, width, height);
                default -> false;
            };
        } finally {
            in.reset();
            in.setByteOrder(order);
        }
    }

    /** Each strip or tile is a JPEG of its own, which the decoder reads after the tables they share. */
    private static boolean exceed(TIFFDirectory tags, ImageInputStream in, int width, int height) throws IOException {
        var offsets = pieces(tags);
        var lengths = either(tags, BaselineTIFFTagSet.TAG_TILE_BYTE_COUNTS, BaselineTIFFTagSet.TAG_STRIP_BYTE_COUNTS);
        if (offsets == null || lengths == null || !sharesOnlyTables(tags)) return true;
        for (int i = 0; i < offsets.getCount(); i++) {
            var offset = offsets.getAsLong(i);
            if (exceeds(in, offset, offset + lengths.getAsLong(i), width, height)) return true;
        }
        return false;
    }

    /**
     * The old form keeps one whole JPEG, at its one strip or around it, or only the parts of one, from which the reader
     * puts together a JPEG that no check here could follow.
     */
    private static boolean oldFormExceeds(TIFFDirectory tags, ImageInputStream in, int width, int height)
            throws IOException {
        var strips = pieces(tags);
        if (strips == null || strips.getCount() != 1) return true;
        var strip = strips.getAsLong(0);
        in.seek(strip);
        if (in.readUnsignedShort() == START) return exceeds(in, strip, Long.MAX_VALUE, width, height);
        var jpeg = tags.getTIFFField(BaselineTIFFTagSet.TAG_JPEG_INTERCHANGE_FORMAT);
        if (jpeg == null) return true;
        var offset = jpeg.getAsLong(0);
        var length = tags.getTIFFField(BaselineTIFFTagSet.TAG_JPEG_INTERCHANGE_FORMAT_LENGTH);
        var around = length == null || offset < strip && offset + length.getAsLong(0) > strip;
        return !around || exceeds(in, offset, Long.MAX_VALUE, width, height);
    }

    private static @Nullable TIFFField pieces(TIFFDirectory tags) {
        return either(tags, BaselineTIFFTagSet.TAG_TILE_OFFSETS, BaselineTIFFTagSet.TAG_STRIP_OFFSETS);
    }

    private static @Nullable TIFFField either(TIFFDirectory tags, int tiles, int strips) {
        var field = tags.getTIFFField(tiles);
        return field != null ? field : tags.getTIFFField(strips);
    }

    /**
     * Whether the tables the JPEGs share, if any, are whole and nothing else. The decoder reads them and a strip as one
     * JPEG, so a size among them would come before the strip's, and a loose end would swallow it.
     */
    private static boolean sharesOnlyTables(TIFFDirectory tags) {
        var field = tags.getTIFFField(BaselineTIFFTagSet.TAG_JPEG_TABLES);
        if (field == null) return true;
        var tables = ByteBuffer.wrap(field.getAsBytes());
        if (Short.toUnsignedInt(tables.getShort(0)) != START) return false;
        var at = 2;
        while (at + 4 <= tables.limit()) {
            var isTable = switch (Short.toUnsignedInt(tables.getShort(at))) {
                case 0xFFC4, 0xFFDB, 0xFFDD, 0xFFFE -> true;
                default -> (tables.getShort(at) & 0xFFF0) == 0xFFE0;
            };
            if (!isTable) return false;
            at += 2 + Short.toUnsignedInt(tables.getShort(at + 2));
        }
        return at == tables.limit() - 2 && Short.toUnsignedInt(tables.getShort(at)) == END;
    }

    /** Whether the JPEG from {@code offset} declares more than {@code width} x {@code height}, or no size by {@code end}. */
    private static boolean exceeds(ImageInputStream in, long offset, long end, int width, int height)
            throws IOException {
        in.seek(offset);
        if (in.readUnsignedShort() != START) return true;
        for (int i = 0; i < MAX_SEGMENTS; i++) {
            var marker = in.readUnsignedShort();
            // A marker may follow any number of 0xFF bytes.
            if (marker == 0xFFFF) {
                in.seek(in.getStreamPosition() - 1);
                continue;
            }
            // Only 0xFFC0 to 0xFFCF and the tables and notes from 0xFFDB up carry a length ahead of the scan.
            if (marker < 0xFFC0 || marker >= 0xFFD0 && marker <= 0xFFDA) return true;
            var length = in.readUnsignedShort();
            if (marker <= 0xFFCF && marker != 0xFFC4 && marker != 0xFFC8 && marker != 0xFFCC) {
                in.readUnsignedByte();
                var rows = in.readUnsignedShort();
                return rows > height || in.readUnsignedShort() > width || in.getStreamPosition() > end;
            }
            in.seek(in.getStreamPosition() + length - 2);
        }
        return true;
    }
}
