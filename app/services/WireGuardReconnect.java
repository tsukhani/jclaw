package services;

import org.jspecify.annotations.Nullable;
import play.Play;
import services.WireGuardAccess.Check;
import services.WireGuardAccess.State;
import utils.SubprocessEnv;
import utils.TestJvm;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Reconnects the macOS WireGuard app's tunnel to the WireGuard card's server once the server's address has changed
 * (JF-1071). The app resolves its peer's endpoint name only when the tunnel starts, and on a network change only
 * rebinds its sockets, so after a move it keeps sending to the old address while it shows Connected. Two failed minute
 * checks in a row stop and start that tunnel with {@code scutil --nc}, and the app resolves the name again as it starts:
 * once an outage, and once more each time the endpoint name resolves to a new address while the outage lasts.
 *
 * <p>The tunnel is the one {@code com.wireguard.macos} service whose endpoint host resolves to an address of the
 * public base URL's host. JClaw changes no tunnel's configuration and starts no tunnel it did not stop, but owes the start
 * of one it did: each later failed check starts it while it reports Disconnected, until it is Connected, the address
 * answers or the card is off. {@link #owedFile} keeps that debt across a restart.
 */
public final class WireGuardReconnect {

    private WireGuardReconnect() {}

    /** Runs a command and returns its result. A test stands one in with {@link WireGuardReconnect#setRunnerForTest}. */
    @FunctionalInterface
    public interface Runner {
        Result run(List<String> command, Duration timeout);
    }

    /** A host's addresses, empty when it does not resolve. A test stands one in with
     *  {@link WireGuardReconnect#setResolverForTest}. */
    @FunctionalInterface
    public interface Resolver {
        Set<String> addresses(String host);
    }

    public record Result(int exitCode, String stdout, String stderr, boolean timedOut) {
        /** The exit code of a program the operating system could not start, which a timeout shares. */
        public static final int NOT_STARTED = -1;

        public boolean ok() { return exitCode == 0 && !timedOut; }

        public boolean notStarted() { return exitCode == NOT_STARTED && !timedOut; }
    }

    static final String SCUTIL = "/usr/sbin/scutil";
    static final int FAILURES_BEFORE_RECONNECT = 2;
    static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(10);
    /** How long a stopped tunnel has to report Disconnected before it is started anyway, and a started one Connected
     *  before its start counts as failed. */
    static final Duration SETTLE_WAIT = Duration.ofSeconds(5);

    private static final String CATEGORY = "wireguard";
    private static final String NC = "--nc";
    private static final String WIREGUARD_TYPE = "com.wireguard.macos";
    private static final String CONNECTED = "Connected";
    private static final String DISCONNECTED = "Disconnected";
    private static final String NOT_RECONNECTED = "No WireGuard tunnel was reconnected: ";
    private static final Duration SETTLE_POLL = Duration.ofMillis(250);

    /** {@code * (Connected)  <id> VPN (com.wireguard.macos) "office"  [VPN:com.wireguard.macos]}: status, id, kind
     *  and type, name. */
    private static final Pattern SERVICE_LINE =
            Pattern.compile("^\\s*\\*?\\s*\\(([^)]*)\\)\\s+(\\S+)\\s+(.*?)\\s*\"(.*)\"\\s+\\[[^\\]]*\\]\\s*$");
    // [ \t], not \s: under MULTILINE \s crosses a newline, so an empty RemoteAddress would take the next line's token.
    private static final Pattern REMOTE_ADDRESS = Pattern.compile("^[ \\t]*RemoteAddress[ \\t]*:[ \\t]*(\\S+)[ \\t]*$",
            Pattern.MULTILINE);

    private static final Runner NO_SCUTIL = (_, _) -> new Result(Result.NOT_STARTED, "", "", false);
    @SuppressWarnings("java:S3077") // a test seam swapped whole, never changed in place
    private static volatile @Nullable Runner runnerForTest;
    @SuppressWarnings("java:S3077") // a test seam swapped whole, never changed in place
    private static volatile @Nullable Resolver resolverForTest;

    // The outage: failed minute checks of outageUrl since it last answered.
    private static @Nullable String outageUrl;
    private static int failures;
    /** The endpoint's addresses at the outage's last reconnect, or null when none has run since the address answered. */
    private static @Nullable Set<String> reconnectedAt;
    private static boolean explained;
    /** The tunnel JClaw stopped and has not yet seen Connected again; kept when the address changes, since the tunnel
     *  stays stopped whatever the card holds. */
    private static @Nullable Owed owed;
    /** Whether this JVM has adopted or ended the debt {@link #owedFile} held at its start; from then on {@link #owed}
     *  holds the debt and the file only mirrors it, so a file that cannot be removed is not adopted again each minute. */
    private static boolean markerTakenOver;
    private static boolean startFailureLogged;

    record Service(String status, String kindAndType, String name) {
        boolean wireGuard() { return kindAndType.endsWith("(" + WIREGUARD_TYPE + ")"); }
    }

    private record Endpoint(Service service, String host, Set<String> addresses) {}

    /** A tunnel JClaw stopped, and {@code what} its reconnect logs: {@code the WireGuard tunnel "x", since ...}, or
     *  {@code ..., which JClaw stopped before it restarted} for one adopted from {@link #owedFile}. */
    private record Owed(String name, String what) {}

    /** Takes each minute check's outcome: {@code check} is null while WireGuard is off or has no address. */
    public static void afterCheck(@Nullable Check check) {
        afterCheck(check, SETTLE_WAIT);
    }

    /** {@link #afterCheck(Check)} giving a tunnel {@code settleWait} to report Disconnected after its stop and Connected
     *  after its start. */
    public static synchronized void afterCheck(@Nullable Check check, Duration settleWait) {
        if (check == null || check.state() == State.ANSWERING) {
            forget();
            return;
        }
        if (WireGuardAccess.TOO_MANY_CHECKS.equals(check.reason())) return;
        if (!check.url().equals(outageUrl)) newOutage(check.url());
        failures++;
        var debt = owed != null ? owed : adoptOwed();
        if (debt != null) {
            startOwed(runner(), debt, settleWait);
            return;
        }
        if (failures < FAILURES_BEFORE_RECONNECT) return;
        reconnectIfDue(check.url(), settleWait);
    }

    private static synchronized void reconnectIfDue(String url, Duration settleWait) {
        var runner = runner();
        var list = runner.run(List.of(SCUTIL, NC, "list"), COMMAND_TIMEOUT);
        if (list.notStarted()) return;
        if (!list.ok()) {
            explain(failure("list", null, list));
            return;
        }
        var services = services(list.stdout());
        var match = tunnelFor(runner, services, url);
        if (match == null) return;
        var previous = reconnectedAt;
        String reason;
        if (previous == null) {
            reason = url + " did not answer " + failures + " checks in a row";
        } else if (!previous.containsAll(match.addresses())) {
            reason = "its endpoint " + match.host() + " now resolves to " + listed(match.addresses()) + " rather than "
                    + listed(previous);
        } else {
            return;
        }
        var name = match.service().name();
        if (services.stream().filter(s -> s.name().equals(name)).count() > 1) {
            explain("more than one service is named " + quoted(name));
            return;
        }
        var status = match.service().status();
        if (!CONNECTED.equals(status)) {
            explain(quoted(name) + " is " + status + (DISCONNECTED.equals(status)
                    ? ", and JClaw starts no tunnel it did not stop"
                    : ", and JClaw reconnects only a tunnel that is Connected"));
            return;
        }
        reconnectedAt = match.addresses();
        var debt = new Owed(name, "the WireGuard tunnel " + quoted(name) + ", since " + reason);
        var failed = reconnect(runner, debt, settleWait);
        if (failed == null) {
            EventLogger.info(CATEGORY, "Reconnected " + debt.what());
        } else {
            EventLogger.warn(CATEGORY, "Could not reconnect " + debt.what() + ": " + failed);
        }
    }

    /** The one WireGuard tunnel whose endpoint resolves to an address of {@code url}'s host; null once
     *  {@link #explain} has said why there is none. */
    private static @Nullable Endpoint tunnelFor(Runner runner, List<Service> services, String url) {
        var tunnels = services.stream().filter(Service::wireGuard).toList();
        if (tunnels.isEmpty()) {
            explain("this computer has no WireGuard app tunnel");
            return null;
        }
        var urlHost = hostOf(url);
        var urlAddresses = urlHost == null ? Set.<String>of() : resolver().addresses(urlHost);
        if (urlHost == null || urlAddresses.isEmpty()) {
            explain((urlHost == null ? url : urlHost) + " does not resolve");
            return null;
        }
        var matches = new ArrayList<Endpoint>();
        for (var tunnel : tunnels) {
            var show = runner.run(List.of(SCUTIL, NC, "show", tunnel.name()), COMMAND_TIMEOUT);
            if (!show.ok()) {
                explain(failure("show", tunnel.name(), show));
                return null;
            }
            var host = endpointHost(show.stdout());
            if (host == null) continue;
            var addresses = resolver().addresses(host);
            if (!Collections.disjoint(addresses, urlAddresses)) matches.add(new Endpoint(tunnel, host, addresses));
        }
        if (matches.size() != 1) {
            explain(matches.isEmpty()
                    ? "no WireGuard tunnel's endpoint resolves to an address of " + urlHost
                    : matches.size() + " WireGuard tunnels' endpoints resolve to an address of " + urlHost + ": "
                            + matches.stream().map(m -> quoted(m.service().name())).collect(Collectors.joining(", ")));
            return null;
        }
        return matches.getFirst();
    }

    /** Null once the tunnel reported Disconnected after the stop and Connected after the start, else what went wrong. A
     *  stop scutil refused leaves nothing owed; one that ran, or timed out and so may have reached the tunnel, owes the
     *  start until the tunnel reports Connected. */
    private static @Nullable String reconnect(Runner runner, Owed debt, Duration settleWait) {
        var name = debt.name();
        var stop = runner.run(List.of(SCUTIL, NC, "stop", name), COMMAND_TIMEOUT);
        if (!stop.ok() && !stop.timedOut()) return failure("stop", name, stop);
        owe(debt);
        var problems = new ArrayList<String>();
        // scutil --nc stop only asks the tunnel to stop, and a start that lands while it is still disconnecting may be
        // lost; the start runs once the wait is over either way.
        if (!DISCONNECTED.equals(awaitStatus(runner, name, DISCONNECTED, settleWait))) {
            if (stop.timedOut()) problems.add(failure("stop", name, stop));
            problems.add(quoted(name) + " never reported Disconnected after the stop");
        }
        var notConnected = start(runner, name, settleWait);
        if (notConnected == null) {
            settle();
        } else {
            problems.add(notConnected);
            startFailureLogged = true;
        }
        if (problems.isEmpty()) return null;
        return String.join("; ", problems)
                + (owed == null ? "" : "; JClaw starts it again at the next failed check that finds it Disconnected");
    }

    /** A later failed check's work while JClaw owes {@code debt}'s start: start it if it reports Disconnected, wait while
     *  it is on its way, and log the reconnect once it reports Connected. */
    private static void startOwed(Runner runner, Owed debt, Duration settleWait) {
        var name = debt.name();
        var status = runner.run(List.of(SCUTIL, NC, "status", name), COMMAND_TIMEOUT);
        if (status.notStarted()) return;
        if (!status.ok()) {
            startFailed(name, failure("status", name, status));
            return;
        }
        var state = state(status);
        if (DISCONNECTED.equals(state)) {
            var notConnected = start(runner, name, settleWait);
            if (notConnected != null) {
                startFailed(name, notConnected);
                return;
            }
        } else if (!CONNECTED.equals(state)) {
            return;
        }
        settle();
        EventLogger.info(CATEGORY, "Reconnected " + debt.what());
    }

    /** Null once the tunnel reports Connected within {@code settleWait} of the start, else what went wrong. */
    private static @Nullable String start(Runner runner, String name, Duration settleWait) {
        var start = runner.run(List.of(SCUTIL, NC, "start", name), COMMAND_TIMEOUT);
        if (!start.ok()) return failure("start", name, start);
        var state = awaitStatus(runner, name, CONNECTED, settleWait);
        if (CONNECTED.equals(state)) return null;
        return quoted(name) + (state == null ? " reported no status" : " was " + state)
                + " rather than Connected after the start";
    }

    /** The tunnel's last status once it reports {@code wanted} or {@code settleWait} is over; null when
     *  {@code scutil --nc status} fails. */
    private static @Nullable String awaitStatus(Runner runner, String name, String wanted, Duration settleWait) {
        long deadline = System.nanoTime() + settleWait.toNanos();
        while (true) {
            var status = runner.run(List.of(SCUTIL, NC, "status", name), COMMAND_TIMEOUT);
            if (!status.ok()) return null;
            var state = state(status);
            if (wanted.equals(state) || System.nanoTime() - deadline >= 0) return state;
            try {
                Thread.sleep(SETTLE_POLL);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return state;
            }
        }
    }

    private static void startFailed(String name, String problem) {
        if (startFailureLogged) return;
        startFailureLogged = true;
        EventLogger.warn(CATEGORY, "Could not start the WireGuard tunnel " + quoted(name) + ", which JClaw stopped: "
                + problem);
    }

    private static void explain(String why) {
        if (explained) return;
        explained = true;
        EventLogger.warn(CATEGORY, NOT_RECONNECTED + why);
    }

    private static synchronized void newOutage(@Nullable String url) {
        outageUrl = url;
        failures = 0;
        reconnectedAt = null;
        explained = false;
        startFailureLogged = false;
    }

    private static void forget() {
        newOutage(null);
        if (owed != null || !markerTakenOver) settle();
    }

    // ===================== the owed start across a restart =====================

    /** Where JClaw records the tunnel it owes a start, so a restart keeps the debt. Each test JVM, which shares the
     *  checkout, keeps its own. */
    public static Path owedFile() {
        var root = Play.applicationPath.toPath();
        return Play.runningInTestMode()
                ? root.resolve("tmp/test-wireguard").resolve(TestJvm.number()).resolve("wireguard-reconnect.owed")
                : root.resolve("data/wireguard-reconnect.owed");
    }

    private static synchronized void owe(Owed debt) {
        owed = debt;
        markerTakenOver = true;
        var file = owedFile();
        try {
            var dir = file.toAbsolutePath().getParent();
            if (dir != null) Files.createDirectories(dir);
            Files.writeString(file, debt.name());
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Could not write " + file + ", so a restart forgets the start JClaw owes "
                    + quoted(debt.name()) + ": " + e.getMessage());
        }
    }

    /** Ends the debt: the tunnel is Connected, the address answers or the card is off. */
    private static synchronized void settle() {
        owed = null;
        markerTakenOver = true;
        var file = owedFile();
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Could not remove " + file + ": " + e.getMessage());
        }
    }

    /** The start the JVM before a restart owed, which this JVM now owes; null when it owed none. */
    private static synchronized @Nullable Owed adoptOwed() {
        if (markerTakenOver) return null;
        markerTakenOver = true;
        var file = owedFile();
        if (!Files.exists(file)) return null;
        String name;
        try {
            name = Files.readString(file).strip();
        } catch (IOException e) {
            EventLogger.warn(CATEGORY, "Could not read " + file + ": " + e.getMessage());
            return null;
        }
        if (name.isEmpty()) return null;
        owed = new Owed(name, "the WireGuard tunnel " + quoted(name) + ", which JClaw stopped before it restarted");
        return owed;
    }

    private static String failure(String verb, @Nullable String name, Result result) {
        var command = "scutil " + NC + " " + verb + (name == null ? "" : " " + quoted(name));
        if (result.timedOut()) return command + " did not finish within " + COMMAND_TIMEOUT.toSeconds() + " s";
        var stderr = result.stderr().strip();
        return command + " exited " + result.exitCode() + (stderr.isEmpty() ? "" : ": " + stderr);
    }

    private static String quoted(String name) {
        return "\"" + name + "\"";
    }

    private static String listed(Set<String> addresses) {
        return String.join(", ", new TreeSet<>(addresses));
    }

    /** {@code scutil --nc status} prints the status on its first line, then an {@code Extended Status} dictionary. */
    private static String state(Result status) {
        return status.stdout().strip().lines().findFirst().orElse("");
    }

    // ===================== parsing =====================

    /** Each service {@code scutil --nc list} prints; the header and any line of another shape are skipped. */
    static List<Service> services(String listOutput) {
        var services = new ArrayList<Service>();
        for (var line : listOutput.lines().toList()) {
            var m = SERVICE_LINE.matcher(line);
            if (m.matches()) services.add(new Service(m.group(1).strip(), m.group(3), m.group(4)));
        }
        return services;
    }

    /** The host of {@code RemoteAddress} in {@code scutil --nc show}, without its port or an IPv6 literal's brackets;
     *  null when there is none, or when it holds no host, as with a tunnel to several peers. */
    static @Nullable String endpointHost(String showOutput) {
        var m = REMOTE_ADDRESS.matcher(showOutput);
        if (!m.find()) return null;
        var address = m.group(1);
        if (address.startsWith("[")) {
            int close = address.indexOf(']');
            return close > 1 ? address.substring(1, close) : null;
        }
        int colon = address.indexOf(':');
        if (colon < 0 || colon != address.lastIndexOf(':')) return address;
        return colon > 0 ? address.substring(0, colon) : null;
    }

    private static @Nullable String hostOf(String url) {
        try {
            return new URI(url).getHost();
        } catch (URISyntaxException _) {
            return null;
        }
    }

    // ===================== the real runner and resolver =====================

    private static Runner runner() {
        var standIn = runnerForTest;
        if (standIn != null) return standIn;
        // A test JVM runs beside the live instance, whose tunnel a real stop would cut.
        return Play.runningInTestMode() ? NO_SCUTIL : WireGuardReconnect::execProcess;
    }

    private static Resolver resolver() {
        var standIn = resolverForTest;
        return standIn != null ? standIn : WireGuardReconnect::resolve;
    }

    /** Through {@code InetAddress}, whose cache keeps an answer for the JDK's default 30 s. */
    private static Set<String> resolve(String host) {
        try {
            return Arrays.stream(InetAddress.getAllByName(host)).map(InetAddress::getHostAddress)
                    .collect(Collectors.toCollection(TreeSet::new));
        } catch (UnknownHostException _) {
            return Set.of();
        }
    }

    private static Result execProcess(List<String> command, Duration timeout) {
        // Linux and the Docker image have no scutil: nothing is started there.
        if (!Files.isExecutable(Path.of(command.getFirst()))) return new Result(Result.NOT_STARTED, "", "", false);
        var pb = new ProcessBuilder(command);
        SubprocessEnv.apply(pb);
        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            return new Result(Result.NOT_STARTED, "", e.getMessage() != null ? e.getMessage() : "exec failed", false);
        }
        // Atomic, read through toString(): the drainers write while a timed-out wait reads.
        var out = new AtomicReference<>("");
        var err = new AtomicReference<>("");
        var tOut = Thread.ofVirtual().start(() -> drain(proc.getInputStream(), out));
        var tErr = Thread.ofVirtual().start(() -> drain(proc.getErrorStream(), err));
        try {
            if (!proc.waitFor(timeout)) {
                proc.destroyForcibly();
                closeQuietly(proc.getInputStream());
                closeQuietly(proc.getErrorStream());
                joinQuietly(tOut);
                joinQuietly(tErr);
                return new Result(Result.NOT_STARTED, out.toString(), err.toString(), true);
            }
            joinQuietly(tOut);
            joinQuietly(tErr);
            return new Result(proc.exitValue(), out.toString(), err.toString(), false);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            closeQuietly(proc.getInputStream());
            closeQuietly(proc.getErrorStream());
            return new Result(Result.NOT_STARTED, out.toString(), err.toString(), true);
        }
    }

    private static void drain(InputStream in, AtomicReference<String> sink) {
        try (in) {
            sink.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException _) {
            // Partial output still says enough for the log.
        }
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException _) {
            // Already tearing the process down.
        }
    }

    private static void joinQuietly(Thread t) {
        try {
            t.join(Duration.ofSeconds(2));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    // ===================== test seams =====================

    /** Every {@code scutil} command runs through {@code runner} until set back to null. */
    public static void setRunnerForTest(@Nullable Runner runner) {
        runnerForTest = runner;
    }

    /** Every host resolves through {@code resolver} until set back to null. */
    public static void setResolverForTest(@Nullable Resolver resolver) {
        resolverForTest = resolver;
    }

    /** Puts both stand-ins back to null, forgets the outage and removes this test JVM's {@link #owedFile}, as a JVM that
     *  starts with none finds it. */
    public static synchronized void resetForTest() {
        runnerForTest = null;
        resolverForTest = null;
        newOutage(null);
        owed = null;
        markerTakenOver = false;
        try {
            Files.deleteIfExists(owedFile());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
