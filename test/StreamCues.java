import com.google.gson.JsonParser;
import services.ConversationTurnStream;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

/**
 * The cues {@link ConversationTurnStream} sends the views of a conversation (JF-208): {@link #ROWS} when rows were saved
 * there that no turn's frames carry, {@link #QUEUE} when its queue changed. A chat page reads its rows or its queue
 * again on each.
 */
public final class StreamCues {

    public static final String ROWS = "rows";
    public static final String QUEUE = "queue";

    private StreamCues() {}

    /** The cues of {@code type} sent to {@code convId} while {@code body} runs, in order, one entry each. */
    public static List<String> heardWhile(long convId, String type, Runnable body) {
        var heard = new CopyOnWriteArrayList<String>();
        var stop = ConversationTurnStream.observeCuesForTest((id, json) -> {
            if (id == convId && type(json).equals(type)) heard.add(type);
        });
        try {
            body.run();
        } finally {
            stop.run();
        }
        return List.copyOf(heard);
    }

    /**
     * What a view of {@code convId} is sent while {@code body} runs, in order: each frame of its turns as
     * {@code frame <type>} and each cue as {@code cue <type>}.
     */
    public static List<String> viewWhile(long convId, Runnable body) {
        var heard = new CopyOnWriteArrayList<String>();
        BiConsumer<Long, byte[]> frames = (id, json) -> {
            if (id == convId) heard.add("frame " + type(json));
        };
        var stopFrames = ConversationTurnStream.observeFramesForTest(frames);
        var stopTerminals = ConversationTurnStream.observeTerminalFramesForTest(frames);
        var stopCues = ConversationTurnStream.observeCuesForTest((id, json) -> {
            if (id == convId) heard.add("cue " + type(json));
        });
        try {
            body.run();
        } finally {
            stopFrames.run();
            stopTerminals.run();
            stopCues.run();
        }
        return List.copyOf(heard);
    }

    /** A cue's type, from the frame {@link ConversationTurnStream#observeCuesForTest} hands its observer. */
    public static String type(byte[] json) {
        return JsonParser.parseString(new String(json, StandardCharsets.UTF_8)).getAsJsonObject().get("type")
                .getAsString();
    }

    /** {@code n} cues of {@code type}, as {@link #heardWhile} lists them. */
    public static List<String> times(int n, String type) {
        return Collections.nCopies(n, type);
    }
}
