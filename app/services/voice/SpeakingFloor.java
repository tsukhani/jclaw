package services.voice;

import com.google.errorprone.annotations.MustBeClosed;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Who speaks on one voice overlay (JF-704): its turns, any number at once, as a barged-in turn winds down beside the one
 * that replaced it; or, alone, a reply none of its utterances asked for, once every turn holding a place has ended, so
 * the overlay never gets two turns' frames interleaved.
 */
public final class SpeakingFloor {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private int places; // guarded by lock
    private volatile boolean alone; // written under lock

    /**
     * A turn's place on the floor: claimed as the operator starts saying its utterance, given back while the utterance
     * waits in the conversation's queue, claimed again as its queued reply arrives, and given back by {@link #close},
     * or once the speech proves too short to be an utterance. Held from the speech's start, so a reply is not spoken
     * over the operator, nor while the utterance is transcribed, whose transcript frame would land among the reply's;
     * given back while queued, as the reply's turn holds the conversation the utterance waits on. A reply is spoken
     * before its turn gives the conversation up, and a turn speaks only once it has held the conversation, so a turn
     * never waits for the floor.
     */
    public final class Turn implements AutoCloseable {
        private boolean claimed; // guarded by lock
        private boolean closed; // guarded by lock

        private Turn() {}

        /**
         * Hold a place, from any thread; a no-op while held or once closed. Never waits: the queue's drain claims it
         * while it holds the conversation.
         */
        public void claim() {
            lock.lock();
            try {
                if (claimed || closed) return;
                claimed = true;
                places++;
            } finally {
                lock.unlock();
            }
        }

        /**
         * Give the place back until the next {@link #claim}, from any thread; a no-op unless held. Never waits: the queue
         * gives it back under its lock.
         */
        public void release() {
            lock.lock();
            try {
                if (!claimed) return;
                claimed = false;
                if (--places == 0) changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                closed = true;
                release();
            } finally {
                lock.unlock();
            }
        }
    }

    /** A turn's place, not yet claimed. */
    @MustBeClosed
    public Turn turn() {
        return new Turn();
    }

    /**
     * Hold a place at once, from any thread, until what this returns is run. Never waits: a stop's cancel holds one for
     * the frames its action has yet to send.
     */
    @SuppressWarnings("MustBeClosed") // what it returns closes it
    public Runnable hold() {
        var place = turn();
        place.claim();
        return place::close;
    }

    /** Whether a reply nobody asked for holds the floor now. */
    public boolean heldAlone() {
        return alone;
    }

    /** Run {@code speech} with the floor to itself, once no turn holds a place on it. */
    public void alone(Runnable speech) {
        lock.lock();
        try {
            while (places > 0 || alone) changed.awaitUninterruptibly();
            alone = true;
        } finally {
            lock.unlock();
        }
        try {
            speech.run();
        } finally {
            lock.lock();
            try {
                alone = false;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }
}
