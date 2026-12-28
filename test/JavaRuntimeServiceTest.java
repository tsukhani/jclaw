import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.SocketEffect;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;
import services.EventLogger;
import services.JavaRuntimeService;
import services.JavaRuntimeService.Answer;
import services.JavaRuntimeService.Download;
import services.JavaRuntimeService.Environment;
import services.JavaRuntimeService.Kind;
import services.JavaRuntimeService.Release;
import services.JavaRuntimeService.Switch;
import services.JavaRuntimeService.Vendor;
import utils.AppClock;
import utils.HttpFactories;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The Java runtime panel's service: which runtime this is, what the catalog offers, which requests it
 * refuses, and what a download leaves on disk. Every case builds its own {@link Environment} and
 * {@link Download}, so of the shared state only the catalog cache is touched.
 */
class JavaRuntimeServiceTest extends UnitTest {

    private static final String ARCHIVE = "zulu25.38.107-ca-jre25.0.5-macosx_aarch64.tar.gz";
    private static final String URL = "https://cdn.azul.com/zulu/bin/" + ARCHIVE;

    @TempDir Path tmp;

    // --- Versions ---

    @Test
    void versionsOrderNumericallyPartByPart() {
        assertEquals(1, Integer.signum(JavaRuntimeService.compareVersions("25.0.4.1", "25.0.4")));
        assertEquals(-1, Integer.signum(JavaRuntimeService.compareVersions("25.0.4", "25.0.4.1")));
        assertEquals(1, Integer.signum(JavaRuntimeService.compareVersions("25.0.5", "25.0.4.1")));
        assertEquals(1, Integer.signum(JavaRuntimeService.compareVersions("25.0.10", "25.0.9")));
        assertEquals(1, Integer.signum(JavaRuntimeService.compareVersions("26.0.1", "25.0.9")));
        assertEquals(0, JavaRuntimeService.compareVersions("25", "25.0.0"));
        assertEquals(0, JavaRuntimeService.compareVersions("27-ea", "27"));
        assertEquals(25, JavaRuntimeService.major("25.0.4.1"));
        assertEquals(27, JavaRuntimeService.major("27-ea"));
        assertTrue(JavaRuntimeService.isNewer("25.0.4.1", "25.0.4"));
        assertFalse(JavaRuntimeService.isNewer("25.0.4", "25.0.4"));
        assertFalse(JavaRuntimeService.isNewer(null, "25.0.4"));
    }

    // --- The catalog ---

    @Test
    void theCatalogIsAskedWhatInstallShAsksAndWindowsAsksForTheZip() {
        assertEquals("https://api.azul.com/metadata/v1/zulu/packages/?java_version=25&os=macos&arch=aarch64"
                        + "&archive_type=tar.gz&java_package_type=jre&release_status=ga&include_fields=sha256_hash,release_type&page_size=20",
                JavaRuntimeService.catalogUrl(25, "macos", "aarch64"));
        assertEquals("https://api.azul.com/metadata/v1/zulu/packages/?java_version=25&os=windows&arch=x64"
                        + "&archive_type=zip&java_package_type=jre&release_status=ga&include_fields=sha256_hash,release_type&page_size=20",
                JavaRuntimeService.catalogUrl(25, "windows", "x64"));
    }

    @Test
    void theHostMapsToInstallShsOsAndArchNames() {
        assertEquals("macos", JavaRuntimeService.azulOs("Mac OS X", false));
        assertEquals("linux", JavaRuntimeService.azulOs("Linux", false));
        assertEquals("linux-musl", JavaRuntimeService.azulOs("Linux", true));
        assertEquals("windows", JavaRuntimeService.azulOs("Windows 11", false));
        assertNull(JavaRuntimeService.azulOs("FreeBSD", false));
        assertEquals("x64", JavaRuntimeService.azulArch("amd64"));
        assertEquals("x64", JavaRuntimeService.azulArch("x86_64"));
        assertEquals("aarch64", JavaRuntimeService.azulArch("aarch64"));
        assertNull(JavaRuntimeService.azulArch("x86"));
    }

    @Test
    void aMuslRuntimeIsKnownByItsReleaseFile() throws IOException {
        var musl = Files.createDirectories(tmp.resolve("musl"));
        Files.writeString(musl.resolve("release"), "JAVA_VERSION=\"25.0.4\"\nLIBC=\"musl\"\n");
        var glibc = Files.createDirectories(tmp.resolve("glibc"));
        Files.writeString(glibc.resolve("release"), "JAVA_VERSION=\"25.0.4\"\nLIBC=\"default\"\n");

        assertTrue(JavaRuntimeService.musl(musl));
        assertFalse(JavaRuntimeService.musl(glibc));
        assertFalse(JavaRuntimeService.musl(tmp.resolve("absent")));
    }

    @Test
    void theNewestPlainJreIsPickedEvenWhenTheCatalogListsAnOlderOneFirst() {
        // The order Azul serves: the builds it flags latest first, so a plain 25.0.4.1 comes after 25.0.3.
        var payload = "[" + String.join(",",
                entry("zulu25.36.205-ca-fx-jre25.0.4.1-macosx_aarch64.tar.gz", "[25,0,4,1]", "[25,36,205,0]", "A1"),
                entry("zulu25.34.17-ca-jre25.0.3-macosx_aarch64.tar.gz", "[25,0,3]", "[25,34,17,0]", "B2"),
                entry("zulu25.36.205-ca-jre25.0.4.1-macosx_aarch64.tar.gz", "[25,0,4,1]", "[25,36,205,0]", "C3"),
                entry("zulu25.36.15-ca-jre25.0.4-macosx_aarch64.tar.gz", "[25,0,4]", "[25,36,15,0]", "D4"),
                entry("zulu25.40.1-ca-crac-jre25.0.6-macosx_aarch64.tar.gz", "[25,0,6]", "[25,40,1,0]", "E5"),
                entry("zulu25.40.1-ca-jre25.0.6-linux_musl_aarch64.tar.gz", "[25,0,6]", "[25,40,1,0]", "F6"),
                entry("zulu26.30.1-ca-jre26.0.1-macosx_aarch64.tar.gz", "[26,0,1]", "[26,30,1,0]", "07")) + "]";

        var picked = JavaRuntimeService.pickLatest(payload, 25, false);
        assertEquals(new Release("25.0.4.1", "https://cdn.azul.com/zulu/bin/zulu25.36.205-ca-jre25.0.4.1-macosx_aarch64.tar.gz",
                hash("C3"), "zulu25.36.205-ca-jre25.0.4.1-macosx_aarch64.tar.gz", null, "25.36.205"), picked);

        // A musl runtime takes the musl build install.sh would.
        assertEquals("zulu25.40.1-ca-jre25.0.6-linux_musl_aarch64.tar.gz",
                JavaRuntimeService.pickLatest(payload, 25, true).archive());
        assertNull(JavaRuntimeService.pickLatest("[]", 25, false));
        assertNull(JavaRuntimeService.pickLatest(payload, 24, false));
    }

    @Test
    void theLiveCatalogsNewestPlainJreCarriesItsReleaseType() throws IOException {
        // Azul's answer to catalogUrl(25, "linux", "x64") on 2026-11-19, CRaC, FX and musl builds among the plain ones.
        var payload = Files.readString(Play.applicationPath.toPath().resolve("test/azul-catalog-jre25-linux-x64.json"));

        assertEquals(new Release("25.0.5.1", "https://cdn.azul.com/zulu/bin/zulu25.38.201-ca-jre25.0.5.1-linux_x64.tar.gz",
                        "12277af4957cd249dc7aa50017ddde967a826fa48971b2411752fefe48e5ca8b",
                        "zulu25.38.201-ca-jre25.0.5.1-linux_x64.tar.gz", "PSU", "25.38.201"),
                JavaRuntimeService.pickLatest(payload, 25, false));
    }

    @Test
    void aReleaseTypeIsPutInPlainWordsAndOneAzulNeverDefinedInNone() {
        assertEquals("a security and bug-fix release", JavaRuntimeService.releaseTypeInWords("PSU"));
        assertEquals("a security-fix release", JavaRuntimeService.releaseTypeInWords("CPU"));
        assertEquals("a security and bug-fix release", JavaRuntimeService.releaseTypeInWords(" psu "));
        assertNull(JavaRuntimeService.releaseTypeInWords("LU"));
        assertNull(JavaRuntimeService.releaseTypeInWords("CPU_PLUS_PSU"));
        assertNull(JavaRuntimeService.releaseTypeInWords(""));
        assertNull(JavaRuntimeService.releaseTypeInWords(null));
    }

    @Test
    void theHigherBuildOfOneJavaVersionIsPickedInEitherOrder() {
        var older = entry("zulu25.38.105-ca-jre25.0.5-macosx_aarch64.tar.gz", "[25,0,5]", "[25,38,105,0]", "A1");
        var respin = entry(ARCHIVE, "[25,0,5]", "[25,38,107,0]", "B2");
        var expected = new Release("25.0.5", URL, hash("B2"), ARCHIVE, null, "25.38.107");

        assertEquals(expected, JavaRuntimeService.pickLatest("[" + older + "," + respin + "]", 25, false));
        assertEquals(expected, JavaRuntimeService.pickLatest("[" + respin + "," + older + "]", 25, false));
    }

    @Test
    void aBuildFromTheCatalogWithNoHashIsStillTheNewestButCarriesNone() {
        var payload = "[{\"name\":\"" + ARCHIVE + "\",\"download_url\":\"" + URL + "\",\"java_version\":[25,0,5]}]";
        assertEquals(new Release("25.0.5", URL, null, ARCHIVE), JavaRuntimeService.pickLatest(payload, 25, false));
    }

