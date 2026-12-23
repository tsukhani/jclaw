package services;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The size and newest change of each workspace folder a counted listing shows as a closed row, as last
 * counted. Walking a large folder takes seconds (the 247k entries of one agent's workspace took 2.5 s,
 * 2026-12-22), so a read serves a folder's last count at once and, once that count is {@code maxAge}
 * old, queues a recount behind it: a later read gets the new count. Only a folder with no count yet is
 * walked while the read waits, as on the first listing after a restart. Recounts run one at a time on
 * one thread, so a listing whose hundred folders all came due costs one core, not a hundred.
 *
 * <p>{@link #forget} drops the counts at, above and under a path JClaw changed, so those folders are
 * walked afresh, and a walk such a change overlaps keeps nothing. A change made around
 * {@link WorkspaceFiles}, such as a command a coding run ran, shows once a recount lands.
 */
public final class WorkspaceFolderCounts {

    /** Counts one folder's whole subtree, {@code root} being the workspace it lies in. */
    @FunctionalInterface
    public interface Walk {
        WorkspaceFiles.Subtree count(Path root, Path dir) throws IOException;
    }

    private record Count(WorkspaceFiles.Subtree subtree, Instant countedAt) {}

    // Stamped when queued, on the reader's thread: the clock a test binds does not reach the recount's thread.
    private record Job(Path root, Path dir, Instant requestedAt) {}

    /** A walk in progress; {@code changed} is set, under the instance lock, by a {@link #forget} that touches it. */
    private static final class Walking {
        final Path dir;
        boolean changed;

        Walking(Path dir) {
            this.dir = dir;
        }
    }

    private final Walk walk;
    private final Duration maxAge;
    private final Cache<Path, Count> counts;
    private final Set<Walking> walking = ConcurrentHashMap.newKeySet();
    private final Set<Path> queued = ConcurrentHashMap.newKeySet();
    private final Queue<Job> pending = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean draining = new AtomicBoolean();

    public WorkspaceFolderCounts(Walk walk, Duration maxAge, long maxFolders) {
        this.walk = walk;
        this.maxAge = maxAge;
        this.counts = Caffeine.newBuilder().maximumSize(maxFolders).build();
    }

    /**
     * {@code dir}'s last count, walking it now only when it has none; one {@code maxAge} old is recounted
     * behind the call.
     *
     * @throws IOException when the folder has no count and the walk fails
     */
    public WorkspaceFiles.Subtree countOf(Path root, Path dir) throws IOException {
        var now = AppClock.now();
        var last = counts.getIfPresent(dir);
        if (last == null) return walkAndKeep(root, dir, now);
        if (!now.isBefore(last.countedAt().plus(maxAge))) queue(new Job(root, dir, now));
        return last.subtree();
    }

    /** Drops the counts of {@code changed}, of every folder above it and of every folder under it. */
    public synchronized void forget(Path changed) {
        for (var w : walking) {
            if (touches(changed, w.dir)) w.changed = true;
        }
        counts.asMap().keySet().removeIf(dir -> touches(changed, dir));
    }

    private static boolean touches(Path changed, Path dir) {
        return changed.startsWith(dir) || dir.startsWith(changed);
    }

    private WorkspaceFiles.Subtree walkAndKeep(Path root, Path dir, Instant countedAt) throws IOException {
        var mine = new Walking(dir);
        walking.add(mine);
        try {
            var subtree = walk.count(root, dir);
            synchronized (this) {
                if (!mine.changed) counts.put(dir, new Count(subtree, countedAt));
            }
            return subtree;
        } finally {
            walking.remove(mine);
        }
    }

    private void queue(Job job) {
        if (!queued.add(job.dir())) return;
        pending.add(job);
        if (draining.compareAndSet(false, true)) Thread.ofVirtual().name("workspace-folder-counts").start(this::drain);
    }

    // The flag drops even when an Error ends the thread, so the next queued recount starts a new one.
    private void drain() {
        do {
            try {
                for (Job job; (job = pending.poll()) != null; ) recount(job);
            } finally {
                draining.set(false);
            }
        } while (!pending.isEmpty() && draining.compareAndSet(false, true));
    }

    private void recount(Job job) {
        try {
            walkAndKeep(job.root(), job.dir(), job.requestedAt());
        } catch (IOException | RuntimeException _) {
            // The last count stays, and the next read that finds it due queues another recount.
        } finally {
            queued.remove(job.dir());
        }
    }
}
