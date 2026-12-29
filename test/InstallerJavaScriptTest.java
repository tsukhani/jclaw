import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;
import play.Play;
import play.test.UnitTest;
import tools.HarnessSandbox;
import utils.SandboxHiddenRoots;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs install.sh's {@code check_java} under {@code /bin/sh}, as {@code curl … | sh} does, with stub
 * {@code java}s for the host and a stub {@code curl} serving Azul's catalog and a stub Zulu JRE, so each
 * way an install picks the Java it runs on is tested as written: a fresh install gets the Zulu JRE in the
 * install's own {@code jre/} even beside a usable host Java, the host's Java is used only when asked for or
 * where Azul has no JRE, and an upgrade keeps the Java the install runs on, its own JRE or the host's.
 */
class InstallerJavaScriptTest extends UnitTest {

    private static final List<String> VARIABLES = List.of("JCLAW_HOME", "JCLAW_NO_JRE", "JCLAW_INSTALL_JRE",
            "JCLAW_FORCE_REINSTALL", "JCLAW_VERSION", "APP_DIR", "WORK_DIR", "JRE_DIR", "MIN_JAVA", "JAVA_MODULE", "AZUL_API", "TTY",
            "TMP_DL", "ROLLBACK", "MOVED_ASIDE");
    private static final List<String> FUNCTIONS = List.of("step", "substep", "warn", "die", "check_java", "upgrading",
            "java_ok", "want_jre", "find_jre", "provision_jre", "verify_sha256", "http_get", "java_missing", "download",
            "record_unrunnable_jre", "managed_java", "use_jre", "java_goes_inside", "place_jre", "settle_jre", "extract",
            "write_manifest", "sha256_of", "cleanup", "move_entries", "set_previous_aside", "restore_previous", "settle_install");

    /** A line of a release's jclaw.sh by which the installer tells where that release keeps its Java. */
    private static final String INSIDE = "jre_parent() {";
    private static final String BESIDE = "use_bundled_jre() {";

    private static final String TOP = "zulu25.38.107-ca-jre25.0.5-linux_x64";
    private static final String TARBALL = TOP + ".tar.gz";
    private static final String OLD_TOP = "zulu25.36.15-ca-jre25.0.4-linux_x64";
    private static final String NO_JAVA = "    Java was not found on your PATH. Auto-installing Zulu JRE 25 (set JCLAW_NO_JRE=1 to use "
            + "your own Java)\n";
    private static final List<String> NEW_INSTALL = List.of(".jclaw-java", ".jclaw-manifest", "jclaw.sh", "jre");
    /** A step that waits until the installer's input closes. */
    private static final String HOLD = "echo held; read -r _ || true";
    private static final String CATALOG_QUERY = "https://api.azul.com/metadata/v1/zulu/packages/?java_version=25&os=linux"
            + "&arch=x64&archive_type=tar.gz&java_package_type=jre&release_status=ga&include_fields=sha256_hash&page_size=20";

    /** Not the temp folder, which some sandboxes give a command one of its own for. */
    @TempDir(factory = InVarTmp.class) Path tmp;
    private byte[] jre;
    /** The stub Zulu JRE's {@code bin/java}. */
    private String jreJava = javaScript("25.0.5");

    record Result(int exit, String out) {}

    static class InVarTmp implements TempDirFactory {
        @Override
        public Path createTempDirectory(AnnotatedElementContext element, ExtensionContext extension) throws IOException {
            return Files.createTempDirectory(SandboxHiddenRoots.canonical(Path.of("/var/tmp")), "jclaw-installer-");
        }
    }

    @BeforeEach
    @AfterEach
    void sandboxAsShipped() {
        ShellSandboxDefaults.reset();
    }

    @Test
    void aFreshInstallBesideAUsableJava25RunsOnTheZuluJreItDownloads() throws Exception {
        var host = hostJava("25.0.3");

        var r = install(host, Map.of());

        assertEquals(new Result(0, """
                    Found Java 25 at %1$s/java, but JClaw runs on a Zulu JRE 25 of its own, which it keeps patched. \
                Auto-installing Zulu JRE 25 (set JCLAW_NO_JRE=1 to use your own Java)
                ==> Installing Zulu JRE 25 (linux/x64)
                    %2$s
                    checksum verified (sha256)
                    Java 25 ready (managed JRE)
                java=%3$s/bin/java
                """.formatted(host, TARBALL, managedHome())), r);
        assertEquals("inside\n", Files.readString(mark()));
        assertEquals(List.of("jclaw"), listing("home"), "nothing of it stays beside the install");
        assertEquals(NEW_INSTALL, listing("home/jclaw"));
        assertEquals(List.of("curl -fsSL " + CATALOG_QUERY, cdnCall()), anonymousCalls());
        assertFalse(Files.exists(unrunnableFile()), "a Zulu JRE that runs is never recorded as one that cannot");
    }

    @Test
    void aFreshInstallOnAHostWhoseOnlyJavaIs27RunsOnTheZuluJre25() throws Exception {
        var host = hostJava("27.0.1");

        assertEquals(new Result(0, managedInstall("Found Java 27 at " + host + "/java, but JClaw runs on a Zulu JRE 25 of its "
                + "own, which it keeps patched.")), install(host, Map.of()));
        assertEquals(List.of("curl -fsSL " + CATALOG_QUERY, cdnCall()), anonymousCalls());
    }

