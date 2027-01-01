import jobs.OwnAttachSocketFreshnessJob;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;
import services.EventLogger;
import services.SkillSecrets;
import services.secrets.SecretGrant;
import services.secrets.SecretGrants;
import services.secrets.SecretProxy;
import utils.AppClock;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JF-324: what the secrets proxy does with a request from a command holding a grant. A placeholder becomes its value
 * only on the way to one of its secret's hosts, encoded for where it sits; anything else carrying one is refused
 * before it reaches a service; and a value a service sends back comes to the command as its placeholder.
 */
class SecretProxyTest extends UnitTest {

    /** Characters each encoding changes, so a raw copy in the wrong place cannot pass for the right one. */
    private static final String VALUE = "p@ss w&rd\"1/é+";
    private static final Pattern PLACEHOLDER = Pattern.compile("jclaw-secret-[a-z2-7]{32}");

    private SecretProxyFixture stub;
    private SecretGrant grant;
    private OkHttpClient client;
    private String placeholder;

    @BeforeEach
    @SuppressWarnings("MustBeClosed") // the grant lives for one test and stop() closes it
    void start() throws Exception {
        stub = new SecretProxyFixture();
        grant = SecretGrants.openForTest(List.of(
                new SkillSecrets.Usable("demo", "API_KEY", VALUE, List.of(SecretProxyFixture.BOUND + ":" + stub.port())),
                new SkillSecrets.Usable("demo", "NEWLINE_KEY", "two\nlines",
                        List.of(SecretProxyFixture.BOUND + ":" + stub.port()))), stub.upstream());
        placeholder = grant.environment().get("API_KEY");
        client = SecretProxyFixture.through(grant);
    }

    @AfterEach
    void stop() {
        grant.close();
        stub.close();
    }

    private String url(String host, String path) {
        return "https://" + host + ":" + stub.port() + path;
    }

    private static String text(Response response) throws IOException {
        return response.body().string();
    }

