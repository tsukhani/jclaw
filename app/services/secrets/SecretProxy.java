package services.secrets;

import okhttp3.ConnectionPool;
import okhttp3.Cookie;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.SkillSecrets;
import utils.AppClock;
import utils.HttpFactories;

import javax.net.ssl.SSLSocket;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The loopback HTTPS proxy a command with skill secrets is pointed at (JF-324). Only a command holding a live grant's
 * login gets through. Every HTTPS request it sends is opened here, so the proxy sees each one whole: it writes a
 * secret's value where its placeholder stands only when the request goes to one of that secret's hosts, refuses a
 * request carrying any other placeholder, and turns a value a server sends back into its placeholder. A renewed
 * secret's new value, in the answer its capture rule names, it stores and replaces likewise ({@link SecretCapture},
 * JF-374). It keeps a skill's cookie jar for the jar's hosts (JF-376): a command given the jar gets its cookies, each
 * {@code Set-Cookie} those hosts send it is stored in the jar, and the jar's values in their answers to it are masked;
 * no command gets a {@code Set-Cookie} from them, and one answering a command not given the jar is discarded. It
 * forwards one request per tunnel, follows no redirect, and carries nothing but HTTPS.
 *
 * <p>Unlike {@link tools.BrowserScreenProxy}, which screens destinations and copies bytes, this proxy must read each
 * request line and header, so it terminates TLS with a certificate {@link SecretsCa} issues for the host. A request
 * whose {@code Host} names another site than its tunnel is refused, since one connection may legally carry two.
 */
public final class SecretProxy {

    private static final int BACKLOG = 128;
    private static final int HEAD_TIMEOUT_MS = 30_000;
    private static final int IO_TIMEOUT_MS = 300_000;
    private static final int MAX_LINE = 16_384;
    private static final int MAX_HEAD = 65_536;
    private static final int MAX_HEADERS = 200;
    private static final int COPY_BUFFER = 16_384;
    /** A body up to this size is rewritten whole and sent with its length; a longer one streams, chunked. */
    static final int BUFFERED_BODY_LIMIT = 1 << 20;
    private static final String NOT_A_PATH = "its request target is not a path";
    private static final String BODY_CUT_SHORT = "body cut short";
    private static final Pattern AUTHORITY = Pattern.compile("([A-Za-z0-9.-]+):(\\d{1,5})");
    private static final Set<String> NOT_FORWARDED = Set.of("connection", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade", "host",
            "content-length", "expect", "accept-encoding");
    private static final Set<String> NOT_RETURNED = Set.of("connection", "keep-alive", "proxy-authenticate",
            "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade", "content-length", "content-encoding");
    private static final Set<String> SET_COOKIE = Set.of("set-cookie", "set-cookie2");
    /**
     * Kept apart from the general tier's, which holds an idle connection for 5 minutes: with no retry, a request on one
     * the service has closed since would fail (JF-1815). The shortest common server default is gunicorn's 2 s.
     */
    private static final ConnectionPool UPSTREAM_POOL = new ConnectionPool(8, 1, TimeUnit.SECONDS);

    @SuppressWarnings("java:S3077") // the running proxy, replaced whole on start and stop
    private static volatile @Nullable SecretProxy running;

    private final ServerSocket server;

