import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.JsonBodyReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.mvc.Http;
import play.mvc.results.RenderJson;
import play.test.UnitTest;

/**
 * JCLAW-823: {@link JsonBodyReader#requiredOr400} must return the documented 400
 * for a non-primitive value (an object or array under the key), not blow up with
 * an {@code UnsupportedOperationException} from {@code getAsString()} — which the
 * framework renders as a 500 with a stack trace. Five controller call sites
 * inherit this guard.
 *
 * <p>{@code requiredOr400} signals the failure via {@link utils.ApiResponses#error},
 * which sets {@code Http.Response.current().status} and throws a {@link RenderJson},
 * so each test seeds a thread-local {@link Http.Response} and inspects it.
 *
 * <p>{@code requiredString} is the non-throwing sibling used by the aggregating
 * callers, so its cases assert the returned value directly.
 */
class JsonBodyReaderTest extends UnitTest {

    private static JsonObject obj(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void objectValueYields400NotAServerError() {
        var response = new Http.Response();
        // The value is a JSON object, not a primitive.
        var body = obj("{\"name\":{}}");
        Http.Response.current.set(response);
        try {
            RenderJson r = assertThrows(RenderJson.class, () -> JsonBodyReader.requiredOr400(body, "name"));
            assertNotNull(r.getJson());
            assertEquals(400, response.status);
        } finally {
            Http.Response.current.remove();
        }
    }

    @Test
    void arrayValueYields400() {
        var response = new Http.Response();
        var body = obj("{\"name\":[1,2]}");
        Http.Response.current.set(response);
        try {
            assertThrows(RenderJson.class, () -> JsonBodyReader.requiredOr400(body, "name"));
            assertEquals(400, response.status);
        } finally {
            Http.Response.current.remove();
        }
    }

    @Test
    void absentKeyYields400() {
        var response = new Http.Response();
        var body = obj("{\"other\":\"x\"}");
        Http.Response.current.set(response);
        try {
            assertThrows(RenderJson.class, () -> JsonBodyReader.requiredOr400(body, "name"));
            assertEquals(400, response.status);
        } finally {
            Http.Response.current.remove();
        }
    }

    @Test
    void nullValueYields400() {
        var response = new Http.Response();
        var body = obj("{\"name\":null}");
        Http.Response.current.set(response);
        try {
            assertThrows(RenderJson.class, () -> JsonBodyReader.requiredOr400(body, "name"));
            assertEquals(400, response.status);
        } finally {
            Http.Response.current.remove();
        }
    }

    @Test
    void primitiveValueIsReturned() {
        // A plain string primitive succeeds and returns the raw value.
        assertEquals("hello", JsonBodyReader.requiredOr400(obj("{\"name\":\"hello\"}"), "name"));
    }

    @Test
    void requiredStringTrimsTheValue() {
        assertEquals("hello", JsonBodyReader.requiredString(obj("{\"name\":\"  hello  \"}"), "name"));
    }

    @Test
    void requiredStringYieldsNullForAbsentNullAndBlank() {
        assertNull(JsonBodyReader.requiredString(obj("{\"other\":\"x\"}"), "name"));
        assertNull(JsonBodyReader.requiredString(obj("{\"name\":null}"), "name"));
        assertNull(JsonBodyReader.requiredString(obj("{\"name\":\"   \"}"), "name"));
    }

    @Test
    void optBooleanYieldsNullForAbsentAndNull() {
        assertNull(JsonBodyReader.optBooleanOr400(obj("{\"other\":true}"), "flag"));
        assertNull(JsonBodyReader.optBooleanOr400(obj("{\"flag\":null}"), "flag"));
    }

    @Test
    void optBooleanReturnsAJsonBoolean() {
        assertEquals(Boolean.TRUE, JsonBodyReader.optBooleanOr400(obj("{\"flag\":true}"), "flag"));
        assertEquals(Boolean.FALSE, JsonBodyReader.optBooleanOr400(obj("{\"flag\":false}"), "flag"));
    }

    // Gson's getAsBoolean unwraps a one-element array, so [true] is the array it would accept.
    @ParameterizedTest
    @ValueSource(strings = {"1", "0", "\"true\"", "\"yes\"", "\"\"", "{}", "[]", "[true]"})
    void optBooleanRefusesAnythingElseWithA400(String value) {
        var response = new Http.Response();
        var body = obj("{\"flag\":" + value + "}");
        Http.Response.current.set(response);
        try {
            var refusal = assertThrows(RenderJson.class, () -> JsonBodyReader.optBooleanOr400(body, "flag"));
            assertEquals(400, response.status);
            var error = obj(refusal.getJson());
            assertEquals("invalid_request", error.get("code").getAsString());
            assertEquals("flag must be true or false", error.get("message").getAsString());
        } finally {
            Http.Response.current.remove();
        }
    }
}
