package utils;

import play.mvc.Http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Shared helpers for webhook controllers.
 */
public final class WebhookUtil {

    private WebhookUtil() {}

    public static String readRawBody() throws IOException {
        return new String(Http.Request.current().body.readAllBytes(), StandardCharsets.UTF_8);
    }
}
