import okhttp3.OkHttpClient;
import utils.HttpFactories;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A streamed LLM call whose attempt times out in milliseconds rather than at the streaming tier's 180 s. A streamed
 * call resolves its client on the calling thread (JF-705), so {@link HttpFactories#callWith} with this transport around
 * the call reaches its request.
 */
public final class ReadTimeoutFixture {

    /**
     * A local stub's answer comes well inside this under any load, and an attempt a regression adds past the ones
     * meant to time out waits this long rather than the tier's 180 s on a stalled or empty stub.
     */
    private static final Duration LATER_READ_TIMEOUT = Duration.ofSeconds(30);

    /**
     * Names a request's place among those sent to its port, counted from 0. A stub picks its reply by it, not by the
     * order requests reach it: one that timed out can be read after its retry, which would then get its stalled reply.
     */
    public static final String ATTEMPT_HEADER = "X-Test-Attempt";

    /** Which requests to a port meet a stalled reply, counting that port's requests from 0. */
    @FunctionalInterface
    public interface Stalls {
        boolean at(int port, int attempt);
    }

    private ReadTimeoutFixture() {}

    /** {@link #readsTimingOutWhere} with the first {@code timingOut} requests to each of {@code ports} stalled. */
    public static OkHttpClient firstReadsTimingOutFrom(int timingOut, Runnable onAttempt, int... ports) {
        return readsTimingOutWhere((_, attempt) -> attempt < timingOut, onAttempt, ports);
    }

    /**
     * The streaming tier with each request to one of {@code ports} that {@code stalls} names timing out as soon as it
     * waits for a reply, and every other request to one of them after {@link #LATER_READ_TIMEOUT}. {@code onAttempt}
     * runs for each, and each carries its {@link #ATTEMPT_HEADER}; requests to other ports keep the tier's timeout. The
     * timeout is still OkHttp's own: the request is written before the read waits, so the server records it, and the
     * call fails as it would after the tier's 180 s.
     */
    public static OkHttpClient readsTimingOutWhere(Stalls stalls, Runnable onAttempt, int... ports) {
        var seen = new ConcurrentHashMap<Integer, AtomicInteger>();
        return HttpFactories.llmStreamingGuarded().newBuilder().addInterceptor(chain -> {
            int port = chain.request().url().port();
            if (Arrays.stream(ports).noneMatch(p -> p == port)) return chain.proceed(chain.request());
            onAttempt.run();
            int attempt = seen.computeIfAbsent(port, _ -> new AtomicInteger()).getAndIncrement();
            var timeout = stalls.at(port, attempt) ? Duration.ofMillis(1) : LATER_READ_TIMEOUT;
            return chain.withReadTimeout((int) timeout.toMillis(), TimeUnit.MILLISECONDS).proceed(chain.request()
                    .newBuilder().header(ATTEMPT_HEADER, Integer.toString(attempt)).build());
        }).build();
    }
}
