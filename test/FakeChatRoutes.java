import com.google.gson.JsonParser;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * The chat routes a load-test client calls, stood in for at the HTTP boundary: {@code GET /api/conversations/{id}/stream}
 * holds a stream open that each {@code POST /api/chat/turn} then writes its turn's frames to, as the script says;
 * {@code POST /api/conversations/{id}/stop} answers stopped; {@code POST /api/chat/stream} answers its turn's frames in
 * its own body. {@link #log} holds every request in order, a turn's start naming its conversation.
 */
final class FakeChatRoutes implements Interceptor {

    /**
     * What the {@code n}th turn started in a conversation gets: its answer, the frames its conversation's stream then
     * carries, after {@code framesAfterMs}, and whether the stream closes after them.
     */
    record Turn(int code, String answer, List<String> frames, long framesAfterMs, boolean closeStream,
                boolean noAnswer) {

        static Turn started(String... frames) {
            return new Turn(200, "{\"status\":\"started\"}", List.of(frames), 0, false, false);
        }

        static Turn queued(long drainsAfterMs, String... frames) {
            return new Turn(200, "{\"status\":\"queued\",\"position\":1}", List.of(frames), drainsAfterMs, false, false);
        }

        static Turn answered(int code, String answer) {
            return new Turn(code, answer, List.of(), 0, false, false);
        }

        static Turn unanswered() {
            return new Turn(0, "", List.of(), 0, false, true);
        }

        Turn after(long ms) {
            return new Turn(code, answer, frames, ms, closeStream, noAnswer);
        }

        Turn thenClose() {
            return new Turn(code, answer, frames, framesAfterMs, true, noAnswer);
        }
    }

    static final String INIT = "{\"type\":\"init\",\"conversationId\":0}";
    static final String FIRST_TOKEN = "{\"timestamp\":\"2026-12-05T00:00:00Z\",\"type\":\"token\",\"content\":\"hi\"}";
    static final String TOKEN = "{\"type\":\"token\",\"content\":\" there\"}";
    static final String COMPLETE = "{\"type\":\"complete\",\"content\":\"hi there\"}";
    static final String ERROR = "{\"type\":\"error\",\"content\":\"The provider refused the request.\"}";
    static final String STOPPED = "{\"type\":\"stopped\"}";

    private static final MediaType EVENT_STREAM = MediaType.get("text/event-stream");
    private static final MediaType JSON = MediaType.get("application/json");
    private static final Pattern STREAM = Pattern.compile("/api/conversations/(\\d+)/stream");
    private static final Pattern STOP = Pattern.compile("/api/conversations/(\\d+)/stop");

    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    private final BiFunction<Long, Integer, Turn> script;
    private final int streamStatus;
    private final Map<Long, Pipe> streams = new ConcurrentHashMap<>();
    private final Map<Long, Integer> turnsStarted = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();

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
                }
            };
            return respond(chain, 200, ResponseBody.create(Okio.buffer(source), EVENT_STREAM, -1));
        }
        var stop = STOP.matcher(path);
        if (stop.matches()) {
            log.add("POST " + path);
            return respond(chain, 200, ResponseBody.create("{\"stopped\":true}", JSON));
        }
        long conversation = conversationOf(request);
        int n = turnsStarted.merge(conversation, 1, Integer::sum) - 1;
        var turn = script.apply(conversation, n);
        log.add("POST " + path + " " + conversation);
        if ("/api/chat/stream".equals(path)) {
            var sse = new StringBuilder();
            for (var frame : turn.frames()) sse.append("data: ").append(frame).append("\n\n");
            return respond(chain, turn.code(), ResponseBody.create(sse.toString(), EVENT_STREAM));
        }
        if (turn.noAnswer()) throw new IOException("no answer");
        var pipe = streams.get(conversation);
        if (pipe != null && !turn.frames().isEmpty()) {
            Thread.ofVirtual().start(() -> publish(pipe, turn));
        }
        return respond(chain, turn.code(), ResponseBody.create(turn.answer(), JSON));
    }

    private void publish(Pipe pipe, Turn turn) {
        try {
            if (turn.framesAfterMs() > 0) Thread.sleep(turn.framesAfterMs());
            BufferedSink sink = Okio.buffer(pipe.sink());
            for (var frame : turn.frames()) {
                sink.writeUtf8("id: " + ids.incrementAndGet() + "\ndata: " + frame + "\n\n");
                sink.flush();
            }
            if (turn.closeStream()) sink.close();
        } catch (IOException | InterruptedException _) {
            // The client closed the stream first.
        }
    }

    private static long conversationOf(okhttp3.Request request) throws IOException {
        var buffer = new Buffer();
        if (request.body() != null) request.body().writeTo(buffer);
        return JsonParser.parseString(buffer.readUtf8()).getAsJsonObject().get("conversationId").getAsLong();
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