    @Test
    void aPlaceholderIsTheValueAtItsHostAndAnEchoedValueComesBackAsThePlaceholder() throws Exception {
        try (var response = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/echo"))
                .header("X-Api-Key", placeholder).build()).execute()) {
            var body = text(response);
            assertEquals(200, response.code(), body);
            assertEquals("method=GET\ntarget=/echo\nx-api-key=" + placeholder + "\nauthorization=null\nbody=", body);
        }
        assertEquals(VALUE, stub.received.getFirst().header("X-Api-Key"));
    }

    @Test
    void eachPlaceAPlaceholderSitsGetsTheValueEncodedForThatPlace() throws Exception {
        var basic = "Basic " + Base64.getEncoder().encodeToString(("admin:" + placeholder).getBytes(StandardCharsets.UTF_8));
        try (var r = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/echo?apikey=" + placeholder))
                .header("Authorization", basic).build()).execute()) {
            assertEquals(200, r.code());
        }
        post("application/json", "{\"password\":\"" + placeholder + "\"}");
        post("application/x-www-form-urlencoded", "user=admin&passwd=" + placeholder);
        post("text/plain", "key " + placeholder);

        var seen = stub.received;
        assertEquals("/echo?apikey=p%40ss%20w%26rd%221%2F%C3%A9%2B", seen.getFirst().target());
        assertEquals("Basic " + Base64.getEncoder().encodeToString(("admin:" + VALUE).getBytes(StandardCharsets.UTF_8)),
                seen.getFirst().header("Authorization"));
        assertEquals("{\"password\":\"p@ss w&rd\\\"1/é+\"}", seen.get(1).bodyText());
        assertEquals("user=admin&passwd=" + URLEncoder.encode(VALUE, StandardCharsets.UTF_8), seen.get(2).bodyText());
        assertEquals("key " + VALUE, seen.get(3).bodyText());
    }

    private void post(String type, String body) throws IOException {
        try (var r = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/echo"))
                .post(RequestBody.create(body.getBytes(StandardCharsets.UTF_8), MediaType.get(type))).build()).execute()) {
            assertEquals(200, r.code(), text(r));
        }
    }

    @Test
    void aPlaceholderSentToAnotherHostIsRefusedAndReachesNothing() throws Exception {
        try (var response = client.newCall(new Request.Builder().url(url(SecretProxyFixture.OTHER, "/echo"))
                .header("X-Api-Key", placeholder).build()).execute()) {
            assertEquals(403, response.code());
            assertEquals("JClaw refused this request: secret API_KEY may be sent only to " + SecretProxyFixture.BOUND + ":"
                    + stub.port() + ", not to " + SecretProxyFixture.OTHER + ":" + stub.port() + ".\n", text(response));
        }
        assertEquals(List.of(), stub.received);
    }

    @Test
    void aRequestWithoutAPlaceholderGoesToAnyHostUnchanged() throws Exception {
        try (var response = client.newCall(new Request.Builder().url(url(SecretProxyFixture.OTHER, "/echo"))
                .header("X-Api-Key", "plain").build()).execute()) {
            assertEquals(200, response.code());
        }
        assertEquals("plain", stub.received.getFirst().header("X-Api-Key"));
        assertEquals(SecretProxyFixture.OTHER, stub.received.getFirst().host());
    }

    @Test
    void anUnknownPlaceholderIsRefusedAndAClosedGrantCannotLogIn() throws Exception {
        var forged = "jclaw-secret-" + "a".repeat(32);
        try (var response = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/echo"))
                .header("X-Api-Key", forged).build()).execute()) {
            assertEquals(403, response.code());
            assertEquals("JClaw refused this request: it carries a secret placeholder this command was not given, or one"
                    + " whose command has ended.\n", text(response));
        }
        grant.close();
        var afterClose = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/echo"))
                .header("X-Api-Key", placeholder).build());
        var refused = assertThrows(IOException.class, afterClose::execute, "a closed grant's login opened a tunnel");
        assertEquals("Failed to authenticate with proxy", refused.getMessage());
        assertEquals(List.of(), stub.received);
    }

    @Test
    void aConnectWithoutTheLoginOrWithAWrongTokenGets407() throws Exception {
        assertEquals("HTTP/1.1 407 Proxy Authentication Required", connectStatus(null));
        var proxyUrl = URI.create(grant.environment().get("HTTPS_PROXY"));
        var id = proxyUrl.getUserInfo().split(":", 2)[0];
        assertEquals("HTTP/1.1 407 Proxy Authentication Required", connectStatus(id + ":" + "b".repeat(32)));
        assertEquals("HTTP/1.1 200 Connection established", connectStatus(proxyUrl.getUserInfo()));
    }

    private String connectStatus(String login) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), SecretProxy.portForTest())) {
            var auth = login == null ? "" : "Proxy-Authorization: Basic "
                    + Base64.getEncoder().encodeToString(login.getBytes(StandardCharsets.UTF_8)) + "\r\n";
            socket.getOutputStream().write(("CONNECT " + SecretProxyFixture.BOUND + ":" + stub.port() + " HTTP/1.1\r\nHost: "
                    + SecretProxyFixture.BOUND + ":" + stub.port() + "\r\n" + auth + "\r\n").getBytes(StandardCharsets.US_ASCII));
            return readLine(socket.getInputStream());
        }
    }

    @Test
    void aRequestWhoseHostNamesAnotherSiteThanItsTunnelIsRefused() throws Exception {
        var proxyUrl = URI.create(grant.environment().get("HTTPS_PROXY"));
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), SecretProxy.portForTest())) {
            var authority = SecretProxyFixture.OTHER + ":" + stub.port();
            socket.getOutputStream().write(("CONNECT " + authority + " HTTP/1.1\r\nProxy-Authorization: Basic "
                    + Base64.getEncoder().encodeToString(proxyUrl.getUserInfo().getBytes(StandardCharsets.UTF_8))
                    + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            assertEquals("HTTP/1.1 200 Connection established", readLine(socket.getInputStream()));
            readLine(socket.getInputStream());
            var tls = (SSLSocket) trustingJclaw().createSocket(socket, SecretProxyFixture.OTHER, stub.port(), true);
            tls.startHandshake();
            tls.getOutputStream().write(("GET /echo HTTP/1.1\r\nHost: " + SecretProxyFixture.BOUND + ":" + stub.port()
                    + "\r\nX-Api-Key: " + placeholder + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            var reply = new String(tls.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(reply.startsWith("HTTP/1.1 403 Forbidden\r\n"), reply);
            assertTrue(reply.endsWith("\r\n\r\nJClaw refused this request: its Host header names " + SecretProxyFixture.BOUND
                    + ":" + stub.port() + " but its tunnel goes to " + SecretProxyFixture.OTHER + ".\n"), reply);
        }
        assertEquals(List.of(), stub.received);
    }

    /** A tunnel to {@code tunnelHost} opened with the grant's login, {@code head} sent raw inside it, and the reply. */
    private String throughTunnel(String tunnelHost, String head) throws Exception {
        try (var socket = openTunnel(tunnelHost, stub.port())) {
            var tls = (SSLSocket) trustingJclaw().createSocket(socket, tunnelHost, stub.port(), true);
            tls.startHandshake();
            tls.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
            return new String(tls.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** A socket whose CONNECT to {@code host}:{@code port}, sent with the grant's login, the proxy has accepted. */
    private Socket openTunnel(String host, int port) throws IOException {
        var proxyUrl = URI.create(grant.environment().get("HTTPS_PROXY"));
        var socket = new Socket(InetAddress.getLoopbackAddress(), SecretProxy.portForTest());
        socket.setSoTimeout(30_000);
        socket.getOutputStream().write(("CONNECT " + host + ":" + port + " HTTP/1.1\r\nProxy-Authorization: Basic "
                + Base64.getEncoder().encodeToString(proxyUrl.getUserInfo().getBytes(StandardCharsets.UTF_8))
                + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        assertEquals("HTTP/1.1 200 Connection established", readLine(socket.getInputStream()));
        readLine(socket.getInputStream());
        return socket;
    }

    /**
     * A reply as its client decrypts it, and what each TLS record after the reply's last byte held, up to the
     * close_notify or the end of the stream.
     */
    private record TunnelEnd(String reply, List<String> afterTheReply) {
        String body() {
            return reply.substring(reply.indexOf("\r\n\r\n") + 4);
        }

        String statusLine() {
            return reply.lines().findFirst().orElse("");
        }

        @Nullable String transferEncoding() {
            return reply.lines().takeWhile(line -> !line.isEmpty()).filter(line -> line.startsWith("Transfer-Encoding: "))
                    .map(line -> line.substring("Transfer-Encoding: ".length())).findFirst().orElse(null);
        }
    }

    /**
     * {@code head} sent to {@link SecretProxyFixture#BOUND}:{@code port} over {@code protocol}, read one record at a
     * time: a client reading the whole stream, as {@link #throughTunnel} does, cannot tell what ends the session, and
     * OpenSSL 3.5 reads a reply as cut short unless a close_notify alone ends it (curl's exit 56, JF-725).
     */
    private TunnelEnd tunnelEnd(int port, String head, String protocol) throws Exception {
        try (var socket = openTunnel(SecretProxyFixture.BOUND, port)) {
            var in = socket.getInputStream();
            var out = socket.getOutputStream();
            var engine = trustingJclawContext().createSSLEngine(SecretProxyFixture.BOUND, port);
            engine.setUseClientMode(true);
            engine.setEnabledProtocols(new String[] {protocol});
            var app = ByteBuffer.allocate(engine.getSession().getApplicationBufferSize());
            var net = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
            engine.beginHandshake();
            var status = engine.getHandshakeStatus();
            while (status != HandshakeStatus.FINISHED && status != HandshakeStatus.NOT_HANDSHAKING) {
                switch (status) {
                    case NEED_WRAP -> status = wrap(engine, ByteBuffer.allocate(0), net, out);
                    case NEED_TASK -> {
                        runTasks(engine);
                        status = engine.getHandshakeStatus();
                    }
                    default -> {
                        var record = record(in);
                        if (record == null) throw new EOFException("the proxy ended the tunnel during the handshake");
                        status = engine.unwrap(ByteBuffer.wrap(record), app.clear()).getHandshakeStatus();
                    }
                }
            }
            wrap(engine, ByteBuffer.wrap(head.getBytes(StandardCharsets.US_ASCII)), net, out);
            var reply = new ByteArrayOutputStream();
            var after = new ArrayList<String>();
            while (true) {
                var record = record(in);
                if (record == null) {
                    after.add("end of stream");
                    break;
                }
                var result = engine.unwrap(ByteBuffer.wrap(record), app.clear());
                runTasks(engine);
                if (result.getStatus() == SSLEngineResult.Status.CLOSED) {
                    after.add("close_notify");
                    break;
                }
                if (result.bytesProduced() > 0) {
                    reply.write(app.array(), 0, result.bytesProduced());
                    after.clear();
                } else {
                    // The JDK drops a user_canceled alert without a trace, so it shows here only as a record with no data.
                    after.add("a record with no data");
                }
            }
            return new TunnelEnd(reply.toString(StandardCharsets.UTF_8), after);
        }
    }

    private static HandshakeStatus wrap(SSLEngine engine, ByteBuffer data, ByteBuffer net, OutputStream out)
            throws IOException {
        HandshakeStatus status;
        do {
            status = engine.wrap(data, net.clear()).getHandshakeStatus();
            out.write(net.array(), 0, net.position());
        } while (data.hasRemaining());
        out.flush();
        return status;
    }

    private static void runTasks(SSLEngine engine) {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) task.run();
    }

    /** One whole TLS record, header included, or null when the stream ends between records. */
    private static byte @Nullable [] record(InputStream in) throws IOException {
        var header = in.readNBytes(5);
        if (header.length == 0) return null;
        if (header.length < 5) throw new EOFException("the stream ended inside a record header");
        var fragment = in.readNBytes(((header[3] & 0xff) << 8) | (header[4] & 0xff));
        var record = Arrays.copyOf(header, 5 + fragment.length);
        System.arraycopy(fragment, 0, record, 5, fragment.length);
        return record;
    }

    @Test
    void aRelayedReplyEndsWithACloseNotifyAloneSoOpenSslReadsItWhole() throws Exception {
        var end = tunnelEnd(stub.port(), "GET /echo HTTP/1.1\r\nHost: " + SecretProxyFixture.BOUND + ":" + stub.port()
                + "\r\n\r\n", "TLSv1.3");
        assertEquals("HTTP/1.1 200 OK", end.statusLine());
        assertEquals("method=GET\ntarget=/echo\nx-api-key=null\nauthorization=null\nbody=", dechunked(end.body()));
        assertEquals(List.of("close_notify"), end.afterTheReply());
    }

    /** The JDK ends TLS 1.2 with close_notify alone, so this also shows {@link #tunnelEnd} passes a correct ending. */
    @Test
    void underTls12ARelayedReplyEndsWithACloseNotifyAloneToo() throws Exception {
        var end = tunnelEnd(stub.port(), "GET /echo HTTP/1.1\r\nHost: " + SecretProxyFixture.BOUND + ":" + stub.port()
                + "\r\n\r\n", "TLSv1.2");
        assertEquals("HTTP/1.1 200 OK", end.statusLine());
        assertEquals("method=GET\ntarget=/echo\nx-api-key=null\nauthorization=null\nbody=", dechunked(end.body()));
        assertEquals(List.of("close_notify"), end.afterTheReply());
    }

    @Test
    void aRefusedRequestsReplyEndsWithACloseNotifyAlone() throws Exception {
        var end = tunnelEnd(stub.port(), "GET /echo HTTP/1.1\r\nHost: " + SecretProxyFixture.OTHER + ":" + stub.port()
                + "\r\n\r\n", "TLSv1.3");
        assertEquals("HTTP/1.1 403 Forbidden", end.statusLine());
        assertEquals("JClaw refused this request: its Host header names " + SecretProxyFixture.OTHER + ":" + stub.port()
                + " but its tunnel goes to " + SecretProxyFixture.BOUND + ".\n", end.body());
        assertEquals(List.of("close_notify"), end.afterTheReply());
        assertEquals(List.of(), stub.received);
    }

    @Test
    void theReplyForAServiceThatCannotBeReachedEndsWithACloseNotifyAlone() throws Exception {
        int closed;
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = listener.getLocalPort();
        }
        var end = tunnelEnd(closed, "GET /echo HTTP/1.1\r\nHost: " + SecretProxyFixture.BOUND + ":" + closed + "\r\n\r\n",
                "TLSv1.3");
        assertEquals("HTTP/1.1 502 Bad Gateway", end.statusLine());
        assertEquals("JClaw could not reach " + SecretProxyFixture.BOUND + ": ConnectException\n", end.body());
        assertEquals(List.of("close_notify"), end.afterTheReply());
    }

    /** What the tunnel carries back for {@code method path}, sent as a client of {@code version} would. */
    private TunnelEnd get(String method, String path, String version) throws Exception {
        return tunnelEnd(stub.port(), method + " " + path + " " + version + "\r\nHost: " + SecretProxyFixture.BOUND + ":"
                + stub.port() + "\r\n\r\n", "TLSv1.3");
    }

    /** The body, all ASCII, that {@code framed} carries in chunks: the empty chunk must end it, with nothing after. */
    private static String dechunked(String framed) {
        var body = new StringBuilder();
        int at = 0;
        while (true) {
            int data = framed.indexOf("\r\n", at) + 2;
            int size = Integer.parseInt(framed.substring(at, data - 2), 16);
            if (size == 0) {
                assertEquals("0\r\n\r\n", framed.substring(at));
                return body.toString();
            }
            body.append(framed, data, data + size);
            at = data + size + 2;
            assertEquals("\r\n", framed.substring(at - 2, at));
        }
    }

    /** 2 s is gunicorn's default, the shortest a common server has: Node's and Apache's are 5 s (JF-1815). */
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST"})
    void aRequestIsAnsweredAlthoughTheServiceClosesConnectionsLeftIdle(String method) throws Exception {
        try (var service = stub.idleClosingService(Duration.ofSeconds(2));
             var own = SecretGrants.openForTest(List.of(new SkillSecrets.Usable("demo", "API_KEY", VALUE,
                     List.of(SecretProxyFixture.BOUND + ":" + service.port()))), stub.upstream())) {
            var command = SecretProxyFixture.through(own);
            var body = method.equals("POST") ? RequestBody.create("a".getBytes(StandardCharsets.US_ASCII)) : null;
            var request = new Request.Builder().method(method, body)
                    .url("https://" + SecretProxyFixture.BOUND + ":" + service.port() + "/item").build();
            assertEquals("200 ok", answer(command, request));
            assertTrue(service.awaitEndedConnection(), "the first request's connection never ended");

            assertEquals("200 ok", answer(command, request));
            assertEquals(List.of(method + " /item HTTP/1.1", method + " /item HTTP/1.1"), service.requestLines);
        }
    }

    private static String answer(OkHttpClient command, Request request) throws IOException {
        try (var response = command.newCall(request).execute()) {
            return response.code() + " " + text(response);
        }
    }

    @Test
    void aDownloadTheServiceCutsShortReachesTheCommandCutShortWithNothingAdded() throws Exception {
        stub.cutShort("/cut", 100, "0123456789".getBytes(StandardCharsets.US_ASCII));
        try (var response = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/cut")).build())
                .execute()) {
            assertEquals(200, response.code());
            assertThrows(EOFException.class, () -> text(response), "the command's client took a cut-off body as whole");
        }
        var end = get("GET", "/cut", "HTTP/1.1");
        assertEquals("HTTP/1.1 200 OK", end.statusLine());
        assertEquals("chunked", end.transferEncoding());
        assertEquals("", end.body(), "the masking still held the ten bytes, which could start a longer secret");
    }

    @Test
    void aLongDownloadCutInsideASecretsValueArrivesUpToTheValue() throws Exception {
        var value = VALUE.getBytes(StandardCharsets.UTF_8);
        var sent = Arrays.copyOf("x".repeat(40_000).getBytes(StandardCharsets.US_ASCII), 40_000 + value.length - 1);
        System.arraycopy(value, 0, sent, 40_000, value.length - 1);
        stub.cutShort("/cut", 100_000, sent);
        var got = new ByteArrayOutputStream();
        try (var response = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/cut")).build())
                .execute()) {
            assertEquals(200, response.code());
            var body = response.body().byteStream();
            assertThrows(EOFException.class, () -> body.transferTo(got));
        }
        assertEquals("x".repeat(40_000), got.toString(StandardCharsets.UTF_8));

        var old = get("GET", "/cut", "HTTP/1.0");
        assertEquals("HTTP/1.1 200 OK", old.statusLine());
        assertNull(old.transferEncoding());
        assertEquals("x".repeat(40_000), old.body());
        assertEquals(List.of("end of stream"), old.afterTheReply(),
                "with no chunks, only a connection ended with no close_notify tells the client its body was cut short");
    }

    @Test
    void aWholeDownloadEndsWithTheFinalChunkAndACloseNotifyAlone() throws Exception {
        var download = ("x".repeat(16_379) + VALUE).repeat(4) + "end";
        stub.route("/download", _ -> download.getBytes(StandardCharsets.UTF_8));
        stub.route("/short", _ -> "0123456789".getBytes(StandardCharsets.US_ASCII));

        var end = get("GET", "/download", "HTTP/1.1");
        assertEquals("chunked", end.transferEncoding());
        assertEquals(download.replace(VALUE, placeholder), dechunked(end.body()));
        assertEquals(List.of("close_notify"), end.afterTheReply());

        var small = get("GET", "/short", "HTTP/1.1");
        assertEquals("a\r\n0123456789\r\n0\r\n\r\n", small.body());
        assertEquals(List.of("close_notify"), small.afterTheReply());
    }

    @Test
    void anHttp10ClientGetsTheBodyWithNoChunksEndedByACloseNotifyAlone() throws Exception {
        var end = get("GET", "/echo", "HTTP/1.0");
        assertEquals("HTTP/1.1 200 OK", end.statusLine());
        assertNull(end.transferEncoding());
        assertEquals("method=GET\ntarget=/echo\nx-api-key=null\nauthorization=null\nbody=", end.body());
        assertEquals(List.of("close_notify"), end.afterTheReply());
    }

    @Test
    void anAnswerWithNoBodyCarriesNoTransferEncodingAndAnEmptyOneOnlyTheFinalChunk() throws Exception {
        stub.replyToEveryOtherPath(r -> new SecretProxyFixture.Reply(Integer.parseInt(r.target().substring(1)), Map.of(),
                new byte[0]));
        var seen = new ArrayList<String>();
        for (var request : List.of("HEAD /200", "GET /204", "GET /304", "GET /200")) {
            var parts = request.split(" ");
            var end = get(parts[0], parts[1], "HTTP/1.1");
            seen.add(request + " -> " + end.statusLine().split(" ")[1] + " " + end.transferEncoding() + " "
                    + end.body().replace("\r\n", "|") + " " + end.afterTheReply());
        }
        assertEquals(List.of("HEAD /200 -> 200 null  [close_notify]", "GET /204 -> 204 null  [close_notify]",
                "GET /304 -> 304 null  [close_notify]", "GET /200 -> 200 chunked 0|| [close_notify]"), seen);
    }

    @Test
    void aRequestTargetThatIsNotAPathIsRefusedBeforeAnySecretIsWritten() throws Exception {
        var bound = SecretProxyFixture.BOUND + ":" + stub.port();
        var other = SecretProxyFixture.OTHER + ":" + stub.port();
        var wrong = new ArrayList<String>();
        for (var target : List.of("@" + other + "/echo?k=" + placeholder, ".evil.test/echo?k=" + placeholder,
                "https://" + other + "/echo?k=" + placeholder, "*")) {
            var reply = throughTunnel(SecretProxyFixture.BOUND, "GET " + target + " HTTP/1.1\r\nHost: " + bound + "\r\n\r\n");
            if (!reply.startsWith("HTTP/1.1 403 Forbidden\r\n")
                    || !reply.endsWith("\r\n\r\nJClaw refused this request: its request target is not a path.\n")) {
                wrong.add(target + " -> " + reply.lines().findFirst().orElse("(no reply)"));
            }
        }
        assertEquals(List.of(), wrong);
        assertEquals(List.of(), stub.received);
    }

    private static SSLSocketFactory trustingJclaw() throws Exception {
        return trustingJclawContext().getSocketFactory();
    }

    private static SSLContext trustingJclawContext() throws Exception {
        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("jclaw", SecretProxy.caForTest());
        var tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        var context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context;
    }

    @FunctionalInterface
    private interface Body {
        void run() throws Exception;
    }

    /** {@code body} with no certificate authority made yet; the JVM's own, if it has one, is put back afterwards. */
    private static void withAnAuthorityOfItsOwn(Body body) throws Exception {
        var running = Class.forName("services.secrets.SecretsCa").getDeclaredField("instance");
        running.setAccessible(true);
        var made = running.get(null);
        running.set(null, null);
        try {
            body.run();
        } finally {
            running.set(null, made);
        }
    }

    private static Clock at(Instant when) {
        return Clock.fixed(when, ZoneOffset.UTC);
    }

    /** A certificate keeps whole seconds, so a limit is exact only from one. */
    private static Instant daysAgo(int days) {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofDays(days));
    }

    /** What {@code SecretsCa.get()} returns at {@code when}: by reflection, since a bound clock never reaches the proxy's threads. */
    private static Object authorityAt(Instant when) throws Exception {
        var get = Class.forName("services.secrets.SecretsCa").getDeclaredMethod("get");
        get.setAccessible(true);
        return AppClock.callWith(at(when), () -> get.invoke(null));
    }

    private static SSLContext serverContextAt(Instant when, Object authority, String host) throws Exception {
        var serverContext = authority.getClass().getDeclaredMethod("serverContext", String.class);
        serverContext.setAccessible(true);
        return AppClock.callWith(at(when), () -> (SSLContext) serverContext.invoke(authority, host));
    }

    private static X509Certificate certificateOf(Object authority) throws Exception {
        var certificate = authority.getClass().getDeclaredMethod("caCertificate");
        certificate.setAccessible(true);
        return (X509Certificate) certificate.invoke(authority);
    }

    /** The first certificate in the PEM file {@code path} names. */
    private static X509Certificate firstIn(String path) throws Exception {
        try (var in = Files.newInputStream(Path.of(path))) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    @Test
    void aHostWhoseCertificateHasEndedIsReachedWithANewOne() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var issued = daysAgo(31);
            serverContextAt(issued, authorityAt(issued), SecretProxyFixture.BOUND);

            assertEquals("200 method=GET\ntarget=/echo\nx-api-key=" + placeholder + "\nauthorization=null\nbody=",
                    stub.send(grant, placeholder));
        });
    }

    @Test
    void aHostsCertificateIsReusedUntilADayBeforeItEnds() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var issued = daysAgo(31);
            var ca = authorityAt(issued);
            var first = serverContextAt(issued, ca, SecretProxyFixture.BOUND);
            var dayBeforeItEnds = issued.plus(Duration.ofDays(29));

            assertSame(first, serverContextAt(issued, ca, SecretProxyFixture.BOUND));
            assertSame(first, serverContextAt(dayBeforeItEnds.minusSeconds(1), ca, SecretProxyFixture.BOUND));
            var second = serverContextAt(dayBeforeItEnds, ca, SecretProxyFixture.BOUND);
            assertNotSame(first, second);
            assertSame(second, serverContextAt(dayBeforeItEnds, ca, SecretProxyFixture.BOUND));
        });
    }

    @Test
    void theCertificatesAreDroppedWhenA257thHostNeedsOne() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var now = daysAgo(0);
            var ca = authorityAt(now);
            var first = serverContextAt(now, ca, "host-1.example.test");
            for (int i = 2; i <= 256; i++) serverContextAt(now, ca, "host-" + i + ".example.test");
            assertSame(first, serverContextAt(now, ca, "host-1.example.test"));

            serverContextAt(now, ca, "host-257.example.test");
            assertNotSame(first, serverContextAt(now, ca, "host-1.example.test"));
        });
    }

    /** A host's certificate lasts 30 days, so an authority with less than that left would end before it. */
    @Test
    void anAuthorityInItsLast30DaysIsReplacedAndTheNextCommandTrustsTheNewOne() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var made = daysAgo(371);
            var first = authorityAt(made);
            var last30Days = made.plus(Duration.ofDays(370));
            assertEquals(made.plus(Duration.ofDays(400)), certificateOf(first).getNotAfter().toInstant());
            assertSame(first, authorityAt(last30Days));

            var inside = last30Days.plusSeconds(1);
            var second = authorityAt(inside);
            assertNotSame(first, second);
            assertEquals(inside.plus(Duration.ofDays(400)), certificateOf(second).getNotAfter().toInstant());
            assertSame(second, authorityAt(inside));

            var env = grant.environment();
            assertEquals(certificateOf(second), firstIn(env.get("SSL_CERT_FILE")));
            assertEquals(certificateOf(second), firstIn(env.get("NODE_EXTRA_CA_CERTS")));
        });
    }

    @Test
    void aCommandRunningWhileTheAuthorityIsReplacedStillReachesItsHost() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var made = daysAgo(371);
            var first = authorityAt(made);
            var running = AppClock.callWith(at(made), () -> SecretProxyFixture.through(grant));

            try (var response = running.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/echo"))
                    .header("X-Api-Key", placeholder).build()).execute()) {
                assertEquals(200, response.code(), text(response));
            }
            assertNotSame(first, authorityAt(Instant.now()), "the request was to be answered under a new authority");
        });
    }

    private static final List<String> TRUST_VARIABLES =
            List.of("SSL_CERT_FILE", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE", "GIT_SSL_CAINFO", "NODE_EXTRA_CA_CERTS");
    private static final FileTime LONG_AGO = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));

    /** The folder of the two trust files {@code env} points a command at. */
    private static Path trustFolderOf(Map<String, String> env) {
        return Path.of(env.get("SSL_CERT_FILE")).getParent();
    }

    private static Map<String, String> trustPaths(Map<String, String> env) {
        return TRUST_VARIABLES.stream().collect(Collectors.toUnmodifiableMap(name -> name, env::get));
    }

    /** What each trust variable of {@code env} names, as a command reads it. */
    private static Map<String, String> trusted(Map<String, String> env) throws IOException {
        var texts = new TreeMap<String, String>();
        for (var name : TRUST_VARIABLES) texts.put(name, Files.readString(Path.of(env.get(name))));
        return texts;
    }

    /** What a temp cleaner leaves of the trust folder. */
    private static void removeTrustFolder(Path folder) throws IOException {
        Files.delete(folder.resolve("ca.pem"));
        Files.delete(folder.resolve("bundle.pem"));
        Files.delete(folder);
    }

    private static void age(Path file) throws IOException {
        Files.getFileAttributeView(file, BasicFileAttributeView.class).setTimes(LONG_AGO, LONG_AGO, null);
    }

    private static List<FileTime> times(Path file) throws IOException {
        var attributes = Files.readAttributes(file, BasicFileAttributes.class);
        return List.of(attributes.lastModifiedTime(), attributes.lastAccessTime());
    }

    private static String mode(Path path) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS));
    }

    /** A client with {@code granted}'s login that trusts what its {@code SSL_CERT_FILE} holds and nothing else, as curl does. */
    private static OkHttpClient trustingTheBundleOf(SecretGrant granted, Map<String, String> env) throws Exception {
        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        try (var in = Files.newInputStream(Path.of(env.get("SSL_CERT_FILE")))) {
            for (var certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("anchor-" + store.size(), certificate);
            }
        }
        var tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        var context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return SecretProxyFixture.through(granted).newBuilder()
                .sslSocketFactory(context.getSocketFactory(), (X509TrustManager) tmf.getTrustManagers()[0]).build();
    }

    /** The first command's paths are filled again too, so one still running reaches its hosts as well. */
    @Test
    void aCommandStartedAfterTheTrustFilesWereRemovedReachesItsHost() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var first = grant.environment();
            var written = trusted(first);
            removeTrustFolder(trustFolderOf(first));

            try (var later = SecretGrants.openForTest(List.of(new SkillSecrets.Usable("demo", "API_KEY", VALUE,
                    List.of(SecretProxyFixture.BOUND + ":" + stub.port()))), stub.upstream())) {
                var env = later.environment();
                assertEquals(trustPaths(first), trustPaths(env));
                assertEquals(written, trusted(env));
                assertEquals("rwx------", mode(trustFolderOf(env)));
                assertEquals(trustFolderOf(env), SecretProxy.trustFolder());
                try (var response = trustingTheBundleOf(later, env).newCall(new Request.Builder()
                        .url(url(SecretProxyFixture.BOUND, "/echo")).header("X-Api-Key", env.get("API_KEY")).build()).execute()) {
                    assertEquals("method=GET\ntarget=/echo\nx-api-key=" + env.get("API_KEY") + "\nauthorization=null\nbody=",
                            text(response));
                    assertEquals(200, response.code());
                }
            }
            assertEquals(VALUE, stub.received.getFirst().header("X-Api-Key"));
        });
    }

    @Test
    void aTrustFileThatIsGoneCutShortOrReplacedByALinkIsWrittenAgainInItsPlace(@TempDir Path elsewhere) throws Exception {
        var other = Files.writeString(elsewhere.resolve("other.pem"), "another program's\n");
        withAnAuthorityOfItsOwn(() -> {
            var first = grant.environment();
            var written = trusted(first);
            for (var name : List.of("ca.pem", "bundle.pem")) {
                var file = trustFolderOf(first).resolve(name);

                Files.delete(file);
                assertEquals(trustPaths(first), trustPaths(grant.environment()), name);
                assertEquals(written, trusted(first), name + " gone");

                Files.writeString(file, Files.readString(file).substring(0, 100));
                assertEquals(trustPaths(first), trustPaths(grant.environment()), name);
                assertEquals(written, trusted(first), name + " cut short");

                Files.delete(file);
                Files.createSymbolicLink(file, other);
                assertEquals(trustPaths(first), trustPaths(grant.environment()), name);
                assertEquals(written, trusted(first), name + " a link");
                assertTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), name);
            }
            assertEquals("another program's\n", Files.readString(other));
        });
    }

    /** As strict as JClaw's own, so only knowing the folder it made tells the two apart. */
    @Test
    void aFolderPutWhereTheTrustFilesWereIsLeftAloneAndNotUsed() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var first = grant.environment();
            var written = trusted(first);
            var old = trustFolderOf(first);
            removeTrustFolder(old);
            Files.createDirectory(old, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Files.writeString(old.resolve("bundle.pem"), "planted\n");

            var events = EventLogger.captureForTest(() -> grant.environment());

            var env = grant.environment();
            var used = trustFolderOf(env);
            assertNotEquals(old, used);
            assertEquals(used, SecretProxy.trustFolder());
            assertEquals("rwx------", mode(used));
            assertEquals(written, trusted(env));
            assertEquals("planted\n", Files.readString(old.resolve("bundle.pem")));
            assertFalse(Files.exists(old.resolve("ca.pem")), "JClaw wrote into a folder it did not make");
            assertEquals(List.of("Secrets proxy: something else now stands at " + old + ", so the certificate files of new"
                    + " commands are in " + used), events.stream().map(EventLogger.Captured::message).toList());

            Files.delete(old.resolve("bundle.pem"));
            Files.delete(old);
        });
    }

    /** The link leads to the very files JClaw wrote, whose folder someone else could then change. */
    @Test
    void aLinkPutWhereTheTrustFilesWereIsNotFollowed(@TempDir Path elsewhere) throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var first = grant.environment();
            var written = trusted(first);
            var old = trustFolderOf(first);
            var moved = Files.move(old, elsewhere.resolve("moved"));
            Files.createSymbolicLink(old, moved);
            age(moved.resolve("ca.pem"));
            age(moved.resolve("bundle.pem"));

            var env = grant.environment();

            var used = trustFolderOf(env);
            assertNotEquals(old, used);
            assertEquals("rwx------", mode(used));
            assertEquals(written, trusted(env));
            assertEquals(List.of(LONG_AGO, LONG_AGO), times(moved.resolve("ca.pem")));
            assertEquals(List.of(LONG_AGO, LONG_AGO), times(moved.resolve("bundle.pem")));
            assertEquals(moved, Files.readSymbolicLink(old));

            Files.delete(old);
        });
    }

    @Test
    void trustFilesThatCannotBeWrittenAgainAreGivenInANewFolder() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var first = grant.environment();
            var written = trusted(first);
            var old = trustFolderOf(first);
            var blocked = old.resolve("bundle.pem");
            Files.delete(blocked);
            Files.writeString(Files.createDirectory(blocked).resolve("inside"), "");

            var events = EventLogger.captureForTest(() -> grant.environment());

            var env = grant.environment();
            var used = trustFolderOf(env);
            assertNotEquals(old, used);
            assertEquals("rwx------", mode(used));
            assertEquals(written, trusted(env));
            assertEquals(List.of("Secrets proxy: " + old + " can no longer be used (java.nio.file.DirectoryNotEmptyException: "
                    + blocked + "), so the certificate files of new commands are in " + used),
                    events.stream().map(EventLogger.Captured::message).toList());

            Files.delete(blocked.resolve("inside"));
            removeTrustFolder(old);
        });
    }

    @Test
    void trustFilesInPlaceKeepTheirContentAndGetNewTimesForTheNextCommand() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var first = grant.environment();
            assertTrustFilesRenewedInPlace(first, now -> AppClock.callWith(at(now), grant::environment));
        });
    }

    @Test
    void theHourlyJobGivesTheTrustFilesOfARunningCommandNewTimesAndWritesThemAgainWhenTheyAreGone() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            var env = grant.environment();
            var written = trusted(env);
            assertTrustFilesRenewedInPlace(env,
                    now -> AppClock.runWith(at(now), () -> new OwnAttachSocketFreshnessJob().doJob()));

            removeTrustFolder(trustFolderOf(env));
            new OwnAttachSocketFreshnessJob().doJob();

            assertEquals(written, trusted(env));
            assertEquals("rwx------", mode(trustFolderOf(env)));
        });
    }

    @Test
    void theHourlyJobMakesNoTrustFilesWhileNoCommandHasNeededThem() throws Exception {
        withAnAuthorityOfItsOwn(() -> {
            new OwnAttachSocketFreshnessJob().doJob();
            assertNull(SecretProxy.trustFolder());
        });
    }

    @FunctionalInterface
    private interface Renewal {
        void at(Instant now) throws Exception;
    }

    private static void assertTrustFilesRenewedInPlace(Map<String, String> env, Renewal renewal) throws Exception {
        var written = trusted(env);
        var files = List.of(Path.of(env.get("NODE_EXTRA_CA_CERTS")), Path.of(env.get("SSL_CERT_FILE")));
        var keys = new ArrayList<Object>();
        for (var file : files) {
            age(file);
            keys.add(Files.readAttributes(file, BasicFileAttributes.class).fileKey());
        }
        var now = daysAgo(0).plus(Duration.ofHours(1));

        renewal.at(now);

        for (int i = 0; i < files.size(); i++) {
            assertEquals(List.of(FileTime.from(now), FileTime.from(now)), times(files.get(i)), files.get(i).toString());
            assertEquals(keys.get(i), Files.readAttributes(files.get(i), BasicFileAttributes.class).fileKey(),
                    files.get(i) + " was written again");
        }
        assertEquals(written, trusted(env));
        assertEquals(trustFolderOf(env), SecretProxy.trustFolder());
    }

    private static String readLine(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') out.write(c);
        var line = out.toString(StandardCharsets.ISO_8859_1);
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    @Test
    void aRedirectComesBackToTheCommandAndIsNotFollowed() throws Exception {
        try (var response = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/redirect"))
                .header("X-Api-Key", placeholder).build()).execute()) {
            assertEquals(302, response.code());
            assertEquals("https://" + SecretProxyFixture.OTHER + ":" + stub.port() + "/echo", response.header("Location"));
        }
        assertEquals(1, stub.received.size());
    }

    @Test
    void aValueWithALineBreakCannotGoInAHeader() throws Exception {
        try (var response = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/echo"))
                .header("X-Api-Key", grant.environment().get("NEWLINE_KEY")).build()).execute()) {
            assertEquals(403, response.code());
            assertEquals("JClaw refused this request: secret NEWLINE_KEY holds a line break, so it cannot go in a header.\n",
                    text(response));
        }
        assertEquals(List.of(), stub.received);
    }

    /** The longest body the proxy reads whole; it streams one byte more. */
    private static int bufferedBodyLimit() throws Exception {
        var size = SecretProxy.class.getDeclaredField("BUFFERED_BODY_LIMIT");
        size.setAccessible(true);
        return size.getInt(null);
    }

    @Test
    void aLongUploadIsRewrittenAsItStreamsAndALongDownloadIsMaskedThroughout() throws Exception {
        int limit = bufferedBodyLimit();
        var upload = "a".repeat(limit + 5_000) + placeholder + "b".repeat(70_000) + placeholder;
        try (var r = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/upload"))
                .post(RequestBody.create(upload.getBytes(StandardCharsets.UTF_8), MediaType.get("text/plain"))).build())
                .execute()) {
            assertEquals(404, r.code(), "the stub has no /upload route; what it received is the check");
        }
        var sent = stub.received.getFirst().bodyText();
        assertEquals("a".repeat(limit + 5_000) + VALUE + "b".repeat(70_000) + VALUE, sent);

        var download = new StringBuilder();
        IntStream.range(0, 300).forEach(i -> download.repeat("x", 16_381 + i % 7).append(VALUE));
        stub.route("/download", _ -> download.toString().getBytes(StandardCharsets.UTF_8));
        try (var r = client.newCall(new Request.Builder().url(url(SecretProxyFixture.BOUND, "/download")).build()).execute()) {
            assertEquals(download.toString().replace(VALUE, placeholder), text(r));
        }
    }

    /**
     * The reply to an upload whose body is {@code sent}, {@code framing} being the header that says how long it is. The
     * connection ends after it with no close_notify, as when its command is killed, yet the reply can still be read:
     * once it has been, whatever the stub was to receive is in {@link SecretProxyFixture#received}.
     */
    private String uploadThenDie(String framing, String sent) throws Exception {
        try (var socket = openTunnel(SecretProxyFixture.BOUND, stub.port())) {
            var tls = (SSLSocket) trustingJclaw().createSocket(socket, SecretProxyFixture.BOUND, stub.port(), true);
            tls.startHandshake();
            tls.getOutputStream().write(("POST /echo HTTP/1.1\r\nHost: " + SecretProxyFixture.BOUND + ":" + stub.port()
                    + "\r\n" + framing + "\r\n\r\n" + sent).getBytes(StandardCharsets.US_ASCII));
            socket.shutdownOutput();
            return new String(tls.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private List<String> bodiesReceived() {
        return stub.received.stream().map(SecretProxyFixture.Received::bodyText).toList();
    }

    @Test
    void anUploadCutOffBeforeItsContentLengthReachesNothing() throws Exception {
        assertEquals("", uploadThenDie("Content-Length: 100", "0123456789"));
        assertEquals("", uploadThenDie("Content-Length: 11", "0123456789"));
        assertEquals("", uploadThenDie("Content-Length: 1", ""));
        assertEquals(List.of(), bodiesReceived());

        var whole = uploadThenDie("Content-Length: 10", "0123456789");
        assertTrue(whole.startsWith("HTTP/1.1 200 OK\r\n"), whole);
        assertEquals(List.of("0123456789"), bodiesReceived());
    }

    @Test
    void aStreamedUploadCutOffBeforeItsContentLengthNeverArrivesWhole() throws Exception {
        int streamed = bufferedBodyLimit() + 1;
        for (int missing : List.of(5_000, 1)) {
            var reply = uploadThenDie("Content-Length: " + (streamed + 5_000), "a".repeat(streamed + 5_000 - missing));
            assertEquals(List.of(), bodiesReceived().stream().map(String::length).toList(), missing + " bytes missing");
            assertEquals("HTTP/1.1 502 Bad Gateway", reply.lines().findFirst().orElse(""));
        }

        var body = "a".repeat(streamed + 5_000);
        var whole = uploadThenDie("Content-Length: " + body.length(), body);
        assertEquals("HTTP/1.1 200 OK", whole.lines().findFirst().orElse(""));
        assertEquals(List.of(body), bodiesReceived());
    }

    /** Cut inside a chunk size written with leading zeros, what arrived reads as the empty chunk that ends a body. */
    @Test
    void aChunkedUploadCutOffAnywhereBeforeItsEndReachesNothing() throws Exception {
        var framed = "5\r\nhello\r\n0005\r\nworld\r\n0\r\nX-Trailer: 1\r\n\r\n";
        var arrived = new ArrayList<String>();
        for (int cut = 0; cut < framed.length(); cut++) {
            uploadThenDie("Transfer-Encoding: chunked", framed.substring(0, cut));
            if (!stub.received.isEmpty()) arrived.add(framed.substring(0, cut).replace("\r\n", "|"));
            stub.received.clear();
        }
        assertEquals(List.of(), arrived);

        var whole = uploadThenDie("Transfer-Encoding: chunked", framed);
        assertTrue(whole.startsWith("HTTP/1.1 200 OK\r\n"), whole);
        assertEquals(List.of("helloworld"), bodiesReceived());
    }

    /** None, a few bytes, the longest body the proxy reads whole, and one it streams. */
    private static IntStream uploadSizes() throws Exception {
        return IntStream.of(0, 10, bufferedBodyLimit(), bufferedBodyLimit() + 5_000);
    }

    @ParameterizedTest
    @MethodSource("uploadSizes")
    void anUploadTheServiceAsksToHaveAgainAtOnceIsSentOnceAndTheCommandGetsThe503(int size) throws Exception {
        stub.replyToEveryOtherPath(_ -> stub.received.size() == 1
                ? new SecretProxyFixture.Reply(503, Map.of("Retry-After", "0"), "busy".getBytes(StandardCharsets.US_ASCII))
                : new SecretProxyFixture.Reply(200, Map.of(), "stored".getBytes(StandardCharsets.US_ASCII)));
        var upload = "a".repeat(size);
        var end = tunnelEnd(stub.port(), "POST /upload HTTP/1.1\r\nHost: " + SecretProxyFixture.BOUND + ":" + stub.port()
                + "\r\nContent-Length: " + upload.length() + "\r\n\r\n" + upload, "TLSv1.3");

        assertEquals(List.of(upload.length()), bodiesReceived().stream().map(String::length).toList());
        assertEquals("HTTP/1.1 503 Service Unavailable", end.statusLine());
        assertEquals("busy", dechunked(end.body()));
    }

    /** At two addresses, as most services are: OkHttp's retry sends the request again only when it has another to try. */
    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST"})
    void aRequestTheServiceTakesAndNeverAnswersIsSentOnceAndTheCommandGetsA502(String method) throws Exception {
        stub.hangUpOn("/hang-up");
        var loopback = InetAddress.getLoopbackAddress();
        var twoAddresses = stub.upstream().newBuilder().dns(_ -> List.of(loopback, loopback)).build();
        try (var own = SecretGrants.openForTest(List.of(), twoAddresses)) {
            var body = method.equals("POST") ? RequestBody.create("a".getBytes(StandardCharsets.US_ASCII)) : null;
            assertEquals("502 JClaw could not reach " + SecretProxyFixture.BOUND + ": IOException\n",
                    answer(SecretProxyFixture.through(own), new Request.Builder().method(method, body)
                            .url(url(SecretProxyFixture.BOUND, "/hang-up")).build()));
        }
        assertEquals(List.of(method + " /hang-up"), stub.received.stream().map(r -> r.method() + " " + r.target()).toList());
    }

    @Test
    void theCommandsEnvironmentHoldsPlaceholdersAndTheProxyNeverAValue() {
        var env = grant.environment();
        assertTrue(PLACEHOLDER.matcher(env.get("API_KEY")).matches(), env.get("API_KEY"));
        assertEquals("http://", env.get("HTTPS_PROXY").substring(0, 7));
        assertTrue(env.get("HTTPS_PROXY").endsWith("@127.0.0.1:" + SecretProxy.portForTest()), env.get("HTTPS_PROXY"));
        assertEquals(env.get("SSL_CERT_FILE"), env.get("CURL_CA_BUNDLE"));
        assertEquals("localhost,127.0.0.1,::1", env.get("NO_PROXY"));
        for (var value : env.values()) assertFalse(value.contains(VALUE), value);
        assertEquals("before [secret API_KEY] after", grant.mask("before " + VALUE + " after"));
    }
}
