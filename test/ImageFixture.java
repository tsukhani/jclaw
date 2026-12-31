import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.spi.IIORegistry;
import javax.imageio.spi.ImageReaderSpi;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import java.awt.color.ColorSpace;
import java.awt.color.ICC_Profile;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/** Images that several tests share: small WebPs, and files that are honest about what they hold or not (JF-1794). */
final class ImageFixture {

    /** A real 16x16 WebP with an alpha channel, base64. */
    static final String TINY_WEBP =
            "UklGRngBAABXRUJQVlA4WAoAAAAQAAAADwAADwAAQUxQSLYAAAABgGPb2rHn/lZcsbJtZwq2bat0Uhml7eo"
            + "fQlamYKezjft7DBExAQCgTEkUAwkbrjCcPFVYgsjWznojjnmSFrsOC19bIwDyl3pgqnLujR/TNibkUn/dSk8"
            + "ECNb5/08euQKQ1G40iy/4T3JZACDmmurwH+oXIn05d4A8OaTBo0my2FZ9T5NTgEGTrvzgOLrzaeTtKg4wC1"
            + "zafP4jv3af9rdrBYBT3PZeZnlDsCR3odJeAEDqWSeEcVZQOCCcAAAA8AIAnQEqEAAQAAIANCWwAnQ4gDeRyV"
            + "HeMVkaTdrnvAAA+ehUtXMb/pV95kq+0ggpoNJp666ZmGkEld9YCikXSwtmER1qVhbv9o2zc122ul0h61jEpe"
            + "6bfr1xUGYEnfYVvJ36ZMgLfJclzwDjXBtNBKgN6KmQ2D/97u7973vuAp/rG1eFXzn/KzcaC4M8eYyXk82NwQ"
            + "3ECyNyXEAA";

    /** A whole 64x64 WebP of one color, 200, 30, 30, as cwebp -lossless -z 0 writes it: 38 bytes, base64. */
    static final String ONE_COLOR_WEBP = "UklGRh4AAABXRUJQVlA4TBEAAAAvP8APAAdQjyLXo/+BiOh/AAA=";

    /** Where the chunk after the header starts: the 12 bytes of the RIFF header and the 18 of VP8X come first. */
    private static final int AFTER_HEADER = 30;

    private ImageFixture() {}

    /**
     * {@link #TINY_WEBP} with a real sRGB profile, which declares {@code profileClaims} bytes in a chunk that declares
     * {@code chunkClaims}; 0 leaves each at its true size.
     */
    static byte[] webpWithProfile(int profileClaims, int chunkClaims) {
        var profile = ICC_Profile.getInstance(ColorSpace.CS_sRGB).getData();
        if (profileClaims > 0) ByteBuffer.wrap(profile).putInt(0, profileClaims);
        var tiny = Base64.getDecoder().decode(TINY_WEBP);
        tiny[20] |= 0x20;
        var file = ByteBuffer.allocate(tiny.length + 8 + profile.length + profile.length % 2)
                .order(ByteOrder.LITTLE_ENDIAN);
        file.put(tiny, 0, AFTER_HEADER).putInt(4, file.capacity() - 8);
        file.putInt(0x50434349).putInt(chunkClaims > 0 ? chunkClaims : profile.length).put(profile);
        return file.position(file.capacity() - (tiny.length - AFTER_HEADER))
                .put(tiny, AFTER_HEADER, tiny.length - AFTER_HEADER).array();
    }

    /** An animation from gif2webp whose first frame is 8x8, all red, and whose second is 48x48. */
    static final String SMALL_FIRST_FRAME_WEBP = "UklGRo4AAABXRUJQVlA4WAoAAAACAAAAPwAAPwAAQU5JTQYAAAAAAAAAAQBBTk1GKgAAAAQAAAQA"
            + "AAcAAAcAAFAAAAJWUDhMEQAAAC8HwAEAB1CPItej/4GI6H8AAEFOTUYwAAAAAAAAAAAALwAALwAAUAAAAFZQOEwXAAAALy/ACwAHUI96FLn/ASAh"
            + "/F8vRvQ/9QAA";

    /** {@link #ONE_COLOR_WEBP}'s 64x64 pixels in a WebP, or in the one frame of an animated one, that gives another size. */
    static byte[] webpAround64Pixels(int width, int height, boolean animated) {
        var picture = Base64.getDecoder().decode(ONE_COLOR_WEBP);
        var pixels = picture.length - 12;
        var file = ByteBuffer.allocate(AFTER_HEADER + (animated ? 14 + 24 : 0) + pixels).order(ByteOrder.LITTLE_ENDIAN);
        file.put(picture, 0, 12).putInt(4, file.capacity() - 8);
        file.putInt(0x58385056).putInt(10).putInt(animated ? 2 : 0).put(threeBytes((animated ? 64 : width) - 1))
                .put(threeBytes((animated ? 64 : height) - 1));
        if (animated) {
            file.putInt(0x4D494E41).putInt(6).put(new byte[6]);
            file.putInt(0x464D4E41).putInt(16 + pixels).put(new byte[6]).put(threeBytes(width - 1))
                    .put(threeBytes(height - 1)).put(new byte[4]);
        }
        return file.put(picture, 12, pixels).array();
    }

