import org.junit.jupiter.api.Test;
import play.Play;
import play.libs.IO;
import play.test.UnitTest;
import play.vfs.VirtualFile;

import java.awt.GraphicsEnvironment;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The test JVM runs AWT headless, and every {@code jvm.memory} key in {@code conf/application.conf}, which the server
 * and the test JVMs launch with, leaves the JVM headless. jclaw.sh's server starts pass the flag too, which
 * {@code DatabaseServerLoopbackTest} (dev) and {@code RestartProgressScriptTest} (prod) check.
 */
class HeadlessJvmTest extends UnitTest {

    static final String FLAG = "-Djava.awt.headless=true";

    private static final Pattern PROFILE_KEY = Pattern.compile("%[^.]+\\.jvm\\.memory");

    @Test
    void theTestJvmRunsHeadless() {
        assertEquals("true", System.getProperty("java.awt.headless"));
        assertTrue(GraphicsEnvironment.isHeadless());
    }

    @Test
    void everyJvmMemoryKeyLeavesTheJvmHeadless() {
        var conf = IO.readUtf8Properties(
                VirtualFile.open(Play.applicationPath).child("conf/application.conf").inputstream());
        // The base key counts even when absent: a profile without its own key launches with it.
        var keys = new TreeSet<String>();
        keys.add("jvm.memory");
        for (var key : conf.stringPropertyNames()) {
            if (PROFILE_KEY.matcher(key).matches()) keys.add(key);
        }

        var expected = new TreeMap<String, String>();
        var lastHeadless = new TreeMap<String, String>();
        for (var key : keys) {
            var last = "no java.awt.headless flag";
            for (var token : conf.getProperty(key, "").strip().split("\\s+")) {
                if (token.equals("-Djava.awt.headless") || token.startsWith("-Djava.awt.headless=")) last = token;
            }
            expected.put(key, FLAG);
            lastHeadless.put(key, last);
        }
        assertEquals(expected, lastHeadless, "the last java.awt.headless flag of each jvm.memory key");
    }
}
