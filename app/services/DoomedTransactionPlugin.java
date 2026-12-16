package services;

import com.google.gson.JsonObject;
import io.netty.handler.stream.ChunkedInput;
import org.jspecify.annotations.Nullable;
import play.PlayPlugin;
import play.mvc.Http;
import play.mvc.results.Error;
import play.mvc.results.NotFound;
import play.mvc.results.Result;
import play.mvc.results.Status;
import play.mvc.results.Unauthorized;

import java.nio.charset.Charset;
import java.util.Locale;
import java.util.Set;

/**
 * Answers 500 with {@link DoomedTransaction#MESSAGE} in place of a success whose request transaction an error caught
 * inside it doomed after it saved or tried to save something, which the fork would roll back while the success went out
 * (JF-1084). An error answer is left as it is. Both hooks run inside the request's transaction: the verdict is taken
 * when the action's result is in, and the answer replaced once that result has written its own. Each invocation clears
 * the thread's {@link WriteMark} as it begins.
 *
 * <p>Framework classes only, as {@link DoomedTransaction} explains. So the body is {@code utils.ApiResponses}' error
 * envelope without its template, which the web interface treats as optional, and the line, carrying only the route's
 * action, goes through {@link DoomedTransaction#report}.
 */
public class DoomedTransactionPlugin extends PlayPlugin {

    private static final String DOOMED = "jclaw.transactionDoomed";

    private static final String BODY = body();

    /** The success's headers that would misdescribe the 500, or let a cache keep it. */
    private static final Set<String> SUCCESS_HEADERS =
            Set.of("location", "content-disposition", "content-length", "etag", "last-modified", "cache-control");

    @SuppressWarnings("java:S3077") // a Runnable swapped whole, never changed in place
    private static volatile @Nullable Runnable beforeVerdictForTest;

    @Override
    public void beforeInvocation() {
        WriteMark.clear();
    }

    @Override
    public void onActionInvocationResult(Result result) {
        var hook = beforeVerdictForTest;
        if (hook != null) hook.run();
        var response = Http.Response.current();
        // A WebSocket action is invoked with no response (play1 WebSocketInvoker): there is no answer to replace.
        if (response == null || isError(result) || response.status >= 400) return;
        if (DoomedTransaction.onThisThread()) Http.Request.current().args.put(DOOMED, Boolean.TRUE);
    }

    @Override
    public void afterActionInvocation() {
        var request = Http.Request.current();
        var response = Http.Response.current();
        if (request == null || response == null) return;
        // Unflagged, a success's transaction can still have been doomed since the verdict: by the result's own apply,
        // a lazy load while it serialized, or by a hook after this one.
        if (request.args.remove(DOOMED) == null && (response.status >= 400 || !DoomedTransaction.onThisThread())) {
            return;
        }
        // A chunked answer went out as it was written; the log line is all that is left to give.
        if (response.chunked) {
            DoomedTransaction.report("%s had sent its answer: %s".formatted(request.action, DoomedTransaction.MESSAGE));
            return;
        }
        DoomedTransaction.report("%s answered 500: %s".formatted(request.action, DoomedTransaction.MESSAGE));
        response.status = Http.StatusCode.INTERNAL_ERROR;
        response.contentType = "application/json; charset=" + response.encoding;
        closeQuietly(response.direct);
        response.direct = null;
        response.headers.keySet().removeIf(name -> SUCCESS_HEADERS.contains(name.toLowerCase(Locale.ROOT)));
        response.setHeader("Cache-Control", "no-store");
        // As Play's own 500 does (PF-62): the success's session and flash describe what was not saved.
        response.cookies.values().removeIf(cookie -> !cookie.sendOnError);
        response.out.reset();
        response.out.writeBytes(BODY.getBytes(Charset.forName(response.encoding)));
    }

    /** The stream the success would have sent is never read now, so it is closed here or not at all. */
    private static void closeQuietly(@Nullable Object direct) {
        try {
            if (direct instanceof AutoCloseable closeable) closeable.close();
            else if (direct instanceof ChunkedInput<?> input) input.close();
        } catch (Exception _) {
            // The 500 goes out either way, and a failed close leaves nothing to tell the client.
        }
    }

    /** Test seam: runs {@code hook} in each request's transaction just before the verdict; null runs nothing. */
    public static void beforeVerdictForTest(@Nullable Runnable hook) {
        beforeVerdictForTest = hook;
    }

    private static boolean isError(Result result) {
        return result instanceof Error || result instanceof NotFound || result instanceof Unauthorized
                || (result instanceof Status status && status.getCode() >= 400);
    }

    private static String body() {
        var body = new JsonObject();
        body.addProperty("type", "error");
        body.addProperty("code", "internal_error");
        body.addProperty("message", DoomedTransaction.MESSAGE);
        return body.toString();
    }
}
