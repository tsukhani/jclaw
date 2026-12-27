import com.google.errorprone.annotations.MustBeClosed;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.OllamaProvider;
import llm.OpenAiProvider;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.test.UnitTest;
import services.ConfigService;
import services.LatencyMetricRecorder;
import services.LoadTestFailures;
import services.LoadTestHarness;
import services.LoadTestRunner;
import services.OperatorAlerts;
import services.Tx;
import utils.ChannelErrorTemplates;
import utils.CircuitBreakers;
import utils.HttpFactories;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A load test whose provider cannot be reached (JF-1453): its connection is refused, its connect times out, or its host
 * has no address. What the server records for each turn is the failure a real read stream ends on, on either wire, so
 * the run reports the provider and why it could not be reached, as it reports a provider's HTTP error (JF-1450), and
 * the operator's chat error names the provider too. Only the chat routes are faked; LoadtestFailingProviderTest drives a
 * refused connection through the real ones.
 */
class LoadtestUnreachableProviderTest extends UnitTest {

    private static final String MODEL = "jf1453-model";
    /** Short, so a connect or read that is never answered fails within the test rather than after the tier's 10 s. */
    private static final Duration TIMEOUT = Duration.ofMillis(250);

    private String provider;
    private @Nullable FakeChatRoutes routes;

