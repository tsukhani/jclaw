import play.Play;
import play.libs.IO;
import play.vfs.VirtualFile;

import java.nio.file.Path;

/**
 * The H2 URL an install opens, as Play resolves {@code conf/application.conf} for a profile. The
 * suite's own {@code Play.configuration} holds {@code %test.db.url}, an in-memory database, so a test
 * of the file database reads the file with Play's reader and applies Play's {@code %<id>.} override.
 */
public final class ShippedDbUrl {

    /** The profile the bundle and the Docker image start with ({@code --%prod}). */
    public static final String PROD = "prod";

    /** The profile of {@code play run} in a checkout: none. */
    public static final String DEV = "";

    private ShippedDbUrl() {}

    /** {@code %<profile>.db.url} where the file declares one, else {@code db.url}. */
    public static String forProfile(String profile) {
        var conf = IO.readUtf8Properties(
                VirtualFile.open(Play.applicationPath).child("conf/application.conf").inputstream());
        var url = conf.getProperty("%" + profile + ".db.url", conf.getProperty("db.url"));
        if (url == null) throw new AssertionError("conf/application.conf declares no db.url");
        return url.strip();
    }

    /** {@code url} with its {@code ./data/jclaw} database moved under {@code dir}, every setting kept. */
    public static String under(Path dir, String url) {
        if (!url.contains("./data/jclaw;")) throw new AssertionError("unexpected db.url shape: " + url);
        return url.replace("./data/jclaw", dir.toAbsolutePath().resolve("jclaw").toString());
    }

    /** {@code url} without its {@code CACHE_SIZE}, as the maintenance tools' own URLs open the file. */
    public static String withoutCacheSize(String url) {
        return url.replaceAll(";CACHE_SIZE=\\d+", "");
    }

    /** {@code url} without its {@code WRITE_DELAY}, as the maintenance tools' own URLs open the file. */
    public static String withoutWriteDelay(String url) {
        return url.replaceAll(";WRITE_DELAY=\\d+", "");
    }
}