    private static byte[] threeBytes(int value) {
        return new byte[]{(byte) value, (byte) (value >> 8), (byte) (value >> 16)};
    }

    /**
     * A 10x10 BMP in the BI_JPEG (4) or BI_PNG (5) form, holding a real 10x10 PNG it declares to be {@code declared}
     * bytes long.
     */
    static byte[] bmpHoldingAnImage(int compression, int declared) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "png", out);
        return ByteBuffer.allocate(54 + out.size()).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 'B').put((byte) 'M').putInt(54 + out.size()).putInt(0).putInt(54)
                .putInt(40).putInt(10).putInt(10).putShort((short) 1).putShort((short) 0).putInt(compression)
                .putInt(declared).put(new byte[16]).put(out.toByteArray()).array();
    }

    /** A real gray JPEG of 32x32 that declares another size. */
    static byte[] jpeg(int width, int height, boolean progressive) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        var out = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            var param = writer.getDefaultWriteParam();
            if (progressive) param.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
            writer.setOutput(stream);
            writer.write(null, new IIOImage(new BufferedImage(32, 32, BufferedImage.TYPE_BYTE_GRAY), null, null), param);
        } finally {
            writer.dispose();
        }
        var jpeg = ByteBuffer.wrap(out.toByteArray());
        var at = 2;
        while (jpeg.getShort(at) != (short) (progressive ? 0xFFC2 : 0xFFC0)) at += 2 + jpeg.getShort(at + 2);
        jpeg.putShort(at + 5, (short) height).putShort(at + 7, (short) width);
        return jpeg.array();
    }

    /** A gray TIFF, 10x10 unless {@code where} says otherwise, of the tags there and {@code jpeg} at byte 200. */
    static byte[] tiffHolding(byte[] jpeg, int compression, Map<Integer, Integer> where) {
        var tags = new TreeMap<>(Map.of(256, 10, 257, 10, 258, 8, 259, compression, 262, 1, 277, 1));
        tags.put(where.containsKey(324) ? 325 : 279, jpeg.length);
        tags.putAll(where);
        return ByteBuffer.allocate(200 + jpeg.length).put(tiff(tags), 0, 200).put(jpeg).array();
    }

    /** The first 264 bytes of a TIFF of {@code tags}, each of one value; what is past them is zeros. */
    static byte[] tiff(SortedMap<Integer, Integer> tags) {
        var file = ByteBuffer.allocate(264).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) tags.size());
        var shorts = List.of(258, 259, 262, 277);
        tags.forEach((tag, value) -> file.putShort(tag.shortValue()).putShort((short) (shorts.contains(tag) ? 3 : 4))
                .putInt(1).putInt(value));
        return file.array();
    }

    /** A 10x10 gray TIFF whose one strip starts at byte 200 of 264, by a tag that claims {@code offsets} values. */
    static byte[] tiffClaimingOffsets(int offsets) {
        var file = ByteBuffer.allocate(264).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 9);
        // Each tag: its number, its type (3 a short, 4 an int), how many values, and the value or where they are.
        for (var tag : new int[][]{{256, 4, 1, 10}, {257, 4, 1, 10}, {258, 3, 1, 8}, {259, 3, 1, 1}, {262, 3, 1, 1},
                {273, 4, offsets, 200}, {277, 3, 1, 1}, {278, 4, 1, 10}, {279, 4, 1, 64}}) {
            file.putShort((short) tag[0]).putShort((short) tag[1]).putInt(tag[2]).putInt(tag[3]);
        }
        return file.array();
    }

    /** Runs {@code test} with the TIFF reader of jai-imageio-core ahead of the JDK's, as it is in some starts. */
    static void withTheOtherTiffReaderFirst(Runnable test) {
        var registry = IIORegistry.getDefaultInstance();
        var tiffs = new ArrayList<ImageReaderSpi>();
        registry.getServiceProviders(ImageReaderSpi.class, false).forEachRemaining(spi -> {
            if (List.of(spi.getFormatNames()).contains("tiff")) tiffs.add(spi);
        });
        if (tiffs.size() != 2) throw new IllegalStateException("not the JDK's TIFF reader and another: " + tiffs);
        var inJdk = Comparator.comparing((ImageReaderSpi spi) ->
                spi.getClass().getModule().equals(ImageIO.class.getModule()));
        var other = Collections.min(tiffs, inJdk);
        var jdks = Collections.max(tiffs, inJdk);
        registry.setOrdering(ImageReaderSpi.class, other, jdks);
        try {
            test.run();
        } finally {
            registry.unsetOrdering(ImageReaderSpi.class, other, jdks);
        }
    }
}
