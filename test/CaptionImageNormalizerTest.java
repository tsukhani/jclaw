import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.caption.CaptionImageNormalizer;

import javax.imageio.ImageIO;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * Caption images are transcoded to PNG when their format isn't universally model-decodable — the
 * concrete trigger is local Ollama rejecting WebP ("Failed to load image"). Verifies WebP → PNG
 * (proving the TwelveMonkeys imageio-webp plugin is on the classpath and registered), JPEG/PNG
 * pass-through, and graceful pass-through for a format ImageIO can't decode or an image too large to decode.
 */
class CaptionImageNormalizerTest extends UnitTest {

    /** A real 16x16 WebP, base64 — decoded via the imageio-webp ImageReader. */
    private static final String TINY_WEBP =
            "UklGRngBAABXRUJQVlA4WAoAAAAQAAAADwAADwAAQUxQSLYAAAABgGPb2rHn/lZcsbJtZwq2bat0Uhml7eo"
            + "fQlamYKezjft7DBExAQCgTEkUAwkbrjCcPFVYgsjWznojjnmSFrsOC19bIwDyl3pgqnLujR/TNibkUn/dSk8"
            + "ECNb5/08euQKQ1G40iy/4T3JZACDmmurwH+oXIn05d4A8OaTBo0my2FZ9T5NTgEGTrvzgOLrzaeTtKg4wC1"
            + "zafP4jv3af9rdrBYBT3PZeZnlDsCR3odJeAEDqWSeEcVZQOCCcAAAA8AIAnQEqEAAQAAIANCWwAnQ4gDeRyV"
            + "HeMVkaTdrnvAAA+ehUtXMb/pV95kq+0ggpoNJp666ZmGkEld9YCikXSwtmER1qVhbv9o2zc122ul0h61jEpe"
            + "6bfr1xUGYEnfYVvJ36ZMgLfJclzwDjXBtNBKgN6KmQ2D/97u7973vuAp/rG1eFXzn/KzcaC4M8eYyXk82NwQ"
            + "3ECyNyXEAA";

    /** 2000x1000, from cwebp: the left half (200, 30, 30), the right half (30, 30, 200). */
    private static final String WIDE_WEBP =
            "UklGRogAAABXRUJQVlA4THsAAAAvz8f5AA8wHvdQvRXy/EcLyKRt5t/0FPRORP8n4O1r5z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+"
            + "4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+4z/+Ez0A";

    /** 2000x1000, from cwebp: the left half (200, 30, 30), the right half transparent. */
    private static final String HALF_CLEAR_WEBP =
            "UklGRoYAAABXRUJQVlA4THoAAAAvz8f5EA8wHoM8HvMf8CCTtpl/01PQOxH9n4C3r53/+I//+I//+I//+I//+I//+I//+I//+I//"
            + "+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+I//+E/0AA==";

    @Test
    void transcodesWebpToPng() throws Exception {
        var out = CaptionImageNormalizer.toModelSafeDataUrl("data:image/webp;base64," + TINY_WEBP);
        assertTrue(out.startsWith("data:image/png;base64,"),
                "WebP must be transcoded to PNG, got: " + out.substring(0, Math.min(40, out.length())));
        var bytes = Base64.getDecoder().decode(out.substring(out.indexOf(',') + 1));
        var img = ImageIO.read(new ByteArrayInputStream(bytes));
        assertNotNull(img, "transcoded output must be a readable PNG");
        assertEquals(16, img.getWidth());
        assertEquals(16, img.getHeight());
    }

    @Test
    void passesThroughModelSafeFormats() {
        var png = "data:image/png;base64,iVBORw0KGgo=";
        assertEquals(png, CaptionImageNormalizer.toModelSafeDataUrl(png), "PNG is already model-safe");
        var jpg = "data:image/jpeg;base64,/9j/4AAQ";
        assertEquals(jpg, CaptionImageNormalizer.toModelSafeDataUrl(jpg), "JPEG is already model-safe");
    }

    @Test
    void leavesUndecodableFormatUnchanged() {
        // ImageIO has no AVIF reader → graceful pass-through, no exception.
        var avif = "data:image/avif;base64," + Base64.getEncoder().encodeToString(new byte[]{0, 0, 0, 32});
        assertEquals(avif, CaptionImageNormalizer.toModelSafeDataUrl(avif));
    }

