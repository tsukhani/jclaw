import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.TailscaleFunnel;
import services.WireGuardAccess;
import utils.AppClock;
import utils.HttpFactories;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * The WireGuard card's settings, the one-public-address rule on {@code ConfigService}'s write and delete, the probe's
 * nonces, and the reachability check against a stub that answers and stubs that do not (JF-800).
 */
class WireGuardAccessTest extends UnitTest {

    private static final String URL = "https://jclaw.example.com";
    private static final String BAD_URL = "The WireGuard public base URL (wireguard.publicBaseUrl) must be an https "
            + "address with no path, query or fragment, such as https://jclaw.example.com.";
    private static final String WIREGUARD_WHILE_FUNNEL = "Tailscale Funnel is on. Turn it off before you turn "
            + "WireGuard on: JClaw uses one public address at a time.";
    private static final String FUNNEL_WHILE_WIREGUARD = "WireGuard is on. Turn it off before you turn Tailscale "
            + "Funnel on: JClaw uses one public address at a time.";
    private static final Instant T0 = Instant.parse("2026-12-07T10:00:00Z");

    @BeforeEach
    void startOff() {
        putBack();
    }

    @AfterEach
    void putBack() {
        ConfigService.delete(WireGuardAccess.CFG_ENABLED);
        ConfigService.delete(WireGuardAccess.CFG_PUBLIC_BASE_URL);
        ConfigService.delete(TailscaleFunnel.CFG_ENABLED);
        WireGuardAccess.resetForTest();
        WireGuardAccess.syncMarker(WireGuardAccess.markerFile(), false);
    }

    // ----- the public base URL -----

    @Test
    void anHttpsHostWithOrWithoutATrailingSlashOrAPortIsAccepted() {
        assertNull(ConfigService.rejectionFor(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL));
        assertNull(ConfigService.rejectionFor(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL + "/"));
        assertNull(ConfigService.rejectionFor(WireGuardAccess.CFG_PUBLIC_BASE_URL, "https://jclaw.example.com:8443"));
    }

