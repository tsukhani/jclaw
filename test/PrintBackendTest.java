import com.hp.jipp.encoding.AttributeGroup;
import com.hp.jipp.encoding.IppInputStream;
import com.hp.jipp.encoding.IppOutputStream;
import com.hp.jipp.encoding.IppPacket;
import com.hp.jipp.encoding.Resolution;
import com.hp.jipp.encoding.ResolutionUnit;
import com.hp.jipp.encoding.Tag;
import com.hp.jipp.model.JobState;
import com.hp.jipp.model.Operation;
import com.hp.jipp.model.Status;
import com.hp.jipp.model.Types;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.printing.DiscoveredPrinter;
import services.printing.IppClient;
import services.printing.JobAttributes;
import services.printing.LpdClient;
import services.printing.PrintDispatcher;
import services.printing.PrintFormatNegotiator;
import services.printing.PrintProtocol;
import services.printing.PrinterDiscovery;
import services.printing.PwgRasterEncoder;
import services.printing.RawSocketClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * The two print backends that can be exercised without a printer (JCLAW-911).
 *
 * <p>Both run against a loopback {@link ServerSocket} on an ephemeral port, so
 * these are real protocol round-trips rather than mocks — the LPD test asserts
 * the exact RFC 1179 byte sequence a daemon would receive. What they cannot
 * cover is a real printer's interpretation of those bytes; see the IPP path,
 * which has no equivalent test for exactly that reason.
 */
class PrintBackendTest extends UnitTest {

    /** What a fake daemon received: the two command lines and the two payloads. */
    private record LpdExchange(String queueCommand, String controlHeader, String control,
                               String dataHeader, byte[] data) {}