    @Test
    void theCatalogIsAskedForThisRuntimesCLibraryAndAFailedAnswerIsAnError() throws IOException {
        var glibc = javaHome("glibc", "default");
        var musl = javaHome("musl", "musl");
        var glibcName = "zulu25.38.107-ca-jre25.0.5-linux_x64.tar.gz";
        var muslName = "zulu25.38.107-ca-jre25.0.5-linux_musl_x64.tar.gz";
        var payloads = Map.of("linux", "[" + entry(glibcName, "[25,0,5]", "[25,38,107,0]", "A1") + "]",
                "linux-musl", "[" + entry(muslName, "[25,0,5]", "[25,38,107,0]", "B2") + "]");
        var asked = new ArrayList<String>();
        Interceptor catalog = chain -> {
            asked.add(chain.request().url().toString());
            return answer(chain.request(), 200, payloads.get(chain.request().url().queryParameter("os")));
        };
        var client = new OkHttpClient.Builder().addInterceptor(catalog).build();

        assertEquals(new Release("25.0.5", "https://cdn.azul.com/zulu/bin/" + glibcName, hash("A1"), glibcName, null, "25.38.107"),
                latestFrom(client, linux(glibc)));
        assertEquals(new Release("25.0.5", "https://cdn.azul.com/zulu/bin/" + muslName, hash("B2"), muslName, null, "25.38.107"),
                latestFrom(client, linux(musl)));
        var query = "https://api.azul.com/metadata/v1/zulu/packages/?java_version=25&os=%s&arch=x64&archive_type=tar.gz"
                + "&java_package_type=jre&release_status=ga&include_fields=sha256_hash,release_type&page_size=20";
        assertEquals(List.of(query.formatted("linux"), query.formatted("linux-musl")), asked);

        Interceptor down = chain -> answer(chain.request(), 503, "unavailable");
        var e = assertThrows(IOException.class,
                () -> latestFrom(new OkHttpClient.Builder().addInterceptor(down).build(), linux(glibc)));
        assertEquals("HTTP 503 from Azul's catalog", e.getMessage());
    }

    // --- Which runtime this is ---

    @Test
    void onlyTheJavaInTheInstallsJreIsBuiltIn() throws IOException {
        var app = install();
        var builtIn = Files.createDirectories(tmp.resolve("jclaw/jre/zulu25-macosx/zulu-25.jre/Contents/Home"));
        var previous = Files.createDirectories(tmp.resolve("jclaw/jre.previous/zulu25/Contents/Home"));
        var beside = Files.createDirectories(tmp.resolve("jre/zulu-25.jre/Contents/Home"));
        var system = Files.createDirectories(tmp.resolve("Library/Java/zulu-25.jdk/Contents/Home"));

        assertEquals(Kind.BUILT_IN, JavaRuntimeService.kind(env(app, builtIn, "25.0.4", false)));
        // A path through a link, or with a dot-segment, is the same runtime.
        var link = Files.createSymbolicLink(tmp.resolve("jre-link"), builtIn);
        assertEquals(Kind.BUILT_IN, JavaRuntimeService.kind(env(app, link, "25.0.4", false)));
        assertEquals(Kind.BUILT_IN, JavaRuntimeService.kind(env(app, tmp.resolve("jclaw/jre/../jre/zulu25-macosx"), "25.0.4", false)));

        assertEquals(Kind.EXTERNAL, JavaRuntimeService.kind(env(app, previous, "25.0.4", false)));
        assertEquals(Kind.EXTERNAL, JavaRuntimeService.kind(env(app, beside, "25.0.4", false)));
        assertEquals(Kind.EXTERNAL, JavaRuntimeService.kind(env(app, system, "25.0.4", false)));
        assertEquals(Kind.CONTAINER, JavaRuntimeService.kind(env(app, builtIn, "25.0.4", true)));

        // A source checkout's Java is the developer's, even one in a jre/.
        Files.createDirectories(app.resolve("app"));
        assertEquals(Kind.EXTERNAL, JavaRuntimeService.kind(env(app, builtIn, "25.0.4", false)));
    }

    @Test
    void theRunningZuluBuildIsReadFromItsVendorVersionOrElseItsReleaseFile() throws IOException {
        var app = install();
        var jre = zuluHome("zulu", "25.0.5", "Zulu25.38+201-CA");

        assertEquals("25.38.105", env(app, jre, "25.0.5", "Zulu25.38+105-CA").build());
        assertEquals("25.38.201", env(app, jre, "25.0.5", false).build());
        assertNull(env(app, jre, "25.0.1", "Temurin-25.0.1+8").build());
        assertNull(env(app, Files.createDirectories(tmp.resolve("no-release")), "25.0.5", false).build());
        assertNull(env(app, zuluHome("temurin", "25.0.1", "Temurin-25.0.1+8"), "25.0.1", false).build());
    }

    // --- Vendors ---

    @Test
    void theVendorIsReadFromJavaVendorOrElseTheReleaseFilesImplementor() throws IOException {
        var app = install();
        var zulu = zuluHome("zulu", "25.0.5", "Zulu25.38+201-CA");
        var temurin = Files.createDirectories(tmp.resolve("temurin"));
        // The release file a Temurin JRE 25.0.5.1 ships, as downloaded from Adoptium on 2026-11-20.
        Files.writeString(temurin.resolve("release"), """
                IMPLEMENTOR="Eclipse Adoptium"
                IMPLEMENTOR_VERSION="Temurin-25.0.5.1+2"
                JAVA_VERSION="25.0.5.1"
                LIBC="default"
                """);

        assertEquals(Vendor.ZULU, vendored(app, zulu, "Azul Systems, Inc.").distribution());
        assertEquals(Vendor.TEMURIN, vendored(app, temurin, "Eclipse Adoptium").distribution());
        // The JVM's own java.vendor decides, even over a release file that says otherwise.
        assertNull(vendored(app, temurin, "Oracle Corporation").distribution());
        assertEquals(Vendor.TEMURIN, vendored(app, temurin, null).distribution());
        assertEquals(Vendor.ZULU, vendored(app, zulu, null).distribution());
        assertNull(vendored(app, tmp.resolve("no-release"), null).distribution());

        // A patch check asks the running vendor's catalog, and Azul's for a vendor JClaw never installs.
        assertEquals(Vendor.TEMURIN, JavaRuntimeService.running(vendored(app, temurin, "Eclipse Adoptium")));
        assertEquals(Vendor.ZULU, JavaRuntimeService.running(vendored(app, temurin, "Oracle Corporation")));
        assertEquals(Vendor.TEMURIN, Vendor.named(" temurin "));
        assertNull(Vendor.named("Corretto"));
        assertNull(Vendor.named(null));
    }

    @Test
    void theLiveAdoptiumPayloadsJreIsPickedWithItsOwnReleaseNotes() throws IOException {
        // Adoptium's answer to adoptiumUrl(25, "linux", "x64") on 2026-11-20.
        var payload = Files.readString(Play.applicationPath.toPath().resolve("test/adoptium-catalog-jre25-linux-x64.json"));
        var name = "OpenJDK25U-jre_x64_linux_hotspot_25.0.5.1_2.tar.gz";

        var picked = JavaRuntimeService.pickTemurin(payload, 25, "linux", "x64");

        assertEquals(new Release("25.0.5.1", "https://github.com/adoptium/temurin25-binaries/releases/download/"
                        + "jdk-25.0.5.1%2B2/" + name, "2edef9e4f81ec5ee426d023336d4cfbd7b4644e99884e7a73a6a867b70b17acf",
                        name, null, null, Vendor.TEMURIN,
                        "https://adoptium.net/temurin/release-notes/?version=jdk-25.0.5.1%2B2"), picked);
        assertEquals("Release notes for Temurin 25.0.5.1", picked.notesLabel());
        assertNull(JavaRuntimeService.pickTemurin(payload, 26, "linux", "x64"));
        assertNull(JavaRuntimeService.pickTemurin(payload, 25, "alpine-linux", "x64"));
        assertNull(JavaRuntimeService.pickTemurin(payload, 25, "linux", "aarch64"));
        assertNull(JavaRuntimeService.pickTemurin("[]", 25, "linux", "x64"));
        // A JDK, an OpenJ9 build, or an entry with no release name for its notes.
        assertNull(JavaRuntimeService.pickTemurin(payload.replace("\"image_type\": \"jre\"", "\"image_type\": \"jdk\""),
                25, "linux", "x64"));
        assertNull(JavaRuntimeService.pickTemurin(payload.replace("\"jvm_impl\": \"hotspot\"", "\"jvm_impl\": \"openj9\""),
                25, "linux", "x64"));
        var unnamed = JavaRuntimeService.pickTemurin(payload.replace("\"release_name\": \"jdk-25.0.5.1+2\"",
                "\"release_name\": \"../x\""), 25, "linux", "x64");
        assertEquals("https://adoptium.net/temurin/release-notes/", unnamed.notesUrl());
        assertEquals("Adoptium's latest release notes", unnamed.notesLabel());
    }

    @Test
    void aTemurinVersionIsTheOpenJdkVersionAndTheNewestIsPicked() {
        var payload = "[" + temurinEntry("jdk-25.0.5+8", 25, 0, 5, null, 8) + ","
                + temurinEntry("jdk-25.0.5.1+2", 25, 0, 5, 1, 2) + "," + temurinEntry("jdk-25.0.4+7", 25, 0, 4, 0, 7) + "]";

        var picked = JavaRuntimeService.pickTemurin(payload, 25, "linux", "x64");

        assertEquals("25.0.5.1", picked.version());
        assertEquals("OpenJDK25U-jre_x64_linux_hotspot_25.0.5.1_2.tar.gz", picked.archive());
        assertEquals("25.0.4", JavaRuntimeService.pickTemurin("[" + temurinEntry("jdk-25.0.4+7", 25, 0, 4, 0, 7) + "]",
                25, "linux", "x64").version());
        assertNull(picked.build(), "a Temurin release orders by Java version alone");
    }

