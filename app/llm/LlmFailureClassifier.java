package llm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.jspecify.annotations.Nullable;
import utils.LlmErrorTemplates.Failure;
import utils.LlmErrorTemplates.Remedy;

import java.util.List;
import java.util.Locale;

/**
 * Which remedy a provider's rejection needs (JCLAW-1134).
 *
 * <p>The {@code LlmException} subclasses partition by fault location, which is what the circuit
 * breaker reads; this partitions the same failures by what an operator has to do about them. The
 * two are orthogonal on purpose — an invalid key, an exhausted balance, an unserved model and an
 * overlong prompt are all one {@code ClientError}, and nothing here changes that.
 *
 * <p>Detection reads the <em>raw</em> body, never the sanitized one: redaction and the 500-char
 * cap can land mid-code. No text read here is ever interpolated into a message — only the
 * {@link Remedy} escapes, and the window a context overflow reports as a parsed int — so the
 * sanitized copy remains the only body text an operator sees.
 */
public final class LlmFailureClassifier {

    private LlmFailureClassifier() {}

    /**
     * Error codes on a 429 that mean the balance is gone rather than the rate being too high
     * (JCLAW-929). Waiting never clears these, so retrying only burns the remaining attempts and
     * hammers the provider — one exhausted-balance backfill of 616 rows spent four attempts
     * each, about 11 seconds per row, embedding none.
     *
     * <p>Matched against the error {@code code}/{@code type} field, never free text: OpenAI
     * separates {@code rate_limit_exceeded} from {@code insufficient_quota} by code alone, and
     * its rate-limit copy has itself used the word "quota". Misreading a transient limit as
     * permanent turns a recoverable call into a hard failure, so this list stays narrow and
     * additions need the same evidence.
     */
    private static final List<String> QUOTA_CODES =
            List.of("insufficient_quota", "credit_balance_exhausted");

    /**
     * Where OpenRouter's 402 says the refusal came from when the credit is there but held by requests still running or
     * just finished: the one 402 it documents a {@code Retry-After} for (JF-1752).
     */
    private static final String IN_FLIGHT_LIMIT_SOURCE = "openrouter_in_flight_budget";

    private static final List<String> AUTH_CODES = List.of("invalid_api_key", "authentication_error",
            "invalid_authentication", "invalid_request_authentication", "unauthorized");

    private static final List<String> MODEL_CODES =
            List.of("model_not_found", "model_not_available", "invalid_model", "unknown_model");

    private static final List<String> CONTEXT_CODES =
            List.of("context_length_exceeded", "context_window_exceeded", "prompt_too_long", "exceed_context_size_error");

    /**
     * Free-text fallbacks, consulted only for a 4xx and only after the code position has had its
     * say. Plenty of OpenAI-compatible servers send no {@code code} at all — Ollama answers a
     * missing model with a bare {@code {"error":"model 'x' not found, try pulling it first"}} —
     * so a code-only rule would leave the two commonest local failures unclassified.
     *
     * <p>Narrower than they look: inside a rejection body "context window" and "model not found"
     * say what they mean. The ambiguous word is "quota", which is why quota detection above stays
     * on the code position and has no phrase list at all.
     */
    private static final List<String> CONTEXT_PHRASES = List.of("maximum context length",
            "context length exceeded", "context window", "prompt is too long", "too many tokens",
            "reduce the length of the messages", "exceeds the available context size");

    private static final List<String> MODEL_PHRASES = List.of("model not found", "no such model",
            "unknown model", "invalid model", "model does not exist", "is not a valid model",
            "try pulling it first");

    /**
     * A model the provider has retired (JF-430). Ollama Cloud answers a 410 that names no model
     * position or code, {@code {"error":"minimax-m2.7 was retired on November 9, 2026. Try
     * glm-5.3-flash:cloud."}}. Only models are said to be retired, so these count on any 4xx;
     * "deprecated" is said of request parameters as well, so it counts only on a 410 Gone.
     */
    private static final List<String> RETIRED_PHRASES = List.of("was retired", "has been retired",
            "is retired");

    private static final List<String> DEPRECATED_PHRASES = List.of("deprecated");

    /**
     * The remedy for a non-200 answer.
     *
     * <p>A 429 is settled before anything else and yields only {@link Remedy#QUOTA_EXHAUSTED} or
     * {@link Remedy#RATE_LIMITED}: the retry loop keys off exactly that distinction, so widening
     * it here would change which calls get retried. A 402 is an empty account unless its body says
     * it is {@link Remedy#IN_FLIGHT_BUDGET}, which is retried as a rate limit is.
     *
     * @param body the provider's raw response body; may be null, empty, or not JSON
     */
    public static Remedy classify(int status, @Nullable String body) {
        var signals = Signals.from(body);
        if (status == 429) {
            return signals.hasCode(QUOTA_CODES) ? Remedy.QUOTA_EXHAUSTED : Remedy.RATE_LIMITED;
        }
        if (status == 402 && IN_FLIGHT_LIMIT_SOURCE.equals(Signals.limitSource(body))) return Remedy.IN_FLIGHT_BUDGET;
        if (signals.hasCode(QUOTA_CODES) || status == 402) return Remedy.QUOTA_EXHAUSTED;
        if (signals.hasCode(AUTH_CODES) || status == 401) return Remedy.INVALID_KEY;
        if (signals.hasCode(CONTEXT_CODES)) return Remedy.CONTEXT_WINDOW_EXCEEDED;
        if (signals.hasCode(MODEL_CODES)) return Remedy.MODEL_NOT_FOUND;
        if (status >= 400 && status < 500) {
            if (signals.mentions(CONTEXT_PHRASES)) return Remedy.CONTEXT_WINDOW_EXCEEDED;
            if (signals.mentions(MODEL_PHRASES) || signals.mentions(RETIRED_PHRASES)) return Remedy.MODEL_NOT_FOUND;
            if (status == 410 && signals.mentions(DEPRECATED_PHRASES)) return Remedy.MODEL_NOT_FOUND;
        }
        return Remedy.UNCLASSIFIED;
    }

