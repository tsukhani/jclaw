import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import services.ConfigService;
import services.Tx;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A loopback chat-completions server, registered as a provider of its own (JF-202), that a functional test can hold:
 * a call waits wherever its responder calls {@link #awaitRelease} until the test calls {@link #release}. The request
 * runs on Play's thread, where an {@code HttpFactories} binding does not reach, so the port is real. {@link #close}
 * unregisters the provider and drops its breaker.
 */
public final class HeldModel implements AutoCloseable {

    /** The model every agent on this provider names; {@link #OTHER_MODEL} is there to be picked instead. */
    public static final String MODEL = "turn-model";
    public static final String OTHER_MODEL = "other-model";
    /** A model to pick that thinks, at {@code low} or {@code high} until {@link #thinkingAt}; the other two do not. */
    public static final String THINKING_MODEL = "thinking-model";
    public static final String REPLY = "It is now.";
    private static final int DEFAULT_WINDOW = 100_000;

    /** What {@link #listing} can list {@link #MODEL} as taking. */
    public enum Capability {
        VISION("supportsVision"), AUDIO("supportsAudio"), VIDEO("supportsVideo");

        private final String field;

        Capability(String field) {
            this.field = field;
        }
    }

    /** How one call is answered; it may hold on {@link #awaitRelease} wherever the test needs it to. */
    public interface Responder {
        void respond(HeldModel model, HttpExchange exchange, JsonObject request) throws Exception;
    }

    public final String provider = "held-" + UUID.randomUUID().toString().substring(0, 8);
    public final AtomicInteger calls = new AtomicInteger();
    /** Counted down when the first call arrives. */
    public final CountDownLatch called = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final HttpServer server;
    private final String pricing;
    private volatile List<String> thinkingLevels = List.of("low", "high");
    // Two turns may call at once, and a held call must not hold the other.
    private final ExecutorService handlers = Executors.newCachedThreadPool();

    /** Each call waits for {@link #release}, then answers {@link #REPLY}. */
    public static HeldModel held() throws IOException {
        return new HeldModel((model, exchange, request) -> {
            model.awaitRelease();
            LlmReplyFixture.send(exchange, replyCompletion());
        });
    }

    /** Each call answers {@link #REPLY} at once. */
    public static HeldModel answering() throws IOException {
        return replying(_ -> replyCompletion());
    }

    /** Each call answers {@link #REPLY} once {@code onCall} has run on the call's thread. */
    public static HeldModel answering(Runnable onCall) throws IOException {
        return new HeldModel((model, exchange, request) -> {
            onCall.run();
            LlmReplyFixture.send(exchange, replyCompletion());
        });
    }

    /** Each call answers at once with the completion JSON {@code completion} makes of its request. */
    public static HeldModel replying(Function<JsonObject, String> completion) throws IOException {
        return new HeldModel((model, exchange, request) -> LlmReplyFixture.send(exchange, completion.apply(request)));
    }

    /** As {@link #HeldModel(Responder)}, with every model priced at these USD per million prompt and completion tokens. */
    public static HeldModel priced(double promptPrice, double completionPrice, Responder responder) throws IOException {
        return new HeldModel(responder, ",\"promptPrice\":%s,\"completionPrice\":%s".formatted(promptPrice, completionPrice));
    }

    public HeldModel(Responder responder) throws IOException {
        this(responder, "");
    }

    private HeldModel(Responder responder, String pricing) throws IOException {
        this.pricing = pricing;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(handlers);
        server.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            called.countDown();
            try {
                var request = JsonParser.parseString(
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                responder.respond(this, exchange, request);
            } catch (Exception _) {
                exchange.close();
            }
        });
        server.start();
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models", models(DEFAULT_WINDOW, Set.of()));
            return null;
        });
        try {
            refreshUntil(() -> ProviderRegistry.get(provider) != null,
                    "test precondition: the held provider never registered");
        } catch (RuntimeException | AssertionError e) {
            close();
            throw e;
        }
    }

    /** {@link #listing(int, Capability...)} with {@link #MODEL}'s window as the constructor lists it. */
    public void listing(Capability... capabilities) {
        listing(DEFAULT_WINDOW, capabilities);
    }

    /**
     * Lists {@link #MODEL} with a window of {@code contextWindow} tokens and these capabilities, the other models as
     * the constructor lists them, and returns once the provider registry serves that listing.
     */
    public void listing(int contextWindow, Capability... capabilities) {
        var takes = Set.of(capabilities);
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".models", models(contextWindow, takes));
            return null;
        });
        refreshUntil(() -> ModelRouter.findModel(provider, MODEL).filter(m -> m.contextWindow() == contextWindow
                && m.supportsVision() == takes.contains(Capability.VISION)
                && m.supportsAudio() == takes.contains(Capability.AUDIO)
                && m.supportsVideo() == takes.contains(Capability.VIDEO)).isPresent(),
                "test precondition: the provider lists " + MODEL + " with " + takes);
    }

    /**
     * Lists {@link #THINKING_MODEL} as thinking at {@code levels}, the other models as the constructor lists them, and
     * returns once the provider registry serves that listing.
     */
    public void thinkingAt(String... levels) {
        thinkingLevels = List.of(levels);
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".models", models(DEFAULT_WINDOW, Set.of()));
            return null;
        });
        refreshUntil(() -> ModelRouter.findModel(provider, THINKING_MODEL)
                .filter(m -> m.effectiveThinkingLevels().equals(thinkingLevels)).isPresent(),
                "test precondition: the provider lists " + THINKING_MODEL + " as thinking at " + thinkingLevels);
    }

    private String models(int contextWindow, Set<Capability> capabilities) {
        var fields = new StringBuilder();
        for (var capability : capabilities) fields.append(",\"").append(capability.field).append("\":true");
        return "[{\"id\":\"" + MODEL + "\",\"name\":\"Turn\",\"contextWindow\":" + contextWindow
                + ",\"maxTokens\":4096" + fields + pricing + "},{\"id\":\"" + OTHER_MODEL
                + "\",\"name\":\"Other\",\"contextWindow\":100000,\"maxTokens\":4096" + pricing
                + "},{\"id\":\"" + THINKING_MODEL + "\",\"name\":\"Thinker\",\"contextWindow\":100000,"
                + "\"maxTokens\":4096,\"supportsThinking\":true,\"thinkingLevels\":[\""
                + String.join("\",\"", thinkingLevels) + "\"]" + pricing + "}]";
    }

    /** Refreshes the registry until {@code ready} holds, failing with {@code unmet} if it never does. */
    private static void refreshUntil(BooleanSupplier ready, String unmet) {
        // refresh() returns at once while another thread's refresh runs, and that one may predate the write.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertTrue(ready.getAsBoolean(), unmet);
        });
    }

    /** {@link #REPLY} as a completion. */
    public static String replyCompletion() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"It is now."},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""";
    }

    /** Let every held call, and every later one, through. */
    public void release() {
        release.countDown();
    }

    /** For a responder: wait until the test calls {@link #release}, 30 s at most. */
    public void awaitRelease() throws InterruptedException {
        release.await(30, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        release.countDown();
        server.stop(0);
        handlers.shutdown();
        Tx.run(() -> {
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            return null;
        });
        ProviderRegistry.refresh();
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
    }
}
