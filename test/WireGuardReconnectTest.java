import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.WireGuardAccess;
import services.WireGuardReconnect;
import services.WireGuardReconnect.Result;
import utils.HttpFactories;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The reconnect of a macOS WireGuard app tunnel whose server moved (JF-1071), through stand-ins for {@code scutil} and
 * DNS: when it runs, which tunnel it touches, and what it logs.
 */
class WireGuardReconnectTest extends UnitTest {

    private static final String URL = "https://jclaw.example.com";
    private static final String URL_HOST = "jclaw.example.com";
    private static final String ENDPOINT_HOST = "vpn.example.net";
    private static final String OLD = "203.0.113.5";
    private static final String NEW = "198.51.100.7";
    private static final String HEADER = "Available network connection services in the current set (*=enabled):";
    private static final String TOO_MANY_CHECKS = "Too many checks are running at once. JClaw checks again in a minute.";
    private static final List<String> RECONNECT = List.of("list", "show abundent", "stop abundent", "status abundent",
            "start abundent", "status abundent");
    private static final List<String> OWED_START = List.of("status abundent", "start abundent", "status abundent");
    private static final String SINCE = "the WireGuard tunnel \"abundent\", since https://jclaw.example.com did not "
            + "answer 2 checks in a row";
    private static final String FIRST_RECONNECT = "info: Reconnected " + SINCE;
    private static final String STARTS_AGAIN = "; JClaw starts it again at the next failed check that finds it "
            + "Disconnected";

    /** Each command run, as its verb and quoted name: {@code stop abundent}. */
    private final List<String> ran = new ArrayList<>();
    /** Answers by command; a command not here is answered by the stand-in tunnels in {@link #tunnels}. */
    private final Map<String, Result> answers = new HashMap<>();
    /** Each stand-in tunnel's status, which its {@code stop} and {@code start} change as {@code scutil}'s would. */
    private final Map<String, String> tunnels = new TreeMap<>();
    /** The status a {@code start} leaves a tunnel in. */
    private String startLeadsTo = "Connected";
    private final Map<String, String> endpoints = new HashMap<>();
    private final Map<String, Set<String>> dns = new HashMap<>();

    @BeforeEach
    void standIn() {
        putBack();
        tunnels.put("abundent", "Connected");
        endpoints.put("abundent", ENDPOINT_HOST + ":51820");
        dns.put(URL_HOST, Set.of(OLD));
        dns.put(ENDPOINT_HOST, Set.of(OLD));
        WireGuardReconnect.setRunnerForTest(recordingRunner(_ -> null));
        WireGuardReconnect.setResolverForTest(host -> dns.getOrDefault(host, Set.of()));
    }

    @AfterEach
    void putBack() {
        WireGuardReconnect.resetForTest();
        ConfigService.delete(WireGuardAccess.CFG_ENABLED);
        ConfigService.delete(WireGuardAccess.CFG_PUBLIC_BASE_URL);
        WireGuardAccess.resetForTest();
        WireGuardAccess.syncMarker(WireGuardAccess.markerFile(), false);
    }

    // ----- the matrix -----

    @Test
    void aTunnelWhoseServerMovedIsStoppedAndStartedOnceTheSecondCheckFails() {
        var first = afterCheck(failed());
        assertEquals(List.of(), ran);
        assertEquals(List.of(), first);

        var second = afterCheck(failed());

        assertEquals(RECONNECT, ran);
        assertEquals(List.of(FIRST_RECONNECT), second);
    }

    @Test
    void aTunnelStillDownAtTheSameAddressIsNotReconnectedAgain() {
        afterCheck(failed());
        afterCheck(failed());
        ran.clear();

        var third = afterCheck(failed());
        var fourth = afterCheck(failed());

        assertEquals(List.of("list", "show abundent", "list", "show abundent"), ran);
        assertEquals(List.of(), third);
        assertEquals(List.of(), fourth);
    }

    @Test
    void aTunnelIsReconnectedOnceMoreWhenItsEndpointResolvesToANewAddress() {
        afterCheck(failed());
        afterCheck(failed());
        afterCheck(failed());
        dns.put(URL_HOST, Set.of(NEW));
        dns.put(ENDPOINT_HOST, Set.of(NEW));
        ran.clear();

        var caughtUp = afterCheck(failed());
        var after = new ArrayList<>(ran);
        var stillDown = afterCheck(failed());

        assertEquals(RECONNECT, after);
        assertEquals(List.of("info: Reconnected the WireGuard tunnel \"abundent\", since its endpoint vpn.example.net "
                + "now resolves to 198.51.100.7 rather than 203.0.113.5"), caughtUp);
        assertEquals(List.of(), stillDown);
        assertEquals(1, ran.stream().filter("stop abundent"::equals).count());
    }