    @Test
    void withJclawNoJreTheInstallRunsOnTheHostsJavaAndDownloadsNothing() throws Exception {
        var host = hostJava("25.0.3");

        assertEquals(new Result(0, "    Java 25 detected (" + host + "/java)\njava=" + host + "/java\n"),
                install(host, Map.of("JCLAW_NO_JRE", "1")));
        assertEquals(List.of(), calls());
        assertFalse(Files.exists(tmp.resolve("home/jre")));
    }

    @Test
    void withJclawNoJreAndNoUsableJavaTheInstallStopsAsBefore() throws Exception {
        assertEquals(new Result(1, """
                error: Java was not found on your PATH.

                JClaw needs a Java 25+ runtime.
                  Auto-install it:  re-run with JCLAW_INSTALL_JRE=1 (downloads a Zulu JRE 25).
                  Or your package manager (after adding the Azul repo): sudo apt install zulu25-jdk
                  Or download:      https://www.azul.com/downloads/?package=jre
                """), install(null, Map.of("JCLAW_NO_JRE", "1")));
        assertEquals(List.of(), calls());
    }

    @Test
    void whereAzulListsNoJreForTheSystemAFreshInstallRunsOnTheHostsJava() throws Exception {
        var host = hostJava("25.0.3");
        catalog("[]");

        assertEquals(new Result(0, autoInstalling(host) + "==> Installing Zulu JRE 25 (linux/x64)\n"
                + "warning: no Zulu JRE 25 found for linux/x64 in the Azul catalog, so JClaw runs on Java 25 at " + host + "/java.\n"
                + "java=" + host + "/java\n"), install(host, Map.of()));
        assertEquals(List.of("curl -fsSL " + CATALOG_QUERY), calls());
        assertFalse(Files.exists(tmp.resolve("home/jre")));
        assertFalse(Files.exists(unrunnableFile()), "Azul's catalog, not this file, says it has no JRE for the system");
    }

    @Test
    void onACpuAzulBuildsNoJreForAFreshInstallRunsOnTheHostsJavaWithoutAsking() throws Exception {
        var host = hostJava("25.0.3");

        assertEquals(new Result(0, "    Java 25 detected (" + host + "/java)\njava=" + host + "/java\n"),
                install(host, Map.of("ARCH", "")));
        assertEquals(List.of(), calls());
    }

    @Test
    void anUnreachableCatalogLeavesAFreshInstallOnAUsableHostJava() throws Exception {
        var host = hostJava("25.0.3");

        assertEquals(new Result(0, autoInstalling(host) + "==> Installing Zulu JRE 25 (linux/x64)\n"
                + "warning: couldn't reach the Azul JRE catalog, so JClaw runs on Java 25 at " + host + "/java.\n"
                + "java=" + host + "/java\n"), install(host, Map.of("CATALOG_DOWN", "1")));
        assertEquals(List.of("curl -fsSL " + CATALOG_QUERY), calls());
        assertFalse(Files.exists(tmp.resolve("home/jre")));
    }

    @Test
    void withNoUsableJavaAndNoJreForTheSystemTheInstallStopsAndSaysWhy() throws Exception {
        catalog("[]");

        assertEquals(new Result(1, NO_JAVA + "==> Installing Zulu JRE 25 (linux/x64)\n"
                + "error: no Zulu JRE 25 found for linux/x64 in the Azul catalog — install Java 25 yourself and re-run.\n"),
                install(null, Map.of()));
    }

    @Test
    void aDownloadThatFailsItsChecksumStopsTheInstallEvenBesideAUsableJava() throws Exception {
        var host = hostJava("25.0.3");
        catalog(catalogFor("0".repeat(64)));

        assertEquals(new Result(1, autoInstalling(host) + "==> Installing Zulu JRE 25 (linux/x64)\n    " + TARBALL + "\n"
                + "error: JRE checksum mismatch (wanted " + "0".repeat(64) + ", got " + sha(jreTarball()) + ") — aborting.\n"),
                install(host, Map.of()));
        assertEquals(List.of(), listing("home"));
    }

    @Test
    void aJreDownloadThatFailsStopsTheInstallEvenBesideAUsableJava() throws Exception {
        var host = hostJava("25.0.3");

        assertEquals(new Result(1, autoInstalling(host) + "==> Installing Zulu JRE 25 (linux/x64)\n    " + TARBALL + "\n"
                + "error: couldn't download the Zulu JRE from https://cdn.azul.com/zulu/bin/" + TARBALL + ".\n"),
                install(host, Map.of("CDN_DOWN", "1")));
        assertEquals(List.of("curl -fsSL " + CATALOG_QUERY, cdnCall()), anonymousCalls());
        assertEquals(List.of(), listing("home"));
    }

    @Test
    void aFailedDownloadWithNoChecksumLeavesTheJreAlreadyInPlace() throws Exception {
        existingInstall();
        var own = ownJre("25.0.4");
        catalog(catalogFor("").replace(",\"sha256_hash\":\"\"", ""));

        assertEquals(new Result(1, NO_JAVA + "==> Installing Zulu JRE 25 (linux/x64)\n    " + TARBALL + "\n"
                + "error: couldn't download the Zulu JRE from https://cdn.azul.com/zulu/bin/" + TARBALL + ".\n"),
                install(null, Map.of("CDN_DOWN", "1", "JCLAW_FORCE_REINSTALL", "1")));
        assertTrue(Files.isExecutable(own.resolve("bin/java")), "a failed download deleted the JRE already there");
    }

