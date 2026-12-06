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
     * A turn's place on the floor, claimed with its first reply text and given back by {@link #close} on the turn's own
     * thread. The claim waits for nothing, so the turn's run, which may hold the conversation, makes it; the wait for a
     * reply spoken alone falls to {@link #take}, on the thread that speaks.
     */
    public final class Turn implements AutoCloseable {
        private boolean claimed; // guarded by lock
        private boolean closed; // guarded by lock

        private Turn() {}

        /**
         * Hold a place, from any thread; a no-op once held or closed. Made when the turn's reply text first comes,
         * before its run gives up the conversation: a reply that waits on the conversation must not reach the floor
         * ahead of the turn that held it. Not at the turn's start: an utterance queued behind the turn whose reply is
         * being spoken would hold the floor that reply waits on, while the reply's turn holds the conversation it waits
         * on.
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

        /** {@link #claim}, then wait while a reply nobody asked for is spoken: before the turn's first frame. */
        public void take() {
            lock.lock();
            try {
                claim();
                while (alone) changed.awaitUninterruptibly();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            lock.lock();
            try {
                closed = true;
                if (!claimed) return;
                claimed = false;
                if (--places == 0) changed.signalAll();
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