    @Test
    void anEndpointWhoseAddressesShrinkOrRotateWithinTheSetIsNotReconnectedAgain() {
        dns.put(URL_HOST, Set.of(OLD, NEW));
        dns.put(ENDPOINT_HOST, Set.of(OLD, NEW));
        afterCheck(failed());
        afterCheck(failed());
        ran.clear();

        dns.put(ENDPOINT_HOST, Set.of(OLD));
        var shrunk = afterCheck(failed());
        dns.put(ENDPOINT_HOST, Set.of(NEW));
        var rotated = afterCheck(failed());

        assertEquals(List.of("list", "show abundent", "list", "show abundent"), ran);
        assertEquals(List.of(), shrunk);
        assertEquals(List.of(), rotated);
    }

    @Test
    void anEndpointThatGainsANewAddressIsReconnectedAgain() {
        afterCheck(failed());
        afterCheck(failed());
        ran.clear();

        dns.put(ENDPOINT_HOST, Set.of(OLD, NEW));
        var grown = afterCheck(failed());

        assertEquals(RECONNECT, ran);
        assertEquals(List.of("info: Reconnected the WireGuard tunnel \"abundent\", since its endpoint vpn.example.net "
                + "now resolves to 198.51.100.7, 203.0.113.5 rather than 203.0.113.5"), grown);
    }

    @Test
    void oneFailedCheckThenAnAnswerReconnectsNothing() {
        afterCheck(failed());
        afterCheck(answered());
        var firstOfTheNext = afterCheck(failed());

        assertEquals(List.of(), ran);
        assertEquals(List.of(), firstOfTheNext);
    }

    @Test
    void aTunnelThatAnswersAndGoesDownAgainIsReconnectedAgain() {
        afterCheck(failed());
        afterCheck(failed());
        afterCheck(answered());
        ran.clear();

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(RECONNECT, ran);
        assertEquals(List.of(FIRST_RECONNECT), second);
    }

    @Test
    void anAnsweringAddressRunsNoScutil() {
        for (int i = 0; i < 3; i++) afterCheck(answered());

        assertEquals(List.of(), ran);
    }

    @Test
    void aComputerWithNoWireGuardTunnelReconnectsNothingAndSaysWhyOncePerOutage() {
        answers.put("list", ok(list("* (Connected)      00000000-0000-4000-8000-000000000002 IPSec "
                + "\"office\"   [IPSec]")));

        afterCheck(failed());
        var second = afterCheck(failed());
        var third = afterCheck(failed());
        afterCheck(answered());
        afterCheck(failed());
        var nextOutage = afterCheck(failed());

        assertEquals(List.of("list", "list", "list"), ran);
        var why = List.of("warn: No WireGuard tunnel was reconnected: this computer has no WireGuard app tunnel");
        assertEquals(why, second);
        assertEquals(List.of(), third);
        assertEquals(why, nextOutage);
    }

    @Test
    void aTunnelWhoseEndpointIsAnotherServerIsNotReconnected() {
        dns.put(ENDPOINT_HOST, Set.of(NEW));

        afterCheck(failed());
        var second = afterCheck(failed());
        var third = afterCheck(failed());

        assertEquals(List.of("list", "show abundent", "list", "show abundent"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: no WireGuard tunnel's endpoint resolves to "
                + "an address of jclaw.example.com"), second);
        assertEquals(List.of(), third);
    }

