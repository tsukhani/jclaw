import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.BoundedImage;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * The formats whose readers allocate by more than an image's width and height (JF-1794): a BMP reader takes the byte
 * size an embedded image declares, a TIFF reader the size of its strips, its tiles, its samples and the JPEGs they
 * hold, and a WebP reader the size a color profile declares, before it gives any size at all. The size
 * limit, the crop and the scale are covered where they are used, in {@code ToolImagesTest} and
 * {@code CaptionImageNormalizerTest}.
 */
class BoundedImageTest extends UnitTest {

    private static final int EDGE = 1568;
    private static final int CLAIMED = 50_000_000;
    private static final int DEFLATE = 8;
    private static final int UNCOMPRESSED = 1;
    private static final int OLD_JPEG = 6;
    private static final int COMPRESSED_AS_JPEG = 7;
    private static final String LARGER_JPEG = "it holds a JPEG larger than its place in the image";
    private static final String LARGER_PICTURE = "it holds a picture larger than the size it gives";

    @Test
    void aBmpThatHoldsAJpegOrPngIsRefusedWithoutAllocatingTheSizeItDeclares() throws IOException {
        for (var compression : List.of(4, 5)) {
            var read = reading(ImageFixture.bmpHoldingAnImage(compression, CLAIMED));

            assertEquals("it is a BMP that holds a JPEG or PNG, which JClaw does not read", read.refusal());
            assertTrue(read.allocated() < CLAIMED / 5, "allocated " + read.allocated() + " bytes");
        }
    }

    @Test
    void aBmpWithTheShortHeaderOfOs2IsRead() throws IOException {
        var bmp = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 'B').put((byte) 'M').putInt(30).putInt(0).putInt(26)
                .putInt(12).putShort((short) 1).putShort((short) 1).putShort((short) 1).putShort((short) 24)
                .put((byte) 30).put((byte) 60).put((byte) 200).array();

        assertEquals(new Color(200, 60, 30), new Color(BoundedImage.whole(bmp).image().getRGB(0, 0)));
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
    void aWebpWhoseColorProfileClaimsMoreThanItsChunkIsRefusedWithoutAllocatingThat() {
        for (var chunk : List.of(0, CLAIMED + 1000)) {
            var read = reading(ImageFixture.webpWithProfile(CLAIMED, chunk));

            assertEquals("its data is not a readable image", read.refusal(), "chunk claims " + chunk);
            assertTrue(read.allocated() < CLAIMED / 5, "allocated " + read.allocated() + " bytes");
        }
    }

    @Test
    void aWebpWithAnHonestColorProfileIsRead() throws IOException {
        var read = BoundedImage.whole(ImageFixture.webpWithProfile(0, 0), EDGE);

        assertEquals(List.of(16, 16), List.of(read.width(), read.height()));
    }

    @Test
    void aWebpThatHoldsAPictureLargerThanTheSizeItGivesIsRefused() throws IOException {
        // The lossy picture of this one is 16x16, and its size is at bytes 24 and 27, less one.
        for (var side : List.of(24, 27)) {
            var webp = Base64.getDecoder().decode(ImageFixture.TINY_WEBP);
            webp[side] = 14;
            assertEquals(LARGER_PICTURE, reading(webp).refusal(), "size byte " + side);
        }
        for (var animated : List.of(false, true)) {
            assertEquals(LARGER_PICTURE, reading(ImageFixture.webpAround64Pixels(63, 64, animated)).refusal());
            assertEquals(LARGER_PICTURE, reading(ImageFixture.webpAround64Pixels(64, 63, animated)).refusal());

            var read = BoundedImage.whole(ImageFixture.webpAround64Pixels(64, 64, animated), EDGE);
            assertEquals(new Color(200, 30, 30), new Color(read.image().getRGB(63, 63)), "animated " + animated);
        }
    }

    @Test
    void aFrameLargerThanAnImageThatIsNotCalledAnAnimationIsRefused() {
        var webp = ImageFixture.webpAround64Pixels(64, 64, true);
        // The header's flags, and the image's width less one.
        webp[20] = 0;
        webp[24] = 62;

        assertEquals(LARGER_PICTURE, reading(webp).refusal());
    }

