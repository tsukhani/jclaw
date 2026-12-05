package services;

import com.google.gson.JsonParser;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.jspecify.annotations.Nullable;
import utils.HttpKeys;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One simulated client on the chat page's path (JF-211): it subscribes to its conversation's stream
 * ({@code GET /api/conversations/{id}/stream}) before its first turn, starts each turn with {@code POST /api/chat/turn},
 * and reads the turn from the stream, its TTFT at the first {@code token} frame and its end at the terminal frame
 * ({@code complete}, {@code error} or {@code stopped}). A turn that queued is read when it drains.
 *
 * <p>A turn whose end the client cannot see (its deadline passed, the stream closed, or the start got no answer) is
 * stopped and the subscription reopened before the next turn, so none of that turn's late frames is read as the next
 * one's. Not thread-safe: one worker drives one client.
 */
public final class LoadTestTurnClient implements AutoCloseable {

    /**
     * A turn as the client saw it.
     *
     * @param completed  whether it ended in {@code complete}, or the start answered a command
     * @param ttftMs     from the start's send to the first {@code token} frame; -1 when none came
     * @param durationMs from the start's send to the terminal frame, or to the failure
     */
    public record Outcome(boolean completed, long ttftMs, long durationMs) {}

    private static final MediaType JSON = MediaType.get(HttpKeys.APPLICATION_JSON);
    private static final String DATA = "data: ";
    // A delta frame opens with its type (TurnFrames.Chunk), so the frequent ones skip the parse.
    private static final String TOKEN_DELTA = DATA + "{\"type\":\"token\"";
    private static final String REASONING_DELTA = DATA + "{\"type\":\"reasoning\"";

    private enum Kind { TOKEN, COMPLETE, ENDED, CLOSED, DEADLINE }

    /** {@code turn} names the turn a deadline belongs to, so one that fired as its turn ended is not the next one's. */
    private record Event(Kind kind, long atNanos, @Nullable Object turn) {}

    private final OkHttpClient http;
    private final String baseUrl;
    private final String cookie;
    private final long conversationId;
    private final boolean compress;
    private final ScheduledExecutorService deadlines;
    private final Duration turnTimeout;
    private @Nullable Subscription subscription;

