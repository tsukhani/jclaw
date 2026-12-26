import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import controllers.ApiPrintersController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.printing.IppClient;
import services.printing.PrintTargetGuard;
import services.printing.PrinterDiscovery;
import utils.JvmShutdown;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * What a question to a printer does when the JVM begins to stop while it waits (JF-1554). Play's stop waits for every
 * open request, so the settings page's requests give up; a print job's questions go on. Each runs in a JVM of its own,
 * since a test cannot stop the one it runs in.
 */
class PrinterReadAtStopTest extends UnitTest {

    private static final String OPTIONS = "services.printing.IppClient.jobOptions(uri)";
    private static final String RASTER = "services.printing.IppClient.rasterCapabilities(uri)";
    private static final String FORMATS = "services.printing.IppClient.supportedFormats(uri)";
    private static final String REACHABLE = "services.printing.PrinterDiscovery.reachable(\"127.0.0.1\", port)";
    /** Waits as a name lookup does: no closed socket ends it. */
    private static final String ENDLESS = "endless()";

    /**
     * How long each question waits when nothing ends it early. A connection's is below OkHttp's 10 s: macOS itself
     * gives up on a loopback one after 7.8 s.
     */
    private static final long CONNECT_LIMIT_MS = 7_000;
    private static final long REACHABILITY_LIMIT_MS = 2_500;
    private static final long READ_LIMIT_MS = 30_000;

    private static final String GAVE_UP = "ENDED early: JClaw is stopping";

    private static final String PROBE = """
            import java.util.concurrent.Callable;
            import java.util.concurrent.CountDownLatch;
            import java.util.concurrent.TimeUnit;
            import java.util.stream.Stream;

            public class Probe {
                static volatile Thread questioned;

                public static void main(String[] args) throws Exception {
                    int port = Integer.parseInt(args[0]);
                    long limitMs = Long.parseLong(args[1]);
                    var uri = "ipp://127.0.0.1:" + port + "/ipp/print";
                    Callable<Object> question = () -> {
                        questioned = Thread.currentThread();
                        return QUESTION;
                    };
                    Callable<Object> request = args[2].equals("page") ? () -> utils.JvmShutdown.untilStop(question) : question;
                    if (args[3].equals("after the stop began")) {
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> ask(request, limitMs)));
                        System.exit(0);
                    }
                    var asking = Thread.ofVirtual().start(() -> ask(request, limitMs));
                    // OkHttp connects on a platform thread of its own, and only those are in getAllStackTraces.
                    org.awaitility.Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> questioned != null && Stream.concat(
                            Stream.of(questioned.getStackTrace()),
                            Thread.getAllStackTraces().values().stream().flatMap(Stream::of))
                            .anyMatch(f -> f.getClassName().equals("sun.nio.ch.NioSocketImpl") && f.getMethodName().equals("park")
                                    || f.getClassName().equals("Probe") && f.getMethodName().equals("endless")));
                    // Play's own hook: the stop goes on once the open request has ended.
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                        System.out.println("STOPPING");
                        try {
                            asking.join();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));
                    System.exit(0);
                }

                static Object endless() throws InterruptedException {
                    // Past every limit here, so a wait the stop does not end fails its test instead of hanging the run.
                    new CountDownLatch(1).await(READ_LIMIT_MS + 5_000, TimeUnit.MILLISECONDS);
                    return "nothing";
                }

                static void ask(Callable<Object> request, long limitMs) {
                    long began = System.nanoTime();
                    String said;
                    try {
                        said = String.valueOf(request.call());
                    } catch (Exception e) {
                        said = e.getMessage();
                    }
                    long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
                    System.out.println("ENDED " + (tookMs < limitMs ? "early" : "at its limit") + ": " + said);
                }
            }
            """;

    @TempDir
    Path dir;

