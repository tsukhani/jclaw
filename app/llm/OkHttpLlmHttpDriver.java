package llm;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import llm.LlmFailureClassifier.CallSite;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.sse.EventSource;
import okhttp3.sse.EventSourceListener;
import okhttp3.sse.EventSources;
import org.jspecify.annotations.Nullable;
import services.telemetry.OtelRuntime;
import utils.HttpFactories;
import utils.HttpKeys;
import utils.Strings;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * OkHttp 5.x-backed LLM transport. The only HTTP path for outbound LLM
 * traffic since JCLAW-187 deleted the JDK alternative; static utility
 * methods because the class has no per-instance state — clients are
 * sourced via {@link utils.HttpFactories#llmStreamingGuarded()}, which a
 * stream's caller resolves and passes in, and
 * {@link utils.HttpFactories#llmSingleShotGuarded()}.
 *
 * <p>The guarded tiers, not the plain ones (JCLAW-1229): a base URL screened
 * once at discovery can later resolve to 169.254.169.254, so every call is
 * screened. The relaxed provider guard permits loopback and RFC-1918, so
 * self-hosted Ollama and LM Studio are unaffected — see
 * {@code SsrfGuard.isBlockedForProvider}.
 *
 * <p>OkHttp does not issue an {@code Upgrade: h2c} on plain HTTP, so the
 * LM-Studio Express upgrade-event hang the previous JDK driver had to
 * dodge with the {@code forLlmProvider} routing rule is structurally
 * absent — JCLAW-187 deleted that helper as well.
 */
final class OkHttpLlmHttpDriver {

    private static final MediaType JSON = MediaType.get(HttpKeys.APPLICATION_JSON);

    /** Single-shot HTTP response. */
    record HttpReply(int statusCode, String body, @Nullable Long retryAfterSeconds) { }

    /**
     * The headers that authenticate one call, and the key among them that no error message may show: a provider error
     * body can echo the request (JCLAW-730), whichever header carried the key.
     */
    record Auth(Map<String, String> headers, String key) {
        static Auth bearer(String key) {
            return new Auth(Map.of(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + key), key);
        }

        void applyTo(Request.Builder builder) {
            headers.forEach(builder::header);
        }
    }

    private OkHttpLlmHttpDriver() { }

    /**
     * Single-shot POST. Returns the full response. Throws on transport failure
     * (connection refused, timeout, malformed URL); HTTP errors are reflected
     * as non-200 status codes in the result, not thrown.
     */
    static HttpReply send(URI uri, Auth auth, String jsonBody, Duration timeout,
                          @Nullable String channel) throws IOException {
        var builder = new Request.Builder()
                .url(uri.toString())
                .post(RequestBody.create(jsonBody, JSON));
        auth.applyTo(builder);
        if (channel != null) builder.tag(String.class, channel);
        var req = builder.build();
        var call = OtelRuntime.traced(HttpFactories.llmSingleShotGuarded()).newCall(req);
        // Per-call timeout via Call.timeout() — no per-call client allocation.
        call.timeout().timeout(timeout.toMillis(), TimeUnit.MILLISECONDS);
        try (var resp = call.execute()) {
            // OkHttp 5 Response.body() is non-null (an empty body yields ""), so no null guard.
            var body = resp.body().string();
            return new HttpReply(resp.code(), body, retryAfterOf(resp).orElse(null));
        }
    }

    /**
     * Streaming POST consuming {@code text/event-stream}. Yields each SSE
     * event's {@code data:} field value (already-stripped) to {@code onEvent},
     * except an error frame;
     * calls {@code onComplete} when the server closes the stream cleanly;
     * calls {@code onError} on transport failure, a non-200 HTTP status, an
     * error frame inside the stream ({@link #inBandError}), or an {@code Exception}
     * thrown by {@code onEvent} (OkHttp reports it through {@code onFailure}); the
     * last two end the stream.
     *
     * <p>The {@code [DONE]} sentinel is NOT filtered out here — LlmProvider's
     * OpenAI wire skips it before parsing.
     *
     * <p>Per-call timeout is intentionally absent: {@code client} is the streaming tier, whose
     * {@code callTimeout(0)} + 180s {@code readTimeout} (see {@link utils.HttpFactories#llmStreamingGuarded()})
     * is what every caller wants — bound individual stalls, not the
     * overall stream. The {@link okhttp3.Call#timeout()} per-call override
     * doesn't compose with EventSource the way it does with single-shot
     * {@code execute()}. The caller resolves {@code client} on its own thread: a
     * {@link utils.HttpFactories#runWith} binding made there does not reach this one.
     *
     * <p>{@code publishCancel} receives the abort for the in-flight call as soon as there is one
     * (JCLAW-1183). It is what lets a watcher on another thread release this one, which is
     * otherwise reachable only by interrupting it — barred here, because this thread's retry path
     * writes to H2 and the JDK closes a file database's channel on interrupt. Canceling surfaces
     * as {@code onFailure}, so the await below unwinds through the ordinary path.
     */
    @SuppressWarnings("java:S107") // the client, the SSE callback surface, the cancel handle, and the call's identity
    static void streamSse(OkHttpClient client, URI uri, Auth auth, String jsonBody, CallSite site,
                          Consumer<String> onEvent, Runnable onComplete, Consumer<Throwable> onError,
                          Consumer<Runnable> publishCancel, @Nullable String channel) {
        var builder = new Request.Builder()
                .url(uri.toString())
                .header(HttpKeys.ACCEPT, "text/event-stream")
                .post(RequestBody.create(jsonBody, JSON));
        auth.applyTo(builder);
        if (channel != null) builder.tag(String.class, channel);
        var req = builder.build();

        var done = new CountDownLatch(1);
        // Canceling after an error frame still ends in onFailure; this keeps that from reporting twice.
        var settled = new AtomicBoolean();
        var listener = new EventSourceListener() {
            @Override public void onEvent(EventSource es, @Nullable String id,
                                          @Nullable String type, String data) {
                if (settled.get()) return;
                var inBand = inBandError(data, auth, site);
                if (inBand == null) {
                    onEvent.accept(data);
                } else if (settled.compareAndSet(false, true)) {
                    try { onError.accept(inBand); }
                    finally {
                        es.cancel();
                        done.countDown();
                    }
                }
            }
            @Override public void onClosed(EventSource es) {
                try { if (settled.compareAndSet(false, true)) onComplete.run(); }
                finally { done.countDown(); }
            }
            @Override public void onFailure(EventSource es, @Nullable Throwable t,
                                            @Nullable Response resp) {
                try {
                    if (!settled.compareAndSet(false, true)) return;
                    if (resp != null && resp.code() != 200) {
                        var body = "";
                        try { body = resp.body().string(); }
                        catch (IOException _) { /* body already consumed or absent */ }
                        onError.accept(classify(resp.code(), body, retryAfterOf(resp).orElse(null), auth, site));
                    } else {
                        onError.accept(t != null ? reachingFailure(t, site)
                                : new LlmProvider.LlmException("SSE failed without cause"));
                    }
                } finally {
                    done.countDown();
                }
            }
        };

        var eventSource = EventSources.createFactory(OtelRuntime.traced(client))
                .newEventSource(req, listener);
        publishCancel.accept(eventSource::cancel);
        try {
            done.await();
        } catch (InterruptedException ie) {
            // Tell OkHttp to abort the in-flight call so the underlying
            // socket connection isn't held open until readTimeout fires.
            // Without this, a canceled chat (user clicks Stop, route
            // navigation, etc.) would leak its connection for up to 180s.
            eventSource.cancel();
            Thread.currentThread().interrupt();
            if (settled.compareAndSet(false, true)) onError.accept(ie);
        }
    }

    /**
     * Streaming POST consuming newline-delimited JSON (JCLAW-1158): Ollama's native
     * {@code /api/chat} answers one JSON object per line rather than SSE frames. Every non-blank
     * line but an error line reaches {@code onLine}; {@code onComplete} runs when the body ends cleanly;
     * {@code onError} on transport failure, a non-200 status, or an error line ({@link #inBandError}),
     * which ends the stream. The same {@code client} and the same
     * cancel contract as {@link #streamSse}: {@code publishCancel} gets the call's abort, which closes
     * the socket and unwinds the blocked read below as an {@link IOException}.
     */
    @SuppressWarnings("java:S107") // the client, the streaming callback surface, the cancel handle, and the call's identity
    static void streamNdjson(OkHttpClient client, URI uri, Auth auth, String jsonBody, CallSite site,
                             Consumer<String> onLine, Runnable onComplete, Consumer<Throwable> onError,
                             Consumer<Runnable> publishCancel, @Nullable String channel) {
        var builder = new Request.Builder()
                .url(uri.toString())
                .post(RequestBody.create(jsonBody, JSON));
        auth.applyTo(builder);
        if (channel != null) builder.tag(String.class, channel);
        var call = OtelRuntime.traced(client).newCall(builder.build());
        publishCancel.accept(call::cancel);
        try (var resp = call.execute()) {
            if (resp.code() != 200) {
                onError.accept(classify(resp.code(), resp.body().string(), retryAfterOf(resp).orElse(null), auth, site));
                return;
            }
            var source = resp.body().source();
            String line;
            while ((line = source.readUtf8Line()) != null) {
                if (line.isBlank()) continue;
                var inBand = inBandError(line, auth, site);
                if (inBand != null) {
                    onError.accept(inBand);
                    return;
                }
                onLine.accept(line);
            }
            onComplete.run();
        } catch (IOException | RuntimeException e) {
            onError.accept(reachingFailure(e, site));
        }
    }

    /**
     * A provider that could not be reached fails as the sync path reports it, naming the provider as a non-200 answer's
     * failure does, rather than as a bare I/O error that names none; any other failure passes as it came.
     */
    private static Throwable reachingFailure(Throwable t, CallSite site) {
        return t instanceof IOException io && LlmProvider.LlmException.Transport.isUnreachable(io)
                ? LlmProvider.LlmException.Transport.calling(site, io)
                : t;
    }

    /**
     * Classify a non-200 streaming status the way {@code LlmProvider.attemptRequest} classifies a
     * single-shot one (JCLAW-1166), so a caller can tell a provider fault from a request of
     * ours, and attach the remedy it needs (JCLAW-1134).
     */
    private static LlmProvider.LlmException classify(int status, String body, @Nullable Long retryAfterSeconds,
                                                     Auth auth, CallSite site) {
        return failureOf(status, "HTTP %d: ".formatted(status), body, retryAfterSeconds, auth, site);
    }

    /**
     * The error a provider reported inside a 200 stream, or null when {@code payload} is not one: an
     * object whose top-level {@code error} member is an object or a string. Ollama ends a failed
     * generation with such an NDJSON line, and an OpenAI-compatible server such as llama.cpp with such
     * an SSE frame, after the status has gone out. Its own numeric {@code code} stands in for the
     * status when it is an HTTP error code, else 500, so a crash mid-reply fails as a 5xx would.
     */
    private static LlmProvider.@Nullable LlmException inBandError(String payload, Auth auth, CallSite site) {
        // Every token chunk passes through here: parse again only a payload that names "error".
        if (!payload.contains("\"error\"")) return null;
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(payload);
        } catch (RuntimeException _) {
            return null; // malformed: the wire skips it
        }
        if (!parsed.isJsonObject()) return null;
        var error = parsed.getAsJsonObject().get("error");
        if (error == null || !(error.isJsonObject() || error.isJsonPrimitive() && error.getAsJsonPrimitive().isString())) {
            return null;
        }
        return failureOf(statusOf(error), "Stream error: ", payload, null, auth, site);
    }

    private static int statusOf(JsonElement error) {
        if (error.isJsonObject() && error.getAsJsonObject().get("code") instanceof JsonPrimitive code
                && code.isNumber()) {
            var status = code.getAsInt();
            if (status >= 400 && status <= 599) return status;
        }
        return 500;
    }

    /**
     * The remedy is read off the raw body and the message off the sanitized one — redaction
     * and the length cap can land mid-code, and only the sanitized copy may be surfaced. The
     * message keeps the body text: {@code ToolCapabilityMemo} matches on it.
     */
    private static LlmProvider.LlmException failureOf(int status, String messagePrefix, String body,
                                                      @Nullable Long retryAfterSeconds, Auth auth, CallSite site) {
        var failure = site.classifying(status, body, retryAfterSeconds);
        ReportedWindows.learn(failure);
        var sanitized = sanitizeErrorBody(body, auth);
        var message = messagePrefix + sanitized;
        if (status == 429 || failure.remedy().clearsWithTime()) {
            return new LlmProvider.LlmException.RateLimited(message, null, failure);
        }
        if (status >= 500) return new LlmProvider.LlmException.ServerError(message, null, failure);
        if (status >= 400) return new LlmProvider.LlmException.ClientError(message, failure, status, sanitized);
        return new LlmProvider.LlmException(message, null, failure);
    }

    /**
     * JCLAW-730: scrub the key and cap the length of a provider's error body, a non-200 answer's or one inside a stream,
     * before it enters an {@link LlmProvider.LlmException} message (which flows into event logs and the UI): a provider
     * that echoes the request could otherwise surface the raw key, and an oversized body would flood the logs.
     */
    private static String sanitizeErrorBody(String body, Auth auth) {
        return Strings.redactAndTruncate(body, auth.key().isEmpty() ? null : auth.key());
    }

    private static Optional<Long> retryAfterOf(Response resp) {
        return Optional.ofNullable(resp.header("Retry-After")).flatMap(OkHttpLlmHttpDriver::parseRetryAfter);
    }

    private static Optional<Long> parseRetryAfter(String value) {
        try { return Optional.of(Long.parseLong(value)).filter(seconds -> seconds >= 0); }
        catch (NumberFormatException _) { return Optional.empty(); }
    }

}