    /**
     * A minimal but real RFC 1179 receiver.
     *
     * <p>Reads by the protocol's own framing — line, then exactly the byte count the
     * header declared — rather than draining whatever happens to be buffered. An
     * earlier version of this helper acked up front and read on {@code available()},
     * which passed or failed depending on how the client's writes coalesced; that is
     * a flaky harness, and a flaky harness is worse than no test. Reading by length
     * also makes the declared counts part of what is asserted.
     */
    private static CompletableFuture<LpdExchange> lpdDaemon(ServerSocket server) {
        return CompletableFuture.supplyAsync(() -> {
            try (var socket = server.accept()) {
                var in = socket.getInputStream();
                var out = socket.getOutputStream();

                var queueCommand = readLine(in);
                ack(out);

                var controlHeader = readLine(in);
                ack(out);
                var control = new String(readExactly(in, payloadLength(controlHeader)),
                        StandardCharsets.US_ASCII);
                readExactly(in, 1); // trailing NUL
                ack(out);

                var dataHeader = readLine(in);
                ack(out);
                var data = readExactly(in, payloadLength(dataHeader));
                readExactly(in, 1); // trailing NUL
                ack(out);

                return new LpdExchange(queueCommand, controlHeader, control, dataHeader, data);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static void ack(OutputStream out) throws IOException {
        out.write(0);
        out.flush();
    }

    /** Byte count from a {@code \002<len> SP <name>} header. */
    private static int payloadLength(String header) {
        // Skip the leading subcommand byte, take up to the space.
        var body = header.substring(1);
        return Integer.parseInt(body.substring(0, body.indexOf(' ')));
    }

    private static String readLine(InputStream in) throws IOException {
        var sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            sb.append((char) c);
        }
        return sb.toString();
    }

    /** Block until exactly {@code n} bytes have arrived — no partial reads. */
    private static byte[] readExactly(InputStream in, int n) throws IOException {
        var buf = new byte[n];
        int read = 0;
        while (read < n) {
            int got = in.read(buf, read, n - read);
            if (got == -1) {
                throw new IOException("stream ended after " + read + " of " + n + " bytes");
            }
            read += got;
        }
        return buf;
    }

    @Test
    void lpdSendsTheRfc1179Sequence() throws Exception {
        try (var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            var daemon = lpdDaemon(server);
            var document = "PDFBYTES".getBytes(StandardCharsets.UTF_8);
            LpdClient.print("127.0.0.1", server.getLocalPort(), "lp", "invoice.pdf",
                    "tester", document, 5000);

            var seen = daemon.get(10, TimeUnit.SECONDS);

            // \002 + queue is "receive a printer job".
            assertEquals("\002lp", seen.queueCommand());
            // Control file is subcommand \002, data file \003.
            assertTrue(seen.controlHeader().startsWith("\002"), seen.controlHeader());
            assertTrue(seen.dataHeader().startsWith("\003"), seen.dataHeader());
            assertTrue(seen.controlHeader().contains("cfA"),
                    "control file name should use the cfA<id> convention: " + seen.controlHeader());
            assertTrue(seen.dataHeader().contains("dfA"),
                    "data file name should use the dfA<id> convention: " + seen.dataHeader());

            // The daemon read both payloads using ONLY the declared byte counts, so
            // arriving intact proves the length headers were correct — a wrong count
            // desynchronizes the stream and fails in readExactly.
            assertArrayEquals(document, seen.data());
            assertTrue(seen.control().contains("Ptester"), seen.control());
            assertTrue(seen.control().contains("Jinvoice.pdf"), seen.control());
        }
    }

    @Test
    void lpdControlFileUsesRawPrintNotFormattedText() {
        var control = new String(
                LpdClient.buildControlFile("host", "user", "report.pdf", "dfA001host"),
                StandardCharsets.US_ASCII);

        // 'l' prints the file verbatim; 'f' would make the daemon treat a PDF as
        // ASCII and paginate it into hundreds of pages of garbage.
        assertTrue(control.contains("\nldfA001host\n") || control.startsWith("ldfA001host\n")
                        || control.contains("ldfA001host"),
                "control file must request raw ('l') printing, got: " + control);
        assertFalse(control.contains("\nfdfA001host"), "must not request formatted ('f') printing");
        assertTrue(control.contains("Hhost"), "control file records the originating host");
        assertTrue(control.contains("Puser"), "control file records the submitting user");
    }

    @Test
    void lpdRejectsControlFileInjectionViaJobName() {
        // Control-file records are newline-delimited, so a newline in a job name
        // would inject an extra record the daemon reads as a command. Job names
        // come from model-supplied arguments, so this is reachable.
        var evil = LpdClient.safeToken("job\nUdfA000evil\nHattacker");
        assertFalse(evil.contains("\n"), "newlines must not survive into a control-file value");

        var control = new String(
                LpdClient.buildControlFile("h", "u", "job\nHattacker", "dfA001h"),
                StandardCharsets.US_ASCII);

        // The invariant is about RECORDS, not substrings. Sanitizing turns
        // "job\nHattacker" into "job_Hattacker", so the text "Hattacker" still
        // appears — harmlessly, inside the J record. What must not happen is a
        // second line STARTING with H, which is what the daemon would parse as a
        // host record. Asserting on the substring instead would fail on correct code.
        var hostRecords = control.lines().filter(l -> l.startsWith("H")).toList();
        assertEquals(List.of("Hh"), hostRecords,
                "exactly one H record, and not the injected one: " + control);
        assertFalse(control.lines().anyMatch(String::isEmpty),
                "a blank record would mean a stray newline survived: " + control);
    }

    @Test
    void lpdSurfacesADaemonRefusal() throws Exception {
        try (var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            // Non-zero first ack = refusal. Reporting this as success is how a job
            // silently vanishes, so it must throw.
            CompletableFuture.runAsync(() -> {
                try (var socket = server.accept()) {
                    socket.getOutputStream().write(2);
                    socket.getOutputStream().flush();
                } catch (IOException _) {
                    // Test server; the assertion is on the client side.
                }
            });
            var port = server.getLocalPort();
            var boom = assertThrows(IOException.class, () ->
                    LpdClient.print("127.0.0.1", port, "lp", "j", "u",
                            "x".getBytes(StandardCharsets.UTF_8), 5000));
            assertTrue(boom.getMessage().contains("refused"), boom.getMessage());
        }
    }

    @Test
    void rawSocketStreamsTheDocumentVerbatim() throws Exception {
        try (var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            var received = CompletableFuture.supplyAsync(() -> {
                try (var socket = server.accept()) {
                    return socket.getInputStream().readAllBytes();
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });

            var payload = "%PDF-1.7 raw stream".getBytes(StandardCharsets.UTF_8);
            RawSocketClient.print("127.0.0.1", server.getLocalPort(), payload, 5000);

            // Raw socket adds no framing at all — byte-for-byte, or the printer
            // gets a corrupt document.
            assertArrayEquals(payload, received.get(10, TimeUnit.SECONDS));
        }
    }

    // ─── Addressing ───

    @Test
    void ippUriHonorsTheAdvertisedResourcePath() {
        var withRp = new DiscoveredPrinter("HP", "10.0.0.5", 631,
                PrintProtocol.IPP, Map.of("rp", "ipp/print"));
        // TXT records omit the leading slash by convention; the URI needs it.
        assertEquals("ipp://10.0.0.5:631/ipp/print", withRp.ippUri());

        var noRp = new DiscoveredPrinter("HP", "10.0.0.5", 631, PrintProtocol.IPP, Map.of());
        assertEquals("ipp://10.0.0.5:631/ipp/print", noRp.ippUri());

        var secure = new DiscoveredPrinter("HP", "10.0.0.5", 631,
                PrintProtocol.IPPS, Map.of("rp", "/secure/print"));
        assertEquals("ipps://10.0.0.5:631/secure/print", secure.ippUri());
    }

    @Test
    void protocolsMapToTheirDnsSdServiceTypes() {
        assertEquals("_ipp._tcp.local.", PrintProtocol.IPP.serviceType());
        assertEquals("_ipps._tcp.local.", PrintProtocol.IPPS.serviceType());
        assertEquals("_pdl-datastream._tcp.local.", PrintProtocol.RAW.serviceType());
        assertEquals("_printer._tcp.local.", PrintProtocol.LPD.serviceType());

        // All four AC-listed service types are covered — that list is the contract.
        assertEquals(4, PrintProtocol.values().length);
    }

    @Test
    void directAddressingFallsBackToTheProtocolDefaultPort() {
        assertEquals(631, PrinterDiscovery.direct("printer.local", null, PrintProtocol.IPP).port());
        assertEquals(9100, PrinterDiscovery.direct("printer.local", null, PrintProtocol.RAW).port());
        assertEquals(515, PrinterDiscovery.direct("printer.local", null, PrintProtocol.LPD).port());
        assertEquals(1234, PrinterDiscovery.direct("printer.local", 1234, PrintProtocol.IPP).port());
        // No protocol given → IPP, the only backend that can report back.
        assertEquals(PrintProtocol.IPP, PrinterDiscovery.direct("p", null, null).protocol());
    }

    @Test
    void reachabilityDistinguishesAListeningPortFromAClosedOne() throws Exception {
        int port;
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = server.getLocalPort();
            assertTrue(PrinterDiscovery.reachable("127.0.0.1", port),
                    "a listening socket must read as reachable");
        }
        // Same port, now closed — without this half the check could return true for
        // everything and still pass, which is what a stale-default badge must never do.
        assertFalse(PrinterDiscovery.reachable("127.0.0.1", port),
                "a closed port must read as unreachable");
    }

    @Test
    void reachabilityRejectsAnUnusableAddressWithoutWaiting() {
        // Blank host and non-port answer immediately rather than burning the timeout
        // on a settings page load.
        assertFalse(PrinterDiscovery.reachable(null, 631));
        assertFalse(PrinterDiscovery.reachable("", 631));
        assertFalse(PrinterDiscovery.reachable("127.0.0.1", 0));
    }

    // ─── Job attributes ───

    @Test
    void jobAttributesValidateAgainstTheRfcKeywordSets() {
        assertNull(new JobAttributes("two-sided-long-edge", "monochrome", "iso_a4_210x297mm")
                .validationError());
        assertNull(JobAttributes.DEFAULTS.validationError());

        assertNotNull(new JobAttributes("duplex", null, null).validationError());
        assertNotNull(new JobAttributes(null, "grayscale", null).validationError());

        // media is deliberately open: its vocabulary spans PWG size names and
        // vendor tray names, so a closed list would reject valid input.
        assertNull(new JobAttributes(null, null, "vendor-tray-7").validationError());
    }

    @Test
    void aFallbackBackendReportsThatItDroppedTheAttributes() throws Exception {
        // The point of the whole droppedAttributes field. A duplex request that
        // falls back to port 9100 prints single-sided, and the operator would
        // otherwise learn that from the paper.
        try (var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture.runAsync(() -> {
                try (var socket = server.accept()) {
                    socket.getInputStream().readAllBytes();
                } catch (IOException _) {
                    // Test sink; the assertion is on the dispatcher's outcome.
                }
            });

            var printer = PrinterDiscovery.direct("127.0.0.1", server.getLocalPort(),
                    PrintProtocol.RAW);
            var outcome = PrintDispatcher.print(printer, "job", "tester",
                    "application/pdf", "x".getBytes(StandardCharsets.UTF_8),
                    new JobAttributes("two-sided-long-edge", "monochrome", null));

            assertEquals(PrintProtocol.RAW, outcome.protocol());
            assertFalse(outcome.verified(), "raw socket cannot confirm anything");
            assertNotNull(outcome.droppedAttributes(),
                    "a raw-socket job must report that the attributes were not applied");
            assertTrue(outcome.droppedAttributes().contains("two-sided-long-edge"),
                    outcome.droppedAttributes());
        }
    }

    @Test
    void aFallbackWithNoAttributesRequestedReportsNothingDropped() throws Exception {
        try (var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture.runAsync(() -> {
                try (var socket = server.accept()) {
                    socket.getInputStream().readAllBytes();
                } catch (IOException _) {
                    // Test sink.
                }
            });

            var printer = PrinterDiscovery.direct("127.0.0.1", server.getLocalPort(),
                    PrintProtocol.RAW);
            var outcome = PrintDispatcher.print(printer, "job", "tester",
                    "application/pdf", "x".getBytes(StandardCharsets.UTF_8),
                    JobAttributes.DEFAULTS);

            // Nothing was asked for, so nothing was lost — warning here would be noise
            // that trains the operator to ignore the real one.
            assertNull(outcome.droppedAttributes());
        }
    }

    @Test
    void oneDeviceIsOneRowAtItsMostCapableProtocol() {
        // A printer advertises several service types on different ports — the
        // Canon answers on 631, 9100 and 515 — and each browse returns it
        // separately. Keying the merge by port showed the operator the same
        // device three times, each row a different protocol, with no indication
        // which to choose.
        var ipp = new DiscoveredPrinter("Canon", "192.168.1.60", 631,
                PrintProtocol.IPP, Map.of());
        var raw = new DiscoveredPrinter("Canon", "192.168.1.60", 9100,
                PrintProtocol.RAW, Map.of());
        var lpd = new DiscoveredPrinter("Canon", "192.168.1.60", 515,
                PrintProtocol.LPD, Map.of());

        // PrintProtocol is declared in capability order, so the ordinal is the
        // ranking — IPP is the only backend that can report a job id back.
        assertTrue(ipp.protocol().compareTo(raw.protocol()) < 0);
        assertTrue(raw.protocol().compareTo(lpd.protocol()) < 0);

        // Whichever browse returns first, the surviving row must be the IPP one:
        // the browses run in parallel, so arrival order is not deterministic and
        // a first-wins merge would pick differently between scans.
        for (var order : List.of(List.of(ipp, raw, lpd), List.of(lpd, raw, ipp),
                List.of(raw, lpd, ipp))) {
            var merged = new LinkedHashMap<String, DiscoveredPrinter>();
            for (var p : order) {
                merged.merge(p.host(), p,
                        (a, b) -> a.protocol().compareTo(b.protocol()) <= 0 ? a : b);
            }
            assertEquals(1, merged.size(), "one device is one row");
            assertEquals(PrintProtocol.IPP, merged.values().iterator().next().protocol(),
                    "arrival order " + order.stream().map(p -> p.protocol().name()).toList());
        }
    }

    @Test
    void discoveryBindsToRealInterfacesNotLoopback() {
        var addresses = PrinterDiscovery.multicastAddresses();

        // The bug this pins, found only against real hardware: discovery used
        // InetAddress.getLocalHost(), which on macOS resolves the hostname to
        // 127.0.0.1. JmDNS bound to loopback and heard nothing, while the OS's own
        // dns-sd saw the printer on all four service types. Discovery returned an
        // empty list on a network with a printer sitting on it — indistinguishable
        // from "no printers", which is why no test caught it.
        for (var a : addresses) {
            assertFalse(a.isLoopbackAddress(),
                    "loopback can never carry mDNS to a printer: " + a);
            assertFalse(a.isAnyLocalAddress(), "wildcard is not a browsable interface: " + a);
        }
        // CI may legitimately have none; what must not happen is loopback being
        // offered as though it were usable.
        assertNotNull(addresses);
    }

    @Test
    void discoveryDegradesToEmptyRatherThanThrowing() {
        // CI and containers routinely have no multicast route. "No printers found"
        // is the honest answer there; a stack trace would suggest a bug.
        assertNotNull(PrinterDiscovery.discover(Duration.ofMillis(50)));
    }

    // ─── Reach, and what the failure says (JCLAW-1229) ───

    @Test
    void aPinnedProtocolIsTheOnlyBackendTried() {
        // One destination became three dialed ports — 631, 9100 and 515. That is the
        // fallback's value for a printer the operator chose, and pure reach for an
        // address the model named, so a named protocol switches the ladder off.
        var raw = PrinterDiscovery.direct("192.0.2.9", 9100, PrintProtocol.RAW);

        assertEquals(List.of(PrintProtocol.RAW), PrintDispatcher.backendOrder(raw, true));
        assertEquals(List.of(PrintProtocol.RAW, PrintProtocol.IPP, PrintProtocol.LPD),
                PrintDispatcher.backendOrder(raw, false),
                "the ladder must survive for a destination nobody pinned");
    }

    @Test
    void anExhaustedJobReportsNoTransportDetail() throws Exception {
        // The per-backend text used to echo the transport exception, which separates
        // "connection refused" from "timed out" — the difference between a closed and
        // a filtered port. That made an aggregated print failure a port scanner the
        // model could read, so the phrasing is now fixed per protocol.
        int deadPort;
        try (var probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            deadPort = probe.getLocalPort();
        }
        var target = PrinterDiscovery.direct("127.0.0.1", deadPort, PrintProtocol.RAW);

        var boom = assertThrows(IOException.class, () -> PrintDispatcher.print(
                target, "job", "user", "text/plain", "x".getBytes(StandardCharsets.UTF_8),
                JobAttributes.DEFAULTS, Map.of(), true));

        assertTrue(boom.getMessage().contains("RAW: no response"), boom.getMessage());
        assertFalse(boom.getMessage().toLowerCase().contains("refus"),
                "the transport verdict must not reach the model: " + boom.getMessage());
        assertFalse(boom.getMessage().contains(String.valueOf(deadPort)),
                "nor the port it was learned from: " + boom.getMessage());
    }

    /**
     * A printer that takes PWG raster at 600 DPI in gray and nothing else, as an AirPrint-class one does. Each Print-Job
     * it accepts adds its document to {@code printed}, and each request its operation to {@code asked}.
     */
    private static HttpServer rasterPrinter(List<String> asked, List<byte[]> printed) throws IOException {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] document;
            IppPacket request;
            try (var in = new IppInputStream(exchange.getRequestBody())) {
                request = in.readPacket();
                document = in.readAllBytes();
            }
            asked.add(request.getOperation().getName());
            AttributeGroup answer;
            if (request.getOperation().equals(Operation.printJob)) {
                printed.add(document);
                answer = AttributeGroup.groupOf(Tag.jobAttributes, Types.jobId.of(7), Types.jobState.of(JobState.pending));
            } else {
                answer = AttributeGroup.groupOf(Tag.printerAttributes,
                        Types.documentFormatSupported.of("image/pwg-raster"),
                        Types.pwgRasterDocumentTypeSupported.of("sgray_8"),
                        Types.pwgRasterDocumentResolutionSupported.of(new Resolution(600, 600, ResolutionUnit.dotsPerInch)));
            }
            exchange.getResponseHeaders().add("Content-Type", "application/ipp");
            exchange.sendResponseHeaders(200, 0);
            try (var out = new IppOutputStream(exchange.getResponseBody())) {
                out.write(new IppPacket(Status.successfulOk, request.getRequestId(),
                        AttributeGroup.groupOf(Tag.operationAttributes, Types.attributesCharset.of("utf-8"),
                                Types.attributesNaturalLanguage.of("en")), answer));
            }
        });
        server.start();
        return server;
    }