    @Test
    void aWebpWhosePictureIsLargerIsRefusedHoweverLittleOfItIsThere() {
        // Cut anywhere after the name and length of the picture, which starts at byte 30, or 68 in a frame.
        for (var animated : List.of(false, true)) {
            var webp = ImageFixture.webpAround64Pixels(63, 64, animated);
            IntStream.range((animated ? 68 : 30) + 8, webp.length).forEach(end ->
                    assertEquals(LARGER_PICTURE, reading(Arrays.copyOf(webp, end)).refusal(), "cut at " + end));
        }
        // The lossy one starts at byte 220, after its transparency.
        var lossy = Base64.getDecoder().decode(ImageFixture.TINY_WEBP);
        lossy[24] = 14;
        IntStream.range(228, lossy.length).forEach(end ->
                assertEquals(LARGER_PICTURE, reading(Arrays.copyOf(lossy, end)).refusal(), "lossy, cut at " + end));
    }

    @Test
    void aFrameThatGivesLessThanItsPictureTakesIsRefused() {
        var webp = ImageFixture.webpAround64Pixels(63, 64, true);
        // The frame's length, at byte 48: its place, size and time, and at most the picture's name and length.
        IntStream.rangeClosed(0, 24).forEach(length -> {
            webp[48] = (byte) length;
            assertEquals(LARGER_PICTURE, reading(webp).refusal(), "length " + length);
        });
    }

    @Test
    void aFrameThatEndsInsideTheNameOfItsPictureIsRefused() {
        var whole = ImageFixture.webpAround64Pixels(63, 64, true);
        // An empty chunk ahead of the picture, at byte 68, so that the frame holds one whole chunk and a part.
        var webp = ByteBuffer.allocate(whole.length + 8).order(ByteOrder.LITTLE_ENDIAN).put(whole, 0, 68)
                .put(new byte[]{'N', 'O', 'T', 'E', 0, 0, 0, 0}).put(whole, 68, whole.length - 68).array();
        IntStream.rangeClosed(25, 31).forEach(length -> {
            webp[48] = (byte) length;
            assertEquals(LARGER_PICTURE, reading(webp).refusal(), "length " + length);
        });
    }

    @Test
    void anAnimationWhoseLaterFramesAreLargerThanItsFirstIsReadAsTheFirst() throws IOException {
        var read = BoundedImage.whole(Base64.getDecoder().decode(ImageFixture.SMALL_FIRST_FRAME_WEBP), EDGE);

        assertEquals(List.of(8, 8), List.of(read.width(), read.height()));
        assertEquals(new Color(200, 30, 30), new Color(read.image().getRGB(7, 7)));
    }

    @Test
    void aWebpWhoseReaderAsksPastItsEndIsRead() throws IOException {
        var read = BoundedImage.whole(Base64.getDecoder().decode(ImageFixture.ONE_COLOR_WEBP), EDGE);

        assertEquals(List.of(64, 64), List.of(read.width(), read.height()));
        assertEquals(new Color(200, 30, 30), new Color(read.image().getRGB(63, 63)));
    }

    @Test
    void aWebpCutOffRightAfterItsSizeCostsNoStackTraceForEachByteItLacks() {
        // 34 bytes that declare 100x100 pixels: the reader asks for 41,000 more, at 28 MB of exceptions before.
        var webp = ByteBuffer.allocate(34).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952).putInt(26).putInt(0x50424557).putInt(0x4C385056).putInt(14)
                .put((byte) 0x2f).putInt(99 | 99 << 14).array();

        var allocated = allocatedBy(() -> assertDoesNotThrow(() -> BoundedImage.whole(webp, EDGE)));

