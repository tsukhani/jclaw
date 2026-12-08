import llm.ImageTokens;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import javax.imageio.ImageIO;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * JF-839: what an image costs a request, from its size in pixels, by the rule Anthropic publishes for Claude's
 * high-resolution tier. The sizes and costs in the tests named after Anthropic's table are that table's rows.
 */
class ImageTokensTest extends UnitTest {

    @Test
    void aPatchOf28PixelsIsOneTokenAndOnePixelMoreStartsAnotherOnEitherEdge() {
        assertEquals(1, ImageTokens.of(28, 28));
        assertEquals(2, ImageTokens.of(29, 28));
        assertEquals(2, ImageTokens.of(28, 29));
        assertEquals(4, ImageTokens.of(40, 30));
    }

    @Test
    void aToolImageAtJClawsLongestEdgeCostsItsOwnPatches() {
        assertEquals(2072, ImageTokens.of(1568, 1018));
        assertEquals(3136, ImageTokens.of(1568, 1568));
    }

    @Test
    void anImageWithinTheTierCostsWhatAnthropicsTableGivesUnresized() {
        assertEquals(1296, ImageTokens.of(1000, 1000));
        assertEquals(1521, ImageTokens.of(1092, 1092));
        assertEquals(2691, ImageTokens.of(1920, 1080));
        assertEquals(3888, ImageTokens.of(2000, 1500));
    }

    @Test
    void aFourKImageIsScaledDownToTheTiersMostAsAnthropicsTableGivesIt() {
        assertEquals(4784, ImageTokens.of(3840, 2160));
    }

    @Test
    void anImageOfExactlyTheMostTokensIsCountedAsItIsAndOneRowMoreIsScaledBackToIt() {
        assertEquals(4784, ImageTokens.of(2576, 1456), "92 x 52 patches, the tier's most");
        assertEquals(4784, ImageTokens.of(2576, 1457), "92 x 53 patches unscaled; scaled to 2575x1456");
    }

    @Test
    void anEdgeOfExactlyTheLongestIsCountedAsItIsAndOnePixelMoreIsScaledBackToIt() {
        assertEquals(92, ImageTokens.of(28, 2576));
        assertEquals(92, ImageTokens.of(28, 2577), "93 patches unscaled; scaled to 28x2576");
        assertEquals(92, ImageTokens.of(100_000, 1), "a strip scaled to 2576x1");
    }

    @Test
    void aSquareOverTheTierIsScaledToTheLargestSquareWithinIt() {
        assertEquals(4761, ImageTokens.of(2000, 2000), "scaled to 1932x1932, 69 x 69 patches");
        assertEquals(4761, ImageTokens.of(Integer.MAX_VALUE, Integer.MAX_VALUE), "a size near the int limit");
        assertEquals(4740, ImageTokens.of(4032, 3024), "a phone photo, scaled to 2212x1659");
    }

    @Test
    void aSizeThatIsNotPositiveCostsTheMostAnImageCan() {
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.of(0, 30));
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.of(40, -1));
    }

    @Test
    void aDataUrlsImageIsCountedFromItsHeaderInEitherShapeChatCompletionsTakes() throws IOException {
        var png = dataUrl("image/png", image("png", 40, 30));
        var jpeg = dataUrl("image/jpeg", image("jpeg", 1568, 1018));

        assertEquals(4, ImageTokens.ofImageUrl(Map.of("url", png)));
        assertEquals(4, ImageTokens.ofImageUrl(png));
        assertEquals(2072, ImageTokens.ofImageUrl(Map.of("url", jpeg)));
        var shouted = "DATA:IMAGE/JPEG;BASE64," + jpeg.substring(jpeg.indexOf(',') + 1);
        assertEquals(2072, ImageTokens.ofImageUrl(Map.of("url", shouted)), "the scheme and type in capitals");
    }

    @Test
    void anImageWhoseSizeCannotBeReadCostsTheMostAnImageCan() throws IOException {
        var png = Base64.getEncoder().encodeToString(image("png", 40, 30));
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.ofImageUrl(Map.of("url", "https://example.com/p.png")));
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.ofImageUrl(Map.of("url", "data:image/png," + png)),
                "not base64");
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.ofImageUrl(Map.of("url", "data:image/png;base64")),
                "no data");
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.ofImageUrl(Map.of("url", "data:image/png;base64,***" + png)),
                "not valid base64");
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.ofImageUrl(Map.of("url", "data:image/png;base64,é" + png)),
                "a character past ASCII");
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.ofImageUrl(Map.of("url", "data:image/png;base64,"
                + Base64.getEncoder().encodeToString("not an image".getBytes(StandardCharsets.UTF_8)))));
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.ofImageUrl(Map.of("detail", "high")), "no url");
        assertEquals(ImageTokens.MAX_TOKENS, ImageTokens.ofImageUrl(null));
    }

    private static String dataUrl(String mime, byte[] bytes) {
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    private static byte[] image(String format, int width, int height) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), format, out);
        return out.toByteArray();
    }
}
