import okhttp3.OkHttpClient;
import utils.HttpFactories;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * A streamed LLM call whose attempt times out in milliseconds rather than at the streaming tier's 180 s. A streamed
 * call resolves its client on the calling thread (JF-705), so {@link HttpFactories#callWith} with this transport around
 * the call reaches its request.
 */
public final class ReadTimeoutFixture {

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
}
