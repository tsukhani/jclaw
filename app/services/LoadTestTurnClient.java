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
     * @param queued     whether the start was answered {@code queued}: the turn waited behind another and ran when it
     *                   drained, so its times include the wait
     * @param ttftMs     from the start's send to the turn's own first {@code token} frame; -1 when none came
     * @param durationMs from the start's send to the turn's own terminal frame, or to the failure
     * @param failure    why it failed, for the operator reading the run (the request and its answer, or the frame that
     *                   ended the turn); null for a turn that completed
     */
    public record Outcome(boolean completed, boolean queued, long ttftMs, long durationMs, @Nullable String failure) {

        public static Outcome failed(long ttftMs, long durationMs, String failure) {
            return new Outcome(false, false, ttftMs, durationMs, failure);
        }
    }

    /** How much of an error frame's text a failure quotes. */
    private static final int QUOTED = 200;

    private static final MediaType JSON = MediaType.get(HttpKeys.APPLICATION_JSON);
    private static final String START = "POST /api/chat/turn";
    private static final String DATA = "data: ";
    // A delta frame opens with its type (TurnFrames.Chunk), so the frequent ones skip the parse.
    private static final String TOKEN_DELTA = DATA + "{\"type\":\"token\"";
    private static final String REASONING_DELTA = DATA + "{\"type\":\"reasoning\"";

    private static final long IDLE_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private enum Kind { INIT, TOKEN, COMPLETE, ENDED, CLOSED, DEADLINE }

    private enum QueueState { IDLE, BUSY, UNREADABLE }

    /** A start's {@code status}, empty for a refusal, a {@code queued} one's place in line, and why a refusal was one. */
    private record Answer(String status, int position, @Nullable String refusal) {

        static Answer refused(String why) {
            return new Answer("", 0, why);
        }
    }

    /** The idle check's answer, and why it could not be read. */
    private record QueueAnswer(QueueState state, @Nullable String unreadable) {

        static final QueueAnswer IDLE = new QueueAnswer(QueueState.IDLE, null);
        static final QueueAnswer BUSY = new QueueAnswer(QueueState.BUSY, null);
    }

    /** A request the server answered with something other than 200, its message the failure to report. */
    private static final class Refused extends IOException {
        Refused(String failure) {
            super(failure);
        }
    }

    /**
     * {@code turn} names the turn a deadline belongs to, so one that fired as its turn ended is not the next one's;
     * {@code turnId} is the id an {@code init} carries, which a stop names (JF-226).
     */
    private record Event(Kind kind, long atNanos, @Nullable Object turn, @Nullable Long turnId, @Nullable String ending) {

        static Event of(Kind kind, long atNanos) {
            return new Event(kind, atNanos, null, null, null);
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
        var notIdle = awaitIdle(http, baseUrl, cookie, conversationId, deadlines, turnTimeout);
        if (notIdle != null) {
            // What holds the conversation may already have frames on this subscription.
            closeSubscription();
            return Outcome.failed(-1, msSince(waiting, System.nanoTime()), notIdle);
        }
        long opening = System.nanoTime();
        var sub = subscription;
        if (sub != null && sub.ended) {
            // Closed while no turn ran: not a turn's failure, so the turn about to start gets a fresh subscription.
            closeSubscription();
            sub = null;
        }
        if (sub == null) {
            var path = "/api/conversations/" + conversationId + "/stream";
            try {
                sub = Subscription.open(http, request(path).get().build());
            } catch (IOException e) {
                return Outcome.failed(-1, msSince(opening, System.nanoTime()), failure("GET " + path, e));
            }
            subscription = sub;
        }
        var events = sub.events;
        var turn = new Object();
        long t0 = System.nanoTime();
        Runnable expire = () -> events.add(new Event(Kind.DEADLINE, System.nanoTime(), turn, null, null));
        var deadline = deadlines.schedule(expire, turnTimeout.toNanos(), TimeUnit.NANOSECONDS);
        try {
            Answer answer;
            try {
                answer = start(body);
            } catch (IOException e) {
                lose(null);
                return Outcome.failed(-1, msSince(t0, System.nanoTime()), failure(START, e));
            }
            return switch (answer.status()) {
                case "started" -> read(events, turn, t0, 0);
                case "queued" -> read(events, turn, t0, answer.position());
                case "command" -> new Outcome(true, false, -1, msSince(t0, System.nanoTime()), null);
                default -> {
                    // A 500 can come after the turn began on the stream, its frames on their way to this subscription.
                    closeSubscription();
                    var refusal = answer.refusal();
                    yield Outcome.failed(-1, msSince(t0, System.nanoTime()),
                            refusal != null ? refusal : START + " answered status '" + answer.status() + "'");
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
                return new Outcome(false, queued, ttftMs, msSince(t0, System.nanoTime()), "the run was interrupted");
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
                        boolean completed = event.kind() == Kind.COMPLETE;
                        return new Outcome(completed, queued, ttftMs, msSince(t0, event.atNanos()),
                                completed ? null : event.ending());
                    }
                }
                case CLOSED -> {
                    lose(turnId);
                    return new Outcome(false, queued, ttftMs, msSince(t0, event.atNanos()),
                            "the conversation stream closed before the turn ended");
                }
                case DEADLINE -> {
                    if (event.turn() == turn) {
                        lose(turnId);
                        return new Outcome(false, queued, ttftMs, msSince(t0, event.atNanos()),
                                "no terminal frame within " + span(turnTimeout));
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
            if (response.code() != 200) return Answer.refused(refusal(START, response.code(), text));
            try {
                var answer = JsonParser.parseString(text).getAsJsonObject();
                if (!answer.has("status")) return Answer.refused(START + " answered 200 without a status");
                // Behind at least the turn holding the conversation, whatever the answer says.
                int position = answer.has("position") ? answer.get("position").getAsInt() : 1;
                return new Answer(answer.get("status").getAsString(), Math.max(1, position), null);
            } catch (RuntimeException _) {
                return Answer.refused(START + " answered 200 with an answer it could not read");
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
     * Wait until {@code GET /api/conversations/{id}/queue} reports the conversation idle, for at most {@code limit}.
     * Null once it does, else why not: {@code limit} passed with a turn still holding it, or an answer that cannot be
     * read, which says nothing about what holds it. A busy conversation is asked again after a few milliseconds.
     */
    public static @Nullable String awaitIdle(OkHttpClient http, String baseUrl, String cookie, long conversationId,
                                             ScheduledExecutorService scheduler, Duration limit) {
        var path = "/api/conversations/" + conversationId + "/queue";
        var request = new Request.Builder().url(baseUrl + path).header("Cookie", cookie).get().build();
        long giveUpAt = System.nanoTime() + limit.toNanos();
        while (true) {
            var answer = queueState(http, request, "GET " + path);
            if (answer.state() == QueueState.IDLE) return null;
            if (answer.state() == QueueState.UNREADABLE) return answer.unreadable();
            if (System.nanoTime() >= giveUpAt) return "the conversation was still busy after " + span(limit);
            if (!pause(scheduler)) return "the run ended while the conversation was busy";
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

    private static QueueAnswer queueState(OkHttpClient http, Request request, String what) {
        var call = http.newCall(request);
        call.timeout().timeout(10, TimeUnit.SECONDS);
        try (var response = call.execute()) {
            var text = response.body().string();
            if (response.code() != 200) return unreadable(refusal(what, response.code(), text));
            var answer = JsonParser.parseString(text).getAsJsonObject();
            if (!answer.has("busy")) return unreadable(what + " answered 200 without busy");
            return answer.get("busy").getAsBoolean() ? QueueAnswer.BUSY : QueueAnswer.IDLE;
        } catch (IOException e) {
            return unreadable(failure(what, e));
        } catch (RuntimeException _) {
            return unreadable(what + " answered 200 with an answer it could not read");
        }
    }

    /** {@code d} as a failure reads it: whole seconds in seconds, else in milliseconds. */
    private static String span(Duration d) {
        return d.toMillisPart() == 0 && d.toSeconds() > 0 ? d.toSeconds() + " s" : d.toMillis() + " ms";
    }

    private static QueueAnswer unreadable(String why) {
        return new QueueAnswer(QueueState.UNREADABLE, why);
    }

    /**
     * {@code request} answered {@code status} as a failure: the status, then the error's {@code code} when the body is
     * one {@code ApiResponses.error} wrote ({@code 401 password_unset}).
     */
    static String refusal(String request, int status, String body) {
        String code = null;
        try {
            var json = JsonParser.parseString(body);
            if (json.isJsonObject()) {
                var field = json.getAsJsonObject().has("code") ? json.getAsJsonObject().get("code")
                        : json.getAsJsonObject().get("error");
                if (field != null && field.isJsonPrimitive()) code = field.getAsString();
            }
        } catch (RuntimeException _) {
            // Not JSON: the status says it all.
        }
        return request + " answered " + status + (code == null || code.isBlank() ? "" : " " + code);
    }

    /** {@code request} failing with {@code e}: its refusal as {@link #refusal} words it, or the I/O error. */
    private static String failure(String request, IOException e) {
        return e instanceof Refused ? request + " " + e.getMessage() : request + " failed: " + e.getMessage();
    }

    /** An {@code error} or {@code stopped} frame as the reason its turn failed, quoting an error's text. */
    static String endedBy(JsonObject frame) {
        var type = frame.has("type") ? frame.get("type").getAsString() : "";
        var content = frame.get("content");
        var text = content != null && content.isJsonPrimitive() ? quoted(content.getAsString()) : "";
        var frameName = "stopped".equals(type) ? "a stopped frame" : "an error frame";
        return "the turn ended with " + frameName + (text.isEmpty() ? "" : ": " + text);
    }

    /**
     * {@code text} as a failure quotes it: on one line, cut at {@link #QUOTED} characters, and with no control
     * character, since a provider's reply can carry a terminal escape to the operator's {@code jclaw.sh loadtest}.
     */
    static String quoted(String text) {
        var line = text.replaceAll("\\p{Cntrl}", " ").strip().replaceAll("\\s+", " ");
        return line.length() > QUOTED ? line.substring(0, QUOTED) + "..." : line;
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
                try (response) {
                    var refusal = refusal("", response.code(), response.body().string());
                    throw new Refused(refusal.strip());
                }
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
                        frame.has("turn") ? frame.get("turn").getAsLong() : null, null);
                case "token" -> Event.of(Kind.TOKEN, atNanos);
                case "complete" -> Event.of(Kind.COMPLETE, atNanos);
                case "error", "stopped" -> new Event(Kind.ENDED, atNanos, null, null, endedBy(frame));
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
