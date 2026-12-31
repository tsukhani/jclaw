package services.pdf;

import okhttp3.HttpUrl;
import okhttp3.Request;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.util.filetypedetector.FileTypeDetector;
import org.jspecify.annotations.Nullable;
import utils.BoundedImage;
import utils.HttpFactories;
import utils.SsrfGuard;
import utils.WorkspacePathGuard;

import javax.imageio.stream.MemoryCacheImageInputStream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The images a document names, read for embedding. A path reads a file inside the agent's workspace
 * through {@link WorkspacePathGuard}, so neither {@code ..} nor a link leaves it; an http(s) URL is
 * fetched on the strict SSRF screen a model-supplied web URL takes; a {@code data:} URI is decoded;
 * anything else, a {@code file:} URL included, is refused. A refused or unreadable image is empty,
 * and the caller draws its alt text instead.
 */
final class PdfImages {

    static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;
    static final long MAX_PIXELS = 40_000_000L;
    static final int MAX_REMOTE_IMAGES = 20;
    static final Duration FETCH_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration LOOKUP_BOUND = Duration.ofSeconds(5);
    private static final int MAX_REDIRECTS = 3;
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");

    private final PDDocument doc;
    private final @Nullable Path workspace;
    private final Map<String, Optional<PDImageXObject>> loaded = new HashMap<>();
    private int remoteFetches;

    PdfImages(PDDocument doc, @Nullable Path workspace) {
        this.doc = doc;
        this.workspace = workspace;
    }

    /** The image {@code url} names, or empty when it is refused, missing, too large or not an image. */
    Optional<PDImageXObject> load(String url) {
        return loaded.computeIfAbsent(url.strip(), this::decode);
    }

    private Optional<PDImageXObject> decode(String url) {
        var bytes = bytes(url);
        if (bytes == null || !withinPixelCap(bytes)) return Optional.empty();
        try {
            return Optional.of(switch (FileTypeDetector.detectFileType(bytes)) {
                // PDFBox decodes these two through ImageIO, with none of the checks they need (JF-1794).
                case BMP, TIFF -> LosslessFactory.createFromImage(doc, BoundedImage.whole(bytes).image());
                default -> PDImageXObject.createFromByteArray(doc, bytes, "image");
            });
        } catch (IOException | RuntimeException _) {
            return Optional.empty();
        }
    }

    private byte @Nullable [] bytes(String url) {
        if (url.isEmpty()) return null;
        var lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) return fetch(url);
        if (lower.startsWith("data:")) return dataUri(url);
        if (SCHEME.matcher(url).find()) return null;
        return workspaceFile(url);
    }

    private byte @Nullable [] workspaceFile(String path) {
        if (workspace == null) return null;
        String decoded;
        try {
            decoded = URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException _) {
            decoded = path;
        }
        try {
            Path file = WorkspacePathGuard.acquireContained(workspace, decoded);
            if (WorkspacePathGuard.isInSkillCredentials(workspace, file)) return null;
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_IMAGE_BYTES) return null;
            return Files.readAllBytes(file);
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    private static byte @Nullable [] dataUri(String url) {
        int comma = url.indexOf(',');
        if (comma < 0 || !url.substring(0, comma).toLowerCase(Locale.ROOT).endsWith(";base64")) return null;
        int padding = 0;
        if (url.endsWith("==")) padding = 2;
        else if (url.endsWith("=")) padding = 1;
        // The decoded size, exact for unbroken base64; characters the MIME decoder skips only lower it.
        if ((url.length() - comma - 1 - padding) * 3L / 4 > MAX_IMAGE_BYTES) return null;
        try {
            return Base64.getMimeDecoder().decode(url.substring(comma + 1));
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    /** Fetches {@code url}, screening it and every redirect it answers with before connecting. */
    private byte @Nullable [] fetch(String url) {
        if (remoteFetches >= MAX_REMOTE_IMAGES) return null;
        remoteFetches++;
        var client = HttpFactories.general().newBuilder()
                .dns(SsrfGuard.SAFE_DNS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        var current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpUrl parsed = HttpUrl.parse(current);
            if (parsed == null) return null;
            try {
                SsrfGuard.assertUrlSafe(current, LOOKUP_BOUND);
            } catch (SecurityException _) {
                return null;
            }
            var call = client.newCall(new Request.Builder().url(parsed).header("Accept", "image/*").build());
            call.timeout().timeout(FETCH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            try (var response = call.execute()) {
                if (response.isRedirect()) {
                    var location = response.header("Location");
                    var next = location == null ? null : parsed.resolve(location);
                    if (next == null) return null;
                    current = next.toString();
                    continue;
                }
                if (response.code() != 200 || response.body().contentLength() > MAX_IMAGE_BYTES) return null;
                try (var in = response.body().byteStream()) {
                    var bytes = in.readNBytes((int) MAX_IMAGE_BYTES + 1);
                    return bytes.length > MAX_IMAGE_BYTES ? null : bytes;
                }
            } catch (IOException | RuntimeException _) {
                return null;
            }
        }
        return null;
    }

    /** Reads the image's dimensions without decoding it, so a small file that inflates to gigabytes is refused. */
    private static boolean withinPixelCap(byte[] bytes) {
        try (var in = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var size = BoundedImage.declaredSize(in);
            return size != null && (long) size.width * size.height <= MAX_PIXELS;
        } catch (IOException | RuntimeException _) {
            return false;
        }
    }
}
