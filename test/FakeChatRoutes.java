import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSink;
import okio.ForwardingSource;
import okio.Okio;
import okio.Pipe;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * The chat routes a load-test client calls, stood in for at the HTTP boundary: {@code GET /api/conversations/{id}/stream}
 * holds a stream open that each {@code POST /api/chat/turn} then writes its turn's frames to, as the script says;
 * {@code GET /api/conversations/{id}/queue} answers whether a turn holds the conversation;
 * {@code POST /api/conversations/{id}/stop} answers stopped; {@code POST /api/chat/stream} answers its turn's frames in
 * its own body. {@link #log} holds every request in order, a turn's start naming its conversation and a stop the turn
 * it names.
 *
 * <p>A started turn with frames holds its conversation until just before its last frame, so a client that reads that
 * frame finds the conversation idle, unless {@link Turn#heldAfterEnd} keeps it busy after the frame, as the server's
 * chat-turn path does. A start that comes while a turn holds the conversation is answered {@code queued}, and its
 * frames go out once that turn lets go. A scripted {@link Turn#queued} turn's stream carries the frames that end the
 * turns in line before it first, as the server's does.
 */
final class FakeChatRoutes implements Interceptor {

    /**
     * What the {@code n}th turn started in a conversation gets: its answer, the frames its conversation's stream then
     * carries ({@code ahead} at once, then its own {@code frames} after {@code framesAfterMs}), and whether the stream
     * closes after them.
     */
    record Turn(int code, String answer, List<String> ahead, List<String> frames, long framesAfterMs,
                boolean closeStream, boolean noAnswer, long heldAfterEndMs) {

        static Turn started(String... frames) {
            return new Turn(200, STARTED, List.of(), List.of(frames), 0, false, false, 0);
        }

        /**
         * Answered {@code queued} at {@code position}: {@code ahead}, the rest of the frames of the turns in line before
         * it, each up to its terminal frame, go out at once, and its own {@code frames} once it drains.
         */
        static Turn queued(int position, List<String> ahead, long drainsAfterMs, String... frames) {
            return new Turn(200, "{\"status\":\"queued\",\"position\":" + position + "}", List.copyOf(ahead),
                    List.of(frames), drainsAfterMs, false, false, 0);
        }

        static Turn answered(int code, String answer) {
            return new Turn(code, answer, List.of(), List.of(), 0, false, false, 0);
        }

        /** Refused with {@code code} after the turn began on the stream, whose frames go out after the answer. */
        static Turn refusedAfterBeginning(int code, long framesAfterMs, String... frames) {
            return new Turn(code, "{\"error\":\"internal_error\"}", List.of(), List.of(frames), framesAfterMs, false,
                    false, 0);
        }

        static Turn unanswered() {
            return new Turn(0, "", List.of(), List.of(), 0, false, true, 0);
        }

        Turn after(long ms) {
            return new Turn(code, answer, ahead, frames, ms, closeStream, noAnswer, heldAfterEndMs);
        }

        Turn thenClose() {
            return new Turn(code, answer, ahead, frames, framesAfterMs, true, noAnswer, heldAfterEndMs);
        }

        Turn heldAfterEnd(long ms) {
            return new Turn(code, answer, ahead, frames, framesAfterMs, closeStream, noAnswer, ms);
        }
    }

    static final String INIT = "{\"type\":\"init\",\"conversationId\":0}";
    static final String FIRST_TOKEN = "{\"timestamp\":\"2026-12-05T00:00:00Z\",\"type\":\"token\",\"content\":\"hi\"}";
    static final String TOKEN = "{\"type\":\"token\",\"content\":\" there\"}";
    static final String COMPLETE = "{\"type\":\"complete\",\"content\":\"hi there\"}";
    static final String ERROR = "{\"type\":\"error\",\"content\":\"The provider refused the request.\"}";
    static final String STOPPED = "{\"type\":\"stopped\"}";

    /** The {@code init} of the turn whose id is {@code turn}, which a stop names. */
    static String initOf(long turn) {
        return "{\"type\":\"init\",\"conversationId\":0,\"turn\":" + turn + "}";
    }

    private static final String STARTED = "{\"status\":\"started\"}";
    private static final String QUEUED = "{\"status\":\"queued\",\"position\":1}";
    private static final MediaType EVENT_STREAM = MediaType.get("text/event-stream");
    private static final MediaType JSON = MediaType.get("application/json");
    private static final Pattern STREAM = Pattern.compile("/api/conversations/(\\d+)/stream");
    private static final Pattern QUEUE = Pattern.compile("/api/conversations/(\\d+)/queue");
    private static final Pattern STOP = Pattern.compile("/api/conversations/(\\d+)/stop");

    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    private final BiFunction<Long, Integer, Turn> script;
    private final int streamStatus;
    private final Map<Long, Pipe> streams = new ConcurrentHashMap<>();
    private final Map<Long, Integer> turnsStarted = new ConcurrentHashMap<>();
    /** The conversations a turn holds now. */
    private final Set<Long> busy = ConcurrentHashMap.newKeySet();
    /** The conversations {@link #hold} holds, apart from {@link #busy}, which a turn's end clears. */
    private final Set<Long> heldOutside = ConcurrentHashMap.newKeySet();
    /** Notified, under its lock, whenever a conversation leaves {@link #busy} or {@link #heldOutside}. */
    private final Object freed = new Object();
    private final AtomicLong ids = new AtomicLong();
    /** Queue polls answered busy, and starts answered queued because a turn held the conversation. */
    final AtomicInteger busyAnswers = new AtomicInteger();
    final AtomicInteger startsWhileBusy = new AtomicInteger();
    /** Trips when a client closes its end of a conversation stream. */
    final CountDownLatch clientClosedAStream = new CountDownLatch(1);
    /** The {@code /queue} answer in place of the real one; a code of 0 for the real one. */
    private volatile int queueAnswerCode;
    private volatile String queueAnswerBody = "";

    /** {@code script} gets the conversation and how many turns it started before this one. */
    FakeChatRoutes(BiFunction<Long, Integer, Turn> script) {
        this(script, 200);
    }

    FakeChatRoutes(BiFunction<Long, Integer, Turn> script, int streamStatus) {
        this.script = script;
        this.streamStatus = streamStatus;
    }

    OkHttpClient client() {
        return new OkHttpClient.Builder().addInterceptor(this).build();
    }

    List<String> logged() {
        synchronized (log) {
            return List.copyOf(log);
        }
    }

    /** Ends every stream still open, so no reader is left waiting on one. */
    void closeAll() {
        streams.values().forEach(Pipe::cancel);
    }

    /** Hold {@code conversation} as a turn this client never started would, one whose stop failed. */
    void hold(long conversation) {
        heldOutside.add(conversation);
    }

    void release(long conversation) {
        synchronized (freed) {
            heldOutside.remove(conversation);
            freed.notifyAll();
        }
    }

    private void free(long conversation) {
        synchronized (freed) {
            busy.remove(conversation);
            freed.notifyAll();
        }
    }

    /** Answer {@code GET /api/conversations/{id}/queue} with {@code code} and {@code body}, or as the server does for 0. */
    void answerQueueWith(int code, String body) {
        queueAnswerCode = code;
        queueAnswerBody = body;
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        var request = chain.request();
        var path = request.url().encodedPath();
        var stream = STREAM.matcher(path);
        if (stream.matches()) {
            long conversation = Long.parseLong(stream.group(1));
            log.add("GET " + path);
            if (streamStatus != 200) return respond(chain, streamStatus, ResponseBody.create("{}", JSON));
            var pipe = new Pipe(1024 * 1024);
            var old = streams.put(conversation, pipe);
            if (old != null) old.cancel();
            var call = chain.call();
            var pipeSource = pipe.source();
            pipeSource.timeout().timeout(20, TimeUnit.MILLISECONDS);
            // A canceled call fails a read blocked on its socket; this does the same for a read blocked on the pipe.
            var source = new ForwardingSource(pipeSource) {
                @Override
                public long read(Buffer sink, long byteCount) throws IOException {
                    while (true) {
                        if (call.isCanceled()) throw new IOException("Canceled");
                        try {
                            return super.read(sink, byteCount);
                        } catch (InterruptedIOException _) {
                            // No frame yet: look at the cancel again.
                        }
                    }
                }

                @Override
                public void close() throws IOException {
                    pipe.cancel();
                    super.close();
                    clientClosedAStream.countDown();
                }
            };
            return respond(chain, 200, ResponseBody.create(Okio.buffer(source), EVENT_STREAM, -1));
        }
        var queue = QUEUE.matcher(path);
        if (queue.matches()) {
            log.add("GET " + path);
            if (queueAnswerCode != 0) return respond(chain, queueAnswerCode, ResponseBody.create(queueAnswerBody, JSON));
            long conversation = Long.parseLong(queue.group(1));
            boolean held = busy.contains(conversation) || heldOutside.contains(conversation);
            if (held) busyAnswers.incrementAndGet();
            return respond(chain, 200, ResponseBody.create("{\"busy\":" + held + ",\"queueSize\":0}", JSON));
        }
        var stop = STOP.matcher(path);
        if (stop.matches()) {
            var named = bodyOf(request);
            log.add("POST " + path + (named.has("turn") ? " turn " + named.get("turn").getAsLong() : ""));
            return respond(chain, 200, ResponseBody.create("{\"stopped\":true}", JSON));
        }
        long conversation = bodyOf(request).get("conversationId").getAsLong();
        int n = turnsStarted.merge(conversation, 1, Integer::sum) - 1;
        var turn = script.apply(conversation, n);
        log.add("POST " + path + " " + conversation);
        if ("/api/chat/stream".equals(path)) {
            var sse = new StringBuilder();
            for (var frame : turn.frames()) sse.append("data: ").append(frame).append("\n\n");
            // A refused request answers with its error body, as the server's ApiResponses.error does, not a stream.
            if (turn.code() != 200 && turn.frames().isEmpty()) {
                return respond(chain, turn.code(), ResponseBody.create(turn.answer(), JSON));
            }
            if (turn.heldAfterEndMs() == 0) {
                return respond(chain, turn.code(), ResponseBody.create(sse.toString(), EVENT_STREAM));
            }
            // The response stays open that long after its last frame.
            var body = new Pipe(1024 * 1024);
            Thread.ofVirtual().start(() -> {
                try (var sink = Okio.buffer(body.sink())) {
                    sink.writeUtf8(sse.toString());
                    sink.flush();
                    // Real time: a client that timed the turn to this close, not to its complete frame, would count it.
                    SimulatedDelay.of(turn.heldAfterEndMs());
                } catch (IOException | InterruptedException _) {
                    // The client stopped reading first.
                }
            });
            return respond(chain, turn.code(), ResponseBody.create(Okio.buffer(body.source()), EVENT_STREAM, -1));
        }
        if (turn.noAnswer()) throw new IOException("no answer");
        var pipe = streams.get(conversation);
        var answer = turn.answer();
        if (pipe != null && (!turn.ahead().isEmpty() || !turn.frames().isEmpty())) {
            boolean waits = heldOutside.contains(conversation) || !busy.add(conversation);
            if (waits && STARTED.equals(answer)) {
                startsWhileBusy.incrementAndGet();
                answer = QUEUED;
            }
            Thread.ofVirtual().start(() -> publish(pipe, conversation, turn, waits));
        }
        return respond(chain, turn.code(), ResponseBody.create(answer, JSON));
    }

    private void publish(Pipe pipe, long conversation, Turn turn, boolean waits) {
        try {
            if (waits) {
                synchronized (freed) {
                    while (heldOutside.contains(conversation) || !busy.add(conversation)) freed.wait();
                }
            }
            BufferedSink sink = Okio.buffer(pipe.sink());
            for (var frame : turn.ahead()) send(sink, frame);
            // Real time, as a model takes it: the client under test times its first token and its turn on the wall clock.
            if (turn.framesAfterMs() > 0) SimulatedDelay.of(turn.framesAfterMs());
            var frames = turn.frames();
            for (int i = 0; i < frames.size(); i++) {
                if (i == frames.size() - 1 && turn.heldAfterEndMs() == 0) free(conversation);
                send(sink, frames.get(i));
            }
            // Real time: a client that counted its wait for the conversation into its next turn would show it there.
            if (turn.heldAfterEndMs() > 0) SimulatedDelay.of(turn.heldAfterEndMs());
            if (turn.closeStream()) sink.close();
        } catch (IOException | InterruptedException _) {
            // The client closed the stream first.
        } finally {
            free(conversation);
        }
    }

    private void send(BufferedSink sink, String frame) throws IOException {
        sink.writeUtf8("id: " + ids.incrementAndGet() + "\ndata: " + frame + "\n\n");
        sink.flush();
    }

    private static JsonObject bodyOf(Request request) throws IOException {
        var buffer = new Buffer();
        if (request.body() != null) request.body().writeTo(buffer);
        return JsonParser.parseString(buffer.readUtf8()).getAsJsonObject();
    }

    private static Response respond(Chain chain, int code, ResponseBody body) {
        return new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(body)
                .build();
    }
}