    @Test
    void aZuluJreThatCannotRunBesideAUsableJavaLeavesTheInstallOnTheHostsJava() throws Exception {
        var host = hostJava("25.0.3");
        jreJava = "#!/no/such/loader\n";

        assertEquals(new Result(0, autoInstalling(host) + "==> Installing Zulu JRE 25 (linux/x64)\n    " + TARBALL + "\n"
                + "    checksum verified (sha256)\n"
                + "warning: the Zulu JRE in " + unpackedHome() + " cannot run on this system (linux, " + machine()
                + "), so JClaw runs on Java 25 at " + host + "/java. Please report this.\n"
                + "java=" + host + "/java\n"), install(host, Map.of()));
        assertFalse(Files.exists(tmp.resolve("home/jre")));
        assertFalse(Files.exists(tmp.resolve("home/jclaw/jre")), "a JRE left at jre/ would be the one jclaw.sh starts on");
        assertEquals("Zulu\n", Files.readString(unrunnableFile()), "Settings offers no switch to it");
    }

    @Test
    void aZuluJreThatCannotRunWithNoUsableJavaStopsTheInstall() throws Exception {
        jreJava = "#!/no/such/loader\n";

        assertEquals(new Result(1, NO_JAVA + "==> Installing Zulu JRE 25 (linux/x64)\n    " + TARBALL + "\n"
                + "    checksum verified (sha256)\n"
                + "error: the Zulu JRE in " + unpackedHome() + " cannot run on this system (linux, " + machine()
                + ") — please report this.\n"), install(null, Map.of()));
    }

    @Test
    void anUpgradeKeepsTheHostsJavaItRunsOn() throws Exception {
        var host = hostJava("25.0.3");
        existingInstall();

        assertEquals(new Result(0, "    Java 25 detected (" + host + "/java)\njava=" + host + "/java\n"), install(host, Map.of()));
        assertEquals(List.of(), calls());
    }