    @Test
    void onTemurinThePatchCheckAsksAdoptiumsCatalogAndNeverAzuls() throws IOException {
        var app = install();
        var jre = Files.createDirectories(tmp.resolve("jclaw/jre/jdk-25.0.5+8-jre"));
        Files.writeString(jre.resolve("release"), "IMPLEMENTOR=\"Eclipse Adoptium\"\nLIBC=\"default\"\n");
        var env = new Environment(app, jre, "25.0.5", "Eclipse Adoptium", "Temurin-25.0.5+8", "Linux", "amd64", false);
        var asked = new ArrayList<String>();
        var payload = Files.readString(Play.applicationPath.toPath().resolve("test/adoptium-catalog-jre25-linux-x64.json"));
        Interceptor catalogs = chain -> {
            asked.add(chain.request().url().toString());
            return answer(chain.request(), "api.adoptium.net".equals(chain.request().url().host()) ? 200 : 500, payload);
        };
        var client = new OkHttpClient.Builder().addInterceptor(catalogs).build();

        var latest = latestFrom(client, env);

        assertEquals(List.of("https://api.adoptium.net/v3/assets/latest/25/hotspot?architecture=x64&image_type=jre"
                + "&os=linux&vendor=eclipse"), asked);
        assertEquals(Vendor.TEMURIN, latest.vendor());
        assertEquals("25.0.5.1", latest.version());
        assertEquals(latest, JavaRuntimeService.stageable(env, latest, null, false));
        assertRefused("Java 25.0.5.1 is up to date.", new Environment(app, jre, "25.0.5.1", "Eclipse Adoptium",
                "Linux", "amd64", false), latest, null, false);

        // A musl runtime asks for Alpine's build.
        Files.writeString(jre.resolve("release"), "IMPLEMENTOR=\"Eclipse Adoptium\"\nLIBC=\"musl\"\n");
        asked.clear();
        assertEquals(new Answer(null, "Adoptium's catalog lists no Java 25 runtime for alpine-linux/x64."),
                HttpFactories.callWith(client, () -> new JavaRuntimeService.Lookup(Vendor.TEMURIN)
                        .answer(true, () -> JavaRuntimeService.fetchLatest(env))));
        assertEquals(List.of("https://api.adoptium.net/v3/assets/latest/25/hotspot?architecture=x64&image_type=jre"
                + "&os=alpine-linux&vendor=eclipse"), asked);
    }

    @Test
    void aSystemAdoptiumHasNoJreForIsAnAnswerThatRefusesTheSwitchWithItsReason() throws IOException {
        var app = install();
        var jre = zuluHome("jclaw/jre/zulu25-win_aarch64", "25.0.5.1", "Zulu25.38+201-CA");
        var windows = new Environment(app, jre, "25.0.5.1", "Azul Systems, Inc.", "Windows 11", "aarch64", false);
        var calls = new AtomicInteger();
        Interceptor empty = chain -> {
            calls.incrementAndGet();
            return answer(chain.request(), 200, "[]");
        };
        var client = new OkHttpClient.Builder().addInterceptor(empty).build();
        var lookup = new JavaRuntimeService.Lookup(Vendor.TEMURIN);
        JavaRuntimeService.Catalog adoptium = () -> JavaRuntimeService.fetchLatest(windows, Vendor.TEMURIN, 25);
        var why = "Adoptium's catalog lists no Java 25 runtime for windows/aarch64.";

        assertEquals(new Answer(null, why), HttpFactories.callWith(client, () -> lookup.answer(true, adoptium)));
        // An answer, so it is kept like a release rather than asked again at every look.
        assertEquals(new Answer(null, why), HttpFactories.callWith(client, () -> lookup.answer(false, adoptium)));
        assertEquals(1, calls.get());
        var refusal = new Answer(null, why);
        var e = assertThrows(IllegalStateException.class,
                () -> JavaRuntimeService.stageable(windows, refusal, null, false));
        assertEquals(why, e.getMessage());
        assertEquals(List.of(new Switch(Vendor.TEMURIN, null, why)),
                HttpFactories.callWith(client, () -> JavaRuntimeService.switches(windows, true)));
        assertEquals(2, calls.get());

        var bsd = new Environment(app, jre, "25.0.5.1", "Azul Systems, Inc.", "FreeBSD", "amd64", false);
        assertEquals(List.of(new Switch(Vendor.TEMURIN, null, "Adoptium builds no Java for FreeBSD on amd64.")),
                HttpFactories.callWith(client, () -> JavaRuntimeService.switches(bsd, true)));
        assertEquals(2, calls.get(), "a system with no name in Adoptium's catalog is never asked about");

        // Unreachable is not an answer: the panel says it could not check.
        Interceptor down = chain -> answer(chain.request(), 503, "unavailable");
        assertEquals(new Answer(null, "Couldn't check Adoptium's catalog for a newer Java."),
                HttpFactories.callWith(new OkHttpClient.Builder().addInterceptor(down).build(),
                        () -> new JavaRuntimeService.Lookup(Vendor.TEMURIN).answer(true, adoptium)));
    }

    @Test
    void aSwitchToTheOtherVendorIsStagedAtTheSameVersionAndRefusedForAnOlderOne() throws IOException {
        var app = install();
        var zulu = env(app, zuluHome("jclaw/jre/zulu25/Contents/Home", "25.0.5.1", "Zulu25.38+201-CA"), "25.0.5.1",
                "Zulu25.38+201-CA");

        var same = temurin("25.0.5.1");
        assertEquals(same, JavaRuntimeService.stageable(zulu, same, null, false));
        assertRefused("Java 25.0.5.1 is up to date.", zulu, release("25.0.5.1", "25.38.201"), null, false);
        var newer = temurin("25.0.6");
        assertEquals(newer, JavaRuntimeService.stageable(zulu, newer, null, false));
        assertRefused("Temurin 25.0.5 is older than the Zulu 25.0.5.1 JClaw runs on, so switching to it would undo fixes.",
                zulu, temurin("25.0.5"), null, false);
        assertRefused("A newer Java is already downloading.", zulu, same, null, true);
        assertRefused("Java 25.0.6 will be installed at the next restart.", zulu, same,
                new JavaRuntimeService.Staged("25.0.6", hash("C3"), ARCHIVE, null, Vendor.TEMURIN), false);

        var onTemurin = new Environment(app, zulu.javaHome(), "25.0.5.1", "Eclipse Adoptium", "Mac OS X", "aarch64", false);
        assertRefused("Zulu 25.0.5 is older than the Temurin 25.0.5.1 JClaw runs on, so switching to it would undo fixes.",
                onTemurin, release("25.0.5", "25.38.107"), null, false);
        assertEquals(release("25.0.5.1", "25.38.201"),
                JavaRuntimeService.stageable(onTemurin, release("25.0.5.1", "25.38.201"), null, false));
    }

    @Test
    void theSwitchesAreTheOtherVendorOnTheBuiltInJavaEitherOnAHostJavaAndNoneElsewhere() throws IOException {
        var app = install();
        var payload = Files.readString(Play.applicationPath.toPath().resolve("test/adoptium-catalog-jre25-linux-x64.json"));
        var zuluName = "zulu25.38.201-ca-jre25.0.5.1-linux_x64.tar.gz";
        Interceptor catalogs = chain -> "api.azul.com".equals(chain.request().url().host())
                ? answer(chain.request(), 200, "[" + entry(zuluName, "[25,0,5,1]", "[25,38,201,0]", "A1") + "]")
                : answer(chain.request(), 200, payload);
        var client = new OkHttpClient.Builder().addInterceptor(catalogs).build();
        var jre = Files.createDirectories(tmp.resolve("jclaw/jre/Home"));
        var system = Files.createDirectories(tmp.resolve("system"));

        assertEquals(List.of(new Switch(Vendor.TEMURIN, "25.0.5.1", null)), switches(client,
                new Environment(app, jre, "25.0.5.1", "Azul Systems, Inc.", "Linux", "amd64", false)));
        assertEquals(List.of(new Switch(Vendor.ZULU, "25.0.5.1", null)), switches(client,
                new Environment(app, jre, "25.0.5.1", "Eclipse Adoptium", "Linux", "amd64", false)));
        assertEquals(List.of(new Switch(Vendor.ZULU, "25.0.5.1", null), new Switch(Vendor.TEMURIN, "25.0.5.1", null)),
                switches(client, new Environment(app, system, "27.0.1", "Oracle Corporation", "Linux", "amd64", false)));
        assertEquals(List.of(new Switch(Vendor.ZULU, "25.0.5.1",
                                "Zulu 25.0.5.1 is older than the Java 25.0.6 JClaw runs on, so switching to it would undo fixes."),
                        new Switch(Vendor.TEMURIN, "25.0.5.1",
                                "Temurin 25.0.5.1 is older than the Java 25.0.6 JClaw runs on, so switching to it would undo fixes.")),
                switches(client, new Environment(app, system, "25.0.6", "Oracle Corporation", "Linux", "amd64", false)));

        assertEquals(List.of(), switches(client, new Environment(app, jre, "25.0.5.1", "Azul Systems, Inc.", "Linux",
                "amd64", true)));
        assertEquals(List.of(), switches(client, new Environment(checkout(), system, "25.0.5.1", "Azul Systems, Inc.",
                "Linux", "amd64", false)));
        assertEquals(List.of(), switches(client, wsl(app, system)));
    }

    @Test
    void aVendorWhoseJavaDidNotStartOnThisSystemIsRefusedWithoutAskingItsCatalogAndTheOtherIsStillOffered()
            throws IOException {
        var app = install();
        var payload = Files.readString(Play.applicationPath.toPath().resolve("test/adoptium-catalog-jre25-linux-x64.json"));
        var asked = new ArrayList<String>();
        Interceptor catalogs = chain -> {
            asked.add(chain.request().url().host());
            return "api.azul.com".equals(chain.request().url().host())
                    ? answer(chain.request(), 200, "[" + entry("zulu25.38.201-ca-jre25.0.5.1-linux_x64.tar.gz",
                            "[25,0,5,1]", "[25,38,201,0]", "A1") + "]")
                    : answer(chain.request(), 200, payload);
        };
        var client = new OkHttpClient.Builder().addInterceptor(catalogs).build();
        var system = Files.createDirectories(tmp.resolve("nix/store/openjdk-headless-25"));
        // Of another major, so each switch asks its catalog past the cache other tests share.
        var nix = new Environment(app, system, "27.0.1", "N/A", "Linux", "amd64", false);
        var zulu = "Zulu cannot run on this system (Linux amd64): it did not start when JClaw tried it here.";
        unrunnable(app, "Zulu\n");

        assertEquals(List.of(new Switch(Vendor.ZULU, null, zulu), new Switch(Vendor.TEMURIN, "25.0.5.1", null)),
                switches(client, nix));
        assertEquals(List.of("api.adoptium.net"), asked, "a vendor that cannot run here is never asked for a Java");
        assertEquals(new Answer(null, zulu), HttpFactories.callWith(client, () -> JavaRuntimeService.offer(nix, null, false)));
        var offered = JavaRuntimeService.offer(nix, Vendor.ZULU, false);
        var idle = new Download();
        var e = assertThrows(IllegalStateException.class,
                () -> JavaRuntimeService.requestStage(nix, offered, idle, (r, _, _) -> fail("staged " + r)));
        assertEquals(zulu, e.getMessage());
        assertEquals(List.of("api.adoptium.net"), asked);

        // One line for each vendor that did not start; a blank or unknown line refuses nothing.
        unrunnable(app, "Zulu\n\nCorretto\nTemurin\n");
        var temurin = "Temurin cannot run on this system (Linux amd64): it did not start when JClaw tried it here.";
        assertEquals(List.of(new Switch(Vendor.ZULU, null, zulu), new Switch(Vendor.TEMURIN, null, temurin)),
                switches(client, nix));
        unrunnable(app, "Corretto\n\n");
        assertEquals(List.of(new Switch(Vendor.ZULU, "25.0.5.1", null), new Switch(Vendor.TEMURIN, "25.0.5.1", null)),
                switches(client, nix));

        // The vendor of the built-in Java runs here, so only the switch away from it can be refused.
        var jre = Files.createDirectories(tmp.resolve("jclaw/jre/Home"));
        var builtIn = new Environment(app, jre, "25.0.5", "Azul Systems, Inc.", "Linux", "amd64", false);
        unrunnable(app, "Zulu\nTemurin\n");
        assertEquals(List.of(new Switch(Vendor.TEMURIN, null, temurin)), switches(client, builtIn));
        var patch = HttpFactories.callWith(client, () -> JavaRuntimeService.offer(builtIn, null, true));
        assertEquals("25.0.5.1", JavaRuntimeService.stageable(builtIn, patch, null, false).version());
        assertEquals(new Answer(null, temurin),
                HttpFactories.callWith(client, () -> JavaRuntimeService.offer(builtIn, Vendor.TEMURIN, false)));
    }

