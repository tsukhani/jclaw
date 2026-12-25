import org.junit.jupiter.api.Test;
import play.Play;
import play.libs.IO;
import play.test.UnitTest;
import play.vfs.VirtualFile;
import utils.SandboxHiddenRoots;

import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Netty extracts the native libraries JClaw's JVM loads (TLS, HTTP/3) into {@code data/native}, a folder the fence hides
 * from every fenced command, not into {@code java.io.tmpdir}, which the macOS fence leaves writable to them (JF-1474).
 * Every {@code jvm.memory} key in {@code conf/application.conf}, which the server and the test JVMs launch with, names
 * it; jclaw.sh's server starts pass it too, which {@code DatabaseServerLoopbackTest} (dev) and
 * {@code RestartProgressScriptTest} (prod) check.
 */
class NativeLibraryFolderTest extends UnitTest {

    static final String FLAG = "-Dio.netty.native.workdir=data/native";

    private static final String PROPERTY = "-Dio.netty.native.workdir";
    private static final Pattern PROFILE_KEY = Pattern.compile("%[^.]+\\.jvm\\.memory");

    @Test
    void theTestJvmExtractsNettysLibrariesIntoData() {
        assertEquals("data/native", System.getProperty("io.netty.native.workdir"));
    }

    @Test
    void everyJvmMemoryKeyNamesTheFolder() {
        var conf = IO.readUtf8Properties(
                VirtualFile.open(Play.applicationPath).child("conf/application.conf").inputstream());
        // The base key counts even when absent: a profile without its own key launches with it.
        var keys = new TreeSet<String>();
        keys.add("jvm.memory");
        for (var key : conf.stringPropertyNames()) {
            if (PROFILE_KEY.matcher(key).matches()) keys.add(key);
        }

        var expected = new TreeMap<String, String>();
        var last = new TreeMap<String, String>();
        for (var key : keys) {
            var flag = "no io.netty.native.workdir flag";
            for (var token : conf.getProperty(key, "").strip().split("\\s+")) {
                if (token.equals(PROPERTY) || token.startsWith(PROPERTY + "=")) flag = token;
            }
            expected.put(key, FLAG);
            last.put(key, flag);
        }
        assertEquals(expected, last, "the last io.netty.native.workdir flag of each jvm.memory key");
    }

    @Test
    void theFolderIsOneNoFencedCommandMayWriteNorAnApprovedSelfEditRun() {
        var folder = SandboxHiddenRoots.canonical(Play.applicationPath.toPath().resolve("data/native"));
        var data = SandboxHiddenRoots.canonical(Play.applicationPath.toPath().resolve("data"));

        assertTrue(SandboxHiddenRoots.secrets().contains(data), "data/ is one of JClaw's secret folders");
        assertEquals(folder, SandboxHiddenRoots.beneath(folder.toString(), SandboxHiddenRoots.confined()),
                "hidden from a fenced command");
        assertEquals(folder, SandboxHiddenRoots.beneath(folder.toString(), SandboxHiddenRoots.secrets()),
                "hidden from a coding run approved to edit JClaw's own files");
    }
}
