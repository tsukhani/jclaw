import org.junit.jupiter.api.Test;
import play.Play;
import play.libs.IO;
import play.test.UnitTest;
import play.vfs.VirtualFile;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The test server's JVM has {@code Locale.ROOT} as its default locale, and every {@code jvm.memory} key in
 * {@code conf/application.conf}, which the server and the test JVMs launch with, sets it. jclaw.sh's server starts pass
 * the flags too, which {@code DatabaseServerLoopbackTest} (dev) and {@code RestartProgressScriptTest} (prod) check.
 */
class DefaultLocaleTest extends UnitTest {

    /** All four: the JVM fills in from the host each one left out, so without the script a Traditional Chinese host's stays. */
    static final List<String> FLAGS = List.of("-Duser.language=", "-Duser.script=", "-Duser.country=", "-Duser.variant=");

    private static final Pattern PROFILE_KEY = Pattern.compile("%[^.]+\\.jvm\\.memory");

    @Test
    void theTestServersDefaultLocaleIsRootInEveryCategory() {
        assertEquals(List.of(Locale.ROOT, Locale.ROOT, Locale.ROOT),
                List.of(Locale.getDefault(), Locale.getDefault(Locale.Category.FORMAT), Locale.getDefault(Locale.Category.DISPLAY)));
    }

    @Test
    void everyJvmMemoryKeySetsTheRootLocale() {
        var conf = IO.readUtf8Properties(
                VirtualFile.open(Play.applicationPath).child("conf/application.conf").inputstream());
        // The base key counts even when absent: a profile without its own key launches with it.
        var localeFlags = Stream.concat(Stream.of("jvm.memory"),
                        conf.stringPropertyNames().stream().filter(key -> PROFILE_KEY.matcher(key).matches()))
                .collect(Collectors.toUnmodifiableMap(key -> key, key -> Arrays.stream(conf.getProperty(key, "").strip().split("\\s+"))
                        .filter(token -> FLAGS.stream().anyMatch(token::startsWith)).toList()));

        assertEquals(localeFlags.keySet().stream().collect(Collectors.toUnmodifiableMap(key -> key, _ -> FLAGS)), localeFlags,
                "the locale flags of each jvm.memory key");
    }
}
