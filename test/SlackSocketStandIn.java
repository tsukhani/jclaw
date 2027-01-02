import channels.SlackChannel;
import com.slack.api.Slack;
import com.slack.api.SlackConfig;
import com.slack.api.util.http.listener.HttpResponseListener;
import com.slack.api.util.thread.DaemonThreadExecutorServiceProvider;
import com.slack.api.util.thread.ExecutorServiceProvider;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slack's Socket Mode server on 127.0.0.1, whose address a stand-in for {@code apps.connections.open} hands out. It
 * counts a bot as connected once the bot has acknowledged a frame, and drops it when told to.
 *
 * <p>The Slack SDK looks at its connection every 5 s, on an executor of its own; {@link #holdLooks} makes each look wait
 * for {@link #look} instead. The executor stays the JDK's, so a look that throws still is the last one.
 */
public final class SlackSocketStandIn extends WebSocketServer implements AutoCloseable {

    /** An envelope JClaw acknowledges and, for want of a payload, does nothing else with. */
    private static final String FRAME = "{\"type\":\"interactive\",\"envelope_id\":\"stand-in\"}";

    private final CountDownLatch listening = new CountDownLatch(1);
    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicInteger connected = new AtomicInteger();
    private final Semaphore looks = new Semaphore(0);
    private final AtomicInteger looksSurvived = new AtomicInteger();
    /** The looks and the message threads of the bot opened last. */
    private volatile ScheduledFuture<?> looking;
    private volatile ExecutorService messageThreads;

    public SlackSocketStandIn() throws InterruptedException {
        super(new InetSocketAddress("127.0.0.1", 0), 1);
        setDaemon(true);
        start();
        assertTrue(listening.await(30, TimeUnit.SECONDS), "the socket server never listened");
    }

    /** What {@code apps.connections.open} answers to send a bot here. */
    public String address() {
        return "{\"ok\":true,\"url\":\"ws://127.0.0.1:" + getPort() + "/\"}";
    }

    /** From now on the SDK looks at a connection opened with {@code appToken} only when {@link #look} lets it. */
    public void holdLooks(String appToken) throws ReflectiveOperationException {
        sdkConfig(appToken).setExecutorServiceProvider(new HeldLooks());
    }

    /**
     * Sends connections opened with {@code appToken} through a proxy, which lets the next one be made only once the
     * returned latch is counted down.
     */
    public CountDownLatch holdNextConnection(String appToken) throws IOException, ReflectiveOperationException {
        var let = new CountDownLatch(1);
        var proxy = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        sdkConfig(appToken).setProxyUrl("http://127.0.0.1:" + proxy.getLocalPort());
        Thread.ofVirtual().start(() -> relayOnce(proxy, let));
        return let;
    }

    /** Throws {@code error} in the SDK once, as it reads the next address {@code appToken} is sent to. */
    public void failNextReconnectWith(String appToken, Error error) throws ReflectiveOperationException {
        var due = new AtomicBoolean(true);
        sdkConfig(appToken).getHttpClientResponseHandlers().add(new HttpResponseListener() {
            @Override
            public void accept(State state) {
                // The SDK may ask auth.test for the token's team first.
                var opens = state.getResponse().request().url().encodedPath().endsWith("/apps.connections.open");
                if (opens && due.getAndSet(false)) throw error;
            }
        });
    }

    /** Lets the SDK look at its connection once. */
    public void look() {
        looks.release();
    }

    /** Waits until {@code count} looks have ended with the SDK still looking. */
    public void awaitLooksSurvived(int count) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(count, looksSurvived.get(), "looks the SDK went on after"));
    }

    /** Waits until the SDK has given the bot opened last up, so no {@link #look} makes it look again. */
    public void awaitLastLook() {
        AwaitFixture.await().untilAsserted(() -> assertEquals(Future.State.FAILED, looking.state(), "the SDK's looks"));
    }

    /** Waits until the bot opened last is closed and nothing one of its messages started is still under way. */
    public void awaitMessagesHandled() {
        AwaitFixture.await().untilAsserted(() -> assertTrue(messageThreads.isTerminated(), "a message is still handled"));
    }

    /** Waits until bots have connected {@code count} times since the start. */
    public void awaitConnected(int count) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(count, connected.get(), "connections made"));
    }

    /** Waits until {@code count} connections have been opened since the start, acknowledged or not. */
    public void awaitOpened(int count) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(count, opened.get(), "connections opened"));
    }

    /** Waits until {@code count} connections are open. */
    public void awaitOpen(int count) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(count, getConnections().size(), "connections open"));
    }

    /** Tells every bot that its connection is about to end, on which the SDK opens another at once. */
    public void askToReconnect() {
        broadcast("{\"type\":\"disconnect\",\"reason\":\"refresh_requested\"}");
    }

    /** Ends every connection from Slack's side. */
    public void drop() {
        getConnections().forEach(WebSocket::close);
        awaitOpen(0);
    }

    @Override
    public void close() throws InterruptedException {
        stop(1_000);
    }

    @Override
    public void onStart() {
        listening.countDown();
    }

    @Override
    public void onOpen(WebSocket bot, ClientHandshake handshake) {
        opened.incrementAndGet();
        bot.send(FRAME);
    }

    @Override
    public void onMessage(WebSocket bot, String acknowledgement) {
        connected.incrementAndGet();
    }

    @Override
    public void onClose(WebSocket bot, int code, String reason, boolean remote) {
        // getConnections() already says who is left.
    }

    @Override
    public void onError(WebSocket bot, Exception failure) {
        // A bot that goes away mid-write is what some tests are about.
    }

    private static SlackConfig sdkConfig(String appToken) throws ReflectiveOperationException {
        var sdk = SlackChannel.class.getDeclaredMethod("sdk", String.class);
        sdk.setAccessible(true);
        return ((Slack) sdk.invoke(null, appToken)).getConfig();
    }

    private void relayOnce(ServerSocket proxy, CountDownLatch let) {
        try (proxy; var bot = proxy.accept(); var server = new Socket("127.0.0.1", getPort())) {
            var connect = new BufferedReader(new InputStreamReader(bot.getInputStream(), StandardCharsets.US_ASCII));
            assertTrue(connect.lines().anyMatch(String::isEmpty), "no whole CONNECT request");
            let.await();
            bot.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            Thread.ofVirtual().start(() -> copy(bot, server));
            copy(server, bot);
        } catch (IOException | InterruptedException _) {
            // The test that waits for this connection fails.
        }
    }

    private static void copy(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException _) {
            // One side has closed.
        }
    }

    private void whenLet(Runnable look) {
        try {
            looks.acquire();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt(); // The bot was closed, which shuts its executor down.
            return;
        }
        look.run();
        looksSurvived.incrementAndGet();
    }

    private final class HeldLooks implements ExecutorServiceProvider {

        @Override
        public ExecutorService createThreadPoolExecutor(String name, int size) {
            return DaemonThreadExecutorServiceProvider.getInstance().createThreadPoolExecutor(name, size);
        }

        @Override
        public ScheduledExecutorService createThreadScheduledExecutor(String name) {
            if (!name.endsWith("session-monitor")) {
                var threads = DaemonThreadExecutorServiceProvider.getInstance().createThreadScheduledExecutor(name);
                messageThreads = threads;
                return threads;
            }
            return new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name(name).factory()) {
                @Override
                public ScheduledFuture<?> scheduleWithFixedDelay(Runnable look, long first, long between, TimeUnit unit) {
                    var all = super.scheduleWithFixedDelay(() -> whenLet(look), 0, 1, TimeUnit.MILLISECONDS);
                    looking = all;
                    return all;
                }
            };
        }
    }
}