    /**
     * @param deadlines   where each turn's deadline waits: a worker blocks on its queue untimed, since many virtual
     *                    threads parked on timed waits stall (JDK-8373224)
     * @param turnTimeout how long a turn may take from its start's send to its terminal frame
     */
    public LoadTestTurnClient(OkHttpClient http, String baseUrl, String cookie, long conversationId, boolean compress,
                              ScheduledExecutorService deadlines, Duration turnTimeout) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.cookie = cookie;
        this.conversationId = conversationId;
        this.compress = compress;
        this.deadlines = deadlines;
        this.turnTimeout = turnTimeout;
    }

    /** Start one turn with {@code body}, a {@code POST /api/chat/turn} body naming this client's conversation. */
    public Outcome runTurn(String body) {
        long opening = System.nanoTime();
        var sub = subscription;
        if (sub == null) {
            try {
                sub = Subscription.open(http, request("/api/conversations/" + conversationId + "/stream").get().build());
            } catch (IOException _) {
                return new Outcome(false, -1, msSince(opening, System.nanoTime()));
            }
            subscription = sub;
        }
        var events = sub.events;
        var turn = new Object();
        long t0 = System.nanoTime();
        Runnable expire = () -> events.add(new Event(Kind.DEADLINE, System.nanoTime(), turn));
        var deadline = deadlines.schedule(expire, turnTimeout.toNanos(), TimeUnit.NANOSECONDS);
        try {
            String status;
            try {
                status = start(body);
            } catch (IOException _) {
                lose();
                return new Outcome(false, -1, msSince(t0, System.nanoTime()));
            }
            return switch (status) {
                case "started", "queued" -> read(events, turn, t0);
                case "command" -> new Outcome(true, -1, msSince(t0, System.nanoTime()));
                // Refused with an answer, so no turn started and the subscription is still in step.
                default -> new Outcome(false, -1, msSince(t0, System.nanoTime()));
            };
        } finally {
            deadline.cancel(false);
        }
    }

    private Outcome read(LinkedBlockingQueue<Event> events, Object turn, long t0) {
        long ttftMs = -1;
        while (true) {
            Event event;
            try {
                event = events.take();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                lose();
                return new Outcome(false, ttftMs, msSince(t0, System.nanoTime()));
            }
            switch (event.kind()) {
                case TOKEN -> {
                    if (ttftMs < 0) ttftMs = msSince(t0, event.atNanos());
                }
                case COMPLETE -> {
                    return new Outcome(true, ttftMs, msSince(t0, event.atNanos()));
                }
                case ENDED -> {
                    return new Outcome(false, ttftMs, msSince(t0, event.atNanos()));
                }
                case CLOSED -> {
                    lose();
                    return new Outcome(false, ttftMs, msSince(t0, event.atNanos()));
                }
                case DEADLINE -> {
                    if (event.turn() == turn) {
                        lose();
                        return new Outcome(false, ttftMs, msSince(t0, event.atNanos()));
                    }
                }
            }
        }
    }

    /** The start's {@code status}; an empty one for a refusal. Throws when no answer came. */
    private String start(String body) throws IOException {
        var call = http.newCall(request("/api/chat/turn").post(RequestBody.create(body, JSON)).build());
        call.timeout().timeout(turnTimeout.toNanos(), TimeUnit.NANOSECONDS);
        try (var response = call.execute()) {
            var text = response.body().string();
            if (response.code() != 200) return "";
            try {
                var answer = JsonParser.parseString(text).getAsJsonObject();
                return answer.has("status") ? answer.get("status").getAsString() : "";
            } catch (RuntimeException _) {
                return "";
            }
        }
    }

    /** Stop whatever runs in the conversation, then drop the subscription, which the next turn reopens. */
    private void lose() {
        var call = http.newCall(request("/api/conversations/" + conversationId + "/stop")
                .post(RequestBody.create("{}", JSON)).build());
        call.timeout().timeout(10, TimeUnit.SECONDS);
        try {
            call.execute().close();
        } catch (IOException _) {
            // A turn it could not stop ends by itself, and the next subscription starts after it.
        }
        closeSubscription();
    }

    private void closeSubscription() {
        var sub = subscription;
        subscription = null;
        if (sub != null) sub.close();
    }

    @Override
    public void close() {
        closeSubscription();
    }

    private Request.Builder request(String path) {
        var builder = new Request.Builder().url(baseUrl + path).header("Cookie", cookie);
        if (compress) builder.header("Accept-Encoding", "br, gzip");
        return builder;
    }

    private static long msSince(long fromNanos, long toNanos) {
        return (toNanos - fromNanos) / 1_000_000L;
    }

    /** What a {@code data:} line is to a reader of turns, or null for a frame it skips. */
    private static @Nullable Kind kindOf(String line) {
        if (!line.startsWith(DATA)) return null;
        if (line.startsWith(TOKEN_DELTA)) return Kind.TOKEN;
        if (line.startsWith(REASONING_DELTA)) return null;
        String type;
        try {
            var frame = JsonParser.parseString(line.substring(DATA.length())).getAsJsonObject();
            type = frame.has("type") ? frame.get("type").getAsString() : "";
        } catch (RuntimeException _) {
            return null;
        }
        return switch (type) {
            case "token" -> Kind.TOKEN;
            case "complete" -> Kind.COMPLETE;
            case "error", "stopped" -> Kind.ENDED;
            default -> null;
        };
    }

    /** One open conversation stream, read on a virtual thread of its own into {@link #events}. */
    private static final class Subscription {
        final LinkedBlockingQueue<Event> events = new LinkedBlockingQueue<>();
        private final Call call;
        private final Response response;

        private Subscription(Call call, Response response) {
            this.call = call;
            this.response = response;
        }

        static Subscription open(OkHttpClient http, Request request) throws IOException {
            var call = http.newCall(request);
            // Open as long as the client is: each turn's deadline bounds the wait instead.
            call.timeout().timeout(0, TimeUnit.SECONDS);
            var response = call.execute();
            if (response.code() != 200) {
                response.close();
                throw new IOException("conversation stream answered HTTP " + response.code());
            }
            var subscription = new Subscription(call, response);
            Thread.ofVirtual().name("loadtest-subscription").start(subscription::read);
            return subscription;
        }

        private void read() {
            // One token event per turn: the reader needs only the first, and a reply streams hundreds.
            boolean tokenSinceEnd = false;
            try (var source = response.body().source()) {
                String line;
                while ((line = source.readUtf8Line()) != null) {
                    var kind = kindOf(line);
                    if (kind == null || (kind == Kind.TOKEN && tokenSinceEnd)) continue;
                    tokenSinceEnd = kind == Kind.TOKEN;
                    events.add(new Event(kind, System.nanoTime(), null));
                }
            } catch (IOException | RuntimeException _) {
                // Closed under the read, by the server or by close(); reported below either way.
            }
            events.add(new Event(Kind.CLOSED, System.nanoTime(), null));
        }

        /**
         * Cancel the call, which fails the reader's read; the reader closes the body itself, since closing it here
         * would read the rest of it on this thread while the reader is still inside a read of the same socket.
         */
        void close() {
            call.cancel();
        }
    }
}