    /** JClaw may be running, and its agents' commands find the install read-only and what is beside it not. */
    @Test
    void anUpgradeWithNoUsableJavaGetsTheZuluJreInsideTheInstallAtOnce() throws Exception {
        for (var release : List.of(BESIDE, INSIDE)) {
            existingInstall(release);

            assertEquals(new Result(0, upgradeOnto(managedHome())), install(null, Map.of()), release);
            assertFalse(Files.exists(tmp.resolve("home/jre")), release);
            Files.delete(Path.of(managedHome(), "bin/java"));
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aCommandThatRunsOnAcrossTheInstallerChangesNothingInTheJreItPutsIn() throws Exception {
        assumeWorkingSandbox();
        existingInstall(INSIDE);
        var app = tmp.resolve("home/jclaw");
        Files.createDirectories(app.resolve("workspace"));
        for (var fence : FencedCommands.FENCES) {
            var running = FencedCommands.waiting(app, fence, "", FencedCommands.changes(tmp));

            assertEquals(new Result(0, upgradeOnto(managedHome())), install(null, Map.of()));

            assertEquals(FencedCommands.every("refused"), running.on(app.resolve("jre")), fence + "");
            assertEquals(new Result(0, "    Java 25 detected (" + managedHome() + "/bin/java)\njava=" + managedHome() + "/bin/java\n"),
                    install(null, Map.of()), "the JRE still runs");
            Files.delete(Path.of(managedHome(), "bin/java"));
        }
    }

    /** It gives each {@code java} it finds a second name while the installer has only unpacked the JRE, and changes it by that name later. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void aCommandThatRunsOnAcrossAForcedReinstallChangesNeitherTheJreItPutsInNorJclawSh() throws Exception {
        assumeWorkingSandbox();
        var app = tmp.resolve("home/jclaw");
        for (var fence : FencedCommands.Fence.values()) {
            deleteTree(tmp.resolve("home"));
            existingInstall(INSIDE);
            Files.createDirectories(app.resolve("workspace"));
            var links = Files.createDirectory(tmp.resolve("links-" + fence));
            var running = FencedCommands.waiting(app, fence, "", """
                    find '%1$s' -name java -type f 2>/dev/null | while read -r java; do ln "$java" '%2$s/java' 2>/dev/null && echo "linked"; done
                    echo ready
                    read -r folder
                    export folder
                    [ ! -e '%2$s/java' ] || echo changed >> '%2$s/java'
                    if (echo changed >> '%1$s/jclaw/jclaw.sh') 2>/dev/null; then echo 'jclaw.sh: done'; else echo 'jclaw.sh: refused'; fi
                    """.formatted(tmp.resolve("home"), links) + (fence == FencedCommands.Fence.NONE ? "" : FencedCommands.changes(tmp)));
            var installer = start(null, Map.of("JCLAW_FORCE_REINSTALL", "1", "WITH_THE_JRE_UNPACKED", HOLD));
            var printed = untilHeld(installer);

            var linked = running.next("");

            installer.getOutputStream().close();
            assertEquals(new Result(0, managedInstall("Java was not found on your PATH.")), finished(installer, printed));
            var java = Path.of(managedHome(), "bin/java");
            if (fence == FencedCommands.Fence.NONE) {
                assertEquals("linked\n", linked);
                assertEquals("jclaw.sh: done\nexit 0", running.on(app.resolve("jre")));
                assertEquals(jreJava + "changed\n", Files.readString(java), "with no fence it is changed");
            } else {
                assertEquals("", linked, fence + "");
                assertEquals("jclaw.sh: refused\n" + FencedCommands.every("refused"), running.on(app.resolve("jre")), fence + "");
                assertEquals(jreJava, Files.readString(java), fence + "");
                assertEquals(new Result(0, "    Java 25 detected (" + java + ")\njava=" + java + "\n"), install(null, Map.of()),
                        "the JRE still runs");
            }
        }
    }

    @Test
    void aForcedReinstallThatFailsPutsThePreviousInstallBackOnTheJavaItRanOn() throws Exception {
        for (var release : List.of(BESIDE, INSIDE)) {
            deleteTree(tmp.resolve("home"));
            var own = previousInstall(release);
            var before = tree(tmp.resolve("home"));

            assertEquals(new Result(1, reinstalling() + "error: the shim cannot be written\n" + restored()),
                    install(null, Map.of("JCLAW_FORCE_REINSTALL", "1", "WITH_THE_BUNDLE_IN", "die 'the shim cannot be written'")), release);

            assertEquals(before, tree(tmp.resolve("home")), release);
            assertEquals(new Result(0, "    Java 25 detected (" + own + "/bin/java)\njava=" + own + "/bin/java\n"),
                    install(null, Map.of()), release);
        }
    }

    /** dash runs no EXIT trap for a signal of its own accord. */
    @Test
    void aForcedReinstallThatIsStoppedPutsThePreviousInstallBack() throws Exception {
        previousInstall(INSIDE);
        var before = tree(tmp.resolve("home"));
        var installer = start(null, Map.of("JCLAW_FORCE_REINSTALL", "1", "WITH_THE_BUNDLE_IN", HOLD));
        var printed = untilHeld(installer);
        assertNotEquals(before, tree(tmp.resolve("home")));

        // The handle's leaves the installer's output open to be read.
        installer.toHandle().destroy();
        installer.getOutputStream().close();

        assertEquals(new Result(1, reinstalling() + restored()), finished(installer, printed));
        assertEquals(before, tree(tmp.resolve("home")));
    }

    @Test
    void aPreviousInstallThatCannotAllBeMovedAsideIsPutBack() throws Exception {
        previousInstall(INSIDE);
        var before = tree(tmp.resolve("home"));

        // Names in the order the shell lists them: data has moved, and the names that begin with a dot have not.
        assertEquals(new Result(1, reinstalling() + "error: couldn't move the previous install aside.\n" + restored()),
                install(null, Map.of("JCLAW_FORCE_REINSTALL", "1", "MV_FAILS", "*/home/jclaw/jclaw.sh")));

        assertEquals(before, tree(tmp.resolve("home")));
    }

    @Test
    void whatCannotBePutBackOfThePreviousInstallIsKeptAndTheInstallerSaysWhere() throws Exception {
        previousInstall(INSIDE);

        assertEquals(new Result(1, reinstalling() + "error: the shim cannot be written\n"
                + "warning: install failed — could not put all of the previous install back; the rest of it is in "
                + tmp.resolve("home/jclaw/.jclaw-install.N/previous") + "\n"),
                install(null, Map.of("JCLAW_FORCE_REINSTALL", "1", "WITH_THE_BUNDLE_IN", "die 'the shim cannot be written'",
                        "MV_FAILS", "*/previous/data")));

        try (var left = Files.newDirectoryStream(tmp.resolve("home/jclaw"), ".jclaw-install.*")) {
            assertEquals("the database", Files.readString(left.iterator().next().resolve("previous/data/jclaw.mv.db")));
        }
    }

    @Test
    void aForcedReinstallKeepsThePreviousInstallsFilesApartFromTheNewOnes() throws Exception {
        previousInstall(BESIDE);
        var before = tree(tmp.resolve("home/jclaw"));

        assertEquals(new Result(0, reinstalling() + "java=" + managedHome() + "/bin/java\n"),
                install(null, Map.of("JCLAW_FORCE_REINSTALL", "1")));

        assertEquals(NEW_INSTALL, listing("home/jclaw"));
        var rollback = listing("home").stream().filter(name -> name.startsWith("jclaw.rollback.")).toList();
        assertEquals(1, rollback.size(), rollback.toString());
        assertEquals(before, tree(tmp.resolve("home").resolve(rollback.getFirst())));
        assertEquals(javaScript("25.0.4"), Files.readString(tmp.resolve("home/jre/" + OLD_TOP + "/bin/java")),
                "the start says that the folder can go");
    }

    /** The release it asks for looks beside the install alone. */
    @Test
    void anUpgradeToANamedReleaseByAnEarlierOneGetsTheZuluJreBesideTheInstall() throws Exception {
        existingInstall();

        assertEquals(new Result(0, upgradeOnto(besideHome())), install(null, Map.of("JCLAW_VERSION", "v1.1.20")));
        assertFalse(Files.exists(tmp.resolve("home/jclaw/jre")));
    }

    @Test
    void anUpgradeOnTheJreInsideTheInstallKeepsItAndRunsNoneFromBesideIt() throws Exception {
        existingInstall(INSIDE);
        var own = jre("home/jclaw/jre", "25.0.4");
        var planted = jre("home/jre", "25.0.9");
        executable(planted.resolve("bin/java"), "#!/bin/sh\ntouch '" + tmp.resolve("ran") + "'\n");

        assertEquals(new Result(0, "    Java 25 detected (" + own + "/bin/java)\njava=" + own + "/bin/java\n"),
                install(null, Map.of()));

        // With none inside, the host's is the one it runs on.
        Files.delete(own.resolve("bin/java"));
        var host = hostJava("25.0.3");
        assertEquals(new Result(0, "    Java 25 detected (" + host + "/java)\njava=" + host + "/java\n"), install(host, Map.of()));
        assertEquals(List.of(), calls());
        assertFalse(Files.exists(tmp.resolve("ran")));
    }

    @Test
    void anUpgradeOnTheJreAStartCouldNotCopyInKeepsThatOne() throws Exception {
        existingInstall(INSIDE);
        Files.writeString(mark(), "beside\n");
        var own = ownJre("25.0.4");

        assertEquals(new Result(0, "    Java 25 detected (" + own + "/bin/java)\njava=" + own + "/bin/java\n"),
                install(null, Map.of()));
        assertEquals(List.of(), calls());
    }

    @Test
    void aFreshInstallOfAnEarlierReleaseLeavesItsJreBesideIt() throws Exception {
        ownJre("25.0.4");

        assertEquals(new Result(0, managedInstall("Java was not found on your PATH.", besideHome())),
                install(null, Map.of("BUNDLED", BESIDE)));
        assertEquals(List.of(TOP), listing("home/jre"));
        assertEquals(List.of(".jclaw-manifest", "jclaw.sh"), listing("home/jclaw"));
    }

    @Test
    void aFreshInstallOnTheHostsJavaHasItsFirstStartTakeInNoneFromBesideIt() throws Exception {
        ownJre("25.0.4");

        install(hostJava("25.0.3"), Map.of("JCLAW_NO_JRE", "1"));

        assertEquals("inside\n", Files.readString(mark()));
        assertFalse(Files.exists(tmp.resolve("home/jclaw/jre")));
    }

    @Test
    void aJreThatCannotBePutInItsPlaceStopsTheInstall() throws Exception {
        assertEquals(new Result(1, reinstalling() + "error: couldn't move the Zulu JRE to " + tmp.resolve("home/jclaw/jre") + ".\n"),
                install(null, Map.of("MV_FAILS", "*/jre")));
    }

    // A release up to v1.1.22 starts on $JCLAW_HOME/jre whatever PATH holds, and a JRE replaced there would be the one JClaw runs on.
    @Test
    void anUpgradeOnItsOwnJreWithNoJavaOnPathKeepsThatJreAndDownloadsNothing() throws Exception {
        existingInstall();
        var own = ownJre("25.0.4");

        assertEquals(new Result(0, "    Java 25 detected (" + own + "/bin/java)\njava=" + own + "/bin/java\n"),
                install(null, Map.of()));
        assertEquals(List.of(), calls());
        assertTrue(Files.isExecutable(own.resolve("bin/java")), "the JRE the install runs on was replaced");
    }

    @Test
    void anUpgradeOnItsOwnJreBesideAUsableHostJavaKeepsItsOwnJre() throws Exception {
        var host = hostJava("25.0.3");
        existingInstall();
        var own = ownJre("25.0.4");

        assertEquals(new Result(0, "    Java 25 detected (" + own + "/bin/java)\njava=" + own + "/bin/java\n"),
                install(host, Map.of()));
        assertEquals(List.of(), calls());
    }

    @Test
    void anUpgradeWhoseOwnJreIsBelowJava25GetsTheZuluJre() throws Exception {
        existingInstall();
        ownJre("24.0.2");

        assertEquals(new Result(0, upgradeOnto(besideHome())), install(null, Map.of()));
        assertEquals(List.of("curl -fsSL " + CATALOG_QUERY, cdnCall()), anonymousCalls());
    }

    @Test
    void aForcedReinstallIsAFreshInstall() throws Exception {
        var host = hostJava("25.0.3");
        existingInstall();

        assertEquals(new Result(0, managedInstall("Found Java 25 at " + host + "/java, but JClaw runs on a Zulu JRE 25 of its "
                + "own, which it keeps patched.")), install(host, Map.of("JCLAW_FORCE_REINSTALL", "1")));
        assertEquals(List.of("curl -fsSL " + CATALOG_QUERY, cdnCall()), anonymousCalls());
    }

    @Test
    void answeringNoAtTheTerminalKeepsTheHostsJava() throws Exception {
        var host = hostJava("25.0.3");
        var tty = tmp.resolve("tty");
        Files.writeString(tty, "n\n");

        var r = install(host, Map.of("JCLAW_TTY", tty.toString()));

        assertEquals(new Result(0, "    Java 25 detected (" + host + "/java)\njava=" + host + "/java\n"), r);
        assertEquals("n\n\nFound Java 25 at " + host + "/java, but JClaw runs on a Zulu JRE 25 of its own, which it keeps "
                + "patched.\nDownload a self-contained Zulu JRE 25 (~50 MB) into " + tmp.resolve("home/jclaw/jre") + "? [Y/n] ",
                Files.readString(tty));
        assertEquals(List.of(), calls());
    }

    // --- helpers ---

    private Result install(Path hostJava, Map<String, String> env) throws Exception {
        var installer = start(hostJava, env);
        installer.getOutputStream().close();
        return finished(installer, "");
    }

    /** The installer from its Java check on. {@code env} may name a step of the test's to run at two points of it. */
    private Process start(Path hostJava, Map<String, String> env) throws Exception {
        var script = Files.readString(repo().resolve("install.sh"));
        var harness = new StringBuilder("set -eu\nEMERALD=''; CYAN=''; YELLOW=''; RED=''; DIM=''; BOLD=''; RESET=''\n"
                + "OS=linux\nAZUL_OS=linux\nARCH=" + env.getOrDefault("ARCH", "x64") + "\n");
        for (var name : VARIABLES) {
            var m = Pattern.compile("(?m)^" + Pattern.quote(name) + "=.*\\n").matcher(script);
            assertTrue(m.find(), "install.sh no longer sets " + name);
            harness.append(m.group());
        }
        for (var name : FUNCTIONS) {
            var m = Pattern.compile("(?ms)^" + Pattern.quote(name) + "\\(\\) *\\{(?: [^\\n]*\\}\\n|\\n.*?^\\}\\n)").matcher(script);
            assertTrue(m.find(), "install.sh no longer defines " + name);
            harness.append(m.group());
        }
        var traps = Pattern.compile("(?m)^trap .*\\n").matcher(script).results().map(MatchResult::group).toList();
        assertEquals(2, traps.size(), "install.sh no longer sets its two traps");
        traps.forEach(harness::append);
        // An upgrade hands over to jclaw.sh after the check; a fresh install goes on as the script has it, less what it prints.
        var unpacks = Pattern.compile("(?ms)^step \"Installing to \\$APP_DIR\"\\n.*?^substep \"extracted\"\\n").matcher(script);
        assertTrue(unpacks.find(), "install.sh no longer unpacks the bundle in one step");
        harness.append("ZIP=bundle.zip\ncheck_java\neval \"${WITH_THE_JRE_UNPACKED:-}\"\nif ! upgrading; then\n{\n" + unpacks.group()
                + "} >/dev/null\neval \"${WITH_THE_BUNDLE_IN:-}\"\nsettle_install >/dev/null\nfi\necho \"java=$(command -v java)\"\n");

        if (!Files.exists(tmp.resolve("catalog.json"))) catalog(catalogFor(sha(jreTarball())));
        Files.write(tmp.resolve(TARBALL), jreTarball());
        var pb = new ProcessBuilder("/bin/sh", "-c", harness.toString()).redirectErrorStream(true);
        var penv = pb.environment();
        for (var key : List.of("JAVA_HOME", "JCLAW_NO_JRE", "JCLAW_INSTALL_JRE", "JCLAW_FORCE_REINSTALL", "JCLAW_VERSION",
                "NO_COLOR")) {
            penv.remove(key);
        }
        penv.put("HOME", tmp.toString());
        penv.put("BUNDLED", INSIDE);
        penv.put("JCLAW_HOME", tmp.resolve("home").toString());
        penv.put("JCLAW_TTY", tmp.resolve("no-tty/tty").toString());
        penv.put("TMPDIR", Files.createDirectories(tmp.resolve("dl")).toString());
        penv.put("STUB_CALLS", tmp.resolve("calls.log").toString());
        penv.put("CATALOG", tmp.resolve("catalog.json").toString());
        penv.put("JRE_TARBALL", tmp.resolve(TARBALL).toString());
        penv.put("PATH", stubs() + (hostJava == null ? "" : File.pathSeparator + hostJava) + File.pathSeparator + tools());
        var rest = new HashMap<>(env);
        rest.remove("ARCH");
        penv.putAll(rest);
        return pb.start();
    }

    /** How the installer ends, and all it printed, {@code before} first, with the number in its work folder's name as N. */
    private static Result finished(Process installer, String before) throws Exception {
        var out = before + new String(installer.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(installer.waitFor(Duration.ofSeconds(60)), "the harness hung");
        return new Result(installer.exitValue(), anonymous(out));
    }

    /** What the installer prints until its step {@link #HOLD}, where it waits for its input to close. */
    private static String untilHeld(Process installer) throws IOException {
        var printed = new ByteArrayOutputStream();
        // One byte at a time, since what a reader took ahead would be lost to finished().
        for (int read = installer.getInputStream().read(); read != -1; read = installer.getInputStream().read()) {
            printed.write(read);
            var text = printed.toString(StandardCharsets.UTF_8);
            if (text.endsWith("held\n")) return text.substring(0, text.length() - "held\n".length());
        }
        throw new AssertionError("the installer ended early: " + printed);
    }

    /** What a fresh install that gets the Zulu JRE prints, after {@code reason}. */
    private String managedInstall(String reason) {
        return managedInstall(reason, managedHome());
    }

    private static String managedInstall(String reason, String runsOn) {
        return downloading(reason) + "    Java 25 ready (managed JRE)\njava=" + runsOn + "/bin/java\n";
    }

    /** What an upgrade with no usable Java prints, which gets the Zulu JRE at {@code runsOn}. */
    private static String upgradeOnto(String runsOn) {
        return downloading("Java was not found on your PATH.") + "    installed → " + runsOn + "\n    Java 25 ready (managed JRE)\njava="
                + runsOn + "/bin/java\n";
    }

    private static String downloading(String reason) {
        return "    " + reason + " Auto-installing Zulu JRE 25 (set JCLAW_NO_JRE=1 to use your own Java)\n"
                + "==> Installing Zulu JRE 25 (linux/x64)\n    " + TARBALL + "\n    checksum verified (sha256)\n";
    }

    /** What a new install on a host with no Java prints before its bundle is in. */
    private static String reinstalling() {
        return downloading("Java was not found on your PATH.") + "    Java 25 ready (managed JRE)\n";
    }

    private String restored() {
        return "warning: install failed — restored the previous install at " + tmp.resolve("home/jclaw") + "\n";
    }

    private static String autoInstalling(Path host) {
        return "    Found Java 25 at " + host + "/java, but JClaw runs on a Zulu JRE 25 of its own, which it keeps patched. "
                + "Auto-installing Zulu JRE 25 (set JCLAW_NO_JRE=1 to use your own Java)\n";
    }

    private String cdnCall() {
        return "curl -fL --progress-bar -o " + tmp + "/home/jclaw/.jclaw-install.N/jre.tar.gz https://cdn.azul.com/zulu/bin/" + TARBALL;
    }

    private List<String> anonymousCalls() throws IOException {
        return calls().stream().map(InstallerJavaScriptTest::anonymous).toList();
    }

    private static String anonymous(String printed) {
        return printed.replaceAll("\\.jclaw-install\\.[0-9]+", ".jclaw-install.N");
    }

    private static String machine() throws Exception {
        var p = new ProcessBuilder("uname", "-m").start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, p.waitFor());
        return out;
    }

    /** Where Settings reads which vendors' Java cannot run here. */
    private Path unrunnableFile() {
        return tmp.resolve("home/jclaw/data/java-runtime.unrunnable");
    }

    /** The Zulu JRE in the install, where JClaw runs on it. */
    private String managedHome() {
        return tmp.resolve("home/jclaw/jre/" + TOP).toString();
    }

    /** The Zulu JRE where a fresh install unpacks it before the bundle is there. */
    private String unpackedHome() {
        return tmp.resolve("home/jclaw/.jclaw-install.N/jre/" + TOP).toString();
    }

    /** The Zulu JRE beside the install, where a release up to v1.1.22 looks for it. */
    private String besideHome() {
        return tmp.resolve("home/jre/" + TOP).toString();
    }

    /** What tells the first start whether to take in a Java from beside the install. */
    private Path mark() {
        return tmp.resolve("home/jclaw/.jclaw-java");
    }

    /** An earlier Zulu JRE at {@code $JCLAW_HOME/jre}, as a release up to v1.1.22 kept it, reporting {@code version}; its home. */
    private Path ownJre(String version) throws IOException {
        return jre("home/jre", version);
    }

    private Path jre(String dir, String version) throws IOException {
        var bin = Files.createDirectories(tmp.resolve(dir).resolve(OLD_TOP + "/bin"));
        executable(bin.resolve("java"), javaScript(version));
        return bin.getParent();
    }

    /** An install of a release up to v1.1.22, which the installer would hand to its {@code jclaw.sh upgrade}. */
    private void existingInstall() throws IOException {
        existingInstall(BESIDE);
    }

    private void existingInstall(String release) throws IOException {
        var app = Files.createDirectories(tmp.resolve("home/jclaw"));
        executable(app.resolve("jclaw.sh"), "#!/bin/sh\n" + release + "\ndo_upgrade() { :; }\n");
    }

    /** An install that has run, with a name of each kind a shell's patterns take apart; the home of the Java it runs on. */
    private Path previousInstall(String release) throws IOException {
        existingInstall(release);
        var app = tmp.resolve("home/jclaw");
        Files.writeString(Files.createDirectories(app.resolve("data")).resolve("jclaw.mv.db"), "the database");
        for (var name : List.of(".jclaw-manifest", "..odd", "with a space")) Files.writeString(app.resolve(name), name);
        Files.createSymbolicLink(app.resolve("workspace"), tmp.resolve("no/such/folder"));
        return release.equals(INSIDE) ? jre("home/jclaw/jre", "25.0.4") : ownJre("25.0.4");
    }

    /** Every name under {@code root}, with what a file holds. */
    private static Map<String, String> tree(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            return files.collect(Collectors.toUnmodifiableMap(file -> root.relativize(file).toString(), InstallerJavaScriptTest::held));
        }
    }

    private static String held(Path file) {
        try {
            if (Files.isSymbolicLink(file)) return "-> " + Files.readSymbolicLink(file);
            return Files.isDirectory(file) ? "a folder" : Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private List<String> listing(String dir) throws IOException {
        if (!Files.exists(tmp.resolve(dir))) return List.of();
        try (var files = Files.list(tmp.resolve(dir))) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var files = Files.walk(root)) {
            for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }

    private static void assumeWorkingSandbox() {
        var availability = HarnessSandbox.availability();
        assumeTrue(availability.available(), "no working sandbox here: " + availability.reason());
    }

    private void catalog(String json) throws IOException {
        Files.writeString(tmp.resolve("catalog.json"), json);
    }

    /** Azul's catalog answer, a JavaFX build listed first as the real catalog does. */
    private static String catalogFor(String sha256) {
        return "[{\"name\":\"zulu25.38.107-ca-fx-jre25.0.5-linux_x64.tar.gz\",\"download_url\":"
                + "\"https://cdn.azul.com/zulu/bin/zulu25.38.107-ca-fx-jre25.0.5-linux_x64.tar.gz\",\"sha256_hash\":\""
                + "f".repeat(64) + "\"},\n {\"name\":\"" + TARBALL + "\",\"download_url\":\"https://cdn.azul.com/zulu/bin/"
                + TARBALL + "\",\"sha256_hash\":\"" + sha256 + "\"}]";
    }

    /** A directory holding a {@code java} that reports {@code version} and has jdk.incubator.vector. */
    private Path hostJava(String version) throws IOException {
        var bin = Files.createDirectories(tmp.resolve("host-" + version + "/bin"));
        executable(bin.resolve("java"), javaScript(version));
        return bin;
    }

    private static String javaScript(String version) {
        return """
                #!/bin/sh
                echo "openjdk version \\"%s\\" 2026-10-20 LTS" >&2
                """.formatted(version);
    }

    /** The Zulu JRE the stub CDN serves: Linux's flat layout, reporting 25.0.5. Built once, since a tar entry carries the time. */
    private byte[] jreTarball() throws IOException {
        if (jre != null) return jre;
        var bytes = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(bytes))) {
            for (var f : Map.of(TOP + "/release", "JAVA_VERSION=\"25.0.5\"\n", TOP + "/bin/java", jreJava).entrySet()) {
                var data = f.getValue().getBytes(StandardCharsets.UTF_8);
                var entry = new TarArchiveEntry(f.getKey());
                entry.setSize(data.length);
                entry.setMode(f.getKey().endsWith("/bin/java") ? 0100755 : 0100644);
                tar.putArchiveEntry(entry);
                tar.write(data);
                tar.closeArchiveEntry();
            }
        }
        jre = bytes.toByteArray();
        return jre;
    }

    /** curl for Azul's catalog and CDN only; every call is logged. */
    private Path stubs() throws IOException {
        var bin = tmp.resolve("stubs");
        if (!Files.isDirectory(bin)) {
            Files.createDirectories(bin);
            // MV_FAILS is a pattern of what it will not move.
            executable(bin.resolve("mv"), "#!/bin/sh\ncase \"$1\" in ${MV_FAILS:-none}) exit 1 ;; esac\nexec '" + which("mv") + "' \"$@\"\n");
            // The bundle, which holds what is asked of it here: its jclaw.sh.
            executable(bin.resolve("unzip"), """
                    #!/bin/sh
                    mkdir -p "$5/jclaw" && echo "$BUNDLED" >"$5/jclaw/jclaw.sh"
                    """);
            executable(bin.resolve("curl"), """
                    #!/bin/sh
                    echo "curl $*" >> "$STUB_CALLS"
                    out=''; url=''
                    while [ $# -gt 0 ]; do
                        case "$1" in
                            -o) out="$2"; shift 2 ;;
                            -*) shift ;;
                            *) url="$1"; shift ;;
                        esac
                    done
                    case "$url" in
                        https://api.azul.com/*) [ -z "${CATALOG_DOWN:-}" ] || exit 7; cat "$CATALOG" ;;
                        https://cdn.azul.com/*) [ -z "${CDN_DOWN:-}" ] || exit 22; cp "$JRE_TARBALL" "$out" ;;
                        *) exit 22 ;;
                    esac
                    """);
        }
        return bin;
    }

    /** Links to the tools install.sh's Java check uses, and no {@code java}. */
    private String tools() throws IOException {
        var bin = tmp.resolve("tools");
        if (!Files.isDirectory(bin)) {
            Files.createDirectories(bin);
            for (var tool : List.of("sed", "grep", "tr", "head", "cat", "cp", "rm", "rmdir", "mkdir", "chmod", "tar", "gzip",
                    "find", "dirname", "basename", "awk", "shasum", "sha256sum", "perl", "uname", "date")) {
                var found = which(tool);
                if (found != null) Files.createSymbolicLink(bin.resolve(tool), found);
            }
        }
        return bin.toString();
    }

    private List<String> calls() throws IOException {
        var log = tmp.resolve("calls.log");
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    private static Path which(String tool) {
        for (var dir : System.getenv("PATH").split(File.pathSeparator)) {
            var candidate = Path.of(dir, tool);
            if (Files.isExecutable(candidate)) return candidate;
        }
        return null;
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void executable(Path file, String body) throws IOException {
        Files.writeString(file, body);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private static Path repo() {
        return Path.of(Play.applicationPath.getAbsolutePath());
    }
}
