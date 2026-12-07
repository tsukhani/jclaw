package services;

import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonObject;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One simulated client on the chat page's path (JF-211): it subscribes to its conversation's stream
 * ({@code GET /api/conversations/{id}/stream}) before its first turn, starts each turn with {@code POST /api/chat/turn},
 * and reads the turn from the stream, its TTFT at the first {@code token} frame and its end at the terminal frame
 * ({@code complete}, {@code error} or {@code stopped}).
 *
 * <p>A start answered {@code queued} at {@code position} n is read when it drains. The server publishes a turn's terminal
 * frame before it hands the conversation on, so the drained turn's own frames, its {@code init} first, whose turn id a
 * stop names, are those after the terminal frames of the n turns in line before it; the frames before are skipped,
 * tokens included.
 *
 * <p>Each turn starts once its conversation is idle ({@link #awaitIdle}), outside its timed window: since that terminal
 * frame comes before the release, a start sent the moment it arrives can queue behind the turn it follows, which no
 * person typing the next message does. A turn whose conversation is not seen idle fails unstarted rather than wait in
 * line behind whatever holds the conversation, which may never let go.
 *
 * <p>A turn whose end the client cannot see (its deadline passed, the stream closed, or the start got no answer) is
 * stopped, and a turn whose start was refused may have begun on the stream before the refusal: either way the
 * subscription is dropped, and the next turn opens a fresh one once the conversation is idle, which replays nothing, so
 * none of the earlier turn's frames is read as the next one's. Not thread-safe: one worker drives one client.
 */
public final class LoadTestTurnClient implements LoadTestRunner.TurnDriver {

    /**
     * A turn as the client saw it.
     *
     * @param completed  whether it ended in {@code complete}, or the start answered a command
     * @param queued     whether the start was answered {@code queued}: the turn waited behind another and ran on the
     *                   sync path when it drained, which streams no tokens
     * @param ttftMs     from the start's send to the turn's own first {@code token} frame; -1 when none came
     * @param durationMs from the start's send to the turn's own terminal frame, or to the failure
     */
    public record Outcome(boolean completed, boolean queued, long ttftMs, long durationMs) {

        public static Outcome failed(long ttftMs, long durationMs) {
            return new Outcome(false, false, ttftMs, durationMs);
        }
    }

    private static final MediaType JSON = MediaType.get(HttpKeys.APPLICATION_JSON);
    private static final String DATA = "data: ";
    // A delta frame opens with its type (TurnFrames.Chunk), so the frequent ones skip the parse.
    private static final String TOKEN_DELTA = DATA + "{\"type\":\"token\"";
    private static final String REASONING_DELTA = DATA + "{\"type\":\"reasoning\"";

    private static final long IDLE_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private enum Kind { INIT, TOKEN, COMPLETE, ENDED, CLOSED, DEADLINE }

    private enum QueueState { IDLE, BUSY, UNREADABLE }

    /** A start's {@code status}, empty for a refusal, and a {@code queued} one's place in line. */
    private record Answer(String status, int position) {

        static final Answer REFUSED = new Answer("", 0);
    }

    /**
     * {@code turn} names the turn a deadline belongs to, so one that fired as its turn ended is not the next one's;
     * {@code turnId} is the id an {@code init} carries, which a stop names (JF-226).
     */
    private record Event(Kind kind, long atNanos, @Nullable Object turn, @Nullable Long turnId) {

        static Event of(Kind kind, long atNanos) {
            return new Event(kind, atNanos, null, null);
        }
    }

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
     * @param turnTimeout how long a turn may take from its start's send to its terminal frame, and how long it waits
     *                    for its conversation to be idle before that
     */
    @MustBeClosed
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
    @Override
    public Outcome runTurn(String body) {
        long waiting = System.nanoTime();
        if (!awaitIdle(http, baseUrl, cookie, conversationId, deadlines, turnTimeout)) {
            // What holds the conversation may already have frames on this subscription.
            closeSubscription();
            return Outcome.failed(-1, msSince(waiting, System.nanoTime()));
        }
        long opening = System.nanoTime();
        var sub = subscription;
        if (sub != null && sub.ended) {
            // Closed while no turn ran: not a turn's failure, so the turn about to start gets a fresh subscription.
            closeSubscription();
            sub = null;
        }
        if (sub == null) {
            try {
                sub = Subscription.open(http, request("/api/conversations/" + conversationId + "/stream").get().build());
            } catch (IOException _) {
                return Outcome.failed(-1, msSince(opening, System.nanoTime()));
            }
            subscription = sub;
        }
        var events = sub.events;
        var turn = new Object();
        long t0 = System.nanoTime();
        Runnable expire = () -> events.add(new Event(Kind.DEADLINE, System.nanoTime(), turn, null));
        var deadline = deadlines.schedule(expire, turnTimeout.toNanos(), TimeUnit.NANOSECONDS);
        try {
            Answer answer;
            try {
                answer = start(body);
            } catch (IOException _) {
                lose(null);
                return Outcome.failed(-1, msSince(t0, System.nanoTime()));
            }
            return switch (answer.status()) {
                case "started" -> read(events, turn, t0, 0);
                case "queued" -> read(events, turn, t0, answer.position());
                case "command" -> new Outcome(true, false, -1, msSince(t0, System.nanoTime()));
                default -> {
                    // A 500 can come after the turn began on the stream, its frames on their way to this subscription.
                    closeSubscription();
                    yield Outcome.failed(-1, msSince(t0, System.nanoTime()));
                }
            };
        } finally {
            deadline.cancel(false);
        }
    }

    /** Read the turn from {@code events}, its own frames being those after the terminal frames of {@code ahead} turns. */
    private Outcome read(LinkedBlockingQueue<Event> events, Object turn, long t0, int ahead) {
        boolean queued = ahead > 0;
        int stillAhead = ahead;
        long ttftMs = -1;
        // Its own turn's only, so a stop never names the turn ahead, which may have handed the conversation on.
        @Nullable Long turnId = null;
        while (true) {
            Event event;
            try {
                event = events.take();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                lose(turnId);
                return new Outcome(false, queued, ttftMs, msSince(t0, System.nanoTime()));
            }
            boolean own = stillAhead == 0;
            // An enum switch: javac takes a `when` guard only on a pattern label, so each arm's condition stays an if.
            switch (event.kind()) {
                case INIT -> {
                    if (own) turnId = event.turnId();
                }
                case TOKEN -> {
                    if (own && ttftMs < 0) ttftMs = msSince(t0, event.atNanos());
                }
                case COMPLETE, ENDED -> {
                    if (!own) {
                        stillAhead--;
                    } else {
                        return new Outcome(event.kind() == Kind.COMPLETE, queued, ttftMs, msSince(t0, event.atNanos()));
                    }
                }
                case CLOSED -> {
                    lose(turnId);
                    return new Outcome(false, queued, ttftMs, msSince(t0, event.atNanos()));
                }
                case DEADLINE -> {
                    if (event.turn() == turn) {
                        lose(turnId);
                        return new Outcome(false, queued, ttftMs, msSince(t0, event.atNanos()));
                    }
                }
            }
        }
    }

    /** The start's answer. Throws when no answer came. */
    private Answer start(String body) throws IOException {
        var call = http.newCall(request("/api/chat/turn").post(RequestBody.create(body, JSON)).build());
        call.timeout().timeout(turnTimeout.toNanos(), TimeUnit.NANOSECONDS);
        try (var response = call.execute()) {
            var text = response.body().string();
            if (response.code() != 200) return Answer.REFUSED;
            try {
                var answer = JsonParser.parseString(text).getAsJsonObject();
                if (!answer.has("status")) return Answer.REFUSED;
                // Behind at least the turn holding the conversation, whatever the answer says.
                int position = answer.has("position") ? answer.get("position").getAsInt() : 1;
                return new Answer(answer.get("status").getAsString(), Math.max(1, position));
            } catch (RuntimeException _) {
                return Answer.REFUSED;
            }
        }
    }

    /**
     * Stop the turn {@code turnId} names, or whatever runs in the conversation when its {@code init} never came, then
     * drop the subscription, which the next turn reopens once the conversation is idle.
     */
    private void lose(@Nullable Long turnId) {
        var stop = turnId == null ? "{}" : "{\"turn\":" + turnId + "}";
        var call = http.newCall(request("/api/conversations/" + conversationId + "/stop")
                .post(RequestBody.create(stop, JSON)).build());
        call.timeout().timeout(10, TimeUnit.SECONDS);
        try {
            call.execute().close();
        } catch (IOException _) {
            // A turn it could not stop runs on, and the next turn waits for it to end before subscribing again.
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

    /**
     * Whether {@code GET /api/conversations/{id}/queue} reported the conversation idle within {@code limit}. False once
     * {@code limit} passes with a turn still holding it, or at an answer that cannot be read, which says nothing about
     * what holds it. A busy conversation is asked again after a few milliseconds.
     */
    public static boolean awaitIdle(OkHttpClient http, String baseUrl, String cookie, long conversationId,
                                    ScheduledExecutorService scheduler, Duration limit) {
        var request = new Request.Builder().url(baseUrl + "/api/conversations/" + conversationId + "/queue")
                .header("Cookie", cookie).get().build();
        long giveUpAt = System.nanoTime() + limit.toNanos();
        while (true) {
            var state = queueState(http, request);
            if (state != QueueState.BUSY) return state == QueueState.IDLE;
            if (System.nanoTime() >= giveUpAt || !pause(scheduler)) return false;
        }
    }

    /**
     * Wait a few milliseconds on {@code scheduler}, or answer false when it no longer takes work. The caller blocks
     * untimed, since many virtual threads parked on timed waits stall (JDK-8373224).
     */
    static boolean pause(ScheduledExecutorService scheduler) {
        var again = new CompletableFuture<Void>();
        try {
            scheduler.schedule(() -> again.complete(null), IDLE_POLL_NANOS, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException _) {
            return false;
        }
        again.join();
        return true;
    }

    private static QueueState queueState(OkHttpClient http, Request request) {
        var call = http.newCall(request);
        call.timeout().timeout(10, TimeUnit.SECONDS);
        try (var response = call.execute()) {
            if (response.code() != 200) return QueueState.UNREADABLE;
            var answer = JsonParser.parseString(response.body().string()).getAsJsonObject();
            if (!answer.has("busy")) return QueueState.UNREADABLE;
            return answer.get("busy").getAsBoolean() ? QueueState.BUSY : QueueState.IDLE;
        } catch (IOException | RuntimeException _) {
            return QueueState.UNREADABLE;
        }
    }

    /** One open conversation stream, read on a virtual thread of its own into {@link #events}. */
    private static final class Subscription {
        final LinkedBlockingQueue<Event> events = new LinkedBlockingQueue<>();
        /** Set once the reader has stopped, just before its {@code CLOSED} event. */
        volatile boolean ended;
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
            try (response) {
                try {
                    var source = response.body().source();
                    String line;
                    while ((line = source.readUtf8Line()) != null) {
                        var event = eventOf(line, System.nanoTime());
                        if (event == null || (event.kind() == Kind.TOKEN && tokenSinceEnd)) continue;
                        tokenSinceEnd = event.kind() == Kind.TOKEN;
                        events.add(event);
                    }
                } catch (IOException | RuntimeException _) {
                    // Closed under the read, by the server or by close(); reported below either way.
                } finally {
                    // Before the body closes, so whoever sees the stream released also sees it ended.
                    ended = true;
                    events.add(Event.of(Kind.CLOSED, System.nanoTime()));
                }
            }
        }

        /** What a {@code data:} line is to a reader of turns, or null for a frame it skips. */
        private static @Nullable Event eventOf(String line, long atNanos) {
            if (!line.startsWith(DATA)) return null;
            if (line.startsWith(TOKEN_DELTA)) return Event.of(Kind.TOKEN, atNanos);
            if (line.startsWith(REASONING_DELTA)) return null;
            JsonObject frame;
            try {
                frame = JsonParser.parseString(line.substring(DATA.length())).getAsJsonObject();
            } catch (RuntimeException _) {
                return null;
            }
            var type = frame.has("type") ? frame.get("type").getAsString() : "";
            return switch (type) {
                case "init" -> new Event(Kind.INIT, atNanos, null,
                        frame.has("turn") ? frame.get("turn").getAsLong() : null);
                case "token" -> Event.of(Kind.TOKEN, atNanos);
                case "complete" -> Event.of(Kind.COMPLETE, atNanos);
                case "error", "stopped" -> Event.of(Kind.ENDED, atNanos);
                default -> null;
            };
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
