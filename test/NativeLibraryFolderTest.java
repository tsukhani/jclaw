import org.junit.jupiter.api.Test;
import play.Play;
import play.libs.IO;
import play.test.UnitTest;
import play.vfs.VirtualFile;
import utils.SandboxHiddenRoots;

import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Netty (TLS, HTTP/3, JF-1474) and brotli4j (JF-1475) extract the native libraries JClaw's JVM loads into
 * {@code data/native}, a folder the fence hides from every fenced command, not into {@code java.io.tmpdir}, which the
 * macOS fence leaves writable to them.
 * Every {@code jvm.memory} key in {@code conf/application.conf}, which the server and the test JVMs launch with, names
 * it; jclaw.sh's server starts pass it too, which {@code DatabaseServerLoopbackTest} (dev) and
 * {@code RestartProgressScriptTest} (prod) check.
 */
class NativeLibraryFolderTest extends UnitTest {

    static final String FLAG = "-Dio.netty.native.workdir=data/native";
    /** brotli4j's own setting, which Netty's does not reach (JF-1475). */
    static final String BROTLI_FLAG = "-Dcom.aayushatharva.brotli4j.native.workdir=data/native";
    /** Both try System.loadLibrary before they extract, so a lookup by name searches only the same folder (JF-1474). */
    static final String LIBRARY_PATH_FLAG = "-Djava.library.path=data/native";
    private static final Pattern PROFILE_KEY = Pattern.compile("%[^.]+\\.jvm\\.memory");

    @Test
    void theTestJvmExtractsNettysAndBrotlisLibrariesIntoData() {
        assertEquals("data/native", System.getProperty("io.netty.native.workdir"));
        assertEquals("data/native", System.getProperty("com.aayushatharva.brotli4j.native.workdir"));
    }

    @Test
    void theTestJvmLooksForALibraryByNameOnlyInData() {
        assertEquals("data/native", System.getProperty("java.library.path"));
    }

    @Test
    void everyJvmMemoryKeyNamesTheFolderForEachFlag() {
        var conf = IO.readUtf8Properties(
                VirtualFile.open(Play.applicationPath).child("conf/application.conf").inputstream());
        var keys = conf.stringPropertyNames().stream().filter(key -> PROFILE_KEY.matcher(key).matches())
                .collect(Collectors.toCollection(TreeSet::new));
        // The base key counts even when absent: a profile without its own key launches with it.
        keys.add("jvm.memory");

        var expected = new TreeMap<String, String>();
        var last = new TreeMap<String, String>();
        for (var key : keys) {
            for (var flag : List.of(FLAG, BROTLI_FLAG, LIBRARY_PATH_FLAG)) {
                var property = flag.substring(0, flag.indexOf('='));
                var found = "no " + property + " flag";
                for (var token : conf.getProperty(key, "").strip().split("\\s+")) {
                    if (token.equals(property) || token.startsWith(property + "=")) found = token;
                }
                expected.put(key + " " + property, flag);
                last.put(key + " " + property, found);
            }
        }
        assertEquals(expected, last, "the last native-folder flag of each kind in each jvm.memory key");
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