    @Test
    void aTinyGifDeclaringMoreThanAHundredMillionPixelsComesBackUnchangedAndOneOfExactlyThatIsScaled()
            throws IOException {
        var over = dataUrl("gif", gifHeader(10_001, 10_000));
        assertEquals(35, gifHeader(10_001, 10_000).length, "test precondition: a tiny file");
        // Not assertEquals: a failure would print the PNG it became.
        assertTrue(over.equals(CaptionImageNormalizer.toModelSafeDataUrl(over)), "over the limit, sent as it came");

        assertSize(1568, 1568, sent(dataUrl("gif", gifHeader(10_000, 10_000))));
    }

    @Test
    void aWebpLargerThanTheCaptionSizeIsSentAsAPngWithThatLongEdge() throws IOException {
        var sent = sent("data:image/webp;base64," + WIDE_WEBP);

        assertSize(1568, 784, sent);
        assertEquals(List.of(new Color(200, 30, 30), new Color(30, 30, 200)),
                List.of(new Color(sent.getRGB(10, 780)), new Color(sent.getRGB(1557, 3))));
    }

    @Test
    void aGifAtTheCaptionSizeKeepsItsDimensionsAndOnePixelMoreIsScaled() throws IOException {
        assertSize(1568, 40, sent(dataUrl("gif", encoded("gif", 1568, 40))));
        assertSize(1568, 40, sent(dataUrl("gif", encoded("gif", 1569, 40))));
        assertSize(40, 1568, sent(dataUrl("gif", encoded("gif", 40, 1568))));
        assertSize(40, 1568, sent(dataUrl("gif", encoded("gif", 40, 1569))));
    }

    @Test
    void aTallImageIsSentWholeNotCutToItsTop() throws IOException {
        var sent = sent(dataUrl("bmp", encoded("bmp", 200, 3136)));

        assertSize(100, 1568, sent);
        assertEquals(List.of(new Color(200, 30, 30), new Color(30, 30, 200)),
                List.of(new Color(sent.getRGB(50, 5)), new Color(sent.getRGB(50, 1562))));
    }

    @Test
    void aTransparentPartStaysTransparentWhenTheImageIsScaled() throws IOException {
        var sent = sent("data:image/webp;base64," + HALF_CLEAR_WEBP);

        assertSize(1568, 784, sent);
        assertEquals(List.of(new Color(200, 30, 30), 0),
                List.of(new Color(sent.getRGB(10, 400), true), sent.getRGB(1557, 400) >>> 24));
    }

    private static String dataUrl(String type, byte[] bytes) {
        return "data:image/" + type + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    /** The PNG {@code dataUrl} becomes, decoded. */
    private static BufferedImage sent(String dataUrl) throws IOException {
        var out = CaptionImageNormalizer.toModelSafeDataUrl(dataUrl);
        assertEquals("data:image/png;base64", out.substring(0, out.indexOf(',')));
        return ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(out.substring(out.indexOf(',') + 1))));
    }

    private static void assertSize(int width, int height, BufferedImage image) {
        assertEquals(List.of(width, height), List.of(image.getWidth(), image.getHeight()));
    }

    /** An image whose top half is (200, 30, 30) and whose bottom half is (30, 30, 200). */
    private static byte[] encoded(String format, int width, int height) throws IOException {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (var y = 0; y < height; y++) {
            var rgb = (y < height / 2 ? new Color(200, 30, 30) : new Color(30, 30, 200)).getRGB();
            for (var x = 0; x < width; x++) image.setRGB(x, y, rgb);
        }
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, out), "test precondition: " + format + " is written");
        return out.toByteArray();
    }

    /** A GIF that declares its size and two colors and holds one pixel, which every reader takes as cut short. */
    private static byte[] gifHeader(int width, int height) {
        return ByteBuffer.allocate(35).order(ByteOrder.LITTLE_ENDIAN)
                .put("GIF89a".getBytes(StandardCharsets.US_ASCII))
                .putShort((short) width).putShort((short) height).put(new byte[] {(byte) 0x80, 0, 0})
                .put(new byte[] {0, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF})
                .put((byte) 0x2C).putInt(0).putShort((short) width).putShort((short) height).put((byte) 0)
                .put(new byte[] {2, 2, 0x44, 1, 0, 0x3B}).array();
    }
}
