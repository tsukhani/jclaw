package services;

import com.google.gson.JsonParser;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import utils.HttpFactories;
import utils.HttpKeys;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;

public final class LocalProviderProbeSupport {

    /** Boot probes don't need the LLM single-shot's 180s default — 7s is plenty. */
    private static final long PROBE_TIMEOUT_SECONDS = 7;

    public record Result(boolean available, int modelCount, @Nullable String reason, boolean connectionRefused) { }

    private LocalProviderProbeSupport() {}

    /**
     * Probe a local LLM provider's {@code /models} endpoint. Every probe shares one client with
     * no HTTP-version pin (JCLAW-186): OkHttp does not attempt h2c upgrade on plain HTTP, so the
     * LM Studio Express/Node upgrade-event hang the JDK driver had to dodge is structurally absent.
     */
    public static Result probeModels(String baseUrl, String notRunningLabel) {
        return probeModels(baseUrl, notRunningLabel, null);
    }

    /**
     * {@link #probeModels(String, String)} sending {@code apiKey}, when there is one, as the Bearer token the provider's
     * LLM calls carry: a server started with an API key answers {@code /models} 401 without it. The key goes only to
     * {@code baseUrl}, and no reason quotes it.
     */
    public static Result probeModels(String baseUrl, String notRunningLabel, @Nullable String apiKey) {
        var builder = new Request.Builder()
                .url(baseUrl + "/models")
                .get();
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + apiKey.strip());
        }
        var req = builder.build();
        var call = HttpFactories.llmSingleShot().newCall(req);
        call.timeout().timeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try (var resp = call.execute()) {
            if (resp.code() != 200) {
                return new Result(false, 0,
                        "GET %s/models returned HTTP %d".formatted(baseUrl, resp.code()),
                        false);
            }
            var bodyStr = resp.body().string();
            var json = JsonParser.parseString(bodyStr).getAsJsonObject();
            var data = json.has("data") ? json.getAsJsonArray("data") : null;
            return new Result(true, data == null ? 0 : data.size(), null, false);
        } catch (ConnectException | SocketTimeoutException _) {
            // Connect timeout vs read timeout — OkHttp surfaces both as
            // SocketTimeoutException. Connect timeout still means the
            // provider isn't running on that port; read timeout means the
            // server accepted the connection but didn't respond in time.
            // The connectionRefused-style hint is most useful for the
            // "not running" case, so default to that classification.
            return new Result(false, 0,
                    "%s not reachable (%s not running)".formatted(baseUrl, notRunningLabel),
                    true);
        } catch (IOException e) {
            return new Result(false, 0,
                    "%s probe failed: %s".formatted(baseUrl, e.getMessage()),
                    false);
        } catch (RuntimeException e) {
            // JCLAW-808: 200 with a body that isn't the expected {"data":[...]}
            // shape — malformed JSON (JsonSyntaxException), a non-object root
            // (IllegalStateException), or a wrong-typed "data" member
            // (ClassCastException from getAsJsonArray). OkHttp got a response, so
            // the port is reachable (connectionRefused stays false), but the
            // payload is unusable. Catch RuntimeException broadly so no unchecked
            // parse surprise escapes the probe.
            return new Result(false, 0,
                    "%s/models returned an unusable body: %s".formatted(baseUrl, e.getMessage()),
                    false);
        }
    }
}
