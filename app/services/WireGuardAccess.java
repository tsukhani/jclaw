package services;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import play.Play;
import utils.AppClock;
import utils.HttpFactories;
import utils.SsrfGuard;
import utils.Strings;
import utils.TestJvm;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The WireGuard card's public address (JF-800). A reverse proxy on a WireGuard peer with a public HTTPS name forwards
 * {@code /api/webhooks/} over the tunnel to this instance; the operating system runs the tunnel, and JClaw only
 * reconnects a macOS WireGuard app tunnel whose server moved ({@link WireGuardReconnect}). This class holds the proxy's
 * base URL, checks that a request sent there reaches this JVM, and keeps Tailscale Funnel and WireGuard from being on
 * together.
 *
 * <p>A check sends a nonce minted here to {@link #PROBE_PATH} under the base URL, and the probe route answers a nonce
 * only while it is pending, so a 200 carrying it proves the round trip reached this JVM rather than another server.
 */
public final class WireGuardAccess {

    private WireGuardAccess() {}

    public static final String CFG_ENABLED = "wireguard.enabled";
    public static final String CFG_PUBLIC_BASE_URL = "wireguard.publicBaseUrl";
    public static final String PROBE_PATH = "/api/webhooks/reachability";
    public static final Duration NONCE_TTL = Duration.ofSeconds(30);
    public static final int MAX_PENDING_NONCES = 16;

    static final String WIREGUARD_WHILE_FUNNEL = "Tailscale Funnel is on. Turn it off before you turn WireGuard on: "
            + "JClaw uses one public address at a time.";
    static final String FUNNEL_WHILE_WIREGUARD = "WireGuard is on. Turn it off before you turn Tailscale Funnel on: "
            + "JClaw uses one public address at a time.";

    private static final String CATEGORY = "wireguard";
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_ANSWER_BYTES = 256;
    private static final int MAX_NONCE_CHARS = 64;
    private static final SecureRandom RANDOM = new SecureRandom();

    public enum State { ANSWERING, NOT_ANSWERING }

    /** One check: {@code reason} says why the address did not answer, and {@code since} is when the state last changed. */
    public record Check(String url, State state, @Nullable String reason, Instant checkedAt, Instant since) {}

    private static final ConcurrentHashMap<String, Instant> PENDING = new ConcurrentHashMap<>();
    private static final Object RECORDING = new Object();
    private static volatile @Nullable Check last;
    private static volatile @Nullable OkHttpClient transportForTest;

    // ===================== settings =====================

    public static boolean isEnabled() {
        return isTrue(ConfigService.get(CFG_ENABLED, "false"));
    }

    /** The configured base URL without its trailing slash, or null when none is set. */
    public static @Nullable String publicBaseUrl() {
        var raw = ConfigService.get(CFG_PUBLIC_BASE_URL);
        return raw == null || raw.isBlank() ? null : Strings.trimTrailingSlash(raw.strip());
    }

    public static boolean isOwnKey(String key) {
        return key.equals(CFG_ENABLED) || key.equals(CFG_PUBLIC_BASE_URL);
    }

    // ===================== whether WireGuard is on this computer =====================

    static final List<Path> MAC_LOCATIONS = List.of(Path.of("/Applications/WireGuard.app"),
            Path.of("/opt/homebrew/bin/wg"), Path.of("/usr/local/bin/wg"), Path.of("/opt/local/bin/wg"));
    static final List<Path> LINUX_LOCATIONS = List.of(Path.of("/sys/module/wireguard"),
            Path.of("/usr/bin/wg"), Path.of("/usr/sbin/wg"));
    private static final List<String> PROGRAMS = List.of("wg", "wg-quick");

    /** False when JClaw can look and finds no WireGuard here. The card only warns on false: the tunnel may end on a
     *  router or another computer, so whether the address answers, not this, decides whether it works. */
    public static boolean installed() {
        return installed(UpgradeService.isContainer(), knownLocations(System.getProperty("os.name", "")),
                System.getenv("PATH"));
    }

    /** Where WireGuard puts itself on {@code osName}, or null for an operating system JClaw has no list for. */
    public static @Nullable List<Path> knownLocations(String osName) {
        var os = osName.toLowerCase(Locale.ROOT);
        if (os.contains("mac")) return MAC_LOCATIONS;
        if (os.contains("linux")) return LINUX_LOCATIONS;
        return null;
    }

    /**
     * True in a container, whose tunnel runs on the host out of its sight, and where {@code known} is null, since JClaw
     * never runs the tunnel and must not hide a switch for one it cannot see; otherwise true when a known location
     * exists or {@code wg} or {@code wg-quick} is an executable on {@code pathEnv}.
     */
    public static boolean installed(boolean inContainer, @Nullable List<Path> known, @Nullable String pathEnv) {
        if (inContainer || known == null) return true;
        if (known.stream().anyMatch(Files::exists)) return true;
        if (pathEnv == null) return false;
        for (var dir : pathEnv.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            for (var program : PROGRAMS) {
                try {
                    if (Files.isExecutable(Path.of(dir, program))) return true;
                } catch (InvalidPathException _) {
                    // A PATH entry that is no path names no program.
                }
            }
        }
        return false;
    }

    /**
     * {@code ConfigService.setWithSideEffects}'s rule for the two keys, and for {@code tailscale.funnel.enabled}, since a
     * write that would leave both Funnel and WireGuard on is refused whichever of the two it turns on.
     *
     * @return the 403 message, or null when the write may proceed
     */
    public static @Nullable String rejectionFor(String key, String value) {
        return switch (key) {
            case CFG_PUBLIC_BASE_URL -> urlRejection(value);
            case CFG_ENABLED -> enabledRejection(value);
            case TailscaleFunnel.CFG_ENABLED -> isTrue(value) && isEnabled() ? FUNNEL_WHILE_WIREGUARD : null;
            default -> null;
        };
    }

    private static @Nullable String enabledRejection(String value) {
        if (!isTrue(value) && !"false".equalsIgnoreCase(value.strip())) {
            return CFG_ENABLED + " must be 'true' or 'false'.";
        }
        if (!isTrue(value)) return null;
        if (TailscaleFunnel.isFunnelEnabled()) return WIREGUARD_WHILE_FUNNEL;
        return publicBaseUrl() == null ? "Set " + CFG_PUBLIC_BASE_URL + " before you turn WireGuard on." : null;
    }

    static @Nullable String urlRejection(String value) {
        var invalid = "The WireGuard public base URL (" + CFG_PUBLIC_BASE_URL + ") must be an https address with no "
                + "path, query or fragment, such as https://jclaw.example.com.";
        URI uri;
        try {
            uri = new URI(value.strip());
        } catch (URISyntaxException _) {
            return invalid;
        }
        var path = uri.getRawPath();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || (path != null && !path.isEmpty() && !"/".equals(path))
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return invalid;
        }
        try {
            SsrfGuard.assertProviderUrlSafe(value.strip());
            return null;
        } catch (SecurityException e) {
            return e.getMessage();
        }
    }

    private static boolean isTrue(@Nullable String value) {
        return value != null && "true".equalsIgnoreCase(value.strip());
    }

    /** What the WireGuard card's switch does when turned off, which the Funnel card's switch also does when turned on. */
    public static void switchOff() {
        ConfigService.setWithSideEffects(CFG_ENABLED, "false");
        EventLogger.info(CATEGORY, "WireGuard switched off");
    }

    /** After a write or delete of either key: the marker follows the switch, and a check, an outage or a start JClaw owes
     *  a tunnel it stopped outlives no switch-off. */
    public static void settingChanged() {
        boolean on = isEnabled();
        if (!on) {
            last = null;
            WireGuardReconnect.afterCheck(null);
        }
        syncMarker(markerFile(), on);
    }

    // ===================== the marker jclaw.sh reads =====================

    /** Present while WireGuard is on, so jclaw.sh never resets the node's Tailscale Funnel then. Each test JVM keeps its own. */
    public static Path markerFile() {
        var root = Play.applicationPath.toPath();
        return Play.runningInTestMode()
                ? root.resolve("tmp/test-wireguard").resolve(TestJvm.number()).resolve("wireguard.on")
                : root.resolve("data/wireguard.on");
    }

    public static void syncMarker(Path marker, boolean on) {
        try {
            if (on) {
                var dir = marker.toAbsolutePath().getParent();
                if (dir != null) Files.createDirectories(dir);
                Files.writeString(marker, "");
            } else {
                Files.deleteIfExists(marker);
            }
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Could not " + (on ? "write " : "remove ") + marker + ": " + e.getMessage());
        }
    }

    // ===================== the probe's nonces =====================

    /** A nonce the probe route answers once within {@link #NONCE_TTL}, or null while {@link #MAX_PENDING_NONCES} are pending. */
    public static synchronized @Nullable String mintNonce() {
        var now = AppClock.now();
        PENDING.values().removeIf(expiry -> !expiry.isAfter(now));
        if (PENDING.size() >= MAX_PENDING_NONCES) return null;
        var bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        var nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        PENDING.put(nonce, now.plus(NONCE_TTL));
        return nonce;
    }

    /** The probe route's answer: true once for a nonce still pending, false for any other string. */
    public static boolean consumeNonce(@Nullable String nonce) {
        if (nonce == null || nonce.isEmpty() || nonce.length() > MAX_NONCE_CHARS) return false;
        var expiry = PENDING.remove(nonce);
        return expiry != null && AppClock.now().isBefore(expiry);
    }

    // ===================== the check =====================

    /** Checks the configured address now and records the outcome, or gives the last check when this one was skipped;
     *  null while WireGuard is off or has no address. */
    public static @Nullable Check checkNow() {
        var url = addressInUse();
        if (url == null) return null;
        var check = check(url);
        return check != null ? check : lastCheck();
    }

    private static @Nullable String addressInUse() {
        return isEnabled() ? publicBaseUrl() : null;
    }

    /** Null when {@link #MAX_PENDING_NONCES} skipped the check: that says nothing of the address, so nothing is recorded. */
    private static @Nullable Check check(String url) {
        var nonce = mintNonce();
        return nonce == null ? null : record(url, failureOf(url, nonce));
    }

    /** The minute job's work: the marker first, in case the setting changed under it (a restored backup), then the check,
     *  then the reconnect of a tunnel whose server moved, which only this path's checks count towards. */
    public static void recheck() {
        syncMarker(markerFile(), isEnabled());
        var url = addressInUse();
        if (url == null) {
            WireGuardReconnect.afterCheck(null);
            return;
        }
        var check = check(url);
        if (check != null) WireGuardReconnect.afterCheck(check);
    }

    /** The last check of the address now configured; null when it has not been checked since it was set or switched on. */
    public static @Nullable Check lastCheck() {
        var check = last;
        return check != null && check.url().equals(publicBaseUrl()) ? check : null;
    }

    /** Null when a request to {@code baseUrl} came back to this JVM carrying {@code nonce}, else why it did not. */
    static @Nullable String failureOf(String baseUrl, String nonce) {
        try {
            var url = HttpUrl.get(baseUrl + PROBE_PATH).newBuilder().addQueryParameter("nonce", nonce).build();
            var override = transportForTest;
            var client = override != null ? override : HttpFactories.generalGuarded();
            var call = client.newCall(new Request.Builder().url(url).get().build());
            call.timeout().timeout(CHECK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            try (var response = call.execute()) {
                if (response.code() != 200) {
                    return "The address answered HTTP " + response.code()
                            + ". Check that the proxy forwards /api/webhooks/ to this JClaw.";
                }
                return nonce.equals(response.peekBody(MAX_ANSWER_BYTES).string().strip()) ? null
                        : "The address answered, but not as this JClaw. Check where the proxy forwards /api/webhooks/.";
            }
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            return "The address did not answer: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } finally {
            PENDING.remove(nonce);
        }
    }

    static Check record(String url, @Nullable String failure) {
        synchronized (RECORDING) {
            DependencyHealth.recordWireGuard(url, failure);
            var now = AppClock.now();
            var state = failure == null ? State.ANSWERING : State.NOT_ANSWERING;
            var previous = last;
            var sameUrl = previous != null && previous.url().equals(url);
            if (previous != null && sameUrl && previous.state() == state) {
                var check = new Check(url, state, failure, now, previous.since());
                last = check;
                return check;
            }
            var check = new Check(url, state, failure, now, now);
            last = check;
            if (failure == null) {
                EventLogger.info(CATEGORY, "The WireGuard address " + url + (sameUrl ? " answers again" : " answers"));
            } else {
                EventLogger.warn(CATEGORY, "The WireGuard address " + url
                        + (sameUrl ? " stopped answering: " : " does not answer: ") + failure);
            }
            return check;
        }
    }

    // ===================== test seams =====================

    /** The client a check dials through in place of the guarded tier, until set back to null: {@code HttpFactories.runWith}
     *  does not reach Play's request thread, where the card's switch runs its check. */
    public static void installTransportForTest(@Nullable OkHttpClient client) {
        transportForTest = client;
    }

    /** Also drops the alert state the checks left (JF-1053), so a later class's first check starts from none. */
    public static void resetForTest() {
        last = null;
        PENDING.clear();
        transportForTest = null;
        DependencyHealth.forget(DependencyHealth.WIREGUARD);
    }
}