    // --- What a download may do ---

    @Test
    void aDownloadIsOfferedOnlyForANewerPatchOfTheBuiltInJava() throws IOException {
        var app = install();
        var builtIn = Files.createDirectories(tmp.resolve("jclaw/jre/Home"));
        var latest = release("25.0.5");
        var env = env(app, builtIn, "25.0.4", false);

        assertEquals(latest, JavaRuntimeService.stageable(env, latest, null, false));
        assertRefused("The runtime comes with the Docker image; pull a newer image to update Java.",
                env(app, builtIn, "25.0.4", true), latest, null, false);
        var system = Files.createDirectories(tmp.resolve("system"));
        assertRefused("JClaw runs on a Java it did not install (" + system + "), so that Java's vendor provides its updates.",
                env(checkout(), system, "25.0.4", false), latest, null, false);
        assertRefused("A newer Java is already downloading.", env, latest, null, true);
        assertRefused("Java 25.0.5 will be installed at the next restart.",
                env, latest, new JavaRuntimeService.Staged("25.0.5", hash("C3"), ARCHIVE), false);
        assertRefused("Couldn't check Azul's catalog for a newer Java.", env, null, null, false);
        assertRefused("Java 25.0.5 is up to date.", env(app, builtIn, "25.0.5", false), latest, null, false);
        assertRefused("Java 25.0.4.1 is up to date.", env(app, builtIn, "25.0.4.1", false), release("25.0.4"), null, false);
    }

    @Test
    void onlyABundleInstallOnAHostJavaCanSwitch() throws IOException {
        var app = install();
        var builtIn = Files.createDirectories(tmp.resolve("jclaw/jre/Home"));
        var system = Files.createDirectories(tmp.resolve("Library/Java/zulu-25.jdk/Contents/Home"));

        assertTrue(JavaRuntimeService.switchable(env(app, system, "25.0.3", false)));
        assertFalse(JavaRuntimeService.switchable(env(app, builtIn, "25.0.3", false)));
        assertFalse(JavaRuntimeService.switchable(env(app, system, "25.0.3", true)));
        assertFalse(JavaRuntimeService.switchable(env(checkout(), system, "25.0.3", false)));
        var clone = Files.createDirectories(tmp.resolve("clone"));
        Files.createDirectories(clone.resolve(".git"));
        assertFalse(JavaRuntimeService.switchable(env(clone, system, "25.0.3", false)));
        assertFalse(JavaRuntimeService.switchable(wsl(app, system)));
    }

    @Test
    void wslIsKnownByItsKernelAndAWindowsDriveByItsFileSystem() {
        assertTrue(JavaRuntimeService.wslWindowsDrive("5.15.167.4-microsoft-standard-WSL2", "9p"));
        assertTrue(JavaRuntimeService.wslWindowsDrive("4.4.0-19041-Microsoft", "drvfs"));
        assertFalse(JavaRuntimeService.wslWindowsDrive("5.15.167.4-microsoft-standard-WSL2", "ext4"));
        assertFalse(JavaRuntimeService.wslWindowsDrive("6.8.0-48-generic", "9p"));
        assertFalse(JavaRuntimeService.wslWindowsDrive(null, "9p"));
        assertFalse(JavaRuntimeService.wslWindowsDrive("5.15.167.4-microsoft-standard-WSL2", null));
    }

    @Test
    void theSwitchStagesTheManagedJavaUnlessItWouldUndoAFix() throws IOException {
        var app = install();
        var system = Files.createDirectories(tmp.resolve("system"));
        var managed = release("25.0.5");

        assertEquals(managed, JavaRuntimeService.stageable(env(app, system, "25.0.3", false), managed, null, false));
        assertEquals(managed, JavaRuntimeService.stageable(env(app, system, "25.0.5", false), managed, null, false));
        assertEquals(managed, JavaRuntimeService.stageable(env(app, system, "27.0.1", false), managed, null, false));
        assertRefused("Zulu 25.0.5 is older than the Java 25.0.5.1 JClaw runs on, so switching to it would undo fixes.",
                env(app, system, "25.0.5.1", false), managed, null, false);

        var host = env(app, system, "25.0.3", false);
        assertRefused("A newer Java is already downloading.", host, managed, null, true);
        assertRefused("Java 25.0.5 will be installed at the next restart.",
                host, managed, new JavaRuntimeService.Staged("25.0.5", hash("C3"), ARCHIVE), false);
        assertRefused("Couldn't check Azul's catalog for a newer Java.", host, null, null, false);
        assertRefused("The runtime comes with the Docker image; pull a newer image to update Java.",
                env(app, system, "25.0.3", true), managed, null, false);
        assertRefused("JClaw runs in WSL from a Windows folder, where a start from Git Bash would also pick up a Java at "
                + tmp.resolve("jclaw/jre") + ", so it stays on the distro's Java; install JClaw with install.sh inside the "
                + "distro for a Java it keeps patched.", wsl(app, system), managed, null, false);
    }

    @Test
    void onlyASwitchBackToAnOlderPatchOfTheHostsMajorUndoesFixes() {
        var system = tmp.resolve("system");
        var managed = release("25.0.5");

        assertFalse(JavaRuntimeService.undoesFixes(env(tmp, system, "25.0.4", false), managed));
        assertFalse(JavaRuntimeService.undoesFixes(env(tmp, system, "25.0.5", false), managed));
        assertTrue(JavaRuntimeService.undoesFixes(env(tmp, system, "25.0.5.1", false), managed));
        assertTrue(JavaRuntimeService.undoesFixes(env(tmp, system, "25.0.6", false), managed));
        assertFalse(JavaRuntimeService.undoesFixes(env(tmp, system, "27.0.1", false), managed));
        assertFalse(JavaRuntimeService.undoesFixes(env(tmp, system, "24.0.2", false), managed));
    }

    @Test
    void aSwitchToAnOlderZuluBuildOfTheHostsJavaVersionUndoesFixesAndIsRefusedByBuild() throws IOException {
        var app = install();
        var host = env(app, Files.createDirectories(tmp.resolve("system")), "25.0.5", "Zulu25.38+107-CA");
        var older = release("25.0.5", "25.38.105");
        var temurin = new Release("25.0.5", "https://github.com/adoptium/temurin25-binaries/releases/download/jre.tar.gz",
                hash("C3"), "jre.tar.gz", null, null, Vendor.TEMURIN, null);

        assertTrue(JavaRuntimeService.undoesFixes(host, older));
        assertFalse(JavaRuntimeService.undoesFixes(host, release("25.0.5", "25.38.107")));
        assertFalse(JavaRuntimeService.undoesFixes(host, release("25.0.5", "25.38.108")));
        assertFalse(JavaRuntimeService.undoesFixes(host, release("25.0.5.1", "25.38.201")));
        assertFalse(JavaRuntimeService.undoesFixes(host, temurin));
        assertRefused("Zulu 25.38.105 is older than the Zulu 25.38.107 JClaw runs on, so switching to it would undo fixes.",
                host, older, null, false);
        assertEquals(temurin, JavaRuntimeService.stageable(host, temurin, null, false));
    }

    @Test
    void theSwitchInstallsTheManagedMajorFromTheVendorAskedForWhateverMajorTheHostRuns() throws IOException {
        var asked = new ArrayList<String>();
        var name = "zulu25.38.107-ca-jre25.0.5-linux_x64.tar.gz";
        var adoptium = Files.readString(Play.applicationPath.toPath().resolve("test/adoptium-catalog-jre25-linux-x64.json"));
        Interceptor catalogs = chain -> {
            var url = chain.request().url();
            asked.add(url.toString());
            return "api.azul.com".equals(url.host())
                    ? answer(chain.request(), 200, "[" + entry(name, "[25,0,5]", "[25,38,107,0]", "D4") + "]")
                    : answer(chain.request(), 200, adoptium);
        };
        var client = new OkHttpClient.Builder().addInterceptor(catalogs).build();
        var host27 = new Environment(tmp.resolve("jclaw"), javaHome("host27", "default"), "27.0.1", "Eclipse Adoptium",
                "Linux", "amd64", false);

        assertEquals(new Answer(new Release("25.0.5", "https://cdn.azul.com/zulu/bin/" + name, hash("D4"), name, null,
                        "25.38.107"), null),
                HttpFactories.callWith(client, () -> JavaRuntimeService.managed(host27, Vendor.ZULU, true)));
        assertEquals("25.0.5.1", HttpFactories.callWith(client,
                () -> JavaRuntimeService.managed(host27, Vendor.TEMURIN, true)).release().version());
        assertEquals(List.of(JavaRuntimeService.catalogUrl(25, "linux", "x64"),
                "https://api.adoptium.net/v3/assets/latest/25/hotspot?architecture=x64&image_type=jre&os=linux&vendor=eclipse"),
                asked);
    }

