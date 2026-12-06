package services.voice;

import com.google.errorprone.annotations.MustBeClosed;

import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Who speaks on one voice overlay (JF-704): its turns, any number at once, as a barged-in turn winds down beside the one
 * that replaced it; or, alone, a reply none of its utterances asked for, once every turn speaking has ended, so the
 * overlay never gets two turns' frames interleaved.
 */
public final class SpeakingFloor {

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    /** A turn's place on the floor: taken by {@link #take} on the turn's own thread, given back by {@link #close}. */
    public final class Turn implements AutoCloseable {
        private boolean taken;

        private Turn() {}

        /**
         * Take the place, waiting while a reply nobody asked for is spoken; once per turn. Called at the turn's first
         * sentence, not its start: an utterance queued behind the turn whose reply is being spoken would otherwise hold
         * the floor that reply waits on, while the reply's turn holds the conversation the utterance waits on.
         */
        public void take() {
            if (taken) return;
            lock.readLock().lock();
            taken = true;
        }

        @Override
        public void close() {
            if (!taken) return;
            taken = false;
            lock.readLock().unlock();
        }
    }

    /** A turn's place, not yet taken. */
    @MustBeClosed
    public Turn turn() {
        return new Turn();
    }

    /** Whether a reply nobody asked for holds the floor now. */
    public boolean heldAlone() {
        return lock.isWriteLocked();
    }

    /** Run {@code speech} with the floor to itself, once no turn holds a place on it. */
    public void alone(Runnable speech) {
        lock.writeLock().lock();
        try {
            speech.run();
        } finally {
            lock.writeLock().unlock();
        }
    }
}
