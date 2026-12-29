import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.security.Security;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Refuses a test's call to a host outside this machine, and fails the test that made it even when the code under test
 * swallows the refusal. A class whose purpose is the real service declares {@link ContactsOutsideHosts}.
 *
 * <p>It judges a name as {@link Names} looks it up and an IP address as a {@code java.net.Socket} dials it. It does not
 * see a program a test starts, a UDP packet such as an mDNS browse, or a {@code SocketChannel} given an IP address.
 *
 * <p>Jupiter registers it as it does {@link SlackRefusalGuard}. The JDK finds {@link Names} through the same system
 * loader, so both share this class's state, and a test, which Play's loader defines, reaches it through that loader too.
 */
public final class OutsideCallGuard implements BeforeAllCallback, BeforeEachCallback, AfterEachCallback,
        AfterAllCallback {

    /** Names reserved never to exist (RFC 2606), and text no host name can hold: neither is worth asking a server. */
    private static final Pattern NO_SUCH_NAME = Pattern.compile("(?i)\\.(test|invalid|example)\\.?\\z|[^\\w.-]");
    /** The addresses reserved for documentation (RFC 5737, RFC 3849), which nothing answers at. */
    private static final Pattern NO_SUCH_ADDRESS =
            Pattern.compile("(192\\.0\\.2|198\\.51\\.100|203\\.0\\.113)\\..*|2001:db8:.*");
    private static final Pattern IP_LITERAL = Pattern.compile("[\\d.]+|[^:]*:.*");

    private static final Queue<String> CALLS = new ConcurrentLinkedQueue<>();
    private static volatile boolean allowed;
    private static volatile String moment = "before the first class";

    public OutsideCallGuard() {
        if (!(ProxySelector.getDefault() instanceof Sockets)) ProxySelector.setDefault(new Sockets(ProxySelector.getDefault()));
    }

    @Override
    @SuppressWarnings("java:S1872") // by name on purpose: Play's loader gives the test class its own copy of the annotation
    public void beforeAll(ExtensionContext context) {
        allowed = Arrays.stream(context.getRequiredTestClass().getAnnotations())
                .anyMatch(a -> a.annotationType().getName().equals(ContactsOutsideHosts.class.getName()));
        moment = "in " + context.getDisplayName() + " outside its tests";
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        moment = "during " + context.getRequiredTestClass().getName() + "." + context.getDisplayName();
    }

    @Override
    public void afterEach(ExtensionContext context) {
        failOnCalls();
        moment = "after " + context.getRequiredTestClass().getName() + "." + context.getDisplayName();
    }

    @Override
    public void afterAll(ExtensionContext context) {
        allowed = false;
        failOnCalls();
    }

    /** Throws for the calls refused since it last ran. */
    public static void failOnCalls() {
        var calls = new ArrayList<String>();
        for (var call = CALLS.poll(); call != null; call = CALLS.poll()) calls.add(call);
        if (calls.isEmpty()) return;
        throw new AssertionError("Refused " + calls.size() + " call(s) to a host outside this machine. Give the code a"
                + " stand-in (HttpFactories.runWith, a MockWebServer, MockTelegramServer) or, for a class whose purpose"
                + " is the real service, declare @ContactsOutsideHosts. A call this test does not make was left running"
                + " by a class before it in this JVM, which logs/test-class-placement.tsv lists:\n  "
                + String.join("\n  ", calls));
    }

    private static void refuse(String host) {
        var from = StackWalker.getInstance().walk(frames -> frames.map(StackWalker.StackFrame::toString)
                .filter(f -> !f.matches("(java|jdk|sun|okhttp3|okio|kotlin|play)\\..*|OutsideCallGuard[.$].*"))
                .findFirst().orElse("a library's own thread"));
        CALLS.add(host + " [" + moment + ", thread " + Thread.currentThread().getName() + ", from " + from + "]");
    }

    /** Judges each name as it is looked up, whichever client asks. */
    public static final class Names extends InetAddressResolverProvider {

        @Override
        public String name() {
            return "OutsideCallGuard";
        }

        /** The JDK keeps a refused name 10 s and a found one 30 s, so the next test to ask would not be judged. */
        static {
            Security.setProperty("networkaddress.cache.negative.ttl", "0");
            Security.setProperty("networkaddress.cache.ttl", "0");
        }

        @Override
        public InetAddressResolver get(Configuration configuration) {
            var system = configuration.builtinResolver();
            return new InetAddressResolver() {
                @Override
                public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                    if (allowed || host.equalsIgnoreCase("localhost")
                            || host.equalsIgnoreCase(configuration.lookupLocalHostName())) {
                        return system.lookupByName(host, policy);
                    }
                    if (!NO_SUCH_NAME.matcher(host).find()) refuse(host);
                    throw new UnknownHostException(host);
                }

                @Override
                public String lookupByAddress(byte[] address) throws UnknownHostException {
                    return system.lookupByAddress(address);
                }
            };
        }
    }

    /** Judges each IP address a plain socket dials: the JDK asks the default selector for {@code socket://host:port}. */
    private static final class Sockets extends ProxySelector {

        /** Nothing listens on port 1, so the dial fails at once with an {@code IOException}, as an unreachable host's does. */
        private static final List<Proxy> NOWHERE =
                List.of(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(InetAddress.getLoopbackAddress(), 1)));

        private final ProxySelector system;

        Sockets(ProxySelector system) {
            this.system = system;
        }

        @Override
        public List<Proxy> select(URI uri) {
            var host = uri.getHost() == null ? "" : uri.getHost().replaceAll("[\\[\\]]", "");
            // A name was judged as it was looked up, or a test mapped it to an address itself.
            if (allowed || !"socket".equals(uri.getScheme()) || !IP_LITERAL.matcher(host).matches() || isHere(host)) {
                return system.select(uri);
            }
            if (!NO_SUCH_ADDRESS.matcher(host).matches()) refuse(host + ":" + uri.getPort());
            return NOWHERE;
        }

        private static boolean isHere(String literal) {
            try {
                var address = InetAddress.ofLiteral(literal);
                return address.isLoopbackAddress() || address.isAnyLocalAddress()
                        || NetworkInterface.getByInetAddress(address) != null;
            } catch (SocketException _) {
                return false;
            }
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException failure) {
            if (uri != null && address != null && failure != null) system.connectFailed(uri, address, failure);
        }
    }
}