    @Test
    void theInstallersAndTheStartInstallTheMajorTheSwitchAsksFor() throws IOException {
        var repo = Path.of(Play.applicationPath.getAbsolutePath());
        var expected = String.valueOf(JavaRuntimeService.MANAGED_MAJOR);
        assertEquals(expected, first(repo.resolve("install.sh"), "(?m)^MIN_JAVA=(\\d+)$"));
        assertEquals(expected, first(repo.resolve("install.ps1"), "(?m)^\\$MinJava\\s*=\\s*(\\d+)\\s*$"));
        assertEquals(expected, first(repo.resolve("jclaw.sh"), "(?m)^JRE_MAJOR=(\\d+)$"));
    }

    @Test
    void aBuildIsOfferedOnlyWhenItIsLaterThanTheRunningOne() throws IOException {
        var app = install();
        var builtIn = Files.createDirectories(tmp.resolve("jclaw/jre/Home"));
        var running = env(app, builtIn, "25.0.5", "Zulu25.38+105-CA");

        assertRefused("Java 25.0.5 is up to date.", running, release("25.0.5", "25.38.104"), null, false);
        assertRefused("Java 25.0.5 is up to date.", running, release("25.0.5", "25.38.105"), null, false);
        var respin = release("25.0.5", "25.38.106");
        assertEquals(respin, JavaRuntimeService.stageable(running, respin, null, false));
        // The Java version decides first, whichever build number is higher.
        var patch = release("25.0.6", "25.36.1");
        assertEquals(patch, JavaRuntimeService.stageable(running, patch, null, false));
        assertRefused("Java 25.0.5 is up to date.", running, release("25.0.4.1", "25.40.9"), null, false);
        // With either build unknown, only the Java versions compare.
        assertRefused("Java 25.0.5 is up to date.", running, release("25.0.5"), null, false);
        assertRefused("Java 25.0.5 is up to date.", env(app, builtIn, "25.0.5", "Temurin-25.0.5+8"), respin, null, false);
        assertRefused("Java 25.0.5 is up to date.", env(app, builtIn, "25.0.5", false), respin, null, false);
    }

    @Test
    void aZuluRespinThatKeepsTheJavaVersionIsOfferedAndStagedWithItsBuild() throws Exception {
        // Azul's out-of-cycle fix: 25.38.107 and the 25.38.105 it replaces both report Java 25.0.5.
        var app = install();
        var env = env(app, zuluHome("jclaw/jre/zulu25/Contents/Home", "25.0.5", "Zulu25.38+105-CA"), "25.0.5", false);
        var bytes = "Zulu 25.38.107".getBytes(StandardCharsets.UTF_8);
        var payload = "[" + entry("zulu25.38.105-ca-jre25.0.5-macosx_aarch64.tar.gz", "[25,0,5]", "[25,38,105,0]", "A1")
                + "," + entry(ARCHIVE, "[25,0,5]", "[25,38,107,0]", sha(bytes)) + "]";
        Interceptor azul = chain -> "api.azul.com".equals(chain.request().url().host())
                ? answer(chain.request(), 200, payload)
                : ok(chain.request(), ResponseBody.create(bytes, null));
        var client = new OkHttpClient.Builder().addInterceptor(azul).build();
        var latest = latestFrom(client, env);

        assertEquals(ARCHIVE, JavaRuntimeService.stageable(env, latest, null, false).archive());

        var progress = new Download();
        JavaRuntimeService.requestStage(env, latest, progress, (r, data, p) -> stage(client, r, data, p));
        awaitDownloadEnded(progress);
        assertNull(progress.lastError());
        assertEquals("version=25.0.5\nsha256=" + sha(bytes) + "\narchive=" + ARCHIVE + "\nbuild=25.38.107\nvendor=Zulu\n",
                Files.readString(app.resolve("data/jre.staged/manifest")));
        assertEquals(new JavaRuntimeService.Staged("25.0.5", sha(bytes), ARCHIVE, "25.38.107", Vendor.ZULU),
                JavaRuntimeService.staged(app.resolve("data")));
    }

    @Test
    void anInstallThatIsNotWritableIsRefusedBeforeAnythingIsWritten() throws IOException {
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")), "root writes past any permission");
        var app = Files.createDirectories(tmp.resolve("read-only"));
        var env = env(app, Files.createDirectories(app.resolve("jre/Home")), "25.0.4", false);
        Files.setPosixFilePermissions(app, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertRefused(app + " is not writable, so a new Java cannot be installed at " + app.resolve("jre") + ".",
                    env, release("25.0.5"), null, false);
            assertRefused(app + " is not writable, so a new Java cannot be installed at " + app.resolve("jre") + ".",
                    env(app, tmp.resolve("system"), "25.0.3", false), release("25.0.5"), null, false);
        } finally {
            Files.setPosixFilePermissions(app, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    // --- The cached check ---

    @Test
    void theCheckIsCachedForAnHourAndAFailedOneForFiveMinutesKeepingTheLastGoodAnswer() {
        var lookup = new JavaRuntimeService.Lookup();
        var calls = new AtomicInteger();
        var up = new AtomicReference<>(release("25.0.5"));
        JavaRuntimeService.Catalog catalog = () -> {
            calls.incrementAndGet();
            var r = up.get();
            if (r == null) throw new IOException("Azul is down");
            return r;
        };
        var start = Instant.parse("2026-10-25T09:00:00Z");

        var never = new JavaRuntimeService.Lookup();
        var tries = new AtomicInteger();
        JavaRuntimeService.Catalog unreachable = () -> {
            tries.incrementAndGet();
            throw new IOException("never reached Azul");
        };
        var couldNot = new Answer(null, "Couldn't check Azul's catalog for a newer Java.");
        assertEquals(couldNot, at(start, () -> never.answer(false, unreachable)));
        assertEquals(couldNot, at(start.plusSeconds(299), () -> never.answer(false, unreachable)));
        assertEquals(1, tries.get());
        assertEquals(couldNot, at(start.plusSeconds(300), () -> never.answer(false, unreachable)));
        assertEquals(2, tries.get());

        assertEquals("25.0.5", at(start, () -> lookup.latest(false, catalog)).version());
        assertEquals("25.0.5", at(start.plusSeconds(3599), () -> lookup.latest(false, catalog)).version());
        assertEquals(1, calls.get());

        up.set(null);
        assertEquals("25.0.5", at(start.plusSeconds(3600), () -> lookup.latest(false, catalog)).version());
        assertEquals("25.0.5", at(start.plusSeconds(3899), () -> lookup.latest(false, catalog)).version());
        assertEquals(2, calls.get());
        assertEquals("25.0.5", at(start.plusSeconds(3900), () -> lookup.latest(false, catalog)).version());
        assertEquals("25.0.5", at(start.plusSeconds(3901), () -> lookup.latest(true, catalog)).version());
        assertEquals(4, calls.get());

        up.set(release("25.0.6"));
        assertEquals("25.0.6", at(start.plusSeconds(3902), () -> lookup.latest(true, catalog)).version());
        assertEquals(5, calls.get());
    }

    // --- The download ---

    @Test
    void aVerifiedDownloadIsStagedWithItsManifestWrittenLast() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        // A staging a stopped JVM left half-written is replaced, not trusted.
        Files.createDirectories(home.resolve("jre.staged"));
        Files.writeString(home.resolve("jre.staged/" + ARCHIVE + ".part"), "half");
        var bytes = "a Zulu JRE".getBytes(StandardCharsets.UTF_8);
        var progress = new Download();
        progress.begin();

        var staged = stage(serving(bytes), new Release("25.0.5", URL, sha(bytes), ARCHIVE), home, progress);

        assertEquals(new JavaRuntimeService.Staged("25.0.5", sha(bytes), ARCHIVE, null, Vendor.ZULU), staged);
        assertEquals(staged, JavaRuntimeService.staged(home));
        assertEquals("version=25.0.5\nsha256=" + sha(bytes) + "\narchive=" + ARCHIVE + "\nvendor=Zulu\n",
                Files.readString(home.resolve("jre.staged/manifest")));
        assertEquals(List.of("manifest", ARCHIVE), listing(home.resolve("jre.staged")));
        assertEquals("a Zulu JRE", Files.readString(home.resolve("jre.staged/" + ARCHIVE)));
        assertEquals(100, progress.currentPercent());
    }

    @Test
    void theDownloadOutlastsTheClientsSixtySecondCallTimeout() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        var bytes = "a Zulu JRE".getBytes(StandardCharsets.UTF_8);
        var timeout = new AtomicLong();
        Interceptor canned = chain -> {
            timeout.set(chain.call().timeout().timeoutNanos());
            return ok(chain.request(), ResponseBody.create(bytes, null));
        };
        // general()'s call timeout, which spans the whole body: ~60 MB in 60 s needs 8 Mbit/s.
        var client = new OkHttpClient.Builder().callTimeout(Duration.ofSeconds(60)).addInterceptor(canned).build();

        stage(client, new Release("25.0.5", URL, sha(bytes), ARCHIVE), home, new Download());

        assertEquals(TimeUnit.MINUTES.toNanos(30), timeout.get());
    }

    // The daily job downloads on a virtual thread, and Azul's CDN answered it over HTTP/2 on TLS when one hung (JF-563).
    @Test
    void anHttp2DownloadOverTlsWhoseServerStallsMidBodyEndsAtTheReadTimeoutAndStagesNothing() throws Exception {
        assertEquals("h2 SocketTimeoutException: timeout", stalledDownload(Protocol.HTTP_2, SocketEffect.Stall.INSTANCE));
    }

    // OkHttp reports a drop as CANCEL if it reads the clean end first, else as the TCP reset its read or write hit.
    @Test
    void anHttp2DownloadOverTlsWhoseConnectionDropsMidBodyEndsAndStagesNothing() throws Exception {
        var ended = stalledDownload(Protocol.HTTP_2, new SocketEffect.CloseSocket());
        assertTrue(Set.of("h2 StreamResetException: stream was reset: CANCEL", "h2 SocketException: Connection reset",
                "h2 SocketException: Connection or outbound has been closed").contains(ended), ended);
    }

    @Test
    void anHttp2DownloadWhoseServerStallsMidBodyEndsAtTheReadTimeoutAndStagesNothing() throws Exception {
        assertEquals("h2_prior_knowledge SocketTimeoutException: timeout",
                stalledDownload(Protocol.H2_PRIOR_KNOWLEDGE, SocketEffect.Stall.INSTANCE));
    }

    @Test
    void anHttp2DownloadWhoseConnectionDropsMidBodyEndsAndStagesNothing() throws Exception {
        var ended = stalledDownload(Protocol.H2_PRIOR_KNOWLEDGE, new SocketEffect.CloseSocket());
        assertTrue(Set.of("h2_prior_knowledge StreamResetException: stream was reset: CANCEL",
                "h2_prior_knowledge SocketException: Connection reset", "h2_prior_knowledge SocketException: Broken pipe")
                .contains(ended), ended);
    }

    // OkHttp 5 puts an HTTP/1.1 read timeout on the socket (the JDK's "Read timed out") and on Okio's source ("timeout")
    // alike, so whichever fires first names it (RealConnection.kt). HTTP/2 sets soTimeout to 0, which is why its stall
    // cases pin one message.
    @Test
    void anHttp1DownloadWhoseServerStallsMidBodyEndsAtTheReadTimeoutAndStagesNothing() throws Exception {
        var ended = stalledDownload(Protocol.HTTP_1_1, SocketEffect.Stall.INSTANCE);
        assertTrue(Set.of("http/1.1 SocketTimeoutException: timeout", "http/1.1 SocketTimeoutException: Read timed out")
                .contains(ended), ended);
    }

    @Test
    void aDownloadThatFailsItsChecksumStagesNothing() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        var bytes = "a Zulu JRE".getBytes(StandardCharsets.UTF_8);
        var wrong = sha("another".getBytes(StandardCharsets.UTF_8));

        var e = assertThrows(IOException.class,
                () -> stage(serving(bytes), new Release("25.0.5", URL, wrong, ARCHIVE), home, new Download()));
        assertEquals("checksum mismatch: Azul's catalog gives " + wrong + ", the download is " + sha(bytes), e.getMessage());
        assertFalse(Files.exists(home.resolve("jre.staged")));
        assertNull(JavaRuntimeService.staged(home));
    }