    private SecretProxy() throws IOException {
        server = new ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress());
        var acceptor = Thread.ofPlatform().daemon().name("secrets-proxy").unstarted(this::acceptLoop);
        acceptor.start();
    }

    /** The running proxy, started on first use. */
    static SecretProxy ensure() {
        var proxy = running;
        if (proxy != null) return proxy;
        synchronized (SecretProxy.class) {
            proxy = running;
            if (proxy == null) {
                try {
                    proxy = new SecretProxy();
                } catch (IOException e) {
                    throw new IllegalStateException("The secrets proxy could not listen on loopback", e);
                }
                running = proxy;
            }
            return proxy;
        }
    }

    int port() {
        return server.getLocalPort();
    }

    /**
     * The folder of the trust files commands are pointed at, or null before the first grant. Every sandbox mounts it
     * read-only: a command must be able to read it wherever its sandbox puts the temp folder, and none may replace
     * what other commands trust.
     */
    public static @Nullable Path trustFolder() {
        return SecretsCa.folderIfCreated();
    }

    /** The port, for a test that drives the proxy with a client of its own. */
    public static int portForTest() {
        return ensure().port();
    }

    /** The certificate commands are told to trust, for a test's client. */
    public static X509Certificate caForTest() {
        return SecretsCa.get().caCertificate();
    }

    /** The client requests go out on, for a test to add only its stub's address and trust to. */
    public static OkHttpClient upstreamClientForTest() {
        return upstreamClient();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                var client = server.accept();
                Thread.ofVirtual().name("secrets-proxy-conn").start(() -> serve(client));
            } catch (IOException _) {
                // A closed listener ends the loop; any other accept failure is one connection lost.
            }
        }
    }

    private static void serve(Socket raw) {
        try (raw) {
            raw.setSoTimeout(HEAD_TIMEOUT_MS);
            var out = raw.getOutputStream();
            var head = Head.read(raw.getInputStream());
            if (head == null) return;
            if (!head.method().equals("CONNECT")) {
                reply(out, 405, "Method Not Allowed", "JClaw's secrets proxy carries HTTPS only, through CONNECT.");
                return;
            }
            var authority = AUTHORITY.matcher(head.target());
            if (!authority.matches()) {
                reply(out, 400, "Bad Request", "CONNECT names no host and port.");
                return;
            }
            var host = authority.group(1).toLowerCase(Locale.ROOT);
            int port = Integer.parseInt(authority.group(2));
            var grant = login(head.header("proxy-authorization"));
            if (grant == null) {
                out.write("""
                        HTTP/1.1 407 Proxy Authentication Required\r
                        Proxy-Authenticate: Basic realm="jclaw"\r
                        Content-Length: 0\r
                        Connection: close\r
                        \r
                        """.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return;
            }
            out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            try (var tls = (SSLSocket) SecretsCa.get().serverContext(host).getSocketFactory()
                    .createSocket(raw, host, port, false)) {
                tls.setUseClientMode(false);
                var params = tls.getSSLParameters();
                params.setApplicationProtocols(new String[] {"http/1.1"});
                tls.setSSLParameters(params);
                tls.startHandshake();
                tls.setSoTimeout(IO_TIMEOUT_MS);
                relayOrDrop(grant, host, port, tls, raw);
                // close() alone sends user_canceled before close_notify under TLS 1.3, and OpenSSL 3.5 then reads a reply
                // ended by the close as cut short (curl exit 56, JF-725); a lone close_notify is RFC 8446 6.1's ending.
                tls.shutdownOutput();
            }
        } catch (IOException | RuntimeException _) {
            // The command went away or broke the protocol, or its answer was cut short: its end of the tunnel knows.
        }
    }

    /**
     * Relays the tunnel's request, and drops the connection under {@code tls} when the answer is cut short. That comes
     * before the caller's {@code tls.close()}, so no close_notify goes out: an HTTP/1.0 client has no other sign that
     * its body was cut short, and Node's fetch hung on the user_canceled that close() alone sends (JF-1780).
     */
    private static void relayOrDrop(SecretGrant grant, String host, int port, SSLSocket tls, Socket raw)
            throws IOException {
        try {
            relay(grant, host, port, tls);
        } catch (CutShort e) {
            raw.close();
            throw e;
        }
    }

    private static @Nullable SecretGrant login(@Nullable String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) return null;
        String decoded;
        try {
            decoded = new String(Base64.getDecoder().decode(header.substring(6).strip()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException _) {
            return null;
        }
        int colon = decoded.indexOf(':');
        return colon < 0 ? null : SecretGrants.byLogin(decoded.substring(0, colon), decoded.substring(colon + 1));
    }

    private static void relay(SecretGrant grant, String host, int port, SSLSocket tls) throws IOException {
        var in = new BufferedInputStream(tls.getInputStream());
        var out = new BufferedOutputStream(tls.getOutputStream());
        var head = Head.read(in);
        if (head == null) return;
        if (!head.version().startsWith("HTTP/1.")) {
            reply(out, 505, "HTTP Version Not Supported", "Only HTTP/1.x is carried.");
            return;
        }
        var hostHeader = head.header("host");
        if (hostHeader == null || !sameAuthority(hostHeader, host, port)) {
            refuse(out, grant, "its Host header names %s but its tunnel goes to %s".formatted(hostHeader, host));
            return;
        }
        // An origin-form target is the only kind a tunnel carries: "@other/..." or ".other/..." after the authority
        // would name another host, and the secret would be written for this one.
        if (!head.target().startsWith("/")) {
            refuse(out, grant, NOT_A_PATH);
            return;
        }
        if (head.header("upgrade") != null) {
            reply(out, 501, "Not Implemented", "JClaw's secrets proxy does not carry protocol upgrades.");
            return;
        }
        try {
            forward(grant, host, port, head, in, out);
        } catch (PlaceholderRewriter.Refused e) {
            refuse(out, grant, e.getMessage());
        }
    }

    private static void forward(SecretGrant grant, String host, int port, Head head, InputStream in, OutputStream out)
            throws IOException, PlaceholderRewriter.Refused {
        var replaced = new PlaceholderRewriter.Replaced();
        // A secret bound to a path is checked against the path the service receives (JF-375), so the path is settled
        // first, with no path-bound secret in it, and every other stand-in is checked against it as OkHttp sends it.
        var raw = head.target();
        int query = raw.indexOf('?');
        var path = PlaceholderRewriter.substitute(query < 0 ? raw : raw.substring(0, query), grant,
                new SecretGrant.Destination(host, port, null), PlaceholderRewriter.Encoding.PERCENT, replaced);
        var sentPath = upstreamUrl(host, port, text(path));
        if (sentPath == null) throw new PlaceholderRewriter.Refused(NOT_A_PATH);
        var where = new SecretGrant.Destination(host, port, sentPath.encodedPath());
        var target = query < 0 ? path : path + PlaceholderRewriter.substitute(raw.substring(query), grant, where,
                PlaceholderRewriter.Encoding.PERCENT, replaced);
        var outgoing = outgoingHeaders(grant, where, head, replaced);
        var headers = outgoing.headers();
        var contentType = outgoing.contentType();
        var ownCookies = outgoing.cookies();
        if ("100-continue".equalsIgnoreCase(head.header("expect"))) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
        var body = body(grant, where, head, in, contentType, replaced);
        var url = upstreamUrl(host, port, text(target));
        if (url == null) throw new PlaceholderRewriter.Refused(NOT_A_PATH);
        SkillSecrets.Jar jar;
        CookieJar held;
        try {
            jar = SecretGrants.jarFor(grant, host, port);
            held = jar == null ? null : SecretGrants.heldJar(grant, jar, host, port);
            var cookies = held == null ? null : held.header(url, AppClock.now());
            // The jar's cookies go first, so a server that reads the first of two by one name reads the jar's.
            if (cookies != null) ownCookies.addFirst(cookies);
        } catch (RuntimeException e) {
            // Unsent: a request without its jar's cookies could be answered with a new session that replaces the jar's.
            EventLogger.warn(SkillSecrets.LOG_CATEGORY, grant.ownerName(), null, ("Secrets proxy: could not read the"
                    + " cookie jars for a request to %s, so it was not sent: %s").formatted(host,
                    e.getClass().getSimpleName()));
            reply(out, 502, "Bad Gateway", SecretCapture.UNCHECKED);
            return;
        }
        if (!ownCookies.isEmpty()) headers.addUnsafeNonAscii("Cookie", String.join("; ", ownCookies));
        var request = new Request.Builder().url(url).headers(headers.build()).method(head.method(), body.body()).build();
        SecretCapture capture;
        try {
            capture = SecretCapture.forRequest(grant, host, port, request,
                    new SecretCapture.Sent(head.headers(), body.sent(), contentType));
        } catch (RuntimeException e) {
            // Without the rules, the answer could hold a key the proxy should have taken: send nothing.
            EventLogger.warn(SkillSecrets.LOG_CATEGORY, grant.ownerName(), null, ("Secrets proxy: could not read the"
                    + " capture rules for a request to %s, so it was not sent: %s").formatted(host,
                    e.getClass().getSimpleName()));
            reply(out, 502, "Bad Gateway", SecretCapture.UNCHECKED);
            return;
        }
        var bound = grant.upstream();
        var client = bound != null ? bound : upstreamClient();
        try (var response = client.newCall(request).execute()) {
            // Judged only now: a streamed body's stand-ins are replaced, and counted, as it is sent.
            var judged = capture != null && SecretCapture.answers(response) ? capture.judge(replaced) : null;
            relayAnswer(grant, jar, held, response, judged, !head.version().equals("HTTP/1.0"), out);
        } catch (CutShort e) {
            // What arrived still goes out, and nothing after it: an error reply would be read as more of the body.
            out.flush();
            throw e;
        } catch (IOException e) {
            if (e.getCause() instanceof PlaceholderRewriter.Refused refused) throw refused;
            reply(out, 502, "Bad Gateway", "JClaw could not reach %s: %s".formatted(host, e.getClass().getSimpleName()));
        }
    }

    /** An answer that failed after its head went to the command, which then gets no other reply. */
    private static final class CutShort extends IOException {
        CutShort(IOException cause) {
            super(cause);
        }
    }

    /**
     * Send the command the {@code response}, less the key {@code judged} takes from it and the cookies {@code jar}
     * keeps, {@code held} being those the request carried. {@code readsChunks} is false for an HTTP/1.0 client.
     */
    private static void relayAnswer(SecretGrant grant, SkillSecrets.@Nullable Jar jar, @Nullable CookieJar held,
                                    Response response, @Nullable SecretCapture judged, boolean readsChunks,
                                    OutputStream out) throws IOException {
        var request = response.request();
        boolean noBody = request.method().equals("HEAD") || response.code() == 204 || response.code() == 304
                || response.code() < 200;
        byte[] read = null;
        if (judged != null) {
            var taken = judged.take(response, noBody);
            if (taken == null) {
                reply(out, 502, "Bad Gateway", SecretCapture.WITHHELD_REPLY);
                return;
            }
            read = taken.body();
        }
        if (jar != null && held != null) keepCookies(grant, jar, held, request.url(), response);
        InputStream body = null;
        if (read != null) body = new ByteArrayInputStream(read);
        else if (!noBody) body = response.body().byteStream();
        respond(response, body, grant, jar != null, readsChunks, out);
    }

    /**
     * The headers a request carries upstream, its stand-ins replaced and counted in {@code replaced}, but for its
     * {@code cookies}, which go out in one Cookie header after the jar's; and its Content-Type as rewritten.
     */
    private record Outgoing(Headers.Builder headers, @Nullable String contentType, List<String> cookies) {}

    private static Outgoing outgoingHeaders(SecretGrant grant, SecretGrant.Destination where, Head head,
                                            PlaceholderRewriter.Replaced replaced) throws PlaceholderRewriter.Refused {
        var headers = new Headers.Builder();
        String contentType = null;
        var cookies = new ArrayList<String>();
        for (var h : head.headers()) {
            var name = h[0];
            var lower = name.toLowerCase(Locale.ROOT);
            if (NOT_FORWARDED.contains(lower)) continue;
            var value = h[1];
            if (lower.equals("authorization")) {
                value = PlaceholderRewriter.substituteBasic(value, grant, where, replaced);
            }
            value = PlaceholderRewriter.substitute(value, grant, where, PlaceholderRewriter.Encoding.HEADER, replaced);
            if (lower.equals("content-type")) contentType = value;
            if (lower.equals("cookie")) cookies.add(text(value));
            else headers.addUnsafeNonAscii(name, text(value));
        }
        return new Outgoing(headers, contentType, cookies);
    }

    /**
     * Store the {@code Set-Cookie}s of {@code response}, from a host {@code jar} is kept for, in the jar (JF-376), for
     * the command of {@code grant}, given the jar, which sent the cookies of {@code held}; and mask in the answer each
     * value the jar held or holds now, and each the answer sets, stored or not. The command never gets the cookies.
     */
    private static void keepCookies(SecretGrant grant, SkillSecrets.Jar jar, CookieJar held, HttpUrl url,
                                    Response response) {
        var values = held.values().stream().map(CookieJar.Valued::value).collect(Collectors.toCollection(LinkedHashSet::new));
        var setCookies = response.headers("Set-Cookie");
        values.addAll(CookieJar.parsed(url, setCookies).stream().map(Cookie::value).toList());
        if (!setCookies.isEmpty()) {
            try {
                var stored = SecretGrants.absorb(grant, jar, url, setCookies);
                if (stored != null) values.addAll(stored.values().stream().map(CookieJar.Valued::value).toList());
            } catch (RuntimeException e) {
                EventLogger.warn(SkillSecrets.LOG_CATEGORY, grant.ownerName(), null, ("Secrets proxy: could not store"
                        + " the cookies %s sent in cookie jar %s of skill %s: %s").formatted(url.host(), jar.name(),
                        jar.skill(), e.getClass().getSimpleName()));
            }
        }
        grant.maskJar(jar, values);
    }

    /**
     * Send {@code response} to the command with every value {@code grant} holds masked, and with {@code body}, which is
     * null when it has none. Called after the capture, which gives the grant the value it stored.
     * {@code withoutCookies} leaves out every {@code Set-Cookie}, which a cookie jar kept. Masking changes the body's
     * length, so it goes in chunks, and a missing last chunk tells the client the body was cut short (JF-1780).
     */
    private static void respond(Response response, @Nullable InputStream body, SecretGrant grant,
                                boolean withoutCookies, boolean readsChunks, OutputStream out) throws CutShort {
        var masker = new PlaceholderRewriter.Masker(grant.bindings());
        var status = new StringBuilder("HTTP/1.1 ").append(response.code()).append(' ')
                .append(response.message().isBlank() ? "Response" : response.message()).append("\r\n");
        for (var i = 0; i < response.headers().size(); i++) {
            var name = response.headers().name(i);
            var lower = name.toLowerCase(Locale.ROOT);
            if (NOT_RETURNED.contains(lower) && !(body == null && lower.equals("content-length"))) continue;
            if (withoutCookies && SET_COOKIE.contains(lower)) continue;
            status.append(name).append(": ").append(masker.mask(response.headers().value(i))).append("\r\n");
        }
        boolean chunked = body != null && readsChunks;
        if (chunked) status.append("Transfer-Encoding: chunked\r\n");
        status.append("Connection: close\r\n\r\n");
        try {
            out.write(status.toString().getBytes(StandardCharsets.UTF_8));
            if (body != null) sendMasked(body, masker, chunked, out);
            if (chunked) out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException e) {
            throw new CutShort(e);
        }
    }

    /** Send {@code body} masked. When reading it fails, the bytes held back as a value's possible start stay unsent. */
    private static void sendMasked(InputStream body, PlaceholderRewriter.Masker masker, boolean chunked,
                                   OutputStream out) throws IOException {
        var masked = new ByteArrayOutputStream(COPY_BUFFER + 4096);
        var buf = new byte[COPY_BUFFER + 4096];
        int carried = 0;
        int n;
        while ((n = body.read(buf, carried, buf.length - carried)) >= 0) {
            int len = carried + n;
            int used = masker.feed(buf, len, false, masked);
            sendPart(masked, chunked, out);
            carried = len - used;
            System.arraycopy(buf, used, buf, 0, carried);
            if (carried == buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
        }
        masker.feed(buf, carried, true, masked);
        sendPart(masked, chunked, out);
    }

    /** Send what {@code masked} holds and empty it. An empty chunk would end the body, so nothing is sent for none. */
    private static void sendPart(ByteArrayOutputStream masked, boolean chunked, OutputStream out) throws IOException {
        if (masked.size() == 0) return;
        if (chunked) out.write((Integer.toHexString(masked.size()) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        masked.writeTo(out);
        if (chunked) out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        masked.reset();
    }

    /**
     * A request body as it goes upstream, and {@code sent}, the body as the command wrote it, or null when it streams,
     * too long to read whole.
     */
    @SuppressWarnings("java:S6218") // carries one request's bytes and is never compared, hashed or printed
    private record Body(@Nullable RequestBody body, byte @Nullable [] sent) {}

    /** The request body, rewritten, each stand-in counted in {@code replaced}: whole when it is small, streamed when it is long. */
    private static Body body(SecretGrant grant, SecretGrant.Destination where, Head head, InputStream in,
                             @Nullable String contentType, PlaceholderRewriter.Replaced replaced)
            throws IOException, PlaceholderRewriter.Refused {
        var transfer = head.header("transfer-encoding");
        boolean chunked = transfer != null && transfer.toLowerCase(Locale.ROOT).contains("chunked");
        var lengthHeader = head.header("content-length");
        long length = 0;
        if (!chunked && lengthHeader != null) {
            try {
                length = Long.parseLong(lengthHeader.strip());
            } catch (NumberFormatException _) {
                throw new PlaceholderRewriter.Refused("its Content-Length is not a number");
            }
        }
        var media = contentType == null ? null : MediaType.parse(contentType);
        var encoding = contentType == null ? PlaceholderRewriter.Encoding.RAW : PlaceholderRewriter.bodyEncoding(contentType);
        if (!chunked && length == 0) {
            return new Body(needsBody(head.method()) ? new WholeBody(media, new byte[0]) : null, new byte[0]);
        }
        BodySource source = chunked ? new ChunkedIn(in) : new LimitedIn(in, length);
        var first = readUpTo(source, BUFFERED_BODY_LIMIT + 1);
        if (first.length <= BUFFERED_BODY_LIMIT) {
            var out = new ByteArrayOutputStream(first.length + 64);
            new PlaceholderRewriter.Substituter(grant, where, encoding, replaced).feed(first, first.length, true, out);
            return new Body(new WholeBody(media, out.toByteArray()), first);
        }
        return new Body(new StreamingBody(media, first, source,
                new PlaceholderRewriter.Substituter(grant, where, encoding, replaced)), null);
    }

    /**
     * Whether the proxy forwards a request header so named: a capture rule's credential may sit only in one the
     * service receives (JF-374).
     */
    public static boolean forwardsHeader(String name) {
        return !NOT_FORWARDED.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * The general tier without its 60 s call limit, which would cut a long download short, and without redirects.
     * Built on a proxy thread, where no test's {@code HttpFactories.runWith} transport is bound.
     */
    private static OkHttpClient upstreamClient() {
        return HttpFactories.general().newBuilder().followRedirects(false).followSslRedirects(false)
                .connectionPool(UPSTREAM_POOL).retryOnConnectionFailure(false).callTimeout(Duration.ZERO)
                .readTimeout(Duration.ofMinutes(5)).writeTimeout(Duration.ofMinutes(5)).build();
    }

    /**
     * {@code target} on the tunnel's own host and port, built rather than concatenated, or null when the result would
     * name any other host, port or login.
     */
    private static @Nullable HttpUrl upstreamUrl(String host, int port, String target) {
        int query = target.indexOf('?');
        HttpUrl url;
        try {
            var builder = new HttpUrl.Builder().scheme("https").host(host).port(port)
                    .encodedPath(query < 0 ? target : target.substring(0, query));
            if (query >= 0) builder.encodedQuery(target.substring(query + 1));
            url = builder.build();
        } catch (IllegalArgumentException _) {
            return null;
        }
        boolean same = url.host().equals(host) && url.port() == port && url.username().isEmpty()
                && url.password().isEmpty();
        return same ? url : null;
    }

    private static boolean needsBody(String method) {
        return method.equals("POST") || method.equals("PUT") || method.equals("PATCH");
    }

    /** A request body OkHttp may send only once, even to a service that asks for it again. */
    private abstract static class SentOnce extends RequestBody {
        private final @Nullable MediaType media;

        SentOnce(@Nullable MediaType media) {
            this.media = media;
        }

        @Override
        public @Nullable MediaType contentType() {
            return media;
        }

        /**
         * Else OkHttp sends the request again on a 503 with Retry-After: 0, whatever {@code retryOnConnectionFailure}
         * says: the command never learns of the 503 (JF-1815), and a streamed body is spent by then (JF-1783).
         */
        @Override
        public boolean isOneShot() {
            return true;
        }
    }

    /** A body read and rewritten whole, sent with its length. */
    private static final class WholeBody extends SentOnce {
        private final byte[] bytes;

        WholeBody(@Nullable MediaType media, byte[] bytes) {
            super(media);
            this.bytes = bytes;
        }

        @Override
        public long contentLength() {
            return bytes.length;
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            sink.write(bytes);
        }
    }

    /** A long body, rewritten as it streams; a refused placeholder found partway aborts the upload. */
    private static final class StreamingBody extends SentOnce {
        private final byte[] first;
        private final BodySource rest;
        private final PlaceholderRewriter.Substituter substituter;

        StreamingBody(@Nullable MediaType media, byte[] first, BodySource rest, PlaceholderRewriter.Substituter substituter) {
            super(media);
            this.first = first;
            this.rest = rest;
            this.substituter = substituter;
        }

        @Override
        public long contentLength() {
            return -1;
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            var out = sink.outputStream();
            var buf = Arrays.copyOf(first, Math.max(first.length, COPY_BUFFER) + SecretGrants.PLACEHOLDER_LENGTH);
            int carried = first.length;
            try {
                while (true) {
                    int used = substituter.feed(buf, carried, false, out);
                    carried -= used;
                    System.arraycopy(buf, used, buf, 0, carried);
                    int n = rest.read(buf, carried, buf.length - carried);
                    if (n < 0) break;
                    carried += n;
                }
                substituter.feed(buf, carried, true, out);
            } catch (PlaceholderRewriter.Refused e) {
                throw new IOException(e.getMessage(), e);
            }
        }
    }

    /**
     * A head is read as Latin-1 so every byte survives the rewrite, and OkHttp writes a header as UTF-8: this turns
     * the one into the other, so a non-ASCII value goes out as the bytes that came in.
     */
    private static String text(String latin1) {
        return new String(latin1.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }

    private static boolean sameAuthority(String hostHeader, String host, int port) {
        var value = hostHeader.strip().toLowerCase(Locale.ROOT);
        return value.equals(host + ":" + port) || port == 443 && value.equals(host);
    }

    private static void refuse(OutputStream out, SecretGrant grant, @Nullable String reason) throws IOException {
        var message = "JClaw refused this request: " + reason + ".";
        EventLogger.warn("skill", grant.ownerName(), null, "Secrets proxy: " + message);
        reply(out, 403, "Forbidden", message);
    }

    private static void reply(OutputStream out, int code, String reason, String message) throws IOException {
        var body = (message + "\n").getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    /** A request head: its line and headers, read a byte at a time so nothing past it is consumed. */
    record Head(String method, String target, String version, List<String[]> headers) {

        @Nullable String header(String name) {
            return headers.stream().filter(h -> h[0].equalsIgnoreCase(name)).findFirst().map(h -> h[1]).orElse(null);
        }

        static @Nullable Head read(InputStream in) throws IOException {
            var line = line(in);
            if (line == null || line.isEmpty()) return null;
            var parts = line.split(" ", 3);
            if (parts.length != 3) throw new IOException("bad request line");
            var headers = new ArrayList<String[]>();
            int total = line.length();
            while (true) {
                var header = line(in);
                if (header == null) throw new IOException("head cut short");
                if (header.isEmpty()) break;
                total += header.length();
                if (total > MAX_HEAD || headers.size() >= MAX_HEADERS) throw new IOException("head too large");
                int colon = header.indexOf(':');
                if (colon <= 0) throw new IOException("bad header");
                headers.add(new String[] {header.substring(0, colon).strip(), header.substring(colon + 1).strip()});
            }
            return new Head(parts[0], parts[1], parts[2], headers);
        }

        private static @Nullable String line(InputStream in) throws IOException {
            var buf = new ByteArrayOutputStream(128);
            int c;
            while ((c = in.read()) >= 0) {
                if (c == '\n') {
                    var bytes = buf.toByteArray();
                    int end = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                    return new String(bytes, 0, end, StandardCharsets.ISO_8859_1);
                }
                buf.write(c);
                if (buf.size() > MAX_LINE) throw new IOException("line too long");
            }
            return buf.size() == 0 ? null : buf.toString(StandardCharsets.ISO_8859_1);
        }
    }

    /**
     * A request body as it arrives, decoded from its framing. Not a stream: the tunnel's socket owns the closing. A -1
     * says the body is whole, and one cut short throws: the JDK reads a killed command's connection as ended in order.
     */
    private interface BodySource {
        int read(byte[] b, int off, int len) throws IOException;
    }

    private static byte[] readUpTo(BodySource source, int limit) throws IOException {
        var out = new ByteArrayOutputStream();
        var buf = new byte[COPY_BUFFER];
        int n;
        while (out.size() < limit && (n = source.read(buf, 0, Math.min(buf.length, limit - out.size()))) >= 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** A body of a known length. */
    private static final class LimitedIn implements BodySource {
        private final InputStream in;
        private long left;

        LimitedIn(InputStream in, long length) {
            this.in = in;
            this.left = length;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) throw new IOException(BODY_CUT_SHORT);
            left -= n;
            return n;
        }
    }

    /** A chunked body, decoded; trailers are read and dropped. */
    private static final class ChunkedIn implements BodySource {
        private final InputStream in;
        private long left;
        private boolean done;

        ChunkedIn(InputStream in) {
            this.in = in;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (done) return -1;
            if (left == 0) {
                var size = Head.line(in);
                if (size == null) throw new IOException(BODY_CUT_SHORT);
                int semi = size.indexOf(';');
                try {
                    left = Long.parseLong((semi >= 0 ? size.substring(0, semi) : size).strip(), 16);
                } catch (NumberFormatException e) {
                    throw new IOException("bad chunk size", e);
                }
                if (left == 0) {
                    String trailer;
                    do {
                        trailer = Head.line(in);
                        // A size cut inside its leading zeros reads as the last chunk, but no blank line follows it.
                        if (trailer == null) throw new IOException(BODY_CUT_SHORT);
                    } while (!trailer.isEmpty());
                    done = true;
                    return -1;
                }
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) throw new IOException(BODY_CUT_SHORT);
            left -= n;
            if (left == 0) Head.line(in);
            return n;
        }
    }
}