    @BeforeEach
    void setUp() {
        provider = "jf1453-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void tearDown() {
        Tx.run(() -> ConfigService.delete("provider." + provider + OllamaProvider.USE_NATIVE_API_SUFFIX));
        var breaker = LlmResilience.breakerName(provider);
        CircuitBreakers.remove(breaker);
        OperatorAlerts.onBreakerForgotten(breaker);
        LoadTestHarness.stop();
        LoadTestRunner.cleanupConversations();
        LatencyMetricRecorder.clear();
        if (routes != null) routes.closeAll();
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void aRefusedConnectionIsReportedAsNotReachedNamingTheProvider(Wire wire) throws Exception {
        var closedPort = closedPort();

        var failure = readStreamFailure(wire, "http://127.0.0.1:" + closedPort, shortTimeouts());

        assertEquals(provider + " could not be reached: Failed to connect to /127.0.0.1:" + closedPort + ": "
                + refusalAt(closedPort), reported(failure));
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void aConnectThatTimesOutIsReportedAsNotReachedNamingTheProvider(Wire wire) throws Exception {
        try (var unanswered = FullBacklog.open()) {
            var failure = readStreamFailure(wire, "http://127.0.0.1:" + unanswered.port(), shortTimeouts());

            assertEquals(provider + " could not be reached: Connect timed out", reported(failure));
        }
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void aHostWithNoAddressIsReportedAsNotReachedNamingTheProvider(Wire wire) throws Exception {
        Dns noAddress = host -> {
            throw new UnknownHostException(host);
        };
        var client = shortTimeouts().newBuilder().dns(noAddress).build();

        var failure = readStreamFailure(wire, "http://jf1453-nowhere.invalid", client);

        assertEquals(provider + " could not be reached: jf1453-nowhere.invalid", reported(failure));
    }

    /** Not the template for a failure inside JClaw, which a bare I/O error got: the call to the provider failed. */
    @ParameterizedTest
    @EnumSource(Wire.class)
    void theOperatorsChatErrorForAProviderThatCannotBeReachedNamesIt(Wire wire) throws Exception {
        var closedPort = closedPort();

        var template = ChannelErrorTemplates.forTurnFailure(
                readStreamFailure(wire, "http://127.0.0.1:" + closedPort, shortTimeouts()));

        assertEquals("llm_call_failed", template.code());
        assertEquals("The call to " + provider + " for model " + MODEL + " failed.", template.whatBroke());
    }

    /** The other side of the line: a provider that took the connection and then never answered was reached. */
    @ParameterizedTest
    @EnumSource(Wire.class)
    void aReadThatTimesOutAfterTheConnectIsNotReportedAsNotReached(Wire wire) throws Exception {
        // Never accepted, but the handshake completes and the request is sent: only its reply never comes.
        try (var silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            var failure = readStreamFailure(wire, "http://127.0.0.1:" + silent.getLocalPort(), shortTimeouts());

            // OkHttp puts an HTTP/1.1 read timeout on the socket (the JDK's "Read timed out") and on Okio's source
            // ("timeout") alike, so whichever fires first names it, as in JavaRuntimeServiceTest's stall case (JF-595).
            var reported = reported(failure);
            assertTrue(Set.of("the turn failed: SocketTimeoutException: timeout",
                    "the turn failed: SocketTimeoutException: Read timed out").contains(reported), reported);
        }
    }

    /** The streaming tier with a short connect and read timeout. */
    private static OkHttpClient shortTimeouts() {
        return HttpFactories.llmStreamingGuarded().newBuilder().connectTimeout(TIMEOUT).readTimeout(TIMEOUT).build();
    }

    /** What a read stream to {@code baseUrl} on {@code wire}, through {@code client}, ended on. */
    private Exception readStreamFailure(Wire wire, String baseUrl, OkHttpClient client) throws InterruptedException {
        var models = List.of(new ModelInfo(MODEL, "JF-1453", 100000, 4096, false));
        var target = wire.provider(provider, baseUrl, models);
        // The stream resolves its client on this thread, so the binding reaches its request.
        var stream = HttpFactories.callWith(client, () -> target.chatStreamAccumulate(MODEL,
                List.of(ChatMessage.user("Why is the sky blue?")), null, _ -> { }, _ -> { },
                null, null, "web"));
        stream.awaitCompletion();
        var error = stream.error();
        assertNotNull(error, "the stream must fail: nothing answers at " + baseUrl);
        return error;
    }

    /**
     * The first failure a run of one turn reports, its server having ended each turn on {@code failure}, as
     * {@code agents.TurnBroadcast} records it before the error frame goes out.
     */
    private String reported(Throwable failure) {
        routes = new FakeChatRoutes((conversation, _) -> {
            LoadTestFailures.record(conversation, failure);
            return FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.ERROR);
        });
        var req = new LoadTestRunner.Request(1, 1, false, new LoadTestHarness.Scenario(1, 200, 5),
                true, false, "loadtest-unreachable-canned", "m", null, List.of(), null, LoadTestRunner.Path.STREAM);
        var run = HttpFactories.callWith(routes.client(), () -> {
            try {
                return LoadTestRunner.run(req);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals(1, run.errorCount(), run::toString);
        assertEquals("the warmup turn", run.firstFailureIn());
        assertEquals(0, run.breakerRefusedCount(), run::toString);
        return run.firstFailure();
    }

    /** A loopback port nothing listens on: it was bound, then let go. */
    static int closedPort() throws IOException {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    /** What the JDK says when a timed connect to {@code port} is refused, as OkHttp's is: the wording is the platform's. */
    static String refusalAt(int port) {
        var refused = assertThrows(ConnectException.class, () -> {
            try (var probe = new Socket()) {
                probe.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 10_000);
            }
        });
        return refused.getMessage();
    }

    /** The wire a provider's read stream takes. */
    enum Wire {
        OPENAI_SSE {
            @Override
            LlmProvider provider(String name, String baseUrl, List<ModelInfo> models) {
                return new OpenAiProvider(new ProviderConfig(name, baseUrl, "sk-test", models));
            }
        },
        OLLAMA_NATIVE {
            @Override
            LlmProvider provider(String name, String baseUrl, List<ModelInfo> models) {
                Tx.run(() -> ConfigService.set("provider." + name + OllamaProvider.USE_NATIVE_API_SUFFIX, "true"));
                return new OllamaProvider(new ProviderConfig(name, baseUrl + "/v1", "ollama-key", models));
            }
        };

        abstract LlmProvider provider(String name, String baseUrl, List<ModelInfo> models);
    }

    /**
     * A listening socket whose accept queue is full, so the kernel drops a further connect's SYN and the connect times
     * out. The queue's length is the platform's (one connection on macOS for a backlog of 1, two on Linux), so it is
     * filled until a connect goes unanswered.
     */
    private static final class FullBacklog implements AutoCloseable {
        private final ServerSocket server;
        private final List<Socket> queued = new ArrayList<>();

        private FullBacklog(ServerSocket server) {
            this.server = server;
        }

        @MustBeClosed
        static FullBacklog open() throws IOException {
            var backlog = new FullBacklog(new ServerSocket(0, 1, InetAddress.getLoopbackAddress()));
            try {
                for (int i = 0; i < 16; i++) {
                    var socket = new Socket();
                    try {
                        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), backlog.port()),
                                (int) TIMEOUT.toMillis());
                        backlog.queued.add(socket);
                    } catch (SocketTimeoutException _) {
                        socket.close();
                        return backlog;
                    }
                }
                throw new IllegalStateException("test precondition: the accept queue never filled");
            } catch (IOException | RuntimeException e) {
                backlog.close();
                throw e;
            }
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            for (var socket : queued) socket.close();
            server.close();
        }
    }
}