    @Test
    void twoMatchingTunnelsReconnectNeither() {
        answers.put("list", ok(list(service("Connected", "abundent"), service("Connected", "abundent-backup"))));
        endpoints.put("abundent-backup", OLD + ":51820");
        dns.put(OLD, Set.of(OLD));

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("list", "show abundent", "show abundent-backup"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: 2 WireGuard tunnels' endpoints resolve to "
                + "an address of jclaw.example.com: \"abundent\", \"abundent-backup\""), second);
    }

    @Test
    void anAddressWhoseHostDoesNotResolveReconnectsNothing() {
        dns.remove(URL_HOST);

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("list"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: jclaw.example.com does not resolve"), second);
    }

    @Test
    void withNoScutilNothingIsStoppedAndNothingIsLogged() {
        WireGuardReconnect.setRunnerForTest((command, _) -> {
            ran.add(String.join(" ", command.subList(2, command.size())));
            return new Result(Result.NOT_STARTED, "", "No such file or directory", false);
        });

        var events = new ArrayList<String>();
        for (int i = 0; i < 3; i++) events.addAll(afterCheck(failed()));

        assertEquals(List.of("list", "list"), ran);
        assertEquals(List.of(), events);
    }

    @Test
    void aCardThatIsOffEndsTheOutageAndRunsNothing() {
        afterCheck(failed());
        afterCheck(null);
        var events = afterCheck(failed());
        afterCheck(null);
        afterCheck(null);

        assertEquals(List.of(), ran);
        assertEquals(List.of(), events);
    }

    @Test
    void aStopThatFailsIsLoggedWithItsStderrStartsNothingAndCountsAsTheReconnect() {
        answers.put("stop abundent", new Result(1, "", "stop connection: Permission denied\n", false));

        afterCheck(failed());
        var second = afterCheck(failed());
        var third = afterCheck(failed());

        assertEquals(List.of("list", "show abundent", "stop abundent", "list", "show abundent"), ran);
        assertEquals(List.of("warn: Could not reconnect the WireGuard tunnel \"abundent\", since "
                + "https://jclaw.example.com did not answer 2 checks in a row: scutil --nc stop \"abundent\" exited 1: "
                + "stop connection: Permission denied"), second);
        assertEquals(List.of(), third);
    }

    @Test
    void aStartThatTimesOutIsLogged() {
        answers.put("start abundent", new Result(Result.NOT_STARTED, "", "", true));

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("list", "show abundent", "stop abundent", "status abundent", "start abundent"), ran);
        assertEquals(List.of("warn: Could not reconnect " + SINCE + ": scutil --nc start \"abundent\" did not finish "
                + "within 10 s" + STARTS_AGAIN), second);
    }

    @Test
    void aShowThatFailsIsLoggedWithItsStderrAndReconnectsNothing() {
        answers.put("show abundent", new Result(1, "", "No service\n", false));

        afterCheck(failed());
        var second = afterCheck(failed());
        var third = afterCheck(failed());

        assertEquals(List.of("list", "show abundent", "list", "show abundent"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: scutil --nc show \"abundent\" exited 1: "
                + "No service"), second);
        assertEquals(List.of(), third);
    }

    @Test
    void aListThatFailsIsLoggedWithItsStderrOncePerOutage() {
        answers.put("list", new Result(1, "", "nc_list: failed\n", false));

        afterCheck(failed());
        var second = afterCheck(failed());
        var third = afterCheck(failed());

        assertEquals(List.of("list", "list"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: scutil --nc list exited 1: nc_list: failed"),
                second);
        assertEquals(List.of(), third);
    }

    // ----- which tunnel -----

    @Test
    void aDisconnectedTunnelIsNeverStarted() {
        answers.put("list", ok(list(service("Disconnected", "abundent"))));

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: \"abundent\" is Disconnected, and JClaw "
                + "starts no tunnel it did not stop"), second);
    }

    @Test
    void aConnectingTunnelIsLeftToConnect() {
        answers.put("list", ok(list(service("Connecting", "abundent"))));

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: \"abundent\" is Connecting, and JClaw "
                + "reconnects only a tunnel that is Connected"), second);
    }

    @Test
    void aFirstReconnectLaterInTheOutageNamesHowManyChecksFailed() {
        answers.put("list", ok(list(service("Connecting", "abundent"))));
        afterCheck(failed());
        afterCheck(failed());
        answers.remove("list");
        ran.clear();

        var third = afterCheck(failed());

        assertEquals(RECONNECT, ran);
        assertEquals(List.of("info: Reconnected the WireGuard tunnel \"abundent\", since https://jclaw.example.com "
                + "did not answer 3 checks in a row"), third);
    }

    @Test
    void aNameAnotherServiceSharesIsNotReconnected() {
        answers.put("list", ok(list(service("Connected", "abundent"),
                "  (Disconnected)   00000000-0000-4000-8000-000000000003 IPSec             \"abundent\"   [IPSec]")));

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: more than one service is named \"abundent\""),
                second);
    }

    @Test
    void anIpv6EndpointIsMatchedByItsAddress() {
        endpoints.put("abundent", "[2001:db8::5]:51820");
        dns.put("2001:db8::5", Set.of("2001:db8:0:0:0:0:0:5"));
        dns.put(URL_HOST, Set.of(OLD, "2001:db8:0:0:0:0:0:5"));

        afterCheck(failed());
        afterCheck(failed());

        assertEquals(RECONNECT, ran);
    }

    @Test
    void aRemoteAddressThatIsNoHostMatchesNothing() {
        endpoints.put("abundent", "Multiple endpoints");

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: no WireGuard tunnel's endpoint resolves to "
                + "an address of jclaw.example.com"), second);
    }

    @Test
    void anEmptyRemoteAddressDoesNotTakeTheNextLineAsItsHost() {
        endpoints.put("abundent", "\n  " + ENDPOINT_HOST + ":51820");

        afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: no WireGuard tunnel's endpoint resolves to "
                + "an address of jclaw.example.com"), second);
    }

    // ----- the stop and the start -----

    @Test
    void aStoppedTunnelIsStartedOnceItReportsDisconnected() {
        var statuses = new ArrayList<>(List.of("Disconnecting", "Disconnected", "Connected"));
        var runner = recordingRunner(key -> key.startsWith("status ") ? ok(statuses.removeFirst() + "\n") : null);
        WireGuardReconnect.setRunnerForTest(runner);

        afterCheck(failed());
        afterCheck(failed());

        assertEquals(List.of("list", "show abundent", "stop abundent", "status abundent", "status abundent",
                "start abundent", "status abundent"), ran);
    }

    @Test
    void aStoppedTunnelThatNeverReportsDisconnectedIsStartedOnceTheWaitIsOver() {
        WireGuardReconnect.setRunnerForTest(
                recordingRunner(key -> key.startsWith("status ") ? ok("Disconnecting\n") : null));

        afterCheck(failed(), Duration.ZERO);
        var second = afterCheck(failed(), Duration.ZERO);

        assertEquals(RECONNECT, ran);
        assertEquals(List.of("warn: Could not reconnect " + SINCE + ": \"abundent\" never reported Disconnected after "
                + "the stop; \"abundent\" was Disconnecting rather than Connected after the start" + STARTS_AGAIN),
                second);
    }

    @Test
    void aStopTheTunnelIgnoresIsLoggedAsAWarningAndCountsAsTheReconnect() {
        WireGuardReconnect.setRunnerForTest(recordingRunner(key -> key.equals("stop abundent") ? ok("") : null));

        afterCheck(failed(), Duration.ZERO);
        var second = afterCheck(failed(), Duration.ZERO);
        ran.clear();
        var third = afterCheck(failed(), Duration.ZERO);

        assertEquals(List.of("warn: Could not reconnect " + SINCE + ": \"abundent\" never reported Disconnected after "
                + "the stop"), second);
        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of(), third);
    }

    @Test
    void aStopThatTimesOutAfterReachingTheTunnelIsAReconnect() {
        WireGuardReconnect.setRunnerForTest(recordingRunner(key -> {
            if (!key.equals("stop abundent")) return null;
            tunnels.put("abundent", "Disconnected");
            return new Result(Result.NOT_STARTED, "", "", true);
        }));

        afterCheck(failed());
        var second = afterCheck(failed());
        var afterSecond = new ArrayList<>(ran);
        ran.clear();
        var third = afterCheck(failed());

        assertEquals(RECONNECT, afterSecond);
        assertEquals(List.of(FIRST_RECONNECT), second);
        assertEquals("Connected", tunnels.get("abundent"));
        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of(), third);
    }

    @Test
    void aStopThatTimesOutWithoutTheTunnelEverReportingDisconnectedIsLogged() {
        answers.put("stop abundent", new Result(Result.NOT_STARTED, "", "", true));

        afterCheck(failed(), Duration.ZERO);
        var second = afterCheck(failed(), Duration.ZERO);

        assertEquals(RECONNECT, ran);
        assertEquals(List.of("warn: Could not reconnect " + SINCE + ": scutil --nc stop \"abundent\" did not finish "
                + "within 10 s; \"abundent\" never reported Disconnected after the stop"), second);
        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
    }

    // ----- the start JClaw owes a tunnel it stopped -----

    @Test
    void aStartThatFailsIsRunAgainAtTheNextFailedCheck() throws IOException {
        var startsLeft = new int[] {1};
        WireGuardReconnect.setRunnerForTest(recordingRunner(key -> key.equals("start abundent") && startsLeft[0]-- > 0
                ? new Result(1, "", "start connection: failed\n", false) : null));

        afterCheck(failed());
        var second = afterCheck(failed());
        var owedAfterSecond = owedMarker();
        ran.clear();
        var third = afterCheck(failed());
        var afterThird = new ArrayList<>(ran);
        ran.clear();
        var fourth = afterCheck(failed());

        assertEquals(List.of("warn: Could not reconnect " + SINCE + ": scutil --nc start \"abundent\" exited 1: "
                + "start connection: failed" + STARTS_AGAIN), second);
        assertEquals("abundent", owedAfterSecond);
        assertEquals(OWED_START, afterThird);
        assertEquals(List.of(FIRST_RECONNECT), third);
        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of(), fourth);
    }

    @Test
    void aReconnectThatEndsConnectedLeavesNoMarker() {
        afterCheck(failed());
        afterCheck(failed());

        assertEquals(RECONNECT, ran);
        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
    }

    @Test
    void theStartOwedBeforeARestartIsRunAfterItAndLoggedOnceConnected() throws IOException {
        answers.put("start abundent", new Result(1, "", "start connection: failed\n", false));
        afterCheck(failed());
        afterCheck(failed());
        restart();
        answers.remove("start abundent");
        ran.clear();

        var first = afterCheck(failed());

        assertEquals(OWED_START, ran);
        assertEquals(List.of("info: Reconnected the WireGuard tunnel \"abundent\", which JClaw stopped before it "
                + "restarted"), first);
        assertEquals("Connected", tunnels.get("abundent"));
        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
    }

    @Test
    void theStartOwedBeforeARestartKeepsBeingOwedWhileItFails() throws IOException {
        answers.put("start abundent", new Result(1, "", "start connection: failed\n", false));
        afterCheck(failed());
        afterCheck(failed());
        restart();
        ran.clear();

        var first = afterCheck(failed());
        var second = afterCheck(failed());

        assertEquals(List.of("status abundent", "start abundent", "status abundent", "start abundent"), ran);
        assertEquals(List.of("warn: Could not start the WireGuard tunnel \"abundent\", which JClaw stopped: "
                + "scutil --nc start \"abundent\" exited 1: start connection: failed"), first);
        assertEquals(List.of(), second);
        assertEquals("abundent", owedMarker());
        assertEquals("Disconnected", tunnels.get("abundent"));
    }

    @Test
    void anAnswerAfterARestartEndsTheStartOwedBeforeIt() throws IOException {
        startLeadsTo = "Disconnected";
        afterCheck(failed(), Duration.ZERO);
        afterCheck(failed(), Duration.ZERO);
        restart();
        ran.clear();

        afterCheck(answered());
        var next = afterCheck(failed(), Duration.ZERO);

        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
        assertEquals(List.of(), ran);
        assertEquals(List.of(), next);
        assertEquals("Disconnected", tunnels.get("abundent"));
    }

    @Test
    void theCardOffAfterARestartEndsTheStartOwedBeforeIt() throws IOException {
        startLeadsTo = "Disconnected";
        afterCheck(failed(), Duration.ZERO);
        afterCheck(failed(), Duration.ZERO);
        restart();
        ran.clear();

        afterCheck(null);
        var next = afterCheck(failed(), Duration.ZERO);

        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
        assertEquals(List.of(), ran);
        assertEquals(List.of(), next);
    }

    @Test
    void aMarkerThatCannotBeWrittenOrRemovedIsLogged() throws IOException {
        afterCheck(failed());
        var marker = WireGuardReconnect.owedFile();
        Files.createDirectories(marker);
        var blocker = Files.writeString(marker.resolve("blocker"), "");
        try {
            var second = afterCheck(failed());

            assertEquals(RECONNECT, ran);
            assertEquals(List.of(
                    "warn: Could not write " + marker + ", so a restart forgets the start JClaw owes \"abundent\": "
                            + marker + ": Is a directory",
                    "warn: Could not remove " + marker + ": " + marker,
                    FIRST_RECONNECT), second);
        } finally {
            Files.delete(blocker);
            Files.delete(marker);
        }
    }

    @Test
    void anOwedStartThatKeepsFailingIsLoggedOncePerOutage() {
        answers.put("start abundent", new Result(1, "", "start connection: failed\n", false));

        afterCheck(failed());
        afterCheck(failed());
        ran.clear();
        var third = afterCheck(failed());
        var fourth = afterCheck(failed());

        assertEquals(List.of("status abundent", "start abundent", "status abundent", "start abundent"), ran);
        assertEquals(List.of(), third);
        assertEquals(List.of(), fourth);
    }

    @Test
    void anOwedTunnelStillConnectingIsLeftToConnectAndLoggedOnceConnected() {
        startLeadsTo = "Connecting";

        afterCheck(failed(), Duration.ZERO);
        var second = afterCheck(failed(), Duration.ZERO);
        ran.clear();
        var connecting = afterCheck(failed(), Duration.ZERO);
        var afterConnecting = new ArrayList<>(ran);
        tunnels.put("abundent", "Connected");
        ran.clear();
        var connected = afterCheck(failed(), Duration.ZERO);
        var afterConnected = new ArrayList<>(ran);
        ran.clear();
        var later = afterCheck(failed(), Duration.ZERO);

        assertEquals(List.of("warn: Could not reconnect " + SINCE + ": \"abundent\" was Connecting rather than "
                + "Connected after the start" + STARTS_AGAIN), second);
        assertEquals(List.of("status abundent"), afterConnecting);
        assertEquals(List.of(), connecting);
        assertEquals(List.of("status abundent"), afterConnected);
        assertEquals(List.of(FIRST_RECONNECT), connected);
        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of(), later);
    }

    @Test
    void anOwedTunnelIsNotRefusedAsDisconnected() {
        startLeadsTo = "Disconnected";

        afterCheck(failed(), Duration.ZERO);
        afterCheck(failed(), Duration.ZERO);
        startLeadsTo = "Connected";
        ran.clear();
        var third = afterCheck(failed(), Duration.ZERO);

        assertEquals(OWED_START, ran);
        assertEquals(List.of(FIRST_RECONNECT), third);
    }

    @Test
    void anAnswerEndsTheOwedStart() throws IOException {
        startLeadsTo = "Disconnected";
        afterCheck(failed(), Duration.ZERO);
        afterCheck(failed(), Duration.ZERO);
        var owedBefore = owedMarker();
        ran.clear();

        afterCheck(answered());
        var next = afterCheck(failed(), Duration.ZERO);

        assertEquals("abundent", owedBefore);
        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
        assertEquals(List.of(), ran);
        assertEquals(List.of(), next);
        assertEquals("Disconnected", tunnels.get("abundent"));
    }

    @Test
    void theCardTurnedOffEndsTheOwedStart() throws IOException {
        startLeadsTo = "Disconnected";
        afterCheck(failed(), Duration.ZERO);
        afterCheck(failed(), Duration.ZERO);
        var owedBefore = owedMarker();
        ran.clear();

        afterCheck(null);
        var next = afterCheck(failed(), Duration.ZERO);

        assertEquals("abundent", owedBefore);
        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
        assertEquals(List.of(), ran);
        assertEquals(List.of(), next);
        assertEquals("Disconnected", tunnels.get("abundent"));
    }

    @Test
    void anOwedStartThatFailsAtAnotherAddressIsLoggedOnce() {
        answers.put("start abundent", new Result(1, "", "start connection: failed\n", false));
        afterCheck(failed());
        afterCheck(failed());
        ran.clear();

        var first = afterCheck(failedAt("https://other.example.com"));
        var second = afterCheck(failedAt("https://other.example.com"));

        assertEquals(List.of("status abundent", "start abundent", "status abundent", "start abundent"), ran);
        assertEquals(List.of("warn: Could not start the WireGuard tunnel \"abundent\", which JClaw stopped: "
                + "scutil --nc start \"abundent\" exited 1: start connection: failed"), first);
        assertEquals(List.of(), second);
    }

    @Test
    void anotherAddressKeepsTheOwedStart() {
        startLeadsTo = "Disconnected";
        afterCheck(failed(), Duration.ZERO);
        afterCheck(failed(), Duration.ZERO);
        startLeadsTo = "Connected";
        ran.clear();

        var other = afterCheck(new WireGuardAccess.Check("https://other.example.com",
                WireGuardAccess.State.NOT_ANSWERING, "The address did not answer: timeout", Instant.EPOCH,
                Instant.EPOCH), Duration.ZERO);

        assertEquals(OWED_START, ran);
        assertEquals(List.of(FIRST_RECONNECT), other);
    }

    @Test
    void aCheckTheNonceLimitSkippedCountsForNothing() {
        afterCheck(failed());
        afterCheck(new WireGuardAccess.Check(URL, WireGuardAccess.State.NOT_ANSWERING, TOO_MANY_CHECKS,
                Instant.EPOCH, Instant.EPOCH));
        assertEquals(List.of(), ran);

        afterCheck(failed());

        assertEquals(RECONNECT, ran);
    }

    @Test
    void anotherAddressStartsItsOwnCount() {
        afterCheck(failed());
        afterCheck(new WireGuardAccess.Check("https://other.example.com", WireGuardAccess.State.NOT_ANSWERING,
                "The address did not answer: timeout", Instant.EPOCH, Instant.EPOCH));

        assertEquals(List.of(), ran);
    }

    // ----- the minute check and the seams -----

    @Test
    void theMinuteCheckReconnectsAndTheCardsCheckDoesNot() {
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL));
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        var refuses = client(_ -> {
            throw new IOException("timeout");
        });

        HttpFactories.runWith(refuses, () -> {
            WireGuardAccess.checkNow();
            WireGuardAccess.checkNow();
        });
        assertEquals(List.of(), ran);

        HttpFactories.runWith(refuses, () -> {
            WireGuardAccess.recheck();
            WireGuardAccess.recheck();
        });
        assertEquals(RECONNECT, ran);
    }

    @Test
    void disablingWireGuardEndsTheOwedStartSoTheTunnelStaysOffOnceItIsOnAgain() {
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL));
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        answers.put("start abundent", new Result(1, "", "start connection: failed\n", false));
        var refuses = client(_ -> {
            throw new IOException("timeout");
        });
        HttpFactories.runWith(refuses, () -> {
            WireGuardAccess.recheck();
            WireGuardAccess.recheck();
        });
        assertEquals(RECONNECT.subList(0, 5), ran);
        assertTrue(Files.exists(WireGuardReconnect.owedFile()));

        WireGuardAccess.switchOff();
        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        answers.remove("start abundent");
        ran.clear();
        var first = events(() -> HttpFactories.runWith(refuses, WireGuardAccess::recheck));
        var afterFirst = new ArrayList<>(ran);
        var second = events(() -> HttpFactories.runWith(refuses, WireGuardAccess::recheck));

        assertEquals(List.of(), afterFirst);
        assertEquals(List.of("warn: The WireGuard address https://jclaw.example.com does not answer: The address did "
                + "not answer: timeout"), first);
        assertEquals(List.of("list", "show abundent"), ran);
        assertEquals(List.of("warn: No WireGuard tunnel was reconnected: \"abundent\" is Disconnected, and JClaw "
                + "starts no tunnel it did not stop"), second);
        assertEquals("Disconnected", tunnels.get("abundent"));
    }

    @Test
    void theMinuteCheckOfAnAnsweringAddressRunsNoScutil() {
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_PUBLIC_BASE_URL, URL));
        assertNull(ConfigService.setWithSideEffects(WireGuardAccess.CFG_ENABLED, "true"));
        var answering = client(chain -> reply(chain, chain.request().url().queryParameter("nonce")));

        HttpFactories.runWith(answering, () -> {
            for (int i = 0; i < 3; i++) WireGuardAccess.recheck();
        });

        assertEquals(List.of(), ran);
    }

    @Test
    void resetPutsTheStandInsBackSoATestJvmRunsNoScutil() {
        WireGuardReconnect.resetForTest();

        var events = new ArrayList<String>();
        for (int i = 0; i < 3; i++) events.addAll(afterCheck(failed()));

        assertEquals(List.of(), events);
    }

    @Test
    void resetRemovesThisTestJvmsMarker() {
        answers.put("start abundent", new Result(1, "", "start connection: failed\n", false));
        afterCheck(failed());
        afterCheck(failed());
        assertTrue(Files.exists(WireGuardReconnect.owedFile()));

        WireGuardReconnect.resetForTest();

        assertFalse(Files.exists(WireGuardReconnect.owedFile()));
    }

    @Test
    void anOwedStartWhoseStatusFailsIsLoggedOnceAndStaysOwed() throws IOException {
        answers.put("start abundent", new Result(1, "", "start connection: failed\n", false));
        afterCheck(failed());
        afterCheck(failed());
        answers.put("status abundent", new Result(1, "", "No service\n", false));
        ran.clear();

        // The reconnect already logged its failed start in this outage, so the warning needs a new one.
        var first = afterCheck(failedAt("https://other.example.com"));
        var second = afterCheck(failedAt("https://other.example.com"));

        assertEquals(List.of("status abundent", "status abundent"), ran);
        assertEquals(List.of("warn: Could not start the WireGuard tunnel \"abundent\", which JClaw stopped: "
                + "scutil --nc status \"abundent\" exited 1: No service"), first);
        assertEquals(List.of(), second);
        assertEquals("abundent", owedMarker());
    }

    // ----- the real runner, which no test JVM hands scutil to -----

    @Test
    void theRealRunnerReportsATimeoutAnExitCodeWithItsOutputAndAProgramThatCannotStart() throws Exception {
        assertEquals(new Result(Result.NOT_STARTED, "", "", true),
                execProcess(List.of("/bin/sleep", "5"), Duration.ofMillis(200)),
                "a stop that hung may have reached the tunnel, so it must read as timed out");
        assertEquals(new Result(3, "out", "err", false),
                execProcess(List.of("/bin/sh", "-c", "printf out; printf err >&2; exit 3"), Duration.ofSeconds(5)));
        assertEquals(new Result(Result.NOT_STARTED, "", "", false),
                execProcess(List.of("/no/such/scutil", "--nc", "list"), Duration.ofSeconds(1)));
    }

    // ----- helpers -----

    private static Result execProcess(List<String> command, Duration timeout) throws ReflectiveOperationException {
        var method = WireGuardReconnect.class.getDeclaredMethod("execProcess", List.class, Duration.class);
        method.setAccessible(true);
        return (Result) method.invoke(null, command, timeout);
    }

    private static WireGuardAccess.Check failed() {
        return failedAt(URL);
    }

    private static WireGuardAccess.Check failedAt(String url) {
        return new WireGuardAccess.Check(url, WireGuardAccess.State.NOT_ANSWERING,
                "The address did not answer: timeout", Instant.EPOCH, Instant.EPOCH);
    }

    private static String owedMarker() throws IOException {
        return Files.readString(WireGuardReconnect.owedFile());
    }

    /** What a JVM that starts after this one finds: no outage and no stand-ins in memory, and the owed start's marker. */
    private void restart() throws IOException {
        var marker = WireGuardReconnect.owedFile();
        var kept = Files.readString(marker);
        WireGuardReconnect.resetForTest();
        Files.writeString(marker, kept);
        WireGuardReconnect.setRunnerForTest(recordingRunner(_ -> null));
        WireGuardReconnect.setResolverForTest(host -> dns.getOrDefault(host, Set.of()));
    }

    private static WireGuardAccess.Check answered() {
        return new WireGuardAccess.Check(URL, WireGuardAccess.State.ANSWERING, null, Instant.EPOCH, Instant.EPOCH);
    }

    /** The wireguard events {@link WireGuardReconnect#afterCheck} logs for {@code check}, as {@code level: message}. */
    private static List<String> afterCheck(WireGuardAccess.Check check) {
        return events(() -> WireGuardReconnect.afterCheck(check));
    }

    /** {@link #afterCheck(WireGuardAccess.Check)} giving a tunnel {@code settleWait} to reach each status. */
    private static List<String> afterCheck(WireGuardAccess.Check check, Duration settleWait) {
        return events(() -> WireGuardReconnect.afterCheck(check, settleWait));
    }

    private static List<String> events(Runnable body) {
        return EventLogger.captureForTest(body).stream()
                .filter(e -> "wireguard".equals(e.category()))
                .map(e -> e.level().toLowerCase() + ": " + e.message())
                .toList();
    }

    /** A runner recording each command, answering from {@code override} first, the test's answers next, and the
     *  stand-in tunnels last. */
    private WireGuardReconnect.Runner recordingRunner(Function<String, Result> override) {
        return (command, _) -> {
            var key = String.join(" ", command.subList(2, command.size()));
            ran.add(key);
            var first = override.apply(key);
            if (first != null) return first;
            var answer = answers.get(key);
            if (answer != null) return answer;
            var name = command.size() > 3 ? command.get(3) : "";
            return switch (command.get(2)) {
                case "list" -> ok(list(tunnels.entrySet().stream().map(t -> service(t.getValue(), t.getKey()))
                        .toArray(String[]::new)));
                case "show" -> ok(show(endpoints.get(name)));
                case "status" -> ok(tunnels.get(name) + "\nExtended Status <dictionary> {\n}\n");
                case "stop" -> {
                    tunnels.put(name, "Disconnected");
                    yield ok("");
                }
                case "start" -> {
                    tunnels.put(name, startLeadsTo);
                    yield ok("");
                }
                default -> ok("");
            };
        };
    }

    private static Result ok(String stdout) {
        return new Result(0, stdout, "", false);
    }

    private static String service(String status, String name) {
        return "* (" + status + ")      00000000-0000-4000-8000-000000000001 VPN (com.wireguard.macos) \"" + name
                + "\"                       [VPN:com.wireguard.macos]";
    }

    private static String list(String... services) {
        return HEADER + "\n" + String.join("\n", services) + "\n";
    }

    private static String show(String remoteAddress) {
        return service("Connected", "abundent") + "\nVPN <dictionary> {\n"
                + "  NEProviderBundleIdentifier : com.wireguard.macos.network-extension\n"
                + "  OnDemandEnabled : 0\n"
                + "  RemoteAddress : " + remoteAddress + "\n}\n"
                + "com.wireguard.macos <dictionary> {\n  UID : 501\n}\n";
    }

    private static OkHttpClient client(Interceptor stub) {
        return new OkHttpClient.Builder().addInterceptor(stub).build();
    }

    private static Response reply(Interceptor.Chain chain, String body) {
        return new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ResponseBody.create(body, null))
                .build();
    }
}
