import okhttp3.OkHttpClient;
import utils.HttpFactories;

import java.time.Duration;
import java.util.Arrays;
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
    private static final Duration LATER_READ_TIMEOUT = Duration.ofSeconds(5);

    private ReadTimeoutFixture() {}

    /**
     * The streaming tier with each read from one of {@code ports} timing out after {@code timeout}, {@code onAttempt}
     * run for each request to one; requests to other ports keep the tier's timeout.
     */
    public static OkHttpClient readsTimingOutFrom(Duration timeout, Runnable onAttempt, int... ports) {
        return HttpFactories.llmStreamingGuarded().newBuilder().addInterceptor(chain -> {
            int port = chain.request().url().port();
            if (Arrays.stream(ports).noneMatch(p -> p == port)) return chain.proceed(chain.request());
            onAttempt.run();
            return chain.withReadTimeout((int) timeout.toMillis(), TimeUnit.MILLISECONDS).proceed(chain.request());
        }).build();
    }

    /**
     * The streaming tier with the first {@code timingOut} requests to one of {@code ports} timing out as soon as they
     * wait for a reply, and later ones after {@link #LATER_READ_TIMEOUT}, {@code onAttempt} run for each request to
     * one; requests to other ports keep the tier's timeout. The timeout is still OkHttp's own: the request is written
     * before the read waits, so the server records it, and the call fails as it would after the tier's 180 s.
     */
    public static OkHttpClient firstReadsTimingOutFrom(int timingOut, Runnable onAttempt, int... ports) {
        var seen = new AtomicInteger();
        return HttpFactories.llmStreamingGuarded().newBuilder().addInterceptor(chain -> {
            int port = chain.request().url().port();
            if (Arrays.stream(ports).noneMatch(p -> p == port)) return chain.proceed(chain.request());
            onAttempt.run();
            var timeout = seen.incrementAndGet() > timingOut ? LATER_READ_TIMEOUT : Duration.ofMillis(1);
            return chain.withReadTimeout((int) timeout.toMillis(), TimeUnit.MILLISECONDS).proceed(chain.request());
        }).build();
    }
}
