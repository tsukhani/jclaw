package agents;

import models.Message;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** How a streamed turn holds its conversation's queue, and with it what may stop the turn (JF-203). */
public sealed interface TurnOwnership {

    /**
     * Takes the queue, or leaves the message queued behind the turn that holds it. {@code cancel} becomes the owner's
     * flag, which an operator stop sets; {@code skipUserAppend} is for a message already saved, a yield's resume.
     * {@code notice} is the {@link BackgroundCompletion} notice a wake's turn takes once it holds the queue, and the
     * wake a busy conversation queues carries it, so the drained turn takes it instead.
     */
    record Acquire(AtomicBoolean cancel, boolean skipUserAppend, @Nullable Long notice) implements TurnOwnership {
        public Acquire(AtomicBoolean cancel, boolean skipUserAppend) {
            this(cancel, skipUserAppend, null);
        }
    }

    /**
     * Owns the queue already at {@code generation}, which a drain handed over: the drained messages' stored rows,
     * {@code pendingIds}, go with the user row, the owner's flag at that generation stops the turn, and its end hands
     * the queue to the next message. {@code notice} is the {@link BackgroundCompletion} notice a drained wake's turn
     * takes before anything else. {@code kind} is the one the drained request's user row is saved with, as it waited
     * in memory, so a request whose stored row was never written keeps it too (JF-955); null for a plain request.
     */
    record Owned(long generation, boolean skipUserAppend, List<Long> pendingIds, @Nullable Long notice,
                 Message.@Nullable Kind kind) implements TurnOwnership {
        // Not compact: javac writes no @Nullable on a compact constructor's Message.Kind parameter to the class file, so
        // NullAway, compiling a caller against that file alone, read kind as non-null.
        public Owned(long generation, boolean skipUserAppend, List<Long> pendingIds, @Nullable Long notice,
                     Message.@Nullable Kind kind) {
            this.generation = generation;
            this.skipUserAppend = skipUserAppend;
            this.pendingIds = List.copyOf(pendingIds);
            this.notice = notice;
            this.kind = kind;
        }

        public Owned(long generation, boolean skipUserAppend, List<Long> pendingIds, @Nullable Long notice) {
            this(generation, skipUserAppend, pendingIds, notice, null);
        }
    }

    /**
     * Runs inside the turn that holds the queue, as an inline subagent child does: it never releases the queue, and
     * its rows are fenced on the owner's generation only while a turn holds it, so a stopped parent drops them.
     */
    record Inline() implements TurnOwnership {}
}
