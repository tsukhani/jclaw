package llm;

import com.google.errorprone.annotations.MustBeClosed;
import org.jspecify.annotations.Nullable;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * What an image in a request costs its prompt, in tokens, from its size in pixels.
 *
 * <p>The rule is Claude's, as Anthropic publishes it for its high-resolution tier (Claude 4.7 and later): the image is
 * scaled down, its aspect kept, to the largest size whose edges, padded to 28 px, are at most {@value #MAX_EDGE} px
 * and which costs at most {@value #MAX_TOKENS} tokens, then costs one token for each 28x28-pixel patch
 * (https://platform.claude.com/docs/en/build-with-claude/vision#evaluate-image-size, with the reference implementation
 * at https://platform.claude.com/docs/en/build-with-claude/vision-coordinates#resize-your-image-before-uploading).
 * Claude's standard tier caps an image lower, so its models are counted high rather than low. For every other provider
 * the cost is inferred, not measured: no provider's reported usage has been compared with this rule.
 */
public final class ImageTokens {

    /** The side of one patch, which is one token. */
    public static final int PATCH = 28;
    public static final int MAX_EDGE = 2576;
    /** The most any image costs, which is also what one whose size cannot be read is counted as. */
    public static final int MAX_TOKENS = 4784;

    private ImageTokens() {
    }

    /** What an image of {@code width} x {@code height} pixels costs; {@link #MAX_TOKENS} when either is not positive. */
    public static int of(int width, int height) {
        if (width <= 0 || height <= 0) return MAX_TOKENS;
        if (fits(width, height)) return (int) patches(width, height);
        // Anthropic's reference implementation: a binary search along the long edge, the short edge rounded half to even.
        int longEdge = Math.max(width, height);
        double aspect = (double) longEdge / Math.min(width, height);
        int fits = 1;
        int over = longEdge;
        while (fits + 1 < over) {
            int mid = (fits + over) >>> 1;
            if (fits(mid, shortEdge(mid, aspect))) {
                fits = mid;
            } else {
                over = mid;
            }
        }
        return (int) patches(fits, shortEdge(fits, aspect));
    }

    /**
     * What the image of an {@code image_url} content part costs, given the part's {@code image_url} value: the
     * {@code {"url": ...}} object Chat Completions sends, or the URL itself. An image whose size cannot be read from a
     * base64 data URL costs {@link #MAX_TOKENS}.
     */
    public static int ofImageUrl(@Nullable Object value) {
        var url = value instanceof Map<?, ?> m ? m.get("url") : value;
        var size = url instanceof String s ? sizeOf(s) : null;
        return size != null ? of(size.width(), size.height()) : MAX_TOKENS;
    }

    private record Size(int width, int height) {
    }

    private static boolean fits(int width, int height) {
        return padded(width) <= MAX_EDGE && padded(height) <= MAX_EDGE && patches(width, height) <= MAX_TOKENS;
    }

    /** In {@code long}: a header can claim an edge near {@link Integer#MAX_VALUE}. */
    private static long padded(int edge) {
        return (long) Math.ceilDiv(edge, PATCH) * PATCH;
    }

    private static long patches(int width, int height) {
        return (long) Math.ceilDiv(width, PATCH) * Math.ceilDiv(height, PATCH);
    }

    private static int shortEdge(int longEdge, double aspect) {
        return Math.max((int) Math.rint(longEdge / aspect), 1);
    }

    /**
     * The size a base64 data URL's image declares, read from its header alone, so a request's images are not decoded
     * each time it is measured; null when it is not such a URL or no reader takes its bytes.
     */
    private static @Nullable Size sizeOf(String url) {
        if (!url.regionMatches(true, 0, "data:", 0, "data:".length())) return null;
        int comma = url.indexOf(',');
        if (comma < 0 || !url.substring(0, comma).toLowerCase(Locale.ROOT).endsWith(";base64")) return null;
        try (var chars = new Chars(url, comma + 1);
             var decoded = new Sticky(Base64.getDecoder().wrap(chars));
             var in = new MemoryCacheImageInputStream(decoded)) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(in, true, true);
                return new Size(reader.getWidth(0), reader.getHeight(0));
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    /**
     * {@code in}, failing for good once it has failed: Base64's decoder steps past a character it refuses, so the
     * next image reader ImageIO tries would read the bytes after it as an image.
     */
    private static final class Sticky extends FilterInputStream {
        private @Nullable IOException failure;

        @MustBeClosed
        Sticky(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            if (failure != null) throw failure;
            try {
                return super.read();
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (failure != null) throw failure;
            try {
                return super.read(b, off, len);
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }
    }

    /**
     * The characters of {@code text} from {@code from}, a byte each, read as they are asked for: a data URL can run to
     * megabytes, of which a header read needs the first few hundred. A character past ASCII, which base64 never holds,
     * reads as one the decoder refuses.
     */
    private static final class Chars extends InputStream {
        private final String text;
        private int at;

        @MustBeClosed
        Chars(String text, int from) {
            this.text = text;
            this.at = from;
        }

        @Override
        public int read() {
            return at < text.length() ? ascii(text.charAt(at++)) : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) return 0;
            if (at >= text.length()) return -1;
            int n = Math.min(len, text.length() - at);
            for (int i = 0; i < n; i++) b[off + i] = (byte) ascii(text.charAt(at++));
            return n;
        }

        private static int ascii(char c) {
            return c < 0x80 ? c : '?';
        }
    }
}
