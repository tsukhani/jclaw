package services.scrape;

import agents.BackgroundCompletion;
import jakarta.persistence.PersistenceException;
import models.Agent;
import models.Conversation;
import models.ScrapeJob;
import models.ScrapeJobPage;
import models.ScrapeJobVersion;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.BackgroundWork;
import services.EventLogger;
import services.Tx;
import services.WorkspaceFiles;
import tools.WebScrapeTool;
import tools.scrape.CrawlListener;
import tools.scrape.PageHarvest;
import tools.scrape.ScrapeJobRequest;
import tools.scrape.ScrapeOutput;
import tools.scrape.WebScrapeSettings;
import utils.AppClock;
import utils.GsonHolder;
import utils.UniqueViolations;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs {@link ScrapeJob}s: a crawl that keeps going after the turn that asked for it (JCLAW-1272).
 *
 * <p>The video job is the model, with one difference that shapes everything here: a video renders at
 * the provider and JClaw only polls it, while a scrape job's work runs in this process. So the job
 * owns a thread, and a restart stops it. {@link #ACTIVE} is this process's own record of which jobs
 * it is running, which is what lets {@link #reconcile} tell a live RUNNING row from one an earlier
 * process left behind without guessing from its age.
 *
 * <p>A job is stopped, to cancel or to pause it, with a flag its crawl reads before each fetch, never
 * by interrupting its thread: the thread writes to H2, and an interrupt closes the database file's
 * channel. Every page it reads is kept with what the crawl learned from it, so a job that stopped
 * short continues from the pages it has rather than from its seed.
 *
 * <p>An agent has one job for an address (JF-1829). One that has ended can be run again, which starts
 * from nothing, and {@link ScrapeVersions} keeps what each run read.
 */
public final class ScrapeJobService {

    /** {@code Message.messageKind} of the message that tells a conversation its job ended. */
    public static final String MESSAGE_KIND_COMPLETE = "scrape_job_complete";

    /**
     * A job the app leaves running is continued on its own until this many interruptions, then waits to
     * be resumed, so a job that takes the app down with it cannot do so for ever.
     */
    public static final int MAX_INTERRUPTIONS = 3;

    static final String EVENT_CATEGORY = "scrape";
    private static final String STOPPED = "stopped on request";
    private static final String PAUSED = "paused";
    private static final String OF_RUN = "job = ?1 AND runNumber = ?2";

    /** Runs a job's crawl, from the start or from where an earlier run of it stopped. */
    @FunctionalInterface
    public interface Crawler {
        WebScrapeTool.JobCrawl crawl(ScrapeJobRequest request, CrawlListener listener, CrawlListener.Resume resume);
    }

    /** What happens after the completion message is posted: a turn that reads it and answers. */
    @FunctionalInterface
    public interface CompletionTurn {
        void run(Agent agent, Conversation conversation, Long notice, boolean ownerInitiated);
    }

    private record Collaborators(Crawler crawler, CompletionTurn turn) {}

    private static final Collaborators PRODUCTION = new Collaborators(
            (request, listener, resume) -> new WebScrapeTool().crawlForJob(request, listener, resume),
            BackgroundCompletion::wake);

    /**
     * Chosen when a job is submitted and kept until it ends, so however often it is paused and resumed
     * it runs with the same ones. That is what lets a test drive its own jobs while real ones an earlier
     * test class submitted still run in the same JVM. A process that restarts has none, and uses {@link #PRODUCTION}.
     */
    private static final Map<Long, Collaborators> COLLABORATORS = new ConcurrentHashMap<>();

    private static final Map<Long, Running> ACTIVE = new ConcurrentHashMap<>();

    /** Held while jobs are started, stopped, paused, reconciled or deleted, so none of those interleave. */
    private static final Object LOCK = new Object();

    private enum Stop { NONE, PAUSE, CANCEL }

    private static final class Running {
        final Long jobId;
        volatile Stop stop = Stop.NONE;
        /** Set under the row's lock as the outcome is recorded: the thread is still there, its crawl is over. */
        volatile boolean ended;
        /** The row's runtime when this run started, which each page it records then rewrites; null until it starts. */
        volatile @Nullable Long runtimeAtStart;

        Running(Long jobId) {
            this.jobId = jobId;
        }

        /** A cancel outranks a pause asked for before it. */
        void request(Stop requested) {
            if (stop != Stop.CANCEL) stop = requested;
        }
    }

    private ScrapeJobService() {}

    /** @param created false when the agent has a job for the address already, which {@code job} then is, unchanged */
    public record Submission(ScrapeJob job, boolean created) {}

    /**
     * Queue a job and start it once the row is committed, if a slot is free, unless the agent has one for the address.
     * It commits on its own, apart from a caller's transaction, so a start that loses the race for the address to
     * another dooms nothing of the caller's.
     *
     * @param conversationId told when the job ends; null for one started from the form or a task
     * @param ownerInitiated whether the asking turn was proven to come from the binding owner, which
     *                       the completion turn keeps rather than widens
     */
    public static Submission submit(Agent agent, @Nullable Long conversationId, ScrapeJobRequest request,
                                    boolean ownerInitiated) {
        try {
            return Tx.inOwnTransaction(() -> {
                var there = at(agent, request);
                return there != null ? new Submission(there, false)
                        : new Submission(create(agent, conversationId, request, ownerInitiated, PRODUCTION), true);
            });
        } catch (PersistenceException e) {
            if (!UniqueViolations.causedBy(e)) throw e;
            // Another start took the address first, and has committed: the insert waited for it.
            var there = Tx.inOwnTransaction(() -> at(agent, request));
            if (there == null) throw e;
            return new Submission(there, false);
        }
    }

    private static @Nullable ScrapeJob at(Agent agent, ScrapeJobRequest request) {
        return ScrapeJob.find("agent.id = ?1 AND addressHash = ?2", agent.id,
                ScrapeAddress.hash(request.url().toString())).first();
    }

    /**
     * {@link #submit} with the crawl and the completion turn replaced, for this job only, in the caller's transaction
     * and for an address the agent has no job for.
     */
    // Public because Play's tests live in the default package.
    public static ScrapeJob submitForTest(Agent agent, @Nullable Long conversationId, ScrapeJobRequest request,
                                          boolean ownerInitiated, Crawler crawler, CompletionTurn turn) {
        return create(agent, conversationId, request, ownerInitiated, new Collaborators(crawler, turn));
    }

    private static ScrapeJob create(Agent agent, @Nullable Long conversationId, ScrapeJobRequest request,
                                    boolean ownerInitiated, Collaborators collaborators) {
        // The job saves its pages in the workspace, so a refused one is said now rather than after the crawl.
        WorkspaceFiles.workspacePath(agent.name);
        var job = Tx.run(() -> {
            var created = new ScrapeJob();
            created.agent = Agent.findById(agent.id);
            created.url = request.url().toString();
            created.options = GsonHolder.GSON.toJson(request.toJson());
            created.save();
            queue(created, conversationId, request, ownerInitiated, collaborators);
            return created;
        });
        EventLogger.info(EVENT_CATEGORY, agent.name, null,
                "Scrape job %d queued for %s".formatted(job.id, job.url));
        return job;
    }

    /** Puts {@code job}'s run {@link ScrapeJob#runNumber} in the queue, with nothing of the run before it left. */
    private static void queue(ScrapeJob job, @Nullable Long conversationId, ScrapeJobRequest request,
                              boolean ownerInitiated, Collaborators collaborators) {
        job.conversation = conversationId == null ? null : Conversation.findById(conversationId);
        job.ownerInitiated = ownerInitiated;
        job.options = GsonHolder.GSON.toJson(request.toJson());
        job.folder = ScrapeJobFiles.runFolder(job.id, job.runNumber);
        job.state = ScrapeJob.State.PENDING;
        job.pagesRead = 0;
        job.pagesFetched = 0;
        job.pagesDiscovered = 0;
        job.runtimeMillis = 0;
        job.interruptions = 0;
        job.stopReason = null;
        job.errorMessage = null;
        job.summary = null;
        job.egress = null;
        job.askedAt = AppClock.now();
        job.startedAt = null;
        job.completedAt = null;
        job.save();
        BackgroundWork.announce(job);
        COLLABORATORS.put(job.id, collaborators);
        // After the commit, or the thread that starts it could look for a row it cannot see yet.
        Tx.afterCommit(ScrapeJobService::dispatchSoon);
    }

    public enum AgainResult { QUEUED, NOT_ENDED, NOT_FOUND }

    /**
     * Run an ended job again, reading every page afresh (JF-1829). Its versions stay, and the latest stays the latest
     * until this run finishes.
     *
     * @param conversationId as {@link #submit} takes it; the run has nothing of an earlier run's
     * @param ownerInitiated as {@link #submit} takes it
     */
    public static AgainResult runAgain(Long id, @Nullable Long conversationId, ScrapeJobRequest request,
                                       boolean ownerInitiated) {
        return runAgain(id, conversationId, request, ownerInitiated, PRODUCTION);
    }

    /** {@link #runAgain} with the crawl and the completion turn replaced, for this run only. */
    public static AgainResult runAgainForTest(Long id, @Nullable Long conversationId, ScrapeJobRequest request,
                                              boolean ownerInitiated, Crawler crawler, CompletionTurn turn) {
        return runAgain(id, conversationId, request, ownerInitiated, new Collaborators(crawler, turn));
    }

    private static AgainResult runAgain(Long id, @Nullable Long conversationId, ScrapeJobRequest request,
                                        boolean ownerInitiated, Collaborators collaborators) {
        synchronized (LOCK) {
            return Tx.run(() -> {
                var job = ScrapeVersions.locked(id);
                if (job == null) return AgainResult.NOT_FOUND;
                if (!job.state.terminal()) return AgainResult.NOT_ENDED;
                WorkspaceFiles.workspacePath(job.agent.name);
                if (!ScrapeAddress.same(job.url, request.url().toString())) {
                    throw new IllegalArgumentException("Scrape job %d is of another address".formatted(id));
                }
                // One an upgrade could not give its version: its pages are no failed run's to clear.
                if (ScrapeVersions.latest(id) == null) ScrapeVersions.keep(job);
                clearUnkept(job);
                job.url = request.url().toString();
                job.runNumber++;
                queue(job, conversationId, request, ownerInitiated, collaborators);
                EventLogger.info(EVENT_CATEGORY, job.agent.name, null,
                        "Scrape job %d queued again for %s, as version %d".formatted(id, request.url(), job.runNumber));
                return AgainResult.QUEUED;
            });
        }
    }

    /** A run that left no version keeps its pages only until the next run, to show why it failed. */
    private static void clearUnkept(ScrapeJob job) {
        if (ScrapeVersions.numbered(job.id, job.runNumber) != null) return;
        ScrapeJobPage.delete(OF_RUN, job, job.runNumber);
        var agentName = job.agent.name;
        var folder = job.runFolder();
        Tx.afterCommit(() -> ScrapeJobFiles.deleteRun(agentName, folder));
    }

    /** What the latest version ran with, else the last run: what a run again repeats unless it is given other options. */
    public static ScrapeJobRequest optionsToRepeat(ScrapeJob job) {
        var latest = ScrapeVersions.latest(job.id);
        return ScrapeJobRequest.fromJson(latest == null ? job.options : latest.options);
    }

    public enum Answer {
        /** The agent had no job for the address. */
        STARTED,
        /** It had one that had ended, which runs again with the options asked for. */
        RUNS_AGAIN,
        /** It has one that has not ended, which is left as it is. */
        NOT_ENDED,
        /** It has one that was not asked for here, and whoever asks is not the operator or the binding's owner. */
        NOT_THEIRS
    }

    /**
     * @param job          the agent's job for the address, as it is now
     * @param conversation told when the job's run ends; null when none is
     * @param latest       the job's latest version; null when it has none
     */
    public record Asked(Answer answer, ScrapeJob job, @Nullable Long conversation, @Nullable ScrapeJobVersion latest) {}

    /**
     * An agent's {@code web_scrape}: start a job for the address, or run again the one the agent has.
     *
     * @param guest whether someone other than the operator or the binding's owner asks. A guest runs again only a job
     *              whose last run a guest asked for in this same chat: any other is the owner's, and a guest's run would
     *              take the place of its latest version.
     */
    public static Asked ask(Agent agent, @Nullable Long conversationId, ScrapeJobRequest request,
                            boolean ownerInitiated, boolean guest) {
        while (true) {
            var submission = submit(agent, conversationId, request, ownerInitiated);
            var id = submission.job().id;
            var answer = Answer.STARTED;
            if (!submission.created()) {
                answer = guest && !lastAskedByAGuestIn(id, conversationId) ? Answer.NOT_THEIRS
                        : answerOf(runAgain(id, conversationId, request, ownerInitiated));
            }
            var asked = answer == null ? null : asked(answer, id);
            if (asked != null) return asked;
            // Deleted since it was found, which freed the address.
        }
    }

    private static boolean lastAskedByAGuestIn(Long id, @Nullable Long conversationId) {
        return Tx.run(() -> ScrapeJob.count("id = ?1 AND ownerInitiated = false AND conversation.id = ?2",
                id, conversationId)) > 0;
    }

    private static @Nullable Answer answerOf(AgainResult again) {
        return switch (again) {
            case QUEUED -> Answer.RUNS_AGAIN;
            case NOT_ENDED -> Answer.NOT_ENDED;
            case NOT_FOUND -> null;
        };
    }

    private static @Nullable Asked asked(Answer answer, Long id) {
        return Tx.run(() -> {
            ScrapeJob job = ScrapeJob.findById(id);
            if (job == null) return null;
            var chat = job.conversation == null ? null : job.conversation.id;
            return new Asked(answer, job, chat, ScrapeVersions.latest(id));
        });
    }

    /** Off the committing thread: a commit callback is no place to open the next transaction. */
    private static void dispatchSoon() {
        Thread.ofVirtual().name("scrape-dispatch").inheritInheritableThreadLocals(false)
                .start(ScrapeJobService::dispatch);
    }

    /** One pass of the scheduler: continue what an earlier process left running, then start what waits. */
    public static void tickOnce() {
        reconcile();
        dispatch();
    }

    /** Start waiting jobs, the one asked for first ahead, until every slot is taken. */
    public static void dispatch() {
        synchronized (LOCK) {
            int room = WebScrapeSettings.jobMaxConcurrent() - ACTIVE.size();
            if (room <= 0) return;
            var pending = Tx.run(() -> idsIn(ScrapeJob.State.PENDING));
            for (var id : pending) {
                if (room <= 0) break;
                if (ACTIVE.containsKey(id)) continue;
                var running = new Running(id);
                ACTIVE.put(id, running);
                // Not inheriting: the job outlives the turn that queued it, and must not carry that
                // turn's owner or task-fire origin into work it no longer supervises.
                Thread.ofVirtual().name("scrape-job-" + id).inheritInheritableThreadLocals(false)
                        .start(() -> run(running));
                room--;
            }
        }
    }

    /**
     * Continue every RUNNING job this process is not running. Only an earlier process, or a run whose
     * outcome could not be recorded, leaves one: a job is in {@link #ACTIVE} before its row says
     * RUNNING, and leaves it only after its row says how it stopped. It goes back to the queue and
     * resumes from its pages, until {@link #MAX_INTERRUPTIONS}, when it is INTERRUPTED instead.
     *
     * @return how many were found
     */
    public static int reconcile() {
        synchronized (LOCK) {
            var running = Tx.run(() -> idsIn(ScrapeJob.State.RUNNING));
            int found = 0;
            for (var id : running) {
                if (ACTIVE.containsKey(id)) continue;
                if (Boolean.TRUE.equals(Tx.run(() -> requeue(id)))) found++;
            }
            return found;
        }
    }

    private static List<Long> idsIn(ScrapeJob.State state) {
        // Not by id alone: a job that runs again keeps its id, and would pass those asked for before it.
        List<ScrapeJob> jobs = ScrapeJob.find("state = ?1 ORDER BY COALESCE(askedAt, createdAt), id", state).fetch();
        return jobs.stream().map(job -> job.id).toList();
    }

    private static boolean requeue(Long id) {
        var job = ScrapeVersions.locked(id);
        if (job == null || job.state != ScrapeJob.State.RUNNING) return false;
        job.interruptions++;
        if (job.interruptions >= MAX_INTERRUPTIONS) {
            writeCombinedQuietly(job, "Read %d page%s from %s before it was interrupted.\n"
                    .formatted(job.pagesRead, job.pagesRead == 1 ? "" : "s", job.url));
            job.state = ScrapeJob.State.INTERRUPTED;
            job.stopReason = "interrupted %d times while running; resume it to continue".formatted(job.interruptions);
            EventLogger.warn(EVENT_CATEGORY, "Scrape job %d was left running %d times; it waits to be resumed"
                    .formatted(id, job.interruptions));
        } else {
            job.state = ScrapeJob.State.PENDING;
            job.stopReason = null;
            EventLogger.info(EVENT_CATEGORY, "Scrape job %d was left running; it continues from its %d pages"
                    .formatted(id, job.pagesRead));
        }
        job.save();
        BackgroundWork.announce(job);
        return true;
    }

    public enum PauseResult { PAUSING, PAUSED, NOT_ACTIVE, NOT_FOUND }

    /**
     * Pause a job. A running one finishes the fetches already in flight, starts no more, and keeps its
     * place; a waiting one leaves the queue until it is resumed.
     */
    public static PauseResult pause(Long id) {
        synchronized (LOCK) {
            return Tx.run(() -> {
                var job = ScrapeVersions.locked(id);
                if (job == null) return PauseResult.NOT_FOUND;
                var running = crawling(id);
                if (running != null) {
                    running.request(Stop.PAUSE);
                    return PauseResult.PAUSING;
                }
                // PENDING, or a RUNNING row no process is running: neither has a crawl to wind down.
                if (!job.state.active()) return PauseResult.NOT_ACTIVE;
                job.state = ScrapeJob.State.PAUSED;
                job.stopReason = PAUSED;
                job.save();
                BackgroundWork.announce(job);
                return PauseResult.PAUSED;
            });
        }
    }

    public enum ResumeResult { RESUMED, NOT_PAUSED, NOT_FOUND }

    /** Put a paused or interrupted job back in the queue; it continues from the pages it has. */
    public static ResumeResult resume(Long id) {
        synchronized (LOCK) {
            return Tx.run(() -> {
                var job = ScrapeVersions.locked(id);
                if (job == null) return ResumeResult.NOT_FOUND;
                if (job.state != ScrapeJob.State.PAUSED && job.state != ScrapeJob.State.INTERRUPTED) {
                    return ResumeResult.NOT_PAUSED;
                }
                job.state = ScrapeJob.State.PENDING;
                job.stopReason = null;
                job.interruptions = 0;
                job.save();
                BackgroundWork.announce(job);
                Tx.afterCommit(ScrapeJobService::dispatchSoon);
                return ResumeResult.RESUMED;
            });
        }
    }

    public enum CancelResult { STOPPING, CANCELLED, ALREADY_FINISHED, NOT_FOUND }

    /**
     * End a job's run. A running one finishes the fetches already in flight and starts no more; a
     * waiting, paused or interrupted one ends where it is.
     */
    public static CancelResult cancel(Long id) {
        synchronized (LOCK) {
            return Tx.run(() -> {
                var job = ScrapeVersions.locked(id);
                if (job == null) return CancelResult.NOT_FOUND;
                var running = crawling(id);
                if (running != null) {
                    running.request(Stop.CANCEL);
                    // Every open page shows it stopping until the crawl winds down.
                    BackgroundWork.announce(job);
                    return CancelResult.STOPPING;
                }
                if (job.state.terminal()) return CancelResult.ALREADY_FINISHED;
                if (job.pagesRead > 0) writeCombinedQuietly(job, header(job));
                job.state = ScrapeJob.State.CANCELLED;
                job.stopReason = STOPPED;
                end(job);
                return CancelResult.CANCELLED;
            });
        }
    }

    /** The thread crawling for a job whose row the caller has locked, or null when none is. */
    private static @Nullable Running crawling(Long id) {
        var running = ACTIVE.get(id);
        return running == null || running.ended ? null : running;
    }

    /** Whether a cancel was asked of a job this process is running, which still finishes its fetches in flight. */
    public static boolean stopping(Long id) {
        var running = crawling(id);
        return running != null && running.stop == Stop.CANCEL;
    }

    /**
     * The time {@code job} has spent running as of {@code now}, leaving out the time it waited or was paused. While
     * this process runs it, that is the runtime its row held when this run started plus the time since; otherwise it
     * is the row's, which a RUNNING row no process runs stopped adding to at its last page.
     */
    public static long runtimeMillis(ScrapeJob job, Instant now) {
        var running = ACTIVE.get(job.id);
        var atStart = running == null ? null : running.runtimeAtStart;
        if (atStart == null || job.state != ScrapeJob.State.RUNNING || job.startedAt == null) return job.runtimeMillis;
        return atStart + Duration.between(job.startedAt, now).toMillis();
    }

    public enum DeleteResult { DELETED, NOT_FINISHED, NOT_FOUND }

    /** Delete a job that is not queued or running, with all its versions, their pages and their folders. */
    public static DeleteResult delete(Long id) {
        synchronized (LOCK) {
            return Tx.run(() -> {
                var job = ScrapeVersions.locked(id);
                if (job == null) return DeleteResult.NOT_FOUND;
                if (crawling(id) != null || job.state.active()) return DeleteResult.NOT_FINISHED;
                var agentName = job.agent.name;
                // The versions an upgrade took from other jobs still have those jobs' folders.
                var folders = new LinkedHashSet<>(List.of(ScrapeJobFiles.folder(id)));
                ScrapeVersions.inOrder(id).forEach(version -> folders.add(version.folder));
                ScrapeVersions.deleteAll(job);
                job.delete();
                COLLABORATORS.remove(id);
                Tx.afterCommit(() -> folders.forEach(folder -> ScrapeJobFiles.deleteFolder(agentName, folder)));
                return DeleteResult.DELETED;
            });
        }
    }

    /** How a run ended, and what to tell its conversation. */
    private record Finished(Long jobId, @Nullable Long conversationId, boolean ownerInitiated, String message,
                            Map<String, Object> metadata) {}

    /**
     * @param lastIndex the highest page index recorded before this run was paused or cut off, which it continues after
     */
    private record Start(ScrapeJobRequest request, String agentName, int runNumber, String folder,
                         CrawlListener.Resume resume, int lastIndex, long runtimeMillis) {}

    private static void run(Running running) {
        var id = running.jobId;
        var collaborators = COLLABORATORS.getOrDefault(id, PRODUCTION);
        Finished finished = null;
        try {
            var start = Tx.run(() -> markRunning(running));
            if (start != null) {
                var listener = new JobListener(id, start, running);
                WebScrapeTool.JobCrawl crawl = null;
                String crash = null;
                try {
                    crawl = collaborators.crawler().crawl(start.request(), listener, start.resume());
                } catch (RuntimeException e) {
                    crash = "the crawl failed: " + reason(e);
                    EventLogger.warn(EVENT_CATEGORY, "Scrape job %d: %s".formatted(id, crash));
                }
                var crawled = crawl;
                var crashed = crash;
                finished = Tx.run(() -> finish(id, running, listener, crawled, crashed));
            }
        } catch (RuntimeException e) {
            // The database went away beneath it; the next reconcile puts the row back in the queue.
            EventLogger.warn(EVENT_CATEGORY, "Scrape job %d stopped without its outcome recorded: %s"
                    .formatted(id, reason(e)));
        } finally {
            ACTIVE.remove(id);
            dispatch();
        }
        // After its slot is free: the completion turn is a model call, not part of the crawl.
        if (finished != null && finished.conversationId() != null) {
            complete(finished, collaborators.turn());
        }
    }

    /**
     * PENDING to RUNNING as one conditional update, then what the crawl needs to pick up where an
     * earlier run stopped. A cancel or pause made through the API commits with its request, after
     * {@link #LOCK} is released, so a read-then-write here could start a job that is no longer
     * waiting; the update waits on that row instead and then matches nothing.
     */
    private static @Nullable Start markRunning(Running running) {
        var id = running.jobId;
        int started = JPA.em().createQuery("UPDATE ScrapeJob j SET j.state = :running, j.startedAt = :now "
                        + "WHERE j.id = :id AND j.state = :pending")
                .setParameter("running", ScrapeJob.State.RUNNING)
                .setParameter("now", AppClock.now())
                .setParameter("id", id)
                .setParameter("pending", ScrapeJob.State.PENDING)
                .executeUpdate();
        if (started == 0) return null;
        ScrapeJob job = ScrapeJob.findById(id);
        if (job == null) return null;
        // Before the commit, so no reader finds the row RUNNING without it.
        running.runtimeAtStart = job.runtimeMillis;
        BackgroundWork.announce(job);
        var request = ScrapeJobRequest.fromJson(job.options);
        var pages = pagesOf(job);
        var recorded = new HashMap<String, CrawlListener.Recorded>();
        int lastIndex = 0;
        for (var page : pages) {
            lastIndex = Math.max(lastIndex, page.pageIndex);
            if (page.requestedUrl == null) continue;
            recorded.put(page.requestedUrl, new CrawlListener.Recorded(page.servedBy,
                    page.harvest == null ? null : PageHarvest.fromJson(page.harvest)));
        }
        var timeLeft = Duration.ofMinutes(request.maxMinutes()).minusMillis(job.runtimeMillis);
        EventLogger.info(EVENT_CATEGORY, job.agent.name, null, pages.isEmpty()
                ? "Scrape job %d started".formatted(id)
                : "Scrape job %d resumed after %d pages".formatted(id, pages.size()));
        return new Start(request, job.agent.name, job.runNumber, job.runFolder(),
                new CrawlListener.Resume(recorded, timeLeft.isNegative() ? Duration.ZERO : timeLeft),
                lastIndex, job.runtimeMillis);
    }

    /** Record how the run stopped. Null when there is nothing to tell a conversation: paused, or gone. */
    private static @Nullable Finished finish(Long id, Running running, JobListener listener,
                                             WebScrapeTool.@Nullable JobCrawl crawl, @Nullable String crash) {
        ScrapeJob read = ScrapeJob.findById(id);
        // Before the row is locked, which a move of a version waits for, and before the state is committed, so a reader
        // who sees the run end can download the file.
        if (read != null) writeCombinedQuietly(read, crawl != null ? crawl.summary() : header(read));
        var job = ScrapeVersions.locked(id);
        running.ended = true;
        if (job == null) {
            COLLABORATORS.remove(id);
            return null;
        }
        job.runtimeMillis = listener.runtimeMillis();
        if (crawl != null) job.summary = crawl.summary();
        if (crash == null && running.stop == Stop.PAUSE) {
            job.state = ScrapeJob.State.PAUSED;
            job.stopReason = PAUSED;
            job.save();
            BackgroundWork.announce(job);
            EventLogger.info(EVENT_CATEGORY, job.agent.name, null,
                    "Scrape job %d paused after %d pages".formatted(id, job.pagesRead));
            return null;
        }
        if (crash != null) {
            job.state = ScrapeJob.State.FAILED;
            job.errorMessage = crash;
        } else if (running.stop == Stop.CANCEL) {
            job.state = ScrapeJob.State.CANCELLED;
            job.stopReason = STOPPED;
        } else if (job.pagesFetched > 0) {
            job.state = ScrapeJob.State.SUCCEEDED;
            job.stopReason = crawl == null ? null : crawl.stoppedBecause();
        } else {
            job.state = ScrapeJob.State.FAILED;
            job.errorMessage = nothingRead(job, crawl);
        }
        end(job);
        EventLogger.info(EVENT_CATEGORY, job.agent.name, null, "Scrape job %d %s: %d of %d pages read"
                .formatted(id, job.state.name().toLowerCase(Locale.ROOT), job.pagesFetched, job.pagesRead));
        return new Finished(id, job.conversation == null ? null : job.conversation.id, job.ownerInitiated,
                completionMessage(job), completionMetadata(job));
    }

    /** Ends the run of {@code job}, whose row the caller has locked, in the state it has just been given. */
    private static void end(ScrapeJob job) {
        job.completedAt = AppClock.now();
        forgetHarvest(job);
        COLLABORATORS.remove(job.id);
        job.save();
        ScrapeVersions.keep(job);
        BackgroundWork.announce(job);
    }

    /** An ended run keeps its pages but no longer needs what a resume would replay. */
    static void forgetHarvest(ScrapeJob job) {
        JPA.em().createQuery("UPDATE ScrapeJobPage p SET p.harvest = NULL WHERE p.job = :job AND p.runNumber = :run")
                .setParameter("job", job)
                .setParameter("run", job.runNumber)
                .executeUpdate();
    }

    private static List<ScrapeJobPage> pagesOf(ScrapeJob job) {
        return ScrapeJobPage.find(OF_RUN + " ORDER BY pageIndex", job, job.runNumber).fetch();
    }

    private static String header(ScrapeJob job) {
        return job.summary != null ? job.summary : "Read %d pages from %s.\n".formatted(job.pagesRead, job.url);
    }

    /** Why a job that retrieved nothing failed, told from its first page or the refusal of its seed. */
    private static String nothingRead(ScrapeJob job, WebScrapeTool.@Nullable JobCrawl crawl) {
        ScrapeJobPage first = ScrapeJobPage.find(OF_RUN + " ORDER BY pageIndex", job, job.runNumber).first();
        if (first != null) {
            return "No page could be read: the starting page was %s (%s)."
                    .formatted(first.outcome.name().toLowerCase(Locale.ROOT), first.reason);
        }
        if (crawl != null && crawl.firstRefusal() != null) {
            return "The starting URL was refused: " + crawl.firstRefusal() + ".";
        }
        return "No page was read.";
    }

    private static void writeCombinedQuietly(ScrapeJob job, String header) {
        var format = ScrapeJobRequest.fromJson(job.options).output().format();
        try {
            ScrapeJobFiles.writeCombined(job, pagesOf(job), format, header);
        } catch (IOException | SecurityException e) {
            EventLogger.warn(EVENT_CATEGORY, "Scrape job %d: could not write its combined file: %s"
                    .formatted(job.id, e.getMessage()));
        }
    }

    private static String completionMessage(ScrapeJob job) {
        var format = ScrapeJobRequest.fromJson(job.options).output().format();
        var where = "Its pages are in the workspace folder '%s', combined in '%s'."
                .formatted(job.runFolder(), ScrapeJobFiles.combinedFile(job.runFolder(), format));
        var head = switch (job.state) {
            case SUCCEEDED -> "Background scrape job %d finished: %d of %d pages retrieved from %s. %s"
                    .formatted(job.id, job.pagesFetched, job.pagesRead, job.url, where);
            case CANCELLED -> "Background scrape job %d was stopped after %d of %d pages were retrieved from %s. %s"
                    .formatted(job.id, job.pagesFetched, job.pagesRead, job.url, where);
            case PENDING, RUNNING, PAUSED, INTERRUPTED, FAILED -> "Background scrape job %d for %s failed: %s"
                    .formatted(job.id, job.url, job.errorMessage);
        };
        var told = head + standing(job);
        return job.summary == null ? told : told + "\n\n" + job.summary.strip();
    }

    /** What a run again left as the latest version, for an agent to read; empty after a first run. */
    private static String standing(ScrapeJob job) {
        var latest = ScrapeVersions.latest(job.id);
        if (job.runNumber == 1 || latest == null) return "";
        return latest.number == job.runNumber
                ? "\n\nThis is version %d of the scrape, and now its latest.".formatted(latest.number)
                : "\n\nVersion %d is still the scrape's latest, in the workspace folder '%s'."
                        .formatted(latest.number, latest.folder);
    }

    private static Map<String, Object> completionMetadata(ScrapeJob job) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("jobId", job.id);
        metadata.put("state", job.state.name());
        metadata.put("url", job.url);
        metadata.put("pagesRead", job.pagesRead);
        metadata.put("pagesFetched", job.pagesFetched);
        metadata.put("folder", job.runFolder());
        metadata.put("version", job.runNumber);
        return metadata;
    }

    /** Post the completion message into the job's conversation and hand the conversation a turn. */
    private static void complete(Finished finished, CompletionTurn turn) {
        record Posted(Agent agent, Conversation conversation, Long notice) {}
        Posted posted;
        try {
            posted = Tx.run(() -> {
                Conversation conversation = Conversation.findById(finished.conversationId());
                if (conversation == null) return null;
                var notice = BackgroundCompletion.post(conversation, finished.message(), MESSAGE_KIND_COMPLETE,
                        GsonHolder.GSON.toJson(finished.metadata()));
                return new Posted(conversation.agent, conversation, notice.id);
            });
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY, "Scrape job %d: could not post its completion message: %s"
                    .formatted(finished.jobId(), reason(e)));
            return;
        }
        if (posted == null) return;
        try {
            turn.run(posted.agent(), posted.conversation(), posted.notice(), finished.ownerInitiated());
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY, "Scrape job %d: the completion turn failed: %s"
                    .formatted(finished.jobId(), reason(e)));
        }
    }

    private static String reason(Exception e) {
        var message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /** Writes each page to disk and records it as it lands. Called on the crawl's own thread. */
    private static final class JobListener implements CrawlListener {
        private final Long jobId;
        private final int runNumber;
        private final String folder;
        private final String agentName;
        private final ScrapeOutput.Format format;
        private final Running running;
        private final long runtimeBefore;
        private final long startedNanos = System.nanoTime();
        private int pageIndex;

        JobListener(Long jobId, Start start, Running running) {
            this.jobId = jobId;
            this.runNumber = start.runNumber();
            this.folder = start.folder();
            this.agentName = start.agentName();
            this.format = start.request().output().format();
            this.running = running;
            this.runtimeBefore = start.runtimeMillis();
            this.pageIndex = start.lastIndex();
        }

        long runtimeMillis() {
            return runtimeBefore + Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();
        }

        @Override
        public void page(Page page) {
            int index = ++pageIndex;
            String file = null;
            var content = page.content();
            if (content != null) {
                file = ScrapeJobFiles.pageFile(folder, index, format);
                ScrapeJobFiles.writePage(agentName, file, content);
            }
            var path = file;
            var harvest = page.harvest();
            var recorded = Tx.run(() -> {
                ScrapeJob job = ScrapeJob.findById(jobId);
                if (job == null) return false;
                var row = new ScrapeJobPage();
                row.job = job;
                row.runNumber = runNumber;
                row.pageIndex = index;
                row.url = page.url();
                row.requestedUrl = page.requested();
                row.crawlDepth = page.depth();
                row.servedBy = page.servedBy();
                row.outcome = ScrapeJobPage.Outcome.of(page.reason());
                row.reason = page.reason() == ScrapeReason.OK ? null : page.reason().name();
                row.chars = content == null ? 0 : content.length();
                row.file = path;
                row.harvest = harvest == null ? null : harvest.toJson();
                row.fetchedAt = AppClock.now();
                row.save();
                job.pagesRead++;
                if (row.outcome == ScrapeJobPage.Outcome.FETCHED) job.pagesFetched++;
                job.runtimeMillis = runtimeMillis();
                job.save();
                return true;
            });
            // Gone with its agent: nothing left to write to.
            if (!Boolean.TRUE.equals(recorded)) running.request(Stop.CANCEL);
        }

        @Override
        public void egress(@Nullable String proxyUrl) {
            Tx.run(() -> {
                ScrapeJob job = ScrapeJob.findById(jobId);
                if (job != null) {
                    job.recordEgress(proxyUrl);
                    job.save();
                }
            });
        }

        @Override
        public void discovered(int urls) {
            Tx.run(() -> {
                ScrapeJob job = ScrapeJob.findById(jobId);
                if (job != null) {
                    job.pagesDiscovered = urls;
                    job.save();
                }
            });
        }

        @Override
        public boolean stopRequested() {
            return running.stop != Stop.NONE;
        }
    }
}
