package services.scrape;

import services.compression.ContentHash;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;

/**
 * Which starting addresses count as one scrape (JF-1829): http and https, a site's name with and without {@code www.}
 * and in any letter case, and a path with and without a slash at its end. The path's own letters, the query string and a
 * port other than the scheme's default tell two addresses apart.
 */
public final class ScrapeAddress {

    private static final String WWW = "www.";

    private ScrapeAddress() {}

    /** What {@code models.ScrapeJob}'s unique constraint holds: a hash, since an address runs to 2,048 characters. */
    public static String hash(String url) {
        return ContentHash.sha256Hex(normalized(url));
    }

    public static boolean same(String url, String other) {
        return normalized(url).equals(normalized(other));
    }

    private static String normalized(String url) {
        URI uri;
        try {
            uri = URI.create(url.strip());
        } catch (IllegalArgumentException _) {
            return url.strip();
        }
        // A name java.net.URI takes for no host, such as one with an underscore, is still in the authority.
        var host = Objects.requireNonNullElse(uri.getHost(), Objects.requireNonNullElse(uri.getRawAuthority(), ""))
                .toLowerCase(Locale.ROOT);
        if (host.startsWith(WWW) && host.indexOf('.', WWW.length()) > 0) host = host.substring(WWW.length());
        // Raw, unlike the crawl's canonical form: decoded, "?q=a%26b" and "?q=a&b" would read as one.
        var path = Objects.requireNonNullElse(uri.getRawPath(), "");
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return host + port(uri) + path + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    private static String port(URI uri) {
        int usual = "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443;
        return uri.getPort() == -1 || uri.getPort() == usual ? "" : ":" + uri.getPort();
    }
}
