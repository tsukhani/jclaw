import models.Conversation;
import models.InterruptedRequest;
import org.jspecify.annotations.Nullable;
import services.InterruptedRequests;
import services.Tx;
import utils.AppClock;

import java.time.Duration;

/** A web conversation's Interrupted list, as earlier stops filled it. */
public final class InterruptedRequestsFixture {

    /**
     * A files column that is no JSON list: the stop that drops its row past the limit deletes it, then throws reading
     * which staged files to delete with it.
     */
    public static final String UNREADABLE_FILES = "not a list of files";

    private InterruptedRequestsFixture() {}

    /**
     * Lists {@link InterruptedRequests#MAX} stopped requests on {@code convo}, "R1" the oldest and "R20" the newest, an
     * hour back, so the next stop drops R1. R1's files column holds {@code r1Files}; null for none.
     */
    public static void fillToTheLimit(Conversation convo, @Nullable String r1Files) {
        var first = AppClock.now().minus(Duration.ofHours(1));
        Tx.run(() -> {
            Conversation managed = Conversation.findById(convo.id);
            for (int i = 1; i <= InterruptedRequests.MAX; i++) {
                var row = new InterruptedRequest();
                row.conversation = managed;
                row.agent = managed.agent;
                row.channelType = managed.channelType;
                row.peerId = managed.peerId;
                row.text = "R" + i;
                row.attachments = i == 1 ? r1Files : null;
                row.interruptedAt = first.plusSeconds(i);
                row.save();
            }
        });
    }
}
