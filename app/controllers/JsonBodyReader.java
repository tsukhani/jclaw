package controllers;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import play.mvc.Http;
import utils.ApiResponses;
import utils.JsonArgs;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Shared JSON body parsing for API controllers. */
public final class JsonBodyReader {

    private JsonBodyReader() { /* static-only utility */ }

    /**
     * Parse the current request body as a {@link JsonObject}. Returns
     * {@code null} on any parse failure — callers should follow with
     * {@code badRequest()} when null.
     */
    public static @Nullable JsonObject readJsonBody() {
        try (var reader = new InputStreamReader(Http.Request.current().body, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        } catch (Exception _) {
            return null;
        }
    }

    /**
     * Read an optional string field. Returns {@code null} when the key is
     * absent, JSON-null, or resolves to a blank string. When {@code trim} is
     * true the returned value is trimmed (blank-after-trim still collapses to
     * {@code null}); when false the raw value is returned verbatim.
     */
    public static @Nullable String optString(JsonObject body, String key, boolean trim) {
        var s = JsonArgs.optNonBlankString(body, key);
        return (s == null || !trim) ? s : s.trim();
    }

    /**
     * Read a required string field, returning {@code null} (never throwing) when the key is absent,
     * JSON-null, or blank; the value is trimmed otherwise. Callers follow a {@code null} with their own
     * aggregated {@code error()} so a single response can name every missing field.
     */
    public static @Nullable String requiredString(JsonObject body, String key) {
        return optString(body, key, true);
    }

    /**
     * Read a required string field, sending a 400 (via {@link ApiResponses#error}) when the key is
     * absent, JSON-null, or blank. Returns the raw (untrimmed) value on success. For callers that fail
     * fast on the first missing field rather than aggregating.
     */
    // Sonar java:S2259: ApiResponses.error() never returns (throws a Play result), so body.get(key)
    // below is non-null — the analyzer can't see the throw.
    @SuppressWarnings("java:S2259")
    public static String requiredOr400(JsonObject body, String key) {
        // isJsonPrimitive() rejects objects/arrays too: {"name":{}} would otherwise
        // reach getAsString() and throw UnsupportedOperationException — a 500 with a
        // stack trace instead of the documented 400.
        if (!body.has(key) || body.get(key).isJsonNull() || !body.get(key).isJsonPrimitive()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field '%s' is required".formatted(key));
        }
        var s = body.get(key).getAsString();
        if (s.isBlank()) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field '%s' must not be blank".formatted(key));
        return s;
    }

    /**
     * Read an optional boolean field: null when the key is absent or JSON-null, and a 400 (via
     * {@link ApiResponses#error}) for anything but a JSON boolean. Gson's own {@code getAsBoolean()} reads
     * {@code 1} and {@code "yes"} as false, the opposite of what the caller meant.
     */
    public static @Nullable Boolean optBooleanOr400(JsonObject body, String key) {
        var el = body.get(key);
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, key + " must be true or false");
        }
        return el.getAsBoolean();
    }

    /** Read a boolean field the route cannot do without: a 400 for anything but a JSON boolean, absent and null included. */
    public static boolean requiredBooleanOr400(@Nullable JsonObject body, String key) {
        var value = body == null ? null : optBooleanOr400(body, key);
        if (value == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, key + " must be true or false");
            throw ApiResponses.unreachable();
        }
        return value;
    }
}