    @Test
    void anArchiveOverTheCapIsRefusedAndOneAtTheCapIsRead() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        var bytes = "a Zulu JRE".getBytes(StandardCharsets.UTF_8);
        long cap = 200L * 1024 * 1024;

        var over = assertThrows(IOException.class,
                () -> stage(declaring(cap + 1, bytes), new Release("25.0.5", URL, sha(bytes), ARCHIVE), home, new Download()));
        assertEquals("refusing a " + (cap + 1) + "-byte archive, over the " + cap + "-byte cap", over.getMessage());
        assertFalse(Files.exists(home.resolve("jre.staged")));

        var at = stage(declaring(cap, bytes), new Release("25.0.5", URL, sha(bytes), ARCHIVE), home, new Download());
        assertEquals(new JavaRuntimeService.Staged("25.0.5", sha(bytes), ARCHIVE, null, Vendor.ZULU), at);
    }

    @Test
    void onlyHttpsFromAzulsCdnIsEverFetched() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        var bytes = "a Zulu JRE".getBytes(StandardCharsets.UTF_8);
        var requests = new AtomicInteger();
        var client = counting(requests, bytes);

        for (var url : List.of("https://cdn.example.com/zulu/bin/" + ARCHIVE, "http://cdn.azul.com/zulu/bin/" + ARCHIVE,
                "https://cdn.azul.com.example.net/" + ARCHIVE)) {
            var e = assertThrows(IOException.class,
                    () -> stage(client, new Release("25.0.5", url, sha(bytes), ARCHIVE), home, new Download()));
            assertEquals("refusing " + url + ": Java is only downloaded over HTTPS from cdn.azul.com", e.getMessage());
        }
        assertEquals(0, requests.get());
        assertFalse(Files.exists(home.resolve("jre.staged")));

        var redirected = assertThrows(IOException.class,
                () -> stage(landingOn("https://downloads.example.org/" + ARCHIVE, bytes),
                        new Release("25.0.5", URL, sha(bytes), ARCHIVE), home, new Download()));
        assertEquals("refusing a redirect to downloads.example.org: Java is only downloaded from cdn.azul.com",
                redirected.getMessage());
        assertFalse(Files.exists(home.resolve("jre.staged")));
    }

    @Test
    void temurinIsFetchedOnlyFromAdoptiumsGitHubReleasesAndTheAssetHostTheyRedirectTo() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        var bytes = "a Temurin JRE".getBytes(StandardCharsets.UTF_8);
        var release = temurin("25.0.5.1");
        var good = new Release(release.version(), release.url(), sha(bytes), release.archive(), null, null,
                Vendor.TEMURIN, null);
        var requests = new AtomicInteger();

        for (var url : List.of("https://github.com/someone/temurin25-binaries/releases/download/x/" + good.archive(),
                "http://github.com/adoptium/temurin25-binaries/" + good.archive(),
                "https://release-assets.githubusercontent.com/github-production-release-asset/1/2",
                "https://cdn.azul.com/zulu/bin/" + good.archive())) {
            var e = assertThrows(IOException.class, () -> stage(counting(requests, bytes),
                    new Release(good.version(), url, good.sha256(), good.archive(), null, null, Vendor.TEMURIN, null),
                    home, new Download()));
            assertEquals("refusing " + url + ": Java is only downloaded over HTTPS from github.com/adoptium", e.getMessage());
        }
        assertEquals(0, requests.get());

        for (var landed : List.of("https://objects.githubusercontent.com/x", "https://github.com/someone/x",
                "https://cdn.azul.com/zulu/bin/" + good.archive())) {
            var e = assertThrows(IOException.class, () -> stage(landingOn(landed, bytes), good, home, new Download()));
            assertEquals("refusing a redirect to " + HttpUrl.get(landed).host() + ": Java is only downloaded from "
                    + "github.com/adoptium or release-assets.githubusercontent.com", e.getMessage());
            assertFalse(Files.exists(home.resolve("jre.staged")));
        }

        var wrong = sha("another".getBytes(StandardCharsets.UTF_8));
        var mismatch = assertThrows(IOException.class, () -> stage(serving(bytes), new Release(good.version(), good.url(),
                wrong, good.archive(), null, null, Vendor.TEMURIN, null), home, new Download()));
        assertEquals("checksum mismatch: Adoptium's catalog gives " + wrong + ", the download is " + sha(bytes),
                mismatch.getMessage());
        var noHash = assertThrows(IOException.class, () -> stage(serving(bytes), new Release(good.version(), good.url(),
                null, good.archive(), null, null, Vendor.TEMURIN, null), home, new Download()));
        assertEquals("Adoptium's catalog gave no SHA-256 for " + good.archive(), noHash.getMessage());
        assertFalse(Files.exists(home.resolve("jre.staged")));

        // Where GitHub sends every Adoptium binary, measured 2026-11-20.
        var staged = stage(landingOn("https://release-assets.githubusercontent.com/github-production-release-asset/"
                + "901810329/59ebb207", bytes), good, home, new Download());
        assertEquals(new JavaRuntimeService.Staged("25.0.5.1", sha(bytes), good.archive(), null, Vendor.TEMURIN), staged);
        assertEquals("version=25.0.5.1\nsha256=" + sha(bytes) + "\narchive=" + good.archive() + "\nvendor=Temurin\n",
                Files.readString(home.resolve("jre.staged/manifest")));
        assertEquals(staged, JavaRuntimeService.staged(home));
    }

    @Test
    void acrossVendorsOnlyTheJavaVersionsCompare() throws IOException {
        assertEquals(1, Integer.signum(JavaRuntimeService.compareBuilds(Vendor.ZULU, "25.0.5", "25.38.107",
                Vendor.ZULU, "25.0.5", "25.38.105")));
        assertEquals(0, JavaRuntimeService.compareBuilds(Vendor.ZULU, "25.0.5", "25.38.107",
                Vendor.TEMURIN, "25.0.5", "25.38.105"));
        assertEquals(0, JavaRuntimeService.compareBuilds(null, "25.0.5", "25.38.107", null, "25.0.5", "25.38.105"));
        assertEquals(1, Integer.signum(JavaRuntimeService.compareBuilds(Vendor.TEMURIN, "25.0.5.1", null,
                Vendor.ZULU, "25.0.5", "25.38.107")));

        var app = install();
        var zulu = env(app, Files.createDirectories(tmp.resolve("jclaw/jre/Home")), "25.0.5", "Zulu25.38+105-CA");
        var numbered = new Release("25.0.5", URL, hash("C3"), ARCHIVE, null, "25.38.107", Vendor.TEMURIN, null);
        assertFalse(JavaRuntimeService.isNewer(numbered, zulu), "another vendor's build number orders nothing");
        assertTrue(JavaRuntimeService.isNewer(release("25.0.5", "25.38.107"), zulu));
    }

    @Test
    void aReleaseWithNoHashOrAStrangeNameIsNeverFetched() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        var bytes = "a Zulu JRE".getBytes(StandardCharsets.UTF_8);
        var requests = new AtomicInteger();
        var client = counting(requests, bytes);

        var noHash = assertThrows(IOException.class,
                () -> stage(client, new Release("25.0.5", URL, null, ARCHIVE), home, new Download()));
        assertEquals("Azul's catalog gave no SHA-256 for " + ARCHIVE, noHash.getMessage());
        var climbing = assertThrows(IOException.class,
                () -> stage(client, new Release("25.0.5", URL, sha(bytes), "../jre/x.tar.gz"), home, new Download()));
        assertEquals("refusing an archive named ../jre/x.tar.gz", climbing.getMessage());
        var injected = assertThrows(IOException.class,
                () -> stage(client, new Release("25.0.5", URL, sha(bytes), ARCHIVE, null, "25.38.107\nversion=26"), home, new Download()));
        assertEquals("refusing a build numbered 25.38.107\nversion=26", injected.getMessage());
        assertEquals(0, requests.get());
    }

    // --- What is on disk ---

    @Test
    void aStagingIsReadyOnlyWithAWholeManifestAndItsArchive() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        var dir = Files.createDirectories(home.resolve("jre.staged"));
        assertNull(JavaRuntimeService.staged(home));

        Files.writeString(dir.resolve("manifest"), "version=25.0.5\nsha256=" + hash("C3") + "\narchive=" + ARCHIVE + "\n");
        assertNull(JavaRuntimeService.staged(home), "the manifest names an archive that is not there");

        Files.writeString(dir.resolve(ARCHIVE), "bytes");
        assertEquals(new JavaRuntimeService.Staged("25.0.5", hash("C3"), ARCHIVE), JavaRuntimeService.staged(home));

        Files.writeString(dir.resolve("manifest"), "version=25.0.5\nsha256=nothex\narchive=" + ARCHIVE + "\n");
        assertNull(JavaRuntimeService.staged(home));

        Files.writeString(dir.resolve("manifest"), "version=25.0.5\nsha256=" + hash("C3") + "\narchive=" + ARCHIVE + "\nbuild=25.38.107\n");
        assertEquals(new JavaRuntimeService.Staged("25.0.5", hash("C3"), ARCHIVE, "25.38.107"), JavaRuntimeService.staged(home));
        Files.writeString(dir.resolve("manifest"), "version=25.0.5\nsha256=" + hash("C3") + "\narchive=" + ARCHIVE + "\nbuild=25.38-1\n");
        assertNull(JavaRuntimeService.staged(home));

        Files.writeString(dir.resolve("manifest"), "version=25.0.5\nsha256=" + hash("C3") + "\narchive=" + ARCHIVE + "\nvendor=Temurin\n");
        assertEquals(new JavaRuntimeService.Staged("25.0.5", hash("C3"), ARCHIVE, null, Vendor.TEMURIN), JavaRuntimeService.staged(home));
        // jclaw.sh takes the two names exactly as written, so the panel does too.
        for (var vendor : List.of("temurin", "Corretto", "")) {
            Files.writeString(dir.resolve("manifest"), "version=25.0.5\nsha256=" + hash("C3") + "\narchive=" + ARCHIVE
                    + "\nvendor=" + vendor + "\n");
            assertNull(JavaRuntimeService.staged(home), vendor);
        }
    }

    @Test
    void aVersionOfThousandsOfPartsIsReadWithoutOverflowingTheStack() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        var dir = Files.createDirectories(home.resolve("jre.staged"));
        var version = "25" + ".0".repeat(100_000);
        Files.writeString(dir.resolve(ARCHIVE), "bytes");
        Files.writeString(dir.resolve("manifest"), "version=" + version + "\nsha256=" + hash("C3") + "\narchive=" + ARCHIVE + "\n");

        assertEquals(new JavaRuntimeService.Staged(version, hash("C3"), ARCHIVE), JavaRuntimeService.staged(home));
    }

    @Test
    void theLastStartIsTheStatusFilesFirstLine() throws IOException {
        var app = install();
        assertNull(JavaRuntimeService.lastStart(app));
        Files.createDirectories(app.resolve("data"));
        Files.writeString(app.resolve("data/java-runtime.status"), "\nupgraded 25.0.4 → 25.0.5\n");
        assertEquals("upgraded 25.0.4 → 25.0.5", JavaRuntimeService.lastStart(app).line());
    }

    // --- The record of a start ---

    @Test
    void aStartIsRecordedInTheInstallsDataOnceAndInNoSourceCheckout() throws IOException {
        var app = install();
        for (int i = 0; i < 2; i++) {
            JavaRuntimeService.recordStart(app);
            assertEquals("", Files.readString(app.resolve("data/java-runtime.started")));
        }

        for (var sign : List.of("app", ".git")) {
            var checkout = Files.createDirectories(tmp.resolve("checkout-" + sign));
            Files.createDirectories(checkout.resolve(sign));
            JavaRuntimeService.recordStart(checkout);
            assertFalse(Files.exists(checkout.resolve("data")), sign);
        }
    }

    @Test
    void aStartThatCannotBeRecordedSaysSoAndGoesOn() throws IOException {
        var app = install();
        Files.writeString(app.resolve("data"), "not a folder");

        var logged = EventLogger.captureForTest(() -> JavaRuntimeService.recordStart(app));

        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().message().startsWith("Could not write " + app.resolve("data/java-runtime.started") + ": "),
                logged.toString());
        assertEquals("not a folder", Files.readString(app.resolve("data")));
    }

    // --- Cancel ---

    @Test
    void cancelRemovesAReadyStagingAndRefusesWhileADownloadRuns() throws IOException {
        var home = Files.createDirectories(tmp.resolve("home"));
        assertFalse(JavaRuntimeService.cancel(home, new Download()));

        var dir = Files.createDirectories(home.resolve("jre.staged"));
        Files.writeString(dir.resolve(ARCHIVE + ".part"), "half");
        assertFalse(JavaRuntimeService.cancel(home, new Download()), "a download with no manifest is not waiting");

        Files.writeString(dir.resolve(ARCHIVE), "bytes");
        Files.writeString(dir.resolve("manifest"), "version=25.0.5\nsha256=" + hash("C3") + "\narchive=" + ARCHIVE + "\n");
        var running = new Download();
        running.begin();
        var e = assertThrows(IllegalStateException.class, () -> JavaRuntimeService.cancel(home, running));
        assertEquals("A newer Java is still downloading; cancel it once the download has finished.", e.getMessage());
        assertTrue(Files.exists(dir.resolve("manifest")));

        assertTrue(JavaRuntimeService.cancel(home, new Download()));
        assertFalse(Files.exists(dir));
    }

    // --- Requesting a download ---

    @Test
    void aRequestedDownloadRunsOffTheCallerAndASecondIsRefusedMeanwhile() throws Exception {
        var app = install();
        var env = env(app, Files.createDirectories(tmp.resolve("jclaw/jre/Home")), "25.0.4", false);
        var progress = new Download();
        var release = new CountDownLatch(1);
        var staging = new AtomicReference<Path>();

        var started = JavaRuntimeService.requestStage(env, release("25.0.5"), progress, (_, data, p) -> {
            staging.set(data);
            p.percent(40);
            awaitQuietly(release);
            throw new IOException("the network went away");
        });

        assertEquals("25.0.5", started.version());
        assertTrue(progress.active(), "the request reads as in flight before the download thread runs");
        var newer = release("25.0.5");
        var again = assertThrows(IllegalStateException.class,
                () -> JavaRuntimeService.requestStage(env, newer, progress, (_, _, _) -> { }));
        assertEquals("A newer Java is already downloading.", again.getMessage());

        release.countDown();
        awaitDownloadEnded(progress);
        assertEquals(app.resolve("data"), staging.get(), "where no agent's command reaches it");
        assertNull(progress.currentPercent());
        assertEquals("Java 25.0.5 could not be downloaded: the network went away", progress.lastError());
    }

    @Test
    void aDownloadStagedInTheCallersThreadIsReadyWhenItReturns() throws IOException {
        var app = install();
        var env = env(app, Files.createDirectories(tmp.resolve("jclaw/jre/Home")), "25.0.4", false);
        var progress = new Download();
        var thread = new AtomicReference<Thread>();

        var staged = JavaRuntimeService.stageNow(env, release("25.0.5"), progress, (_, _, p) -> {
            thread.set(Thread.currentThread());
            p.percent(100);
        });

        assertEquals("25.0.5", staged.version());
        assertEquals(Thread.currentThread(), thread.get());
        assertFalse(progress.active());
        assertNull(progress.currentPercent());
        assertNull(progress.lastError());
    }

    @Test
    void aDownloadInTheCallersThreadIsRefusedAsTheButtonsIsAndAFailureIsThrownButNotKeptForThePanel()
            throws IOException {
        var app = install();
        var env = env(app, Files.createDirectories(tmp.resolve("jclaw/jre/Home")), "25.0.4", false);
        var calls = new AtomicInteger();
        JavaRuntimeService.Stager counting = (_, _, _) -> calls.incrementAndGet();

        var running = new Download();
        running.begin();
        var newer = release("25.0.5");
        var busy = assertThrows(IllegalStateException.class,
                () -> JavaRuntimeService.stageNow(env, newer, running, counting));
        assertEquals("A newer Java is already downloading.", busy.getMessage());
        var same = release("25.0.4");
        var idle = new Download();
        var current = assertThrows(IllegalStateException.class,
                () -> JavaRuntimeService.stageNow(env, same, idle, counting));
        assertEquals("Java 25.0.4 is up to date.", current.getMessage());
        assertEquals(0, calls.get());

        var progress = new Download();
        var failed = assertThrows(IOException.class, () -> JavaRuntimeService.stageNow(env, release("25.0.5"), progress,
                (_, _, _) -> {
                    throw new IOException("the network went away");
                }));
        assertEquals("the network went away", failed.getMessage());
        assertFalse(progress.active());
        // The daily check records its own failure, which the panel shows on a line of its own.
        assertNull(progress.lastError());
    }

    // --- helpers ---

    private static void assertRefused(String why, Environment env, Release latest, JavaRuntimeService.Staged staged,
                                      boolean downloading) {
        var e = assertThrows(IllegalStateException.class,
                () -> JavaRuntimeService.stageable(env, latest, staged, downloading));
        assertEquals(why, e.getMessage());
    }

    private Path install() throws IOException {
        var app = tmp.resolve("jclaw");
        Files.createDirectories(app.resolve("conf"));
        return app;
    }

    /** {@code data/java-runtime.unrunnable} as install.sh and jclaw.sh write it. */
    private static void unrunnable(Path app, String lines) throws IOException {
        Files.createDirectories(app.resolve("data"));
        Files.writeString(app.resolve("data/java-runtime.unrunnable"), lines);
    }

    private static String first(Path file, String regex) throws IOException {
        var m = Pattern.compile(regex).matcher(Files.readString(file));
        assertTrue(m.find(), file + " no longer matches " + regex);
        return m.group(1);
    }

    /** A source checkout, known by its {@code app/}. */
    private Path checkout() throws IOException {
        var app = tmp.resolve("checkout");
        Files.createDirectories(app.resolve("app"));
        return app;
    }

    private static Environment env(Path app, Path javaHome, String version, boolean container) {
        return new Environment(app, javaHome, version, "Azul Systems, Inc.", "Mac OS X", "aarch64", container);
    }

    /** install.ps1's WSL route: the distro's Java, running the install from a Windows drive. */
    private static Environment wsl(Path app, Path javaHome) {
        return new Environment(app, javaHome, "25.0.3", "Ubuntu", "Linux", "amd64", false, true);
    }

    private static Environment env(Path app, Path javaHome, String version, String vendorVersion) {
        return new Environment(app, javaHome, version, "Azul Systems, Inc.", vendorVersion, "Mac OS X", "aarch64", false);
    }

    private Path javaHome(String name, String libc) throws IOException {
        var home = Files.createDirectories(tmp.resolve(name));
        Files.writeString(home.resolve("release"), "JAVA_VERSION=\"25.0.4\"\nLIBC=\"" + libc + "\"\n");
        return home;
    }

    /** A runtime whose release file names its build in {@code IMPLEMENTOR_VERSION}, as Zulu 11 and later write it. */
    private Path zuluHome(String path, String version, String implementorVersion) throws IOException {
        var home = Files.createDirectories(tmp.resolve(path));
        Files.writeString(home.resolve("release"), "IMPLEMENTOR=\"Azul Systems, Inc.\"\nIMPLEMENTOR_VERSION=\""
                + implementorVersion + "\"\nJAVA_VERSION=\"" + version + "\"\n");
        return home;
    }

    private Environment linux(Path javaHome) {
        return new Environment(tmp.resolve("jclaw"), javaHome, "25.0.4", "Azul Systems, Inc.", "Linux", "amd64", false);
    }

    private static Release latestFrom(OkHttpClient client, Environment env) throws IOException {
        var failure = new AtomicReference<IOException>();
        var release = HttpFactories.callWith(client, () -> {
            try {
                return JavaRuntimeService.fetchLatest(env);
            } catch (IOException e) {
                failure.set(e);
                return null;
            }
        });
        if (failure.get() != null) throw failure.get();
        return release;
    }

    private static Release release(String version) {
        return new Release(version, URL, hash("C3"), ARCHIVE);
    }

    private static Release temurin(String version) {
        var name = "OpenJDK25U-jre_aarch64_mac_hotspot_" + version + "_2.tar.gz";
        return new Release(version, "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-" + version
                + "%2B2/" + name, hash("D4"), name, null, null, Vendor.TEMURIN, null);
    }

    private static Environment vendored(Path app, Path javaHome, String vendor) {
        return new Environment(app, javaHome, "25.0.5", vendor, "Mac OS X", "aarch64", false);
    }

    private static List<Switch> switches(OkHttpClient client, Environment env) {
        return HttpFactories.callWith(client, () -> JavaRuntimeService.switches(env, true));
    }

    /** One entry of Adoptium's {@code assets/latest} answer, shaped as its live payload is. */
    private static String temurinEntry(String releaseName, int major, int minor, int security, Integer patch, int build) {
        var name = "OpenJDK25U-jre_x64_linux_hotspot_" + major + "." + minor + "." + security
                + (patch != null && patch > 0 ? "." + patch : "") + "_" + build + ".tar.gz";
        return "{\"binary\":{\"architecture\":\"x64\",\"image_type\":\"jre\",\"jvm_impl\":\"hotspot\",\"os\":\"linux\","
                + "\"package\":{\"checksum\":\"" + hash("E5") + "\",\"link\":\"https://github.com/adoptium/temurin25-binaries/"
                + "releases/download/" + releaseName.replace("+", "%2B") + "/" + name + "\",\"name\":\"" + name + "\"}},"
                + "\"release_name\":\"" + releaseName + "\",\"version\":{\"build\":" + build + ",\"major\":" + major
                + ",\"minor\":" + minor + (patch == null ? "" : ",\"patch\":" + patch) + ",\"security\":" + security + "}}";
    }

    private static Release release(String version, String build) {
        return new Release(version, URL, hash("C3"), ARCHIVE, null, build);
    }

    private static <T> T at(Instant instant, Supplier<T> body) {
        return AppClock.callWith(Clock.fixed(instant, ZoneOffset.UTC), body::get);
    }

    private static String entry(String name, String version, String distro, String hashSeed) {
        return "{\"availability_type\":\"CA\",\"distro_version\":" + distro + ",\"download_url\":\"https://cdn.azul.com/zulu/bin/"
                + name + "\",\"java_version\":" + version + ",\"latest\":true,\"name\":\"" + name
                + "\",\"product\":\"zulu\",\"sha256_hash\":\"" + hash(hashSeed).toUpperCase() + "\"}";
    }

    /** A 64-hex-digit hash made by repeating a seed. */
    private static String hash(String seed) {
        return seed.toLowerCase().repeat(64 / seed.length());
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JavaRuntimeService.Staged stage(OkHttpClient client, Release release, Path home, Download progress)
            throws IOException {
        var failure = new AtomicReference<IOException>();
        var staged = HttpFactories.callWith(client, () -> {
            try {
                return JavaRuntimeService.download(release, home, progress);
            } catch (IOException e) {
                failure.set(e);
                return null;
            }
        });
        if (failure.get() != null) throw failure.get();
        return staged;
    }

    /**
     * A download on a virtual thread, as the daily job runs it, from a real socket that sends part of the archive
     * and then {@code effect}: the protocol it was served over, the exception's class and its message, once it has
     * checked the download read part of the body and left no {@code jre.staged/}. {@link Protocol#HTTP_2} is served
     * over TLS, where ALPN picks it. The call timeout stays at its 30 minutes, so a timeout here is the 1 s read
     * timeout, and a download still running after 30 s fails the test as the hang it would be.
     */
    private String stalledDownload(Protocol protocol, SocketEffect effect) throws Exception {
        var bytes = new byte[1024 * 1024];
        new Random(563).nextBytes(bytes);
        try (var server = new MockWebServer()) {
            var tls = protocol == Protocol.HTTP_2;
            var protocols = tls ? List.of(Protocol.HTTP_2, Protocol.HTTP_1_1) : List.of(protocol);
            var client = new OkHttpClient.Builder().protocols(protocols).readTimeout(Duration.ofSeconds(1));
            if (tls) {
                var keys = localhostKeys();
                server.useHttps(serving(keys).getSocketFactory());
                var trust = trusting(keys);
                var context = SSLContext.getInstance("TLS");
                context.init(null, new X509TrustManager[] {trust}, null);
                client.sslSocketFactory(context.getSocketFactory(), trust);
            }
            server.setProtocols(protocols);
            server.enqueue(new MockResponse.Builder().body(new Buffer().write(bytes)).onResponseBody(effect).build());
            server.start();
            var stub = HttpUrl.get((tls ? "https" : "http") + "://localhost:" + server.getPort() + "/zulu/bin/" + ARCHIVE);
            var served = new AtomicReference<Protocol>();
            // The response keeps the CDN request, so the download's landing check passes as it would there.
            client.addInterceptor(chain -> {
                var response = chain.proceed(chain.request().newBuilder().url(stub).build());
                served.set(response.protocol());
                return response.newBuilder().request(chain.request()).build();
            });
            var home = Files.createDirectories(tmp.resolve("home"));
            var progress = new Download();
            progress.begin();
            var thrown = new CompletableFuture<Throwable>();
            var downloader = client.build();
            Thread.ofVirtual().start(() -> {
                try {
                    stage(downloader, new Release("25.0.5", URL, sha(bytes), ARCHIVE), home, progress);
                    thrown.complete(null);
                } catch (Throwable t) {
                    thrown.complete(t);
                }
            });
            var t = thrown.get(30, TimeUnit.SECONDS);
            assertNotNull(t, "a download cut off mid-body was staged");
            var percent = progress.currentPercent();
            assertTrue(percent > 0 && percent < 100, "the stub sent " + percent + "% of the archive, not part of it");
            assertFalse(Files.exists(home.resolve("jre.staged")), "a failed download left jre.staged");
            return served.get() + " " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    /** A certificate for localhost from the JDK's keytool, as {@code McpRedirectSavedHeadersTest} makes one. */
    private KeyStore localhostKeys() throws Exception {
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Assumptions.assumeTrue(Files.isExecutable(keytool), "the test JVM has no keytool");
        var store = tmp.resolve("localhost.p12");
        var p = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "cdn", "-keyalg", "EC",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "changeit")
                .redirectErrorStream(true).start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(Duration.ofSeconds(60)) && p.exitValue() == 0, out);
        var keys = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        return keys;
    }

    private static SSLContext serving(KeyStore keys) throws Exception {
        var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, "changeit".toCharArray());
        var context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);
        return context;
    }

    /** Trusts exactly the certificate in {@code keys}. */
    private static X509TrustManager trusting(KeyStore keys) throws Exception {
        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("cdn", keys.getCertificate("cdn"));
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        return (X509TrustManager) factory.getTrustManagers()[0];
    }

    private static OkHttpClient serving(byte[] body) {
        return landingOn(null, body);
    }

    private static OkHttpClient counting(AtomicInteger requests, byte[] body) {
        Interceptor canned = chain -> {
            requests.incrementAndGet();
            return ok(chain.request(), ResponseBody.create(body, null));
        };
        return new OkHttpClient.Builder().addInterceptor(canned).build();
    }

    /** Answers as if the request had been redirected to {@code landed}, or as asked when it is null. */
    private static OkHttpClient landingOn(String landed, byte[] body) {
        Interceptor canned = chain -> {
            var request = landed == null ? chain.request() : chain.request().newBuilder().url(landed).build();
            return ok(request, ResponseBody.create(body, null));
        };
        return new OkHttpClient.Builder().addInterceptor(canned).build();
    }

    /** A body whose Content-Length header says {@code declared} while it carries {@code body}. */
    private static OkHttpClient declaring(long declared, byte[] body) {
        Interceptor canned = chain -> ok(chain.request(),
                ResponseBody.create(new Buffer().write(body), null, declared));
        return new OkHttpClient.Builder().addInterceptor(canned).build();
    }

    private static Response ok(Request request, ResponseBody body) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("canned")
                .body(body).build();
    }

    private static Response answer(Request request, int code, String body) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("canned")
                .body(ResponseBody.create(body, null)).build();
    }

    private static List<String> listing(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitDownloadEnded(Download progress) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertFalse(progress.active(), "the download is still in flight"));
    }
}