    @Test
    void aJobPastTheSizeLimitFailsNamingItAndReachesNoOtherBackend() throws Exception {
        var asked = new CopyOnWriteArrayList<String>();
        var printed = new CopyOnWriteArrayList<byte[]>();
        var server = rasterPrinter(asked, printed);
        try {
            // Not pinned, so RAW and LPD are there to fall back to: this printer would take the source on 9100, print
            // nothing and have the job reported as sent.
            var target = PrinterDiscovery.direct("127.0.0.1", server.getAddress().getPort(), PrintProtocol.IPP);
            var text = "hello printer".getBytes(StandardCharsets.UTF_8);

            var refused = assertThrows(IOException.class, () -> PwgRasterEncoder.callWithLimitForTest(5000,
                    () -> PrintDispatcher.print(target, "job", "user", "text/plain", text, JobAttributes.DEFAULTS)));

            assertEquals("The job passes the 5000-byte limit once rendered for this printer, so nothing was sent. "
                    + "Print fewer pages at a time.", refused.getMessage());
            assertEquals(List.of("Get-Printer-Attributes", "Get-Printer-Attributes"), asked);
            assertEquals(List.of(), printed);

            // The same job under the limit is printed.
            var outcome = PrintDispatcher.print(target, "job", "user", "text/plain", text, JobAttributes.DEFAULTS);

            assertEquals(PrintProtocol.IPP, outcome.protocol());
            assertEquals(7, outcome.jobId());
            assertEquals(List.of(), outcome.skipped());
            assertEquals(1, printed.size());
            assertArrayEquals(PrintFormatNegotiator.prepare(text, "text/plain", Set.of("image/pwg-raster"),
                    JobAttributes.DEFAULTS, new IppClient.RasterCapabilities(600, true, Set.of("sgray_8"), null))
                    .document(), printed.getFirst());
        } finally {
            server.stop(0);
        }
    }