        assertTrue(allocated < 10_000_000, "allocated " + allocated + " bytes");
    }

    @Test
    void aTiffIsReadByTheJdkWhenAnotherReaderComesFirst() {
        // The other reader takes this tile, whose data the file does not hold, for a readable one.
        ImageFixture.withTheOtherTiffReaderFirst(() -> assertEquals("its data is not a readable image",
                reading(tiff(10, 10, 1, UNCOMPRESSED, 20_000, 15_000, 64)).refusal()));
    }

    @Test
    void aTiffStripHoldingAJpegLargerThanItIsRefusedAndOnePaddedToAWholeBlockIsRead() throws IOException {
        for (var progressive : List.of(true, false)) {
            assertEquals(LARGER_JPEG,
                    reading(tiffHoldingAJpeg(COMPRESSED_AS_JPEG, 10, 26, progressive)).refusal());
            assertEquals(LARGER_JPEG,
                    reading(tiffHoldingAJpeg(COMPRESSED_AS_JPEG, 26, 10, progressive)).refusal());
            var read = BoundedImage.whole(tiffHoldingAJpeg(COMPRESSED_AS_JPEG, 25, 25, progressive), EDGE);
            assertEquals(List.of(10, 10), List.of(read.width(), read.height()));
        }
    }

    @Test
    void aTiffTileHoldingAJpegLargerThanItIsRefusedAndOneOfItsSizeIsRead() throws IOException {
        var tile = Map.of(322, 16, 323, 16, 324, 200);
        assertEquals(LARGER_JPEG,
                reading(ImageFixture.tiffHolding(ImageFixture.jpeg(32, 16, false), COMPRESSED_AS_JPEG, tile)).refusal());

        var read = BoundedImage.whole(ImageFixture.tiffHolding(ImageFixture.jpeg(16, 16, false), COMPRESSED_AS_JPEG, tile), EDGE);
        assertEquals(List.of(10, 10), List.of(read.width(), read.height()));
    }

    @Test
    void aTiffInTheOldJpegFormIsRefusedByTheJpegItNamesToo() throws IOException {
        assertEquals(LARGER_JPEG,
                reading(tiffHoldingAJpeg(OLD_JPEG, 26, 26, true)).refusal());
        // Named by the old form's own tag alone: the strip starts past the JPEG's first bytes.
        assertEquals(LARGER_JPEG, reading(ImageFixture.tiffHolding(ImageFixture.jpeg(26, 26, false), OLD_JPEG,
                Map.of(273, 210, 278, 10, 279, 64, 513, 200))).refusal());
    }

    @Test
    void aTiffInTheOldJpegFormIsReadFromOneStripAndRefusedWhenItKeepsOnlyParts() throws IOException {
        var jpeg = ImageFixture.jpeg(10, 10, false);
        for (var whole : List.of(Map.of(273, 200, 278, 10), Map.of(273, 210, 278, 10, 279, 64, 513, 200),
                Map.of(273, 210, 278, 10, 279, 64, 513, 200, 514, 11))) {
            var read = BoundedImage.whole(ImageFixture.tiffHolding(jpeg, OLD_JPEG, whole), EDGE);
            assertEquals(List.of(10, 10), List.of(read.width(), read.height()), whole.toString());
        }
        for (var parts : List.of(Map.of(273, 210, 278, 10, 279, 64), Map.of(273, 210, 278, 10, 279, 64, 513, 200, 514, 10),
                Map.of(273, 210, 278, 10, 279, 64, 513, 211, 514, 10))) {
            assertEquals(LARGER_JPEG, reading(ImageFixture.tiffHolding(jpeg, OLD_JPEG, parts)).refusal(), parts.toString());
        }
    }

    @Test
    void aTiffWhoseSharedTablesAreMoreThanTablesOrNotWholeIsRefused() throws IOException {
        var strip = ImageFixture.jpeg(10, 10, false);
        var note = "FFFE0004AAAA";

        var read = BoundedImage.whole(sharing("FFD8" + note + "FFD9", strip), EDGE);
        assertEquals(List.of(10, 10), List.of(read.width(), read.height()));
        for (var tables : List.of("FFD8" + note + "FFC0000B08002000200101110000" + "FFD9", "FFD8" + note, note + "FFD9",
                "FFD8" + note + "FFFE0006AAAAFFD9", "FFD8" + note + "FFD900")) {
            assertEquals(LARGER_JPEG, reading(sharing(tables, strip)).refusal(), tables);
        }
    }

    @Test
    void aTiffStripThatStartsNoJpegOrEndsBeforeItsSizeIsRefused() throws IOException {
        var jpeg = ImageFixture.jpeg(10, 10, false);

        assertEquals(LARGER_JPEG, reading(ImageFixture.tiffHolding(jpeg, COMPRESSED_AS_JPEG, Map.of(273, 202, 278, 10, 279, 64))).refusal());
        assertEquals(LARGER_JPEG, reading(ImageFixture.tiffHolding(jpeg, COMPRESSED_AS_JPEG, Map.of(273, 200, 278, 10, 279, 30))).refusal());
    }

    @Test
    void aTiffWhoseJpegHidesItsSizeBehindAMarkerWithoutALengthIsRefused() throws IOException {
        var tiff = tiffHoldingAJpeg(COMPRESSED_AS_JPEG, 10, 10, false);
        var jpeg = ByteBuffer.wrap(tiff);
        assertEquals((short) 0xFFD8, jpeg.getShort(200), "test precondition: the JPEG starts at byte 200");
        jpeg.putShort(202, (short) 0xFF01);

        assertEquals(LARGER_JPEG, reading(tiff).refusal());
    }

    @Test
    void aTiffWhoseJpegHasAHundredSegmentsBeforeItsPixelsIsReadAndOneOfMoreIsRefused() throws IOException {
        // An empty note is 4 bytes. The writer puts two segments of its own ahead of the size, the hundredth here.
        var note = new byte[]{(byte) 0xFF, (byte) 0xFE, 0, 2};
        var strip = Map.of(273, 200, 278, 10);

        var read = BoundedImage.whole(ImageFixture.tiffHolding(startingWith(note, 97, ImageFixture.jpeg(10, 10, false)), COMPRESSED_AS_JPEG, strip), EDGE);
        assertEquals(List.of(10, 10), List.of(read.width(), read.height()));
        assertEquals(LARGER_JPEG,
                reading(ImageFixture.tiffHolding(startingWith(note, 98, ImageFixture.jpeg(10, 10, false)), COMPRESSED_AS_JPEG, strip)).refusal());
    }

    @Test
    void aTiffWhoseJpegPadsAMarkerIsRead() throws IOException {
        var padded = startingWith(new byte[]{(byte) 0xFF}, 3, ImageFixture.jpeg(10, 10, false));

        var read = BoundedImage.whole(ImageFixture.tiffHolding(padded, COMPRESSED_AS_JPEG, Map.of(273, 200, 278, 10)), EDGE);

        assertEquals(List.of(10, 10), List.of(read.width(), read.height()));
    }

    @Test
    void anOrdinaryJpegCompressedTiffIsReadInStripsAndInTiles() throws IOException {
        for (var tile : List.of(0, 256)) {
            var read = BoundedImage.whole(jpegCompressedTiff(2000, 1003, tile), EDGE);

            assertEquals(List.of(2000, 1003, 1568, 786), List.of(read.width(), read.height(),
                    read.image().getWidth(), read.image().getHeight()), "tile " + tile);
        }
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

    @Test
    void anImageReadWithNoEdgeKeepsItsOwnSize() throws IOException {
        var image = BoundedImage.whole(encoded("png", 9000, 20)).image();

        assertEquals(List.of(9000, 20), List.of(image.getWidth(), image.getHeight()));
    }

    private record Read(String refusal, long allocated) {}

    /** Why {@code bytes} is refused, and what was allocated on the way. */
    private static Read reading(byte[] bytes) {
        var refusal = new AtomicReference<String>();
        var allocated = allocatedBy(() -> refusal.set(
                assertThrows(IOException.class, () -> BoundedImage.whole(bytes, EDGE)).getMessage()));
        return new Read(refusal.get(), allocated);
    }

    /** What {@code work} allocated, on a platform thread, as only that one's allocation is counted. */
    private static long allocatedBy(Runnable work) {
        var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        return CompletableFuture.supplyAsync(() -> {
            var before = threads.getCurrentThreadAllocatedBytes();
            work.run();
            return threads.getCurrentThreadAllocatedBytes() - before;
        }, count -> Thread.ofPlatform().start(count)).join();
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

    private static byte[] jpegCompressedTiff(int width, int height, int tile) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("tiff").next();
        var out = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            var param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionType("JPEG");
            if (tile > 0) {
                param.setTilingMode(ImageWriteParam.MODE_EXPLICIT);
                param.setTiling(tile, tile, 0, 0);
            }
            writer.setOutput(stream);
            writer.write(null, new IIOImage(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), null, null),
                    param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    /** A 10x10 gray TIFF whose one strip is {@code jpeg}, with the bytes {@code tables} spells in hex as its JPEG tables. */
    private static byte[] sharing(String tables, byte[] jpeg) {
        var shared = HexFormat.of().parseHex(tables);
        var tiff = ImageFixture.tiffHolding(jpeg, COMPRESSED_AS_JPEG, Map.of(273, 200, 278, 10, 347, 200 + jpeg.length));
        // The tenth tag, after the seven below 279 and 279 itself, gets its type, 7 for bytes, and their count.
        return ByteBuffer.allocate(tiff.length + shared.length).order(ByteOrder.LITTLE_ENDIAN).put(tiff).put(shared)
                .putShort(10 + 12 * 9 + 2, (short) 7).putInt(10 + 12 * 9 + 4, shared.length).array();
    }

    /** A 10x10 gray TIFF whose one strip is {@link ImageFixture#jpeg}. */
    private static byte[] tiffHoldingAJpeg(int compression, int width, int height, boolean progressive)
            throws IOException {
        return ImageFixture.tiffHolding(ImageFixture.jpeg(width, height, progressive), compression, Map.of(273, 200, 278, 10));
    }

    /** {@code jpeg} with {@code bytes}, {@code times} over, between its first marker and its second. */
    private static byte[] startingWith(byte[] bytes, int times, byte[] jpeg) {
        var longer = ByteBuffer.allocate(jpeg.length + times * bytes.length).put(jpeg, 0, 2);
        IntStream.range(0, times).forEach(_ -> longer.put(bytes));
        return longer.put(jpeg, 2, jpeg.length - 2).array();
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
        return ImageFixture.tiff(tags);
    }
}
