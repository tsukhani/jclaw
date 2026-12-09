import services.NotificationBus;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The {@code conversation.busy} payloads ConversationQueue publishes, which ConversationTopics reads a turn's end from.
 * The conversation stream's queue cue goes out with each ({@link StreamCues}), and is what a chat tab reads its queue
 * again on (JF-208).
 */
public final class BusyAnnouncements {

    private BusyAnnouncements() {}

    /** The payloads published for {@code convId} while {@code body} runs, in order. */
    public static List<Map<String, Object>> heardWhile(long convId, Runnable body) {
        var heard = new CopyOnWriteArrayList<Map<String, Object>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_BUSY.equals(type)
                    && Long.valueOf(convId).equals(data.get("conversationId"))) heard.add(data);
        });
        try {
            body.run();
        } finally {
            unsubscribe.run();
        }
        return List.copyOf(heard);
    }

    public static Map<String, Object> busy(long convId, boolean busy) {
        return Map.of("conversationId", convId, "busy", busy);
    }
}
