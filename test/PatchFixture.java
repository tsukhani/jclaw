import play.mvc.Http;
import play.test.FunctionalTest;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** {@link FunctionalTest} has no PATCH: this sends one as its {@code PUT} sends a PUT, signed-in session included. */
final class PatchFixture {

    private PatchFixture() {}

    static Http.Response patch(Http.Request request, String path, String json) {
        request.method = "PATCH";
        request.contentType = "application/json";
        request.url = path;
        request.path = path;
        request.querystring = "";
        request.body = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        var session = savedCookies();
        if (session != null) request.cookies = session;
        return FunctionalTest.makeRequest(request);
    }

    // Private in FunctionalTest, and the only place a login's session is kept.
    @SuppressWarnings("unchecked")
    private static Map<String, Http.Cookie> savedCookies() {
        try {
            var field = FunctionalTest.class.getDeclaredField("savedCookies");
            field.setAccessible(true);
            return (Map<String, Http.Cookie>) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new LinkageError("FunctionalTest no longer keeps its cookies in savedCookies", e);
        }
    }
}
