package agents;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** How a streamed turn holds its conversation's queue, and with it what may stop the turn (JF-203). */
public sealed interface TurnOwnership {

    /**
     * Takes the queue, or leaves the message queued behind the turn that holds it. {@code cancel} becomes the owner's
     * flag, which an operator stop sets; {@code skipUserAppend} is for a message already saved, a yield's resume.
     */
    record Acquire(AtomicBoolean cancel, boolean skipUserAppend) implements TurnOwnership {}

    /**
     * Owns the queue already at {@code generation}, which a drain handed over: the drained messages' stored rows,
     * {@code pendingIds}, go with the user row, the owner's flag at that generation stops the turn, and its end hands
     * the queue to the next message.
     */
    record Owned(long generation, boolean skipUserAppend, List<Long> pendingIds) implements TurnOwnership {
        public Owned {
            pendingIds = List.copyOf(pendingIds);
        }
    }

    /**
     * Runs inside the turn that holds the queue, as an inline subagent child does: it never releases the queue, and
     * its rows are fenced on the owner's generation only while a turn holds it, so a stopped parent drops them.
     */
    record Inline() implements TurnOwnership {}
}