    @Test
    void anythingButABareHttpsAddressIsRefused() {
        for (var value : List.of("http://jclaw.example.com", "https://jclaw.example.com/api",
                "https://jclaw.example.com/?a=1", "https://jclaw.example.com?", "https://jclaw.example.com#top",
                "https://user:pass@jclaw.example.com", "jclaw.example.com", "", "https://", "https://exa mple.com")) {
            assertEquals(BAD_URL, ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, value), value);
        }
        assertNull(ConfigService.get(WireGuardAccess.CFG_PUBLIC_BASE_URL));
    }

    @Test
    void theCloudMetadataAddressIsRefusedAtTheSave() {
        assertEquals("SSRF guard: host is a blocked IP literal: 169.254.169.254",
                ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, "https://169.254.169.254"));
    }

    @Test
    void theStoredUrlIsReadWithoutItsTrailingSlash() {
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL + "/"));
        assertEquals(URL, WireGuardAccess.publicBaseUrl());
    }

    // ----- the switch and the one-public-address rule -----

    @Test
    void theSwitchTakesOnlyTrueOrFalse() {
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
        assertEquals("wireguard.enabled must be 'true' or 'false'.",
                ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "yes"));
        assertFalse(WireGuardAccess.isEnabled());
    }

    @Test
    void wireGuardWithNoAddressStaysOff() {
        assertEquals("Set wireguard.publicBaseUrl before you turn WireGuard on.",
                ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        assertFalse(WireGuardAccess.isEnabled());
    }

    @Test
    void wireGuardCannotGoOnWhileFunnelIsOn() {
        ConfigService.set(TailscaleFunnel.CFG_ENABLED, "true");
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);

        assertEquals(WIREGUARD_WHILE_FUNNEL, ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        assertFalse(WireGuardAccess.isEnabled());
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "false"));
    }

    @Test
    void funnelCannotGoOnWhileWireGuardIsOn() {
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));

        assertEquals(FUNNEL_WHILE_WIREGUARD, ConfigService.setWithSideEffects(TailscaleFunnel.CFG_ENABLED, "true"));
        assertEquals(FUNNEL_WHILE_WIREGUARD, ConfigService.setWithSideEffects(TailscaleFunnel.CFG_ENABLED, "TRUE"));
        assertFalse(TailscaleFunnel.isFunnelEnabled());
        assertNull(ConfigService.setWithSideEffects(TailscaleFunnel.CFG_ENABLED, "false"));
    }

    @Test
    void deletingWireGuardsSwitchTurnsItOffAndLetsFunnelOn() {
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        assertTrue(Files.exists(WireGuardAccess.markerFile()));

        ConfigService.deleteWithSideEffects(WireGuardAccess.CFG_ENABLED);

        assertFalse(WireGuardAccess.isEnabled());
        assertFalse(Files.exists(WireGuardAccess.markerFile()), "jclaw.sh may reset a kept funnel again");
        assertNull(ConfigService.setWithSideEffects(TailscaleFunnel.CFG_ENABLED, "true"));
    }

    @Test
    void deletingFunnelsSwitchLetsWireGuardOn() {
        ConfigService.set(TailscaleFunnel.CFG_ENABLED, "true");
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
        assertEquals(WIREGUARD_WHILE_FUNNEL, ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));

        ConfigService.deleteWithSideEffects(TailscaleFunnel.CFG_ENABLED);

        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        assertTrue(WireGuardAccess.isEnabled());
    }

    @Test
    void theMarkerFollowsTheSwitch() {
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
        assertFalse(Files.exists(WireGuardAccess.markerFile()));

        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        assertTrue(Files.exists(WireGuardAccess.markerFile()));

        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "false"));
        assertFalse(Files.exists(WireGuardAccess.markerFile()));
    }

    // ----- the probe's nonces -----

    @Test
    void aNonceIsAnsweredOnceAndNothingElseIs() {
        var nonce = WireGuardAccess.mintNonce();
        assertNotNull(nonce);

        assertFalse(WireGuardAccess.consumeNonce("not-" + nonce));
        assertFalse(WireGuardAccess.consumeNonce(null));
        assertFalse(WireGuardAccess.consumeNonce(""));
        assertTrue(WireGuardAccess.consumeNonce(nonce));
        assertFalse(WireGuardAccess.consumeNonce(nonce));
    }

    @Test
    void aNonceIsAnsweredUntilItsThirtySecondsRunOut() {
        var kept = at(T0, WireGuardAccess::mintNonce);
        var lapsed = at(T0, WireGuardAccess::mintNonce);

        assertTrue(at(T0.plus(Duration.ofSeconds(30)).minusMillis(1), () -> WireGuardAccess.consumeNonce(kept)));
        assertFalse(at(T0.plus(Duration.ofSeconds(30)), () -> WireGuardAccess.consumeNonce(lapsed)));
    }

    @Test
    void sixteenNoncesMayBePendingAndASeventeenthWaitsForOneToGo() {
        var minted = IntStream.range(0, WireGuardAccess.MAX_PENDING_NONCES).mapToObj(_ -> WireGuardAccess.mintNonce())
                .toList();

        assertEquals(16, minted.stream().distinct().filter(Objects::nonNull).count());
        assertNull(WireGuardAccess.mintNonce());
        assertTrue(WireGuardAccess.consumeNonce(minted.getFirst()));
        assertNotNull(WireGuardAccess.mintNonce());
    }

    @Test
    void lapsedNoncesMakeRoomForNewOnes() {
        IntStream.range(0, WireGuardAccess.MAX_PENDING_NONCES).forEach(_ -> at(T0, WireGuardAccess::mintNonce));

        assertNull(at(T0.plusSeconds(29), WireGuardAccess::mintNonce));
        assertNotNull(at(T0.plusSeconds(30), WireGuardAccess::mintNonce));
    }

    // ----- the check -----

    @Test
    void aCheckSkippedByTheNonceLimitLeavesWhatTheCardShows() {
        switchOn();
        var answered = check(chain -> reply(chain, 200, chain.request().url().queryParameter("nonce")));
        var held = IntStream.range(0, WireGuardAccess.MAX_PENDING_NONCES).mapToObj(_ -> WireGuardAccess.mintNonce()).toList();

        var logged = EventLogger.captureForTest(() -> assertEquals(answered, check(_ -> {
            throw new AssertionError("the skipped check asked the address");
        })));
        held.forEach(WireGuardAccess::consumeNonce);

        assertEquals(answered, WireGuardAccess.lastCheck());
        assertEquals(List.of(), logged.stream().filter(e -> "wireguard".equals(e.category())).toList());
    }

    @Test
    void anAddressThatSendsTheNonceBackAnswers() {
        switchOn();
        var seen = new ArrayList<String>();

        var check = check(chain -> {
            var url = chain.request().url();
            seen.add(chain.request().method() + " " + url.scheme() + "://" + url.host() + url.encodedPath());
            return reply(chain, 200, url.queryParameter("nonce"));
        });

        assertEquals(List.of("GET https://jclaw.example.com/api/webhooks/reachability"), seen);
        assertEquals(WireGuardAccess.State.ANSWERING, check.state());
        assertNull(check.reason());
        assertEquals(check, WireGuardAccess.lastCheck());
    }

    @Test
    void aNonceIsNoLongerPendingOnceItsCheckEnds() {
        switchOn();
        var sent = new ArrayList<String>();

        check(chain -> {
            sent.add(chain.request().url().queryParameter("nonce"));
            return reply(chain, 404, "Not Found");
        });

        assertEquals(1, sent.size());
        assertFalse(WireGuardAccess.consumeNonce(sent.getFirst()));
    }

    @Test
    void aProxyThatDoesNotForwardThePathDoesNotAnswer() {
        switchOn();

        var check = check(chain -> reply(chain, 404, "Not Found"));

        assertEquals(WireGuardAccess.State.NOT_ANSWERING, check.state());
        assertEquals("The address answered HTTP 404. Check that the proxy forwards /api/webhooks/ to this JClaw.",
                check.reason());
    }

    @Test
    void anotherServerAnsweringTwoHundredDoesNotAnswer() {
        switchOn();

        var check = check(chain -> reply(chain, 200, "<html>Welcome to nginx</html>"));

        assertEquals("The address answered, but not as this JClaw. Check where the proxy forwards /api/webhooks/.",
                check.reason());
    }

    @Test
    void anAddressNothingListensOnDoesNotAnswer() {
        switchOn();

        var check = check(_ -> {
            throw new IOException("Connection refused");
        });

        assertEquals(WireGuardAccess.State.NOT_ANSWERING, check.state());
        assertEquals("The address did not answer: Connection refused", check.reason());
    }

    @Test
    void nothingIsCheckedWhileWireGuardIsOff() {
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL);
        var dialed = new ArrayList<String>();

        var check = HttpFactories.callWith(client(chain -> {
            dialed.add(chain.request().url().toString());
            return reply(chain, 200, "");
        }), WireGuardAccess::checkNow);

        assertNull(check);
        assertEquals(List.of(), dialed);
    }

    @Test
    void theLogSaysWhenTheAddressStopsAnsweringAndWhenItAnswersAgain() {
        switchOn();
        Interceptor answers = chain -> reply(chain, 200, chain.request().url().queryParameter("nonce"));
        Interceptor refuses = _ -> {
            throw new IOException("timeout");
        };

        var first = at(T0, () -> checkLogged(answers));
        var steady = at(T0.plusSeconds(60), () -> checkLogged(answers));
        var down = at(T0.plusSeconds(120), () -> checkLogged(refuses));
        var stillDown = at(T0.plusSeconds(180), () -> checkLogged(refuses));
        var back = at(T0.plusSeconds(240), () -> checkLogged(answers));

        assertEquals(List.of("info: The WireGuard address https://jclaw.example.com answers"), first.events());
        assertEquals(List.of(), steady.events());
        assertEquals(T0, steady.check().since());
        assertEquals(List.of("warn: The WireGuard address https://jclaw.example.com stopped answering: "
                + "The address did not answer: timeout"), down.events());
        assertEquals(List.of(), stillDown.events());
        assertEquals(T0.plusSeconds(120), stillDown.check().since());
        assertEquals(T0.plusSeconds(180), stillDown.check().checkedAt());
        assertEquals(List.of("info: The WireGuard address https://jclaw.example.com answers again"), back.events());
        assertEquals(T0.plusSeconds(240), back.check().since());
    }

    @Test
    void aCheckOfAnEarlierAddressIsNotShownForANewOne() {
        switchOn();
        check(chain -> reply(chain, 200, chain.request().url().queryParameter("nonce")));

        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, "https://other.example.com"));

        assertNull(WireGuardAccess.lastCheck());
    }

    @Test
    void switchingOffForgetsTheLastCheck() {
        switchOn();
        check(chain -> reply(chain, 200, chain.request().url().queryParameter("nonce")));

        WireGuardAccess.switchOff();
        ConfigService.set(WireGuardAccess.CFG_ENABLED, "true");

        assertNull(WireGuardAccess.lastCheck());
    }

    // ----- helpers -----

    private record Logged(WireGuardAccess.Check check, List<String> events) {}

    private static void switchOn() {
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL));
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
    }

    private static WireGuardAccess.Check check(Interceptor stub) {
        var check = HttpFactories.callWith(client(stub), WireGuardAccess::checkNow);
        assertNotNull(check);
        return check;
    }

    private static Logged checkLogged(Interceptor stub) {
        var holder = new WireGuardAccess.Check[1];
        var events = EventLogger.captureForTest(() -> holder[0] = check(stub)).stream()
                .filter(e -> "wireguard".equals(e.category()))
                .map(e -> e.level().toLowerCase() + ": " + e.message())
                .toList();
        return new Logged(holder[0], events);
    }

    private static OkHttpClient client(Interceptor stub) {
        return new OkHttpClient.Builder().addInterceptor(stub).build();
    }

    private static Response reply(Interceptor.Chain chain, int code, String body) {
        return new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(code == 200 ? "OK" : "Not Found")
                .body(ResponseBody.create(body, null))
                .build();
    }

    private static <T> T at(Instant instant, Supplier<T> body) {
        return AppClock.callWith(Clock.fixed(instant, ZoneOffset.UTC), body::get);
    }

    // ----- whether WireGuard is on this computer -----

    @TempDir Path tmp;

    private Path program(String name, boolean executable) throws IOException {
        var dir = Files.createDirectories(tmp.resolve("bin-" + name + "-" + executable));
        var file = Files.createFile(dir.resolve(name));
        assertTrue(file.toFile().setExecutable(executable));
        return dir;
    }

    @Test
    void macOsAndLinuxEachHaveTheirOwnLocations() {
        assertEquals(List.of(Path.of("/Applications/WireGuard.app"), Path.of("/opt/homebrew/bin/wg"),
                Path.of("/usr/local/bin/wg"), Path.of("/opt/local/bin/wg")), WireGuardAccess.knownLocations("Mac OS X"));
        assertEquals(List.of(Path.of("/sys/module/wireguard"), Path.of("/usr/bin/wg"), Path.of("/usr/sbin/wg")),
                WireGuardAccess.knownLocations("Linux"));
        assertNull(WireGuardAccess.knownLocations("Windows 11"));
    }

    @Test
    void anOperatingSystemWithNoLocationsCountsAsInstalled() {
        assertTrue(WireGuardAccess.installed(false, null, null));
    }

    @Test
    void aContainerCountsAsInstalledWhateverItHolds() {
        assertTrue(WireGuardAccess.installed(true, List.of(tmp.resolve("missing")), ""));
    }

    @Test
    void aKnownLocationThatExistsIsInstalled() throws IOException {
        var app = Files.createDirectory(tmp.resolve("WireGuard.app"));

        assertTrue(WireGuardAccess.installed(false, List.of(tmp.resolve("missing"), app), null));
    }

    @Test
    void noKnownLocationAndNoPathIsNotInstalled() {
        assertFalse(WireGuardAccess.installed(false, List.of(tmp.resolve("missing")), null));
        assertFalse(WireGuardAccess.installed(false, List.of(tmp.resolve("missing")), ""));
        assertFalse(WireGuardAccess.installed(false, List.of(), tmp.toString()));
    }

    @Test
    void wgOrWgQuickOnPathIsInstalled() throws IOException {
        assertTrue(WireGuardAccess.installed(false, List.of(), program("wg", true).toString()));
        assertTrue(WireGuardAccess.installed(false, List.of(), program("wg-quick", true).toString()));
    }

    @Test
    void aWgFileThatCannotRunIsNotInstalled() throws IOException {
        assertFalse(WireGuardAccess.installed(false, List.of(), program("wg", false).toString()));
    }

    @Test
    void blankAndMalformedPathEntriesAreSkipped() throws IOException {
        var path = String.join(File.pathSeparator, "", "bad\0dir", tmp.resolve("empty").toString(),
                program("wg", true).toString());

        assertTrue(WireGuardAccess.installed(false, List.of(), path));
        assertFalse(WireGuardAccess.installed(false, List.of(), String.join(File.pathSeparator, "", "bad\0dir")));
    }
}