    /**
     * The provider and model of one in-flight call, so its failure can name what actually failed.
     * Built from the request being sent rather than from the agent's configuration — an unpinned
     * task inherits its agent's current model, and a failover moves the call to a different
     * provider altogether.
     *
     * @param contextWindow the model's window from this provider's catalog, or null when the
     *                      model is not listed there
     */
    public record CallSite(String provider, @Nullable String model,
                           @Nullable Integer contextWindow) {

        public Failure failure(Remedy remedy, @Nullable Long retryAfterSeconds) {
            return new Failure(remedy, provider, model, retryAfterSeconds, contextWindow);
        }

        /**
         * The failure for a non-200 answer, classified from its raw body. A context overflow carries, beside the
         * catalog's window, the window and the prompt size the body reports in llama.cpp's {@code n_ctx} and
         * {@code n_prompt_tokens}: the prompt size only beside the window.
         */
        public Failure classifying(int status, @Nullable String body) {
            return classifying(status, body, null);
        }

        /** {@link #classifying(int, String)}, a refusal that clears with time carrying the wait the answer asked for. */
        public Failure classifying(int status, @Nullable String body, @Nullable Long retryAfterSeconds) {
            var remedy = classify(status, body);
            if (remedy.clearsWithTime()) return failure(remedy, retryAfterSeconds);
            if (remedy != Remedy.CONTEXT_WINDOW_EXCEEDED || body == null) return failure(remedy, null);
            var error = Signals.errorObject(body);
            var window = error != null ? Signals.positiveInt(error, "n_ctx") : null;
            if (error == null || window == null) return failure(remedy, null);
            return new Failure(remedy, provider, model, null, contextWindow, window,
                    Signals.positiveInt(error, "n_prompt_tokens"));
        }
    }

    /** The three positions a provider states an error in, lowercased once. */
    private record Signals(@Nullable String code, @Nullable String type, @Nullable String message) {

        static Signals from(@Nullable String body) {
            if (body == null || body.isBlank()) return new Signals(null, null, null);
            var error = errorObject(body);
            if (error == null) return new Signals(null, null, lower(body));
            return new Signals(lower(string(error, "code")), lower(string(error, "type")),
                    lower(string(error, "message")));
        }

        /** {@code List.of(...).contains(null)} throws, and an absent field is the common case. */
        boolean hasCode(List<String> codes) {
            return (code != null && codes.contains(code)) || (type != null && codes.contains(type));
        }

        boolean mentions(List<String> phrases) {
            if (message == null) return false;
            return phrases.stream().anyMatch(message::contains);
        }

        /**
         * The {@code error} object, or null when the body is not JSON or states its error some
         * other way — a bare string, a top-level message. Both of those still reach the phrase
         * list, through the whole-body fallback in {@link #from}.
         */
        private static @Nullable JsonObject errorObject(String body) {
            try {
                var root = JsonParser.parseString(body);
                if (!root.isJsonObject()) return null;
                var error = root.getAsJsonObject().get("error");
                return error != null && error.isJsonObject() ? error.getAsJsonObject() : null;
            } catch (Exception _) {
                return null;
            }
        }

        /** {@code error.metadata.limit_source}, which names the limit an OpenRouter 402 hit, or null. */
        static @Nullable String limitSource(@Nullable String body) {
            var error = body == null ? null : errorObject(body);
            return error != null && error.get("metadata") instanceof JsonObject metadata
                    ? string(metadata, "limit_source") : null;
        }

        private static @Nullable String string(JsonObject obj, String field) {
            var el = obj.get(field);
            return el != null && el.isJsonPrimitive() ? el.getAsString() : null;
        }

        /** {@code field} when it is a JSON number whose value is a positive int, else null, as a quoted one is. */
        private static @Nullable Integer positiveInt(JsonObject obj, String field) {
            if (!(obj.get(field) instanceof JsonPrimitive p) || !p.isNumber()) return null;
            try {
                int value = p.getAsBigDecimal().intValueExact();
                return value > 0 ? value : null;
            } catch (ArithmeticException | NumberFormatException _) {
                return null;
            }
        }

        private static @Nullable String lower(@Nullable String s) {
            return s == null ? null : s.toLowerCase(Locale.ROOT);
        }
    }
}