    @Test
    void thePagesRequestsGiveUpOnAPrinterThatTakesNoConnectionWhenTheStopBegins() throws Exception {
        try (var printer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()); var _ = fillQueue(printer)) {
            assertEquals(Set.of("STOPPING", GAVE_UP), page(OPTIONS, printer, CONNECT_LIMIT_MS));
            assertEquals(Set.of("STOPPING", GAVE_UP), page(REACHABLE, printer, REACHABILITY_LIMIT_MS));
        }
    }

    @Test
    void theOptionsRequestGivesUpOnAPrinterThatTakesTheConnectionAndSaysNothing() throws Exception {
        for (var question : List.of(OPTIONS, RASTER)) {
            try (var printer = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
                assertEquals(Set.of("STOPPING", GAVE_UP), page(question, printer, READ_LIMIT_MS), question);
                assertTrue(wasContacted(printer), question + " had reached the printer");
            }
        }
    }

    @Test
    void aRequestGivesUpOnAQuestionNothingCanEnd() throws Exception {
        try (var printer = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            assertEquals(Set.of("STOPPING", GAVE_UP), page(ENDLESS, printer, READ_LIMIT_MS));
        }
    }

    @Test
    void aRequestMadeOnceTheStopHasBegunDoesNotContactThePrinter() throws Exception {
        try (var printer = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            for (var question : List.of(OPTIONS, REACHABLE)) {
                assertEquals(Set.of(GAVE_UP),
                        probe(question, printer, REACHABILITY_LIMIT_MS, "page", "after the stop began", null), question);
            }
            assertFalse(wasContacted(printer), "nothing reached the printer");
        }
    }

    @Test
    void aPrintJobsQuestionsStillWaitForThePrinter() throws Exception {
        for (var question : List.of(FORMATS, RASTER)) {
            try (var printer = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
                assertEquals(Set.of("STOPPING", "ENDED early: IPP request failed: HTTP 503"),
                        probe(question, printer, READ_LIMIT_MS, "print job", "while it waits", printer), question);
            }
        }
        try (var printer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()); var _ = fillQueue(printer)) {
            assertEquals(Set.of("STOPPING", "ENDED at its limit: false"),
                    probe(REACHABLE, printer, REACHABILITY_LIMIT_MS, "print job", "while it waits", null));
        }
    }

    @Test
    void anAnsweredOrFailedQuestionLeavesNothingRegisteredForTheStop() throws Exception {
        var source = dir.resolve("Registered.java");
        Files.writeString(source, """
                import java.util.Map;

                public class Registered {
                    static int hooks() throws Exception {
                        var field = Class.forName("java.lang.ApplicationShutdownHooks").getDeclaredField("hooks");
                        field.setAccessible(true);
                        return ((Map<?, ?>) field.get(null)).size();
                    }

                    public static void main(String[] args) throws Exception {
                        utils.JvmShutdown.untilStop(() -> 0);
                        int before = hooks();
                        System.out.println("ENDED during: " + (utils.JvmShutdown.untilStop(Registered::hooks) - before));
                        System.out.println("ENDED answered: " + (hooks() - before));
                        try {
                            utils.JvmShutdown.untilStop(() -> { throw new java.io.IOException("no route to host"); });
                        } catch (java.io.IOException e) {
                            System.out.println("ENDED failed: " + (hooks() - before) + " " + e.getMessage());
                        }
                    }
                }
                """);

        assertEquals(Set.of("ENDED during: 1", "ENDED answered: 0", "ENDED failed: 0 no route to host"),
                run(source, List.of(), null));
    }

    @Test
    void aFaultInTheQuestionReachesTheRequestAsItIs() {
        var fault = new IllegalStateException("a defect, not a silent printer");

        assertSame(fault, assertThrows(IllegalStateException.class, () -> JvmShutdown.untilStop(() -> {
            throw fault;
        })));
    }

    @Test
    void bothOfThePagesRequestsAskThePrinterOnlyThroughUntilStop() {
        var controller = new ClassFileImporter().importClasses(ApiPrintersController.class).get(ApiPrintersController.class);
        var questions = controller.getMethodCallsFromSelf().stream()
                .filter(call -> call.getTargetOwner().isEquivalentTo(IppClient.class)
                        || call.getTargetOwner().isEquivalentTo(PrintTargetGuard.class)
                        || call.getTargetOwner().isEquivalentTo(PrinterDiscovery.class) && call.getName().equals("reachable"))
                .collect(Collectors.partitioningBy(JavaAccess::isDeclaredInLambda,
                        Collectors.mapping(JavaAccess::getName, Collectors.toCollection(TreeSet::new))));
        assertEquals(Set.of("isForbiddenDestination", "jobOptions", "rasterCapabilities", "reachable"), questions.get(true));
        assertEquals(Set.of(), questions.get(false));

        assertEquals(Set.of("options", "defaultStatus"), controller.getMethodCallsFromSelf().stream()
                .filter(call -> call.getTargetOwner().isEquivalentTo(JvmShutdown.class) && call.getName().equals("untilStop"))
                .map(call -> call.getOrigin().getName()).collect(Collectors.toSet()));
    }

    private Set<String> page(String question, ServerSocket printer, long limitMs) throws Exception {
        return probe(question, printer, limitMs, "page", "while it waits", null);
    }

    /** What the child printed; {@code answering} is the printer that answers only once the child is stopping. */
    private Set<String> probe(String question, ServerSocket printer, long limitMs, String asker, String when,
                              ServerSocket answering) throws Exception {
        var source = dir.resolve("Probe.java");
        Files.writeString(source, PROBE.replace("QUESTION", question).replace("READ_LIMIT_MS", String.valueOf(READ_LIMIT_MS)));
        return run(source, List.of(String.valueOf(printer.getLocalPort()), String.valueOf(limitMs), asker, when), answering);
    }

    /** A set, since the JVM runs its shutdown hooks at once and their lines come in either order. */
    private static Set<String> run(Path source, List<String> args, ServerSocket answering) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--add-opens", "java.base/java.lang=ALL-UNNAMED", "-cp",
                Path.of("build/classes/java/main").toAbsolutePath() + File.pathSeparator + System.getProperty("java.class.path"),
                source.toString()));
        command.addAll(args);
        var errors = source.resolveSibling("stderr.txt");
        var process = new ProcessBuilder(command).redirectError(errors.toFile()).start();
        var lines = new TreeSet<String>();
        try (var out = new BufferedReader(process.inputReader(StandardCharsets.UTF_8))) {
            for (var line = out.readLine(); line != null; line = out.readLine()) {
                if (line.startsWith("ENDED") || line.equals("STOPPING")) lines.add(line);
                if (answering != null && line.equals("STOPPING")) answerUnavailable(answering);
            }
        }
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the probe JVM exited");
        assertEquals(0, process.exitValue(), () -> lines + "\n" + read(errors));
        return lines;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            return e.toString();
        }
    }

    private static void answerUnavailable(ServerSocket printer) throws IOException {
        try (var asked = printer.accept()) {
            asked.getOutputStream().write("HTTP/1.1 503 Busy\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
        }
    }

    /** Fills the queue of connections {@code printer} never takes, so the next one gets no answer at all. */
    private static AutoCloseable fillQueue(ServerSocket printer) throws IOException {
        var queued = new ArrayList<Socket>();
        for (int i = 0; i < 200; i++) {
            var socket = new Socket();
            queued.add(socket);
            try {
                socket.connect(new InetSocketAddress(printer.getInetAddress(), printer.getLocalPort()), 300);
            } catch (SocketTimeoutException _) {
                return () -> {
                    for (var open : queued) open.close();
                };
            }
        }
        throw new IllegalStateException("200 connections were all taken");
    }

    /** A connection the child made stays in the queue after the child has gone. */
    private static boolean wasContacted(ServerSocket printer) throws IOException {
        printer.setSoTimeout(200);
        try (var _ = printer.accept()) {
            return true;
        } catch (SocketTimeoutException _) {
            return false;
        }
    }
}
