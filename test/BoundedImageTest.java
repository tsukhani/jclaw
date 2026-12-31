import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.BoundedImage;

import javax.imageio.ImageIO;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * The two formats whose readers allocate by more than an image's width and height (JF-1794): a BMP reader takes the
 * byte size an embedded image declares, and a TIFF reader the size of its strips, its tiles and its samples. The size
 * limit, the crop and the scale are covered where they are used, in {@code ToolImagesTest} and
 * {@code CaptionImageNormalizerTest}.
 */
class BoundedImageTest extends UnitTest {

    private static final int EDGE = 1568;
    private static final int CLAIMED = 50_000_000;
    private static final int DEFLATE = 8;
    private static final int UNCOMPRESSED = 1;

    @Test
    void aBmpThatHoldsAnEmbeddedPngIsRefusedWithoutAllocatingTheSizeItDeclares() throws IOException {
        var read = reading(bmpHoldingAPng(CLAIMED));

        assertEquals("it is a BMP that holds a JPEG or PNG, which JClaw does not read", read.refusal());
        assertTrue(read.allocated() < CLAIMED / 5, "allocated " + read.allocated() + " bytes");
    }

    @Test
    void aTiffStripThatClaimsMoreBytesThanTheFileHoldsIsRefusedWithoutAllocatingThem() {
        var read = reading(tiff(10, 10, 1, DEFLATE, 0, 0, CLAIMED));

        assertEquals("its data is not a readable image", read.refusal());
        assertTrue(read.allocated() < CLAIMED / 5, "allocated " + read.allocated() + " bytes");
    }

    @Test
    void aSmallTiffWhoseTileIsLargerThanThreeHundredMegabytesIsRefusedAndOneOfExactlyThatIsRead() {
        // Uncompressed, so a tile within the limit is not allocated either: it runs out of data at once.
        assertEquals("its pixels take too much memory to decode",
                reading(tiff(10, 10, 1, UNCOMPRESSED, 20_001, 15_000, 64)).refusal());
        assertEquals("its data is not a readable image",
                reading(tiff(10, 10, 1, UNCOMPRESSED, 20_000, 15_000, 64)).refusal());
    }

    @Test
    void aTiffOfFewPixelsButManySamplesIsRefusedByWhatTheyTakeTogether() {
        assertEquals("its pixels take too much memory to decode",
                reading(tiff(1000, 1000, 301, UNCOMPRESSED, 0, 0, 64)).refusal());
    }

    @Test
    void anOrdinaryTiffOrBmpIsReadAndScaled() throws IOException {
        for (var format : List.of("tiff", "bmp")) {
            var read = BoundedImage.whole(encoded(format, 2000, 1000), EDGE);

            assertEquals(List.of(2000, 1000, 1000, 1568, 784), List.of(read.width(), read.height(), read.shownHeight(),
                    read.image().getWidth(), read.image().getHeight()), format);
            assertEquals(new Color(200, 30, 30), new Color(read.image().getRGB(700, 300)), format);
        }
    }

    private record Read(String refusal, long allocated) {}

    /** Why {@code bytes} is refused, and what was allocated on the way, which only a platform thread counts. */
    private static Read reading(byte[] bytes) {
        var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        return CompletableFuture.supplyAsync(() -> {
            var before = threads.getCurrentThreadAllocatedBytes();
            var refusal = assertThrows(IOException.class, () -> BoundedImage.whole(bytes, EDGE));
            return new Read(refusal.getMessage(), threads.getCurrentThreadAllocatedBytes() - before);
        }, read -> Thread.ofPlatform().start(read)).join();
    }

    private static byte[] encoded(String format, int width, int height) throws IOException {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            g.setColor(new Color(200, 30, 30));
            g.fillRect(0, 0, width, height);
        } finally {
            g.dispose();
        }
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, out), "test precondition: " + format + " is written");
        return out.toByteArray();
    }

    /** A 10x10 BMP in the BI_PNG form, holding a real 10x10 PNG it declares to be {@code declared} bytes long. */
    private static byte[] bmpHoldingAPng(int declared) throws IOException {
        var png = encoded("png", 10, 10);
        return ByteBuffer.allocate(54 + png.length).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 'B').put((byte) 'M').putInt(54 + png.length).putInt(0).putInt(54)
                .putInt(40).putInt(10).putInt(10).putShort((short) 1).putShort((short) 0).putInt(5).putInt(declared)
                .put(new byte[16]).put(png).array();
    }

    /**
     * A TIFF of 8-bit samples whose one strip, or one tile when {@code tileWidth} is not 0, starts at byte 200 and
     * claims {@code dataBytes}; the file holds 64 zeros there.
     */
    private static byte[] tiff(int width, int height, int samples, int compression, int tileWidth, int tileHeight,
                               int dataBytes) {
        var tags = new TreeMap<Integer, Integer>();
        tags.put(256, width);
        tags.put(257, height);
        tags.put(258, 8);
        tags.put(259, compression);
        tags.put(262, 1);
        tags.put(277, samples);
        if (tileWidth == 0) {
            tags.put(273, 200);
            tags.put(278, height);
            tags.put(279, dataBytes);
        } else {
            tags.put(322, tileWidth);
            tags.put(323, tileHeight);
            tags.put(324, 200);
            tags.put(325, dataBytes);
        }
        var file = ByteBuffer.allocate(264).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) tags.size());
        var shorts = List.of(258, 259, 262, 277);
        tags.forEach((tag, value) -> file.putShort(tag.shortValue()).putShort((short) (shorts.contains(tag) ? 3 : 4))
                .putInt(1).putInt(value));
        return file.array();
    }
}
