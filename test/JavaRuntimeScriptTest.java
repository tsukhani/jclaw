import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.JavaRuntimeService;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Runs jclaw.sh's staged-runtime functions against a scratch install ({@code <home>/jclaw}, its Java in
 * {@code jre/}) whose runtimes are stub {@code java} scripts, so the swap, the first install on a host Java, every
 * way they refuse, the zip branches and the first start after an earlier release, which kept that Java beside the
 * install, are tested as written rather than restated.
 */
class JavaRuntimeScriptTest extends UnitTest {

    private static final String OLD_TOP = "zulu25.36.15-ca-jre25.0.4-macosx_aarch64";
    private static final String NEW_TOP = "zulu25.38.107-ca-jre25.0.5-macosx_aarch64";
    private static final String HOME_IN_ARCHIVE = "/zulu-25.jre/Contents/Home";
    private static final String TARBALL = NEW_TOP + ".tar.gz";
    private static final String ZIP = "zulu25.38.107-ca-jre25.0.5-win_x64.zip";
    private static final String TEMURIN_TOP = "jdk-25.0.5.1+2-jre";
    private static final String TEMURIN_TARBALL = "OpenJDK25U-jre_aarch64_mac_hotspot_25.0.5.1_2.tar.gz";

    @TempDir Path tmp;