    /**
     * JmDNS {@code close()} costs about 2 s whatever the browse window — 2008 ms for a bare create-then-close
     * (JCLAW-1254) — so a browse that waits on it pays that every call. What keeps {@code discover} tracking its
     * timeout is that the close runs on a thread of its own.
     *
     * <p>Asserted on the structure rather than on a stopwatch (JCLAW-1292): the wall-clock version asserted 50 ms
     * against a 1 s bound and failed at 7,766 ms on a machine busy with other work, which says nothing about the
     * invariant. These two reads hold or fail the same on a loaded machine and an idle one.
     */
    @Test
    void jmdnsCloseNeverRunsOnTheBrowseThread() {
        var discovery = ArchitectureTest.APP_CLASSES.get(PrinterDiscovery.class.getName());

        // ArchUnit folds a lambda's body into the method that declares it, so the flag rather than
        // the name is what says which side of the detach a call sits on.
        var closes = discovery.getCodeUnits().stream()
                .flatMap(unit -> unit.getMethodCallsFromSelf().stream())
                .filter(call -> call.getTarget().getName().equals("close")
                        && call.getTargetOwner().getName().startsWith("javax.jmdns."))
                .toList();
        assertFalse(closes.isEmpty(), "nothing closes JmDNS any more, so this test reads nothing");
        var onTheBrowseThread = closes.stream()
                .filter(call -> !call.isDeclaredInLambda())
                .map(call -> call.getOrigin().getName())
                .collect(Collectors.toCollection(TreeSet::new));
        assertTrue(onTheBrowseThread.isEmpty(),
                "JmDNS.close() belongs in the detached body, not on the browse thread: " + onTheBrowseThread);

        var detachers = discovery.getCodeUnits().stream()
                .filter(unit -> unit.getName().equals("closeDetached"))
                .filter(unit -> unit.getMethodCallsFromSelf().stream()
                        .anyMatch(call -> call.getTarget().getName().equals("start")
                                && call.getTargetOwner().getName().startsWith("java.lang.Thread")))
                .count();
        assertEquals(1, detachers,
                "closeDetached must hand that body to a thread rather than running it inline");
    }
}