    @Test
    void aGoodTarballIsSwappedInAndTheReplacedRuntimeKeptAsJrePrevious() throws Exception {
        var home = install();
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));

        var out = run(home, Map.of(), "use_bundled_jre; apply_staged_jre; echo \"JAVA_HOME=$JAVA_HOME\"; echo \"JAVA=$(command -v java)\"");

        assertTrue(out.contains("""
                ==> Installing the downloaded Java runtime...
                    Java runtime: upgraded 25.0.4 \u2192 25.0.5
                """), out);
        assertEquals("upgraded 25.0.4 → 25.0.5", status(home));
        // pwd, as jclaw.sh resolves it: logical, so a symlinked temp directory keeps its name.
        var newHome = home.resolve("jclaw/jre/" + NEW_TOP + HOME_IN_ARCHIVE);
        assertTrue(out.contains("JAVA_HOME=" + newHome + "\n"), out);
        assertTrue(out.contains("JAVA=" + newHome + "/bin/java\n"), "the start re-resolves to the new runtime: " + out);
        assertTrue(Files.readString(home.resolve("jclaw/jre.previous/" + OLD_TOP + HOME_IN_ARCHIVE + "/bin/java")).contains("25.0.4"));
        assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre")));
        assertFalse(Files.exists(home.resolve("jclaw/data/jre.staged")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.new")));

        // One copy: the next upgrade's replaced runtime takes jre.previous's place.
        var next = "zulu25.40.1-ca-jre25.0.6-macosx_aarch64";
        stage(home, next + ".tar.gz", "25.0.6", JavaRuntimeScripts.tarGz(runtime(next, "25.0.6", true)));
        var second = run(home, Map.of(), "apply_staged_jre");
        assertTrue(second.contains("Java runtime: upgraded 25.0.5 → 25.0.6"), second);
        assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre.previous")));
        assertEquals(List.of(next), listing(home.resolve("jclaw/jre")));
    }

    @Test
    void aBundleKeptBehindALinkGetsItsRuntimeInItsRealFolder() throws Exception {
        var home = install();
        var links = Files.createDirectory(tmp.resolve("links"));
        var link = Files.createSymbolicLink(links.resolve("jclaw"), home.resolve("jclaw"));
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));

        var out = JavaRuntimeScripts.run(tmp, link, link.toRealPath(), Map.of(), "apply_staged_jre; echo \"JAVA=$(command -v java)\"");

        var real = home.toRealPath();
        assertEquals("==> Installing the downloaded Java runtime...\n    Java runtime: upgraded 25.0.4 → 25.0.5\nJAVA="
                + real.resolve("jclaw/jre/" + NEW_TOP + HOME_IN_ARCHIVE + "/bin/java") + "\n", out);
        assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre")));
        assertEquals(List.of("jclaw"), listing(home));
        assertEquals(List.of("jclaw"), listing(links));
    }

    @Test
    void aRespinOfTheSameJavaVersionIsInstalledAndTheLastStartNamesBothBuilds() throws Exception {
        var oldTop = "zulu25.38.105-ca-jre25.0.5-macosx_aarch64";
        var home = install(oldTop, "25.0.5", "Zulu25.38+105-CA");
        stage(home, TARBALL, "25.0.5", "25.38.107", JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", "Zulu25.38+107-CA", true)));

        var out = run(home, Map.of(), "apply_staged_jre");

        assertTrue(out.contains("    Java runtime: upgraded Zulu 25.38.105 → Zulu 25.38.107 (Java 25.0.5)\n"), out);
        assertEquals("upgraded Zulu 25.38.105 → Zulu 25.38.107 (Java 25.0.5)", status(home));
        assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre")));
        assertEquals(List.of(oldTop), listing(home.resolve("jclaw/jre.previous")));

        // A new Java version is named by its versions, builds or not.
        var next = "zulu25.40.1-ca-jre25.0.6-macosx_aarch64";
        stage(home, next + ".tar.gz", "25.0.6", "25.40.1", JavaRuntimeScripts.tarGz(runtime(next, "25.0.6", "Zulu25.40+1-CA", true)));
        assertTrue(run(home, Map.of(), "apply_staged_jre").contains("    Java runtime: upgraded 25.0.5 → 25.0.6\n"));
        assertEquals(List.of(next), listing(home.resolve("jclaw/jre")));
    }

    @Test
    void aSwitchToTemurinAndBackIsInstalledAndTheLastStartNamesBothVendors() throws Exception {
        var zuluTop = "zulu25.38.201-ca-jre25.0.5.1-macosx_aarch64";
        var home = install(zuluTop, "25.0.5.1", "Zulu25.38+201-CA");
        stage(home, TEMURIN_TARBALL, "25.0.5.1", null, "Temurin",
                JavaRuntimeScripts.tarGz(runtime(TEMURIN_TOP, "25.0.5.1", "Temurin-25.0.5.1+2", true)));

        var out = run(home, Map.of(), "apply_staged_jre; echo \"JAVA=$(command -v java)\"");

        assertEquals("==> Installing the downloaded Java runtime...\n"
                + "    Java runtime: switched Zulu 25.0.5.1 → Temurin 25.0.5.1\n"
                + "JAVA=" + home.resolve("jclaw/jre/" + TEMURIN_TOP + HOME_IN_ARCHIVE + "/bin/java") + "\n", out);
        assertEquals("switched Zulu 25.0.5.1 → Temurin 25.0.5.1", status(home));
        assertEquals(List.of(TEMURIN_TOP), listing(home.resolve("jclaw/jre")));
        assertEquals(List.of(zuluTop), listing(home.resolve("jclaw/jre.previous")));

        var backTop = "zulu25.38.203-ca-jre25.0.5.1-macosx_aarch64";
        stage(home, backTop + ".tar.gz", "25.0.5.1", "25.38.203", "Zulu",
                JavaRuntimeScripts.tarGz(runtime(backTop, "25.0.5.1", "Zulu25.38+203-CA", true)));
        assertEquals("""
                ==> Installing the downloaded Java runtime...
                    Java runtime: switched Temurin 25.0.5.1 \u2192 Zulu 25.0.5.1
                """, run(home, Map.of(), "apply_staged_jre"));
        assertEquals(List.of(backTop), listing(home.resolve("jclaw/jre")));
        assertEquals(List.of(TEMURIN_TOP), listing(home.resolve("jclaw/jre.previous")));

        // A patch from the vendor it runs reads as an upgrade, as before.
        var nextTop = "zulu25.40.1-ca-jre25.0.6-macosx_aarch64";
        stage(home, nextTop + ".tar.gz", "25.0.6", "25.40.1", "Zulu", JavaRuntimeScripts.tarGz(runtime(nextTop, "25.0.6", "Zulu25.40+1-CA", true)));
        assertEquals("""
                ==> Installing the downloaded Java runtime...
                    Java runtime: upgraded 25.0.5.1 \u2192 25.0.6
                """, run(home, Map.of(), "apply_staged_jre"));
        assertEquals("upgraded 25.0.5.1 → 25.0.6", status(home));
        assertEquals(List.of(nextTop), listing(home.resolve("jclaw/jre")));
        assertEquals(List.of(backTop), listing(home.resolve("jclaw/jre.previous")));
    }

    @Test
    void aStagedJavaThatReportsAnotherVendorKeepsTheCurrentJava() throws Exception {
        var home = install();
        stage(home, TEMURIN_TARBALL, "25.0.5", null, "Temurin", JavaRuntimeScripts.tarGz(runtime(TEMURIN_TOP, "25.0.5", "Zulu25.38+107-CA", true)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"),
                "kept Java 25.0.4: Temurin 25.0.5 reported Zulu when it ran");

        stage(home, TEMURIN_TARBALL, "25.0.5", null, "Temurin", JavaRuntimeScripts.tarGz(runtime(TEMURIN_TOP, "25.0.5", null, true)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"),
                "kept Java 25.0.4: Temurin 25.0.5 reported another vendor when it ran");

        // The vendor is checked after the version, so a Java that reports neither says the version first.
        stage(home, TEMURIN_TARBALL, "25.0.5", null, "Temurin", JavaRuntimeScripts.tarGz(runtime(TEMURIN_TOP, "25.0.3", "Zulu25.38+107-CA", true)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: Java 25.0.5 reported 25.0.3 when it ran");

        stage(home, TEMURIN_TARBALL, "25.0.5", null, "Corretto", JavaRuntimeScripts.tarGz(runtime(TEMURIN_TOP, "25.0.5", "Temurin-25.0.5+8", true)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: the staged runtime's manifest is malformed");
    }

    @Test
    void aTemurinStagingThatFailsItsChecksumKeepsTheCurrentJava() throws Exception {
        var home = install(OLD_TOP, "25.0.4", "Zulu25.36+15-CA");
        stage(home, TEMURIN_TARBALL, "25.0.5", null, "Temurin", JavaRuntimeScripts.tarGz(runtime(TEMURIN_TOP, "25.0.5", "Temurin-25.0.5+8", true)));
        Files.write(home.resolve("jclaw/data/jre.staged/" + TEMURIN_TARBALL), "tampered".getBytes(StandardCharsets.UTF_8));

        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: Java 25.0.5 failed its SHA-256 check");
    }

    @Test
    void aSwitchFromAHostJavaNamesTheVendorItInstalls() throws Exception {
        var home = hostInstall();
        var host = hostJava("25.0.3");
        stage(home, TEMURIN_TARBALL, "25.0.5", null, "Temurin", JavaRuntimeScripts.tarGz(runtime(TEMURIN_TOP, "25.0.5", "Temurin-25.0.5+8", true)));

        var out = run(home, Map.of("JAVA_HOME", host.toString()), "apply_staged_jre");

        assertEquals("==> Installing the downloaded Java runtime...\n    Java runtime: switched from the "
                + "host's Java 25.0.3 to Temurin 25.0.5 at " + home + "/jclaw/jre\n", out);
        assertEquals(List.of(TEMURIN_TOP), listing(home.resolve("jclaw/jre")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.previous")));
    }

    @Test
    void theStartupCacheFingerprintNamesTheVendorSoTheFirstStartAfterASwitchRetrainsIt() throws Exception {
        var zuluTop = "zulu25.38.201-ca-jre25.0.5.1-macosx_aarch64";
        var home = install(zuluTop, "25.0.5.1", "Zulu25.38+201-CA");
        var onZulu = run(home, Map.of("PATH", home.resolve("jclaw/jre/" + zuluTop + HOME_IN_ARCHIVE + "/bin")
                + File.pathSeparator + System.getenv("PATH"), "JAVA_TOOL_OPTIONS", ""), "aot_fingerprint");
        stage(home, TEMURIN_TARBALL, "25.0.5.1", null, "Temurin",
                JavaRuntimeScripts.tarGz(runtime(TEMURIN_TOP, "25.0.5.1", "Temurin-25.0.5.1+2", true)));
        run(home, Map.of(), "apply_staged_jre");

        var onTemurin = run(home, Map.of("PATH", home.resolve("jclaw/jre/" + TEMURIN_TOP + HOME_IN_ARCHIVE + "/bin")
                + File.pathSeparator + System.getenv("PATH"), "JAVA_TOOL_OPTIONS", ""), "aot_fingerprint");

        assertTrue(onZulu.startsWith("""
                openjdk version "25.0.5.1" 2026-10-20 LTS
                OpenJDK Runtime Environment Zulu25.38+201-CA (build 25.0.5.1+8-LTS)
                """), onZulu);
        // The same Java version and the same install: only the vendor's line tells the two apart, and it does.
        assertEquals(onZulu.replace("Zulu25.38+201-CA", "Temurin-25.0.5.1+2"), onTemurin);
    }

    @Test
    void aRuntimeThatDoesNotReportTheStagedBuildKeepsTheCurrentJava() throws Exception {
        var home = install();
        stage(home, TARBALL, "25.0.5", "25.38.107", JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", "Zulu25.38+106-CA", true)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"),
                "kept Java 25.0.4: Zulu 25.38.107 reported Zulu 25.38.106 when it ran");

        stage(home, TARBALL, "25.0.5", "25.38.107", JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", null, true)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"),
                "kept Java 25.0.4: Zulu 25.38.107 reported no Zulu build when it ran");
    }

    @Test
    void aZipIsUnpackedWithUnzip() throws Exception {
        Assumptions.assumeTrue(which("unzip") != null, "this host has no unzip");
        var home = install();
        stage(home, ZIP, zip(runtime(NEW_TOP, "25.0.5", true)));

        var out = run(home, Map.of(), "apply_staged_jre");

        assertTrue(out.contains("Java runtime: upgraded 25.0.4 → 25.0.5"), out);
        assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre")));
        assertEquals(List.of(OLD_TOP), listing(home.resolve("jclaw/jre.previous")));
    }

    @Test
    void withoutUnzipWindowsOwnTarExeUnpacksTheZip() throws Exception {
        var home = install();
        stage(home, ZIP, zip(runtime(NEW_TOP, "25.0.5", true)));
        var system32 = Files.createDirectories(tmp.resolve("Windows/System32"));
        var jar = Path.of(System.getProperty("java.home"), "bin", "jar");
        Assumptions.assumeTrue(Files.isExecutable(jar), "the test JVM has no jar tool to stand in for tar.exe");
        // bsdtar's -xf ZIP -C DEST, done with jar, which drops the exec bit tar.exe would keep.
        JavaRuntimeScripts.executable(system32.resolve("tar.exe"), "#!/bin/sh\necho \"tar.exe $*\" >> \"$STUB_CALLS\"\n"
                + "cd \"$4\" && '" + jar + "' xf \"$2\" && chmod -R u+x .\n");

        var out = run(home, Map.of("IS_WINDOWS", "1", "SYSTEMROOT", tmp.resolve("Windows").toString(),
                "PATH", toolsWithout("unzip")), "apply_staged_jre");

        assertTrue(out.contains("Java runtime: upgraded 25.0.4 → 25.0.5"), out);
        assertEquals(List.of("tar.exe -xf " + home.resolve("jclaw/data/jre.staged/" + ZIP) + " -C " + home.resolve("jclaw/jre.new")), calls());
        assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre")));
    }

    @Test
    void aZipWithNothingToUnpackItKeepsTheCurrentJava() throws Exception {
        var home = install();
        stage(home, ZIP, zip(runtime(NEW_TOP, "25.0.5", true)));

        var out = run(home, Map.of("PATH", toolsWithout("unzip")), "apply_staged_jre");

        assertKept(home, out, "kept Java 25.0.4: there is no unzip or tar.exe to unpack Java 25.0.5 with");
    }

    @Test
    void aStagingThatFailsItsChecksumKeepsTheCurrentJava() throws Exception {
        var home = install();
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        Files.write(home.resolve("jclaw/data/jre.staged/" + TARBALL), "tampered".getBytes(StandardCharsets.UTF_8));

        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: Java 25.0.5 failed its SHA-256 check");
    }

    @Test
    void anArchiveThatWillNotUnpackKeepsTheCurrentJava() throws Exception {
        var home = install();
        stage(home, TARBALL, "not a tarball".getBytes(StandardCharsets.UTF_8));

        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: Java 25.0.5 could not be unpacked");
    }

    @Test
    void aRuntimeThatDoesNotReportTheStagedVersionKeepsTheCurrentJava() throws Exception {
        var home = install();
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.3", true)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: Java 25.0.5 reported 25.0.3 when it ran");

        // Run as the start runs it: a runtime missing the module jvm.memory adds reports nothing.
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", false)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: Java 25.0.5 reported no version when it ran");
        assertFalse(Files.exists(unrunnableFile(home)), "a Java that runs without the module can run on this system");
    }

    @Test
    void aStagedJavaThatCannotRunOnThisSystemKeepsTheHostsJavaSaysSoAndIsRecordedOnce() throws Exception {
        var home = hostInstall();
        var host = hostJava("25.0.3");
        var env = Map.of("JAVA_HOME", host.toString(), "PATH", uname("Linux", "aarch64") + File.pathSeparator
                + System.getenv("PATH"));
        stage(home, TARBALL, "25.0.5", null, "Zulu", JavaRuntimeScripts.tarGz(unrunnable(NEW_TOP)));

        var line = "kept the host's Java 25.0.3: Zulu 25.0.5 cannot run on this system (Linux aarch64)";
        assertEquals("==> Installing the downloaded Java runtime...\n    Java runtime: " + line + "\n"
                + "JAVA_HOME=" + host + "\n", run(home, env, "apply_staged_jre; echo \"JAVA_HOME=$JAVA_HOME\""));
        assertEquals(line, status(home));
        assertEquals("Zulu\n", Files.readString(unrunnableFile(home)));
        assertFalse(Files.exists(home.resolve("jclaw/jre")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.new")));
        assertFalse(Files.exists(home.resolve("jclaw/data/jre.staged")), "a staging that failed is dropped, not retried");

        stage(home, TARBALL, "25.0.5", null, "Zulu", JavaRuntimeScripts.tarGz(unrunnable(NEW_TOP)));
        run(home, env, "apply_staged_jre");
        stage(home, TEMURIN_TARBALL, "25.0.5", null, "Temurin", JavaRuntimeScripts.tarGz(unrunnable(TEMURIN_TOP)));
        assertEquals("""
                ==> Installing the downloaded Java runtime...
                    Java runtime: kept the host's Java 25.0.3: Temurin 25.0.5 cannot run on this system (Linux aarch64)
                """, run(home, env, "apply_staged_jre"));
        assertEquals("Zulu\nTemurin\n", Files.readString(unrunnableFile(home)), "each vendor once, on its own line");
    }

    @Test
    void aSwitchFromTheBuiltInJavaThatCannotRunOnThisSystemKeepsTheBuiltInJava() throws Exception {
        var home = install();
        var env = Map.of("PATH", uname("Linux", "x86_64") + File.pathSeparator + System.getenv("PATH"));

        stage(home, TEMURIN_TARBALL, "25.0.5", null, "Temurin", JavaRuntimeScripts.tarGz(unrunnable(TEMURIN_TOP)));
        assertKept(home, run(home, env, "apply_staged_jre"),
                "kept Java 25.0.4: Temurin 25.0.5 cannot run on this system (Linux x86_64)");
        assertEquals("Temurin\n", Files.readString(unrunnableFile(home)));

        // A manifest an earlier release staged names no vendor, so the start cannot say whose Java it was.
        Files.delete(unrunnableFile(home));
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(unrunnable(NEW_TOP)));
        assertKept(home, run(home, env, "apply_staged_jre"),
                "kept Java 25.0.4: Java 25.0.5 cannot run on this system (Linux x86_64)");
        assertFalse(Files.exists(unrunnableFile(home)));
    }

    @Test
    void aStagedMajorVersionIsNeverInstalled() throws Exception {
        var home = install();
        var top = "zulu26.30.1-ca-jre26.0.1-macosx_aarch64";
        stage(home, top + ".tar.gz", "26.0.1", JavaRuntimeScripts.tarGz(runtime(top, "26.0.1", true)));

        assertKept(home, run(home, Map.of(), "apply_staged_jre"),
                "kept Java 25.0.4: Java 26.0.1 is not a patch of the Java it runs on");
    }

    @Test
    void anArchiveHoldingTwoJavasIsNeverInstalled() throws Exception {
        var home = install();
        var files = runtime(NEW_TOP, "25.0.5", true);
        files.putAll(runtime("second", "25.0.5", true));
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(files));

        assertKept(home, run(home, Map.of(), "apply_staged_jre"),
                "kept Java 25.0.4: Java 25.0.5 did not unpack to exactly one bin/java");
    }

    @Test
    void aManifestNamingAPathOutsideTheStagingIsRefused() throws Exception {
        var home = install();
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        Files.writeString(home.resolve("jclaw/data/jre.staged/manifest"),
                "version=25.0.5\nsha256=" + "a".repeat(64) + "\narchive=../jre/evil.tar.gz\n");

        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: the staged runtime's manifest is malformed");

        stage(home, TARBALL, "25.0.5", "25.38+107", JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", "Zulu25.38+107-CA", true)));
        assertKept(home, run(home, Map.of(), "apply_staged_jre"), "kept Java 25.0.4: the staged runtime's manifest is malformed");
    }

    @Test
    void anUnfinishedDownloadIsLeftAloneAndRecordsNothing() throws Exception {
        var home = install();
        Files.createDirectories(home.resolve("jclaw/data/jre.staged"));
        Files.write(home.resolve("jclaw/data/jre.staged/" + TARBALL + ".part"), "half".getBytes(StandardCharsets.UTF_8));

        assertEquals("", run(home, Map.of(), "apply_staged_jre"));
        assertFalse(Files.exists(home.resolve("jclaw/data/java-runtime.status")));
        assertTrue(Files.exists(home.resolve("jclaw/data/jre.staged/" + TARBALL + ".part")));
        assertEquals(List.of(OLD_TOP), listing(home.resolve("jclaw/jre")));
    }

    @Test
    void aStartWithNothingStagedClearsAnOlderStatusLine() throws Exception {
        var home = install();
        Files.createDirectories(home.resolve("jclaw/data"));
        Files.writeString(home.resolve("jclaw/data/java-runtime.status"), "upgraded 25.0.3 → 25.0.4\n");

        assertEquals("", run(home, Map.of(), "apply_staged_jre"));
        assertFalse(Files.exists(home.resolve("jclaw/data/java-runtime.status")));
        assertEquals(List.of(OLD_TOP), listing(home.resolve("jclaw/jre")));
    }

    @Test
    void aSwapThatCannotMoveTheNewRuntimeInPutsTheOldOneBack() throws Exception {
        var home = install();
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        // Fails only the second rename, after jre/ has already moved aside to jre.previous.
        var failing = Files.createDirectories(tmp.resolve("failing-mv"));
        JavaRuntimeScripts.executable(failing.resolve("mv"), "#!/bin/sh\ncase \"$1\" in */jre.new) exit 1 ;; esac\nexec '"
                + which("mv") + "' \"$@\"\n");

        var out = run(home, Map.of("PATH", failing + File.pathSeparator + System.getenv("PATH")), "apply_staged_jre");

        assertKept(home, out, "kept Java 25.0.4: could not move Java 25.0.5 into " + home + "/jclaw/jre");
    }

    @Test
    void onAHostJavaOfAnotherMajorTheStagedJava25BecomesTheFirstBuiltInJava() throws Exception {
        var home = hostInstall();
        var host = hostJava("27.0.1");
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));

        var out = run(home, Map.of("JAVA_HOME", host.toString()),
                "apply_staged_jre; echo \"JAVA_HOME=$JAVA_HOME\"; echo \"JAVA=$(command -v java)\"");

        var line = "switched from the host's Java 27.0.1 to Java 25.0.5 at " + home + "/jclaw/jre";
        var newHome = home.resolve("jclaw/jre/" + NEW_TOP + HOME_IN_ARCHIVE);
        assertEquals("==> Installing the downloaded Java runtime...\n    Java runtime: " + line + "\n"
                + "JAVA_HOME=" + newHome + "\nJAVA=" + newHome + "/bin/java\n", out);
        assertEquals(line, status(home));
        assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.previous")), "nothing was replaced, so nothing is kept");
        assertFalse(Files.exists(home.resolve("jclaw/data/jre.staged")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.new")));
    }

    @Test
    void withoutJavaHomeTheHostsJavaIsTheOneOnThePath() throws Exception {
        var home = hostInstall();
        var host = hostJava("25.0.3");
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));

        var out = run(home, Map.of("JAVA_HOME", "", "PATH", host.resolve("bin") + File.pathSeparator + System.getenv("PATH")),
                "apply_staged_jre");

        assertEquals("==> Installing the downloaded Java runtime...\n"
                + "    Java runtime: switched from the host's Java 25.0.3 to Java 25.0.5 at " + home + "/jclaw/jre\n", out);
        assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre")));
    }

    @Test
    void aStagingThatFailsOnAHostJavaLeavesTheStartOnItAndSaysWhy() throws Exception {
        var home = hostInstall();
        var host = hostJava("25.0.3");
        var kept = "kept the host's Java 25.0.3: ";

        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        Files.write(home.resolve("jclaw/data/jre.staged/" + TARBALL), "tampered".getBytes(StandardCharsets.UTF_8));
        assertHostKept(home, host, kept + "Java 25.0.5 failed its SHA-256 check");

        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", false)));
        assertHostKept(home, host, kept + "Java 25.0.5 reported no version when it ran");

        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.3", true)));
        assertHostKept(home, host, kept + "Java 25.0.5 reported 25.0.3 when it ran");

        var top = "zulu26.30.1-ca-jre26.0.1-macosx_aarch64";
        stage(home, top + ".tar.gz", "26.0.1", JavaRuntimeScripts.tarGz(runtime(top, "26.0.1", true)));
        assertHostKept(home, host, kept + "Java 26.0.1 is not the Java 25 JClaw installs");

        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        Files.writeString(home.resolve("jclaw/data/jre.staged/manifest"), "version=25.0.5\nsha256=" + "a".repeat(64) + "\narchive=../evil.tar.gz\n");
        assertHostKept(home, host, kept + "the staged runtime's manifest is malformed");
    }

    @Test
    void aMoveIntoJreThatFailsOnAHostJavaLeavesNoJreBehind() throws Exception {
        var home = hostInstall();
        var host = hostJava("25.0.3");
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        var failing = Files.createDirectories(tmp.resolve("failing-mv"));
        JavaRuntimeScripts.executable(failing.resolve("mv"), "#!/bin/sh\ncase \"$1\" in */jre.new) exit 1 ;; esac\nexec '"
                + which("mv") + "' \"$@\"\n");

        var out = run(home, Map.of("JAVA_HOME", host.toString(), "PATH", failing + File.pathSeparator + System.getenv("PATH")),
                "apply_staged_jre; echo \"JAVA_HOME=$JAVA_HOME\"");

        var line = "kept the host's Java 25.0.3: could not move Java 25.0.5 into " + home + "/jclaw/jre";
        assertEquals("==> Installing the downloaded Java runtime...\n    Java runtime: " + line + "\n"
                + "JAVA_HOME=" + host + "\n", out);
        assertEquals(line, status(home));
        assertFalse(Files.exists(home.resolve("jclaw/jre")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.new")));
    }

    @Test
    void aJreFolderWithNoJavaInItIsNeverReplaced() throws Exception {
        var home = hostInstall();
        var host = hostJava("25.0.3");
        Files.createDirectories(home.resolve("jclaw/jre/notes"));
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));

        var out = run(home, Map.of("JAVA_HOME", host.toString()), "apply_staged_jre");

        var line = "kept the host's Java 25.0.3: " + home + "/jclaw/jre holds no Java; move it away to install Java 25.0.5";
        assertEquals("==> Installing the downloaded Java runtime...\n    Java runtime: " + line + "\n", out);
        assertEquals(line, status(home));
        assertEquals(List.of("notes"), listing(home.resolve("jclaw/jre")));
        assertFalse(Files.exists(home.resolve("jclaw/data/jre.staged")));
    }

    @Test
    void trailingZeroPartsDropSoTheCatalogsVersionMatchesJavas() throws Exception {
        var home = install();
        assertEquals("25\n25.0.10\n25.0.4\n25.0.4.1\n",
                run(home, Map.of(), "jre_version_norm 25.0.0; jre_version_norm 25.0.10; jre_version_norm 25.0.4.0; jre_version_norm 25.0.4.1"));
    }

    @Test
    void theStartSwapsTheRuntimeAfterItsChecksAndBeforeTheJvmRuns() throws Exception {
        var script = Files.readString(JavaRuntimeScripts.repo().resolve("jclaw.sh"));
        int start = script.indexOf("\ndo_start_prod() {\n");
        int portCheck = script.indexOf("    if port_answers \"$BACKEND_PORT\"; then\n", start);
        int apply = script.indexOf("    apply_staged_jre\n", start);
        int train = script.indexOf("    aot_prepare --http.port=\"$BACKEND_PORT\" \"${jvm_opts[@]}\"\n", start);
        assertTrue(start > 0 && portCheck > start && apply > portCheck && train > apply,
                "do_start_prod applies a staged runtime after the running and port checks, before the AOT cache and the JVM");
        int defined = script.indexOf("\nuse_bundled_jre() {\n");
        assertTrue(defined > 0 && script.indexOf("\nuse_bundled_jre\n") > defined, "the top level resolves the built-in JRE");
    }

    // ===== a Java beside the install, where releases up to v1.1.22 kept it =====

    private static final String START = JavaRuntimeScripts.START + "; echo \"JAVA_HOME=$JAVA_HOME\"";
    private static final Map<String, String> CONTAINER = Map.of("JCLAW_CONTAINER", "1");

    @Test
    void theFirstStartAfterAnEarlierReleaseCopiesItsJavaIntoTheInstallAndRunsOnTheCopy() throws Exception {
        var home = earlierInstall();
        var java = Path.of(OLD_TOP + HOME_IN_ARCHIVE + "/bin/java");
        var beside = Files.readString(home.resolve("jre").resolve(java));
        var secondName = Files.createLink(tmp.resolve("second-name"), home.resolve("jre").resolve(java));

        assertEquals("==> Copying JClaw's Java from " + home + "/jre to " + home + "/jclaw/jre...\n"
                + "JAVA_HOME=" + home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE) + "\n", run(home, Map.of(), START));

        assertEquals("inside\n", mark(home));
        assertFalse(Files.exists(home.resolve("jclaw/jre.new")));
        assertEquals(beside, Files.readString(home.resolve("jre").resolve(java)), "a rollback starts the earlier release on it");
        Files.writeString(secondName, "changed");
        assertEquals(beside, Files.readString(home.resolve("jclaw/jre").resolve(java)), "a move would have kept its other names");
        assertTrue(Files.isExecutable(home.resolve("jclaw/jre").resolve(java)));

        assertEquals(unneeded(home) + "JAVA_HOME=" + home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE) + "\n",
                run(home, Map.of(), START), "the start after it");
        deleteTree(home.resolve("jre"));
        assertEquals("JAVA_HOME=" + home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE) + "\n", run(home, Map.of(), START));
    }

    @Test
    void aJavaAnEarlierReleaseStagedBesideTheInstallIsInstalledByTheFirstStartAlone() throws Exception {
        for (var onItsOwn : List.of(true, false)) {
            var home = onItsOwn ? earlierInstall() : hostInstall();
            database(home);
            stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
            Files.move(home.resolve("jclaw/data/jre.staged"), home.resolve("jre.staged"));
            var again = tmp.resolve("again");
            JavaRuntimeScripts.copy(home.resolve("jre.staged"), again);
            var env = Map.of("JAVA_HOME", hostJava("25.0.3").toString());

            var out = run(home, env, JavaRuntimeScripts.START);

            assertEquals((onItsOwn ? "==> Copying JClaw's Java from " + home + "/jre to " + home + "/jclaw/jre...\n" : "")
                    + "==> Installing the downloaded Java runtime...\n    Java runtime: " + (onItsOwn ? "upgraded 25.0.4 → 25.0.5"
                    : "switched from the host's Java 25.0.3 to Java 25.0.5 at " + home + "/jclaw/jre") + "\n", out);
            assertEquals(List.of(NEW_TOP), listing(home.resolve("jclaw/jre")));
            assertEquals(onItsOwn ? List.of("jclaw", "jre") : List.of("jclaw"), listing(home));

            Files.move(again, home.resolve("jre.staged"));
            run(home, env, JavaRuntimeScripts.START);
            assertFalse(Files.exists(home.resolve("jclaw/data/java-runtime.status")), "the second start installed one from there");
            assertTrue(Files.exists(home.resolve("jre.staged/manifest")));
            deleteTree(home);
        }
    }

    /** What a link leads to can change between the start's checks and its use. */
    @Test
    void noStartTakesInAJavaOrADownloadThroughALinkBesideTheInstall() throws Exception {
        var home = hostInstall();
        database(home);
        plant(tmp.resolve("elsewhere/jre"));
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        Files.move(home.resolve("jclaw/data/jre.staged"), tmp.resolve("elsewhere/jre.staged"));
        for (var name : List.of("jre", "jre.staged")) Files.createSymbolicLink(home.resolve(name), tmp.resolve("elsewhere").resolve(name));
        var host = hostJava("25.0.3");

        for (int i = 0; i < 2; i++) {
            assertEquals("JAVA_HOME=" + host + "\n", run(home, Map.of("JAVA_HOME", host.toString()), START));
        }

        assertFalse(Files.exists(tmp.resolve("ran")));
        assertEquals("inside\n", mark(home));
        assertEquals(List.of(".jclaw-java", "conf", "data"), listing(home.resolve("jclaw")));
        assertEquals(List.of("jclaw.mv.db"), listing(home.resolve("jclaw/data")));
    }

    /** An installer of such a release can have put the Java there and not started JClaw, and its upgrade starts this one on that Java. */
    @Test
    void theFirstStartThatRunsOnTheJavaBesideTheInstallAlreadyCopiesItInWithNoDatabaseThere() throws Exception {
        var home = earlierInstall();
        Files.delete(home.resolve("jclaw/data/jclaw.mv.db"));

        assertEquals("==> Copying JClaw's Java from " + home + "/jre to " + home + "/jclaw/jre...\nJAVA_HOME="
                + home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE) + "\n",
                run(home, Map.of("JAVA_HOME", home.resolve("jre/" + OLD_TOP + HOME_IN_ARCHIVE).toString()), START));
        assertEquals("inside\n", mark(home));
    }

    /** Only a start copies the Java in, so until the first one no other command runs what is there. */
    @Test
    void noCommandButAStartUsesAJavaBesideTheInstallBeforeTheFirstStart() throws Exception {
        for (var home : List.of(hostInstall(), earlierInstall())) {
            deleteTree(home.resolve("jre"));
            plantedBeside(home);
            var env = Map.of("PATH", hostJava("25.0.3").resolve("bin") + File.pathSeparator + System.getenv("PATH"));

            for (var command : List.of("bash ./jclaw.sh aot-cache", "bash ./jclaw.sh status")) {
                JavaRuntimeScripts.runInstalled(tmp, home.resolve("jclaw"), env, command);
                assertFalse(Files.exists(tmp.resolve("ran")), command);
                assertFalse(Files.exists(home.resolve("jclaw/.jclaw-java")), command);
            }
            deleteTree(home);
        }
    }

    @Test
    void aStartOnAHostWithNoJavaSaysHowToUseTheOneBesideTheInstall() throws Exception {
        var home = hostInstall();
        plantedBeside(home);

        assertEquals(notUsed(home) + "Error: Java not found. JDK 25+ is required.\nexit 1\n",
                run(home, Map.of("PATH", toolsWithout("java")), "(" + JavaRuntimeScripts.START + ") || echo \"exit $?\""));
        assertFalse(Files.exists(tmp.resolve("ran")));
    }

    /** Its Java comes with the image, and its database is on a volume. */
    @Test
    void noContainerOfTheImageRunsAJavaBesideTheInstall() throws Exception {
        var home = hostInstall();
        database(home);
        plantedBeside(home);
        var host = hostJava("25.0.3");
        var env = new HashMap<>(CONTAINER);
        env.put("JAVA_HOME", host.toString());
        env.put("PATH", host.resolve("bin") + File.pathSeparator + System.getenv("PATH"));

        for (int i = 0; i < 2; i++) {
            JavaRuntimeScripts.runInstalled(tmp, home.resolve("jclaw"), env, JavaRuntimeScripts.imageStart());
            assertFalse(Files.exists(tmp.resolve("ran")), "the image's start");
        }
        assertEquals(notUsed(home) + "JAVA_HOME=" + host + "\n", run(home, env, START), "jclaw.sh start in it");
        assertFalse(Files.exists(tmp.resolve("ran")));
        assertTrue(Files.exists(home.resolve("jre.staged/manifest")));
    }

    @Test
    void theFirstStartOfABundleUnpackedByHandTakesInNoJavaOrDownloadFromBesideIt() throws Exception {
        var home = hostInstall();
        plantedBeside(home);
        var host = hostJava("25.0.3");

        for (int i = 0; i < 2; i++) {
            assertEquals(notUsed(home) + "JAVA_HOME=" + host + "\n", run(home, Map.of("JAVA_HOME", host.toString()), START));
            assertEquals("inside\n", mark(home));
            database(home);
        }
        assertFalse(Files.exists(tmp.resolve("ran")));
        assertTrue(Files.exists(home.resolve("jre.staged/manifest")));
        assertFalse(Files.exists(home.resolve("jclaw/data/jre.staged")));
    }

    /** It cannot say that it was the first, so a later start would take what a command put there in the meantime. */
    @Test
    void aStartThatCannotWriteInTheInstallTakesInNothingFromBesideItAndPrintsNoErrorOfTheShell() throws Exception {
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")), "root writes past any permission");
        var home = hostInstall();
        database(home);
        plantedBeside(home);
        var host = hostJava("25.0.3");
        var install = home.resolve("jclaw");
        Files.setPosixFilePermissions(install, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            for (int i = 0; i < 2; i++) {
                assertEquals(notUsed(home) + "JAVA_HOME=" + host + "\n", run(home, Map.of("JAVA_HOME", host.toString()), START));
            }
        } finally {
            Files.setPosixFilePermissions(install, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertEquals(List.of("conf", "data"), listing(install));

        // What the JVM of either start leaves in data/, before any command can run.
        JavaRuntimeService.recordStart(install);
        for (int i = 0; i < 2; i++) {
            assertEquals(notUsed(home) + "JAVA_HOME=" + host + "\n", run(home, Map.of("JAVA_HOME", host.toString()), START),
                    "a start once the install can be written again");
            assertEquals("inside\n", mark(home));
        }
        assertFalse(Files.exists(tmp.resolve("ran")));
        assertTrue(Files.exists(home.resolve("jre.staged/manifest")));
    }

    /** As the image's start line does: that JVM leaves the database, and nothing in the install says where its Java is. */
    @Test
    void aStartAfterAJvmThatJclawShDidNotStartTakesInNothingFromBesideTheInstall() throws Exception {
        var home = hostInstall();
        JavaRuntimeService.recordStart(home.resolve("jclaw"));
        database(home);
        plantedBeside(home);
        var host = hostJava("25.0.3");

        assertEquals(notUsed(home) + "JAVA_HOME=" + host + "\n", run(home, Map.of("JAVA_HOME", host.toString()), START));

        assertEquals("inside\n", mark(home));
        assertFalse(Files.exists(tmp.resolve("ran")));
        assertTrue(Files.exists(home.resolve("jre.staged/manifest")));
    }

    /** As the installer leaves an upgrade of a release up to v1.1.22 that had no Java: the one it downloads goes inside at once. */
    @Test
    void theFirstStartOfAnInstallWithAJavaInsideTakesInNothingFromBesideIt() throws Exception {
        var home = install();
        database(home);
        plantedBeside(home);

        for (int i = 0; i < 2; i++) {
            assertEquals(unneeded(home) + "JAVA_HOME=" + home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE) + "\n",
                    run(home, Map.of(), START));
            assertEquals("inside\n", mark(home));
        }
        assertFalse(Files.exists(tmp.resolve("ran")));
        assertEquals(List.of(OLD_TOP), listing(home.resolve("jclaw/jre")));
        assertTrue(Files.exists(home.resolve("jre.staged/manifest")));
        assertFalse(Files.exists(home.resolve("jclaw/data/jre.staged")));
    }

    /** A start cut short between putting the Java inside and saying so leaves this. */
    @Test
    void aStartOnTheJavaInsideTakesNoneFromBesideTheInstallFromThenOnWhateverTheLastOneLeftWritten() throws Exception {
        var home = install();
        database(home);
        Files.writeString(home.resolve("jclaw/.jclaw-java"), "beside\n");
        assertEquals("JAVA_HOME=" + home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE) + "\n", run(home, Map.of(), START));
        assertEquals("inside\n", mark(home));

        assertBackOnTheHostsJava(home);
    }

    @Test
    void aSwitchInstalledWhileTheEarlierReleasesJavaCannotBeCopiedEndsTheUseOfTheOneBesideTheInstall() throws Exception {
        var home = earlierInstall();
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));

        assertEquals("""
                ==> Copying JClaw's Java from %1$s/jre to %1$s/jclaw/jre...
                    Java runtime: could not copy it, so JClaw runs on %1$s/jre and tries again at the next start.
                ==> Installing the downloaded Java runtime...
                    Java runtime: switched from the host's Java 25.0.4 to Java 25.0.5 at %1$s/jclaw/jre
                JAVA_HOME=%2$s
                """.formatted(home, home.resolve("jclaw/jre/" + NEW_TOP + HOME_IN_ARCHIVE)), run(home, fullDisk(home), START));
        assertEquals("inside\n", mark(home));

        deleteTree(home.resolve("jre"));
        assertBackOnTheHostsJava(home);
    }

    /** The operator renames the Java inside away, as the user guide says, once a command has put one beside the install. */
    private void assertBackOnTheHostsJava(Path home) throws Exception {
        plantedBeside(home);
        Files.move(home.resolve("jclaw/jre"), home.resolve("jclaw/jre.mine"));
        var host = hostJava("25.0.3");

        assertEquals(notUsed(home) + "JAVA_HOME=" + host + "\n", run(home, Map.of("JAVA_HOME", host.toString()), START));

        assertFalse(Files.exists(tmp.resolve("ran")));
        assertFalse(Files.exists(home.resolve("jclaw/jre")));
        assertTrue(Files.exists(home.resolve("jre.staged/manifest")));
    }

    @Test
    void aJavaThatCameBesideAnInstallThatHadNoneIsNotUsedAndTheStartSaysHowToHaveItUsed() throws Exception {
        var home = hostInstall();
        var host = hostJava("25.0.3");
        var env = Map.of("JAVA_HOME", host.toString());
        assertEquals("JAVA_HOME=" + host + "\n", run(home, env, START));
        assertEquals("inside\n", mark(home));
        database(home);
        plant(home.resolve("jre"));

        for (int i = 0; i < 2; i++) {
            assertEquals(notUsed(home) + "JAVA_HOME=" + host + "\n", run(home, env, START));
        }
        assertFalse(Files.exists(tmp.resolve("ran")));

        JavaRuntimeScripts.copy(home.resolve("jre"), home.resolve("jclaw/jre"));
        deleteTree(home.resolve("jre"));
        assertEquals("JAVA_HOME=" + home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE) + "\n", run(home, env, START));
    }

    /** As on a full disk. */
    @Test
    void aStartThatCannotCopyTheEarlierReleasesJavaRunsOnItAndTheNextTriesAgain() throws Exception {
        var home = earlierInstall();
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        Files.move(home.resolve("jclaw/data/jre.staged"), tmp.resolve("later"));

        assertEquals("""
                ==> Copying JClaw's Java from %1$s/jre to %1$s/jclaw/jre...
                    Java runtime: could not copy it, so JClaw runs on %1$s/jre and tries again at the next start.
                JAVA_HOME=%2$s
                """.formatted(home, home.resolve("jre/" + OLD_TOP + HOME_IN_ARCHIVE)), run(home, fullDisk(home), START));
        assertEquals("beside\n", mark(home));
        assertEquals("beside\n", Files.readString(tmp.resolve("while-copying")), "a start killed there leaves the next to try again");
        assertEquals(List.of(".jclaw-java", "conf", "data"), listing(home.resolve("jclaw")));

        Files.move(tmp.resolve("later"), home.resolve("jre.staged"));
        assertEquals("==> Copying JClaw's Java from " + home + "/jre to " + home + "/jclaw/jre...\nJAVA_HOME="
                + home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE) + "\n", run(home, Map.of(), START));
        assertEquals("inside\n", mark(home));
        assertTrue(Files.exists(home.resolve("jre.staged/manifest")), "only the first start takes a download from there");
    }

    /** A clone runs on its developer's Java, and an approved edit of JClaw's code may add a folder to it. */
    @Test
    void aSourceCheckoutUsesNoJavaInItOrBesideIt() throws Exception {
        for (var sign : List.of("app", ".git")) {
            var home = hostInstall();
            Files.createDirectories(home.resolve("jclaw").resolve(sign));
            for (var dir : List.of("jre", "jclaw/jre")) plant(home.resolve(dir));
            stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
            var host = hostJava("25.0.3");

            assertEquals("JAVA_HOME=" + host + "\n", run(home, Map.of("JAVA_HOME", host.toString()), START), sign);
            assertFalse(Files.exists(tmp.resolve("ran")), sign);
            assertFalse(Files.exists(home.resolve("jclaw/.jclaw-java")), sign);
            deleteTree(home);
        }
    }

    /** {@code upgrade --version} to a release up to v1.1.22, which looks beside the install alone. */
    @Test
    void anUpgradeToAnEarlierReleasePutsTheJavaWhereThatReleaseLooksForItAndMovesAsideWhatWasThere() throws Exception {
        var home = install();
        Files.writeString(Files.createDirectories(home.resolve("jre")).resolve("notes.txt"), "a project of the operator's\n");
        var release = Files.createDirectories(tmp.resolve("release"));
        Files.writeString(release.resolve("jclaw.sh"), "use_bundled_jre() {\n");

        var out = run(home, Map.of(), "jre_for_older_release '" + release + "'");

        var aside = listing(home).stream().filter(name -> name.startsWith("jre.")).toList();
        assertEquals(1, aside.size(), aside.toString());
        assertEquals("    Moved " + home + "/jre to " + home + "/" + aside.getFirst() + ", since that release keeps JClaw's Java there.\n"
                + "==> Copying JClaw's Java to " + home + "/jre, where that release looks for it...\n", out);
        assertEquals("a project of the operator's\n", Files.readString(home.resolve(aside.getFirst()).resolve("notes.txt")));
        assertEquals(Files.readString(home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE + "/bin/java")),
                Files.readString(home.resolve("jre/" + OLD_TOP + HOME_IN_ARCHIVE + "/bin/java")));
        assertEquals(List.of(OLD_TOP), listing(home.resolve("jre")));

        deleteTree(home.resolve("jre"));
        deleteTree(home.resolve(aside.getFirst()));
        assertEquals("==> Copying JClaw's Java to " + home + "/jre, where that release looks for it...\n",
                run(home, Map.of(), "jre_for_older_release '" + release + "'"));

        deleteTree(home.resolve("jre"));
        Files.writeString(release.resolve("jclaw.sh"), "jre_parent() {\n");
        assertEquals("", run(home, Map.of(), "jre_for_older_release '" + release + "'"));
        assertEquals(List.of("jclaw"), listing(home));
    }

    // --- helpers ---

    private void assertKept(Path home, String out, String line) throws IOException {
        assertTrue(out.contains("    Java runtime: " + line + "\n"), out);
        assertEquals(line, status(home));
        assertEquals(List.of(OLD_TOP), listing(home.resolve("jclaw/jre")));
        assertTrue(Files.readString(home.resolve("jclaw/jre/" + OLD_TOP + HOME_IN_ARCHIVE + "/bin/java")).contains("25.0.4"));
        assertFalse(Files.exists(home.resolve("jclaw/jre.previous")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.new")));
        assertFalse(Files.exists(home.resolve("jclaw/data/jre.staged")), "a staging that failed is dropped, not retried");
    }

    private void assertHostKept(Path home, Path host, String line) throws Exception {
        var out = run(home, Map.of("JAVA_HOME", host.toString()), "apply_staged_jre; echo \"JAVA_HOME=$JAVA_HOME\"");
        assertEquals("==> Installing the downloaded Java runtime...\n    Java runtime: " + line + "\n"
                + "JAVA_HOME=" + host + "\n", out);
        assertEquals(line, status(home));
        assertFalse(Files.exists(home.resolve("jclaw/jre")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.previous")));
        assertFalse(Files.exists(home.resolve("jclaw/jre.new")));
        assertFalse(Files.exists(home.resolve("jclaw/data/jre.staged")), "a staging that failed is dropped, not retried");
    }

    /** An install that runs on a Java it did not install, with no {@code jre/}. */
    private Path hostInstall() throws IOException {
        var home = install();
        deleteTree(home.resolve("jclaw/jre"));
        return home;
    }

    /** A host Java's home, outside {@code <home>}, whose {@code bin/java} reports {@code version}. */
    private Path hostJava(String version) throws IOException {
        var javaHome = tmp.resolve("host-java-" + version);
        Files.createDirectories(javaHome.resolve("bin"));
        JavaRuntimeScripts.executable(javaHome.resolve("bin/java"), "#!/bin/sh\necho \"openjdk version \\\"" + version + "\\\" 2026-04-21\" >&2\n");
        return javaHome;
    }

    /** {@code <home>/jclaw} with the jvm.memory module flag, and its {@code jre/} on Java 25.0.4. */
    private Path install() throws IOException {
        return install(OLD_TOP, "25.0.4", null);
    }

    private Path install(String top, String version, String vendorVersion) throws IOException {
        var home = tmp.resolve("home");
        Files.createDirectories(home.resolve("jclaw/conf"));
        Files.writeString(home.resolve("jclaw/conf/application.conf"), "jvm.memory=--add-modules=jdk.incubator.vector\n");
        for (var f : runtime(top, version, vendorVersion, true).entrySet()) {
            var path = home.resolve("jclaw/jre/" + f.getKey());
            Files.createDirectories(path.getParent());
            if (f.getKey().endsWith("/bin/java")) JavaRuntimeScripts.executable(path, f.getValue());
            else Files.writeString(path, f.getValue());
        }
        return home;
    }

    private static Map<String, String> runtime(String top, String version, boolean hasModule) {
        return runtime(top, version, null, hasModule);
    }

    /** @param vendorVersion the build the stub's {@code -version} names, as Zulu's does, or null for a line naming none */
    private static Map<String, String> runtime(String top, String version, String vendorVersion, boolean hasModule) {
        var files = new LinkedHashMap<String, String>();
        files.put(top + HOME_IN_ARCHIVE + "/release", "JAVA_VERSION=\"" + version + "\"\n");
        files.put(top + HOME_IN_ARCHIVE + "/bin/java", """
                #!/bin/sh
                for a in "$@"; do
                    case "$a" in
                        --add-modules=*) if [ "%s" = no ]; then echo "java.lang.module.FindException: Module jdk.incubator.vector not found" >&2; exit 1; fi ;;
                    esac
                done
                echo "openjdk version \\"%s\\" 2026-10-20 LTS" >&2
                echo "OpenJDK Runtime Environment %s (build %s+8-LTS)" >&2
                """.formatted(hasModule ? "yes" : "no", version, vendorVersion == null ? "" : vendorVersion, version));
        return files;
    }

    /** A runtime whose {@code java} cannot start: its loader is missing, as a glibc build's was in JF-547's nixos/nix container. */
    private static Map<String, String> unrunnable(String top) {
        var files = new LinkedHashMap<String, String>();
        files.put(top + HOME_IN_ARCHIVE + "/release", "JAVA_VERSION=\"25.0.5\"\n");
        files.put(top + HOME_IN_ARCHIVE + "/bin/java", "#!/no/such/ld-linux-aarch64.so.1\n");
        return files;
    }

    /** A directory whose {@code uname} names this system {@code os} on {@code machine}. */
    private Path uname(String os, String machine) throws IOException {
        var bin = Files.createDirectories(tmp.resolve("uname"));
        JavaRuntimeScripts.executable(bin.resolve("uname"), "#!/bin/sh\ncase \"$1\" in -s) echo " + os + " ;; -m) echo " + machine
                + " ;; *) exit 1 ;; esac\n");
        return bin;
    }

    /** What says where the install's Java is ({@code jre_parent}). */
    private static String mark(Path home) throws IOException {
        return Files.readString(home.resolve("jclaw/.jclaw-java"));
    }

    /** {@link #install} as a release up to v1.1.22 left it, with its Java beside it. */
    private Path earlierInstall() throws IOException {
        var home = install();
        Files.move(home.resolve("jclaw/jre"), home.resolve("jre"));
        database(home);
        return home;
    }

    /** What JClaw leaves in an install once it has run there. */
    private static void database(Path home) throws IOException {
        Files.writeString(Files.createDirectories(home.resolve("jclaw/data")).resolve("jclaw.mv.db"), "the database");
    }

    /** A Java beside the install, and a download of one waiting there. */
    private void plantedBeside(Path home) throws Exception {
        plant(home.resolve("jre"));
        stage(home, TARBALL, JavaRuntimeScripts.tarGz(runtime(NEW_TOP, "25.0.5", true)));
        Files.move(home.resolve("jclaw/data/jre.staged"), home.resolve("jre.staged"));
    }

    private static String notUsed(Path home) {
        return """
                    Java runtime: JClaw does not use the Java in %1$s/jre, since an agent's command may have put it there.
                                  If you trust it and want JClaw to use it, copy it to %1$s/jclaw/jre and start JClaw again.
                """.formatted(home);
    }

    private static String unneeded(Path home) {
        return "    Java runtime: JClaw runs on the Java in %1$s/jclaw/jre. It does not use %1$s/jre, so you can delete that folder.".formatted(home)
                + "\n";
    }

    /** An environment in which each copy stops half done, and leaves what the install said of its Java in {@code while-copying}. */
    private Map<String, String> fullDisk(Path home) throws IOException {
        var failing = Files.createDirectories(tmp.resolve("failing-cp"));
        JavaRuntimeScripts.executable(failing.resolve("cp"), "#!/bin/sh\ncat '" + home.resolve("jclaw/.jclaw-java")
                + "' > '" + tmp.resolve("while-copying") + "'\nmkdir -p \"$3/half\"\nexit 1\n");
        return Map.of("PATH", failing + File.pathSeparator + System.getenv("PATH"));
    }

    /** A Java at {@code dir} that leaves a file when it runs. */
    private void plant(Path dir) throws IOException {
        var java = Files.createDirectories(dir.resolve(OLD_TOP + HOME_IN_ARCHIVE + "/bin")).resolve("java");
        JavaRuntimeScripts.executable(java, "#!/bin/sh\ntouch '" + tmp.resolve("ran") + "'\necho 'openjdk version \"25.0.4\"' >&2\n");
    }

    private static Path unrunnableFile(Path home) {
        return home.resolve("jclaw/data/java-runtime.unrunnable");
    }

    private static void stage(Path home, String archive, byte[] bytes) throws Exception {
        stage(home, archive, "25.0.5", bytes);
    }

    private static void stage(Path home, String archive, String version, byte[] bytes) throws Exception {
        stage(home, archive, version, null, bytes);
    }

    private static void stage(Path home, String archive, String version, String build, byte[] bytes) throws Exception {
        stage(home, archive, version, build, null, bytes);
    }

    /** As the JVM stages it: {@code vendor} is the manifest's vendor line, or null for one an earlier release wrote. */
    private static void stage(Path home, String archive, String version, String build, String vendor, byte[] bytes)
            throws Exception {
        var dir = home.resolve("jclaw/data/jre.staged");
        deleteTree(dir);
        Files.createDirectories(dir);
        Files.write(dir.resolve(archive), bytes);
        Files.writeString(dir.resolve("manifest"), "version=" + version + "\nsha256=" + JavaRuntimeScripts.sha(bytes) + "\narchive=" + archive
                + "\n" + (build == null ? "" : "build=" + build + "\n") + (vendor == null ? "" : "vendor=" + vendor + "\n"));
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(bytes)) {
            for (var f : files.entrySet()) {
                var entry = new ZipArchiveEntry(f.getKey());
                entry.setUnixMode(f.getKey().endsWith("/bin/java") ? 0100755 : 0100644);
                zip.putArchiveEntry(entry);
                zip.write(f.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    private String run(Path home, Map<String, String> env, String commands) throws Exception {
        return JavaRuntimeScripts.run(tmp, home.resolve("jclaw"), home.resolve("jclaw"), env, commands);
    }

    /** A PATH holding links to the tools these functions use, except {@code missing}. */
    private String toolsWithout(String missing) throws IOException {
        var bin = Files.createDirectories(tmp.resolve("tools"));
        for (var tool : List.of("find", "grep", "head", "sed", "mkdir", "rm", "mv", "tar", "gzip", "shasum",
                "sha256sum", "awk", "dirname", "cat", "chmod", "perl", "unzip")) {
            var found = which(tool);
            if (found != null && !tool.equals(missing) && !Files.exists(bin.resolve(tool))) {
                Files.createSymbolicLink(bin.resolve(tool), found);
            }
        }
        return bin.toString();
    }

    private static Path which(String tool) {
        for (var dir : System.getenv("PATH").split(File.pathSeparator)) {
            var candidate = Path.of(dir, tool);
            if (Files.isExecutable(candidate)) return candidate;
        }
        return null;
    }

    private List<String> calls() throws IOException {
        var log = tmp.resolve("calls.log");
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    private static String status(Path home) throws IOException {
        return Files.readString(home.resolve("jclaw/data/java-runtime.status")).strip();
    }

    private static List<String> listing(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
