package services;

import jakarta.persistence.Query;
import models.Conversation;
import models.ScrapeJob;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.scrape.ScrapeJobService;
import tools.DeliveryResolver;
import tools.SubagentSpawnTool;
import utils.SecretRedactor;
import utils.Strings;
import utils.VirtualThreads;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A conversation's background work (JF-207): the subagent and coding runs it started, the scrape jobs it asked for,
 * and the task runs that report to it or deliver their output to it, each with one status vocabulary whatever its
 * kind. Each kind is stopped through its own route ({@code POST /api/subagent-runs/{id}/kill},
 * {@code /api/scrape-jobs/{id}/cancel}, {@code /api/task-runs/{id}/cancel}), which takes the item's {@code id}.
 *
 * <p>Every change to an item is announced as {@link NotificationBus#BUS_CONVERSATION_BACKGROUND_WORK} once it
 * commits, so every open page re-reads the list.
 */
public final class BackgroundWork {

    /**
     * How long an ended item stays listed. The panel shows an ended row only once the operator has it in view, then
     * drops it, so this has to outlast the operator being in another chat or having the panel closed; past it, the
     * transcript's own cards are the record.
     */
    public static final Duration ENDED_WINDOW = Duration.ofMinutes(10);
    /**
     * Most items one read puts in each list: subagent and coding runs are read together and share it, while scrape
     * jobs and task runs each have their own. Each kind's own page lists the rest.
     */
    public static final int MAX_PER_KIND = 100;
    /** Longest {@link Item#outcome}, cut to one line. */
    public static final int OUTCOME_CHARS = 200;

    private static final String REMINDER = "reminder";
    private static final String WEB = "web";
    private static final String EVENT_CATEGORY = "background";
    private static final String OWNER = "owner";

    private BackgroundWork() {}

    public enum Kind { SUBAGENT, CODING, SCRAPE, TASK }

    /** One vocabulary for every kind; {@link Item#recordedStatus} keeps the kind's own word. */
    public enum Status {
        /** A scrape job waiting for a slot. */
        WAITING,
        RUNNING,
        /** A scrape job paused, or interrupted by restarts, which resuming continues. */
        PAUSED,
        COMPLETED,
        FAILED,
        /** Killed or canceled, by the operator or an agent. */
        STOPPED,
        /** Ended by its time limit: a subagent run's timeout, or a task run its fire deadline canceled. */
        TIMED_OUT;

        public boolean ended() {
            return switch (this) {
                case WAITING, RUNNING, PAUSED -> false;
                case COMPLETED, FAILED, STOPPED, TIMED_OUT -> true;
            };
        }
    }

    /**
     * @param id                  what the kind's own routes take: the subagent run's, the scrape job's or the task run's id
     * @param name                the spawn's label (else {@code agentName}), the scrape's URL or the task's name
     * @param agentName           the agent doing the work: a run's child agent, as the Subagents page names a run
     *                            beside its label, or the scrape job's or the task's agent
     * @param recordedStatus      the kind's own status, as its page and its routes name it
     * @param startedAt           when the work was started; a scrape job's is when it was asked for
     * @param elapsedMs           time spent on it as of {@link Listing#asOf}; it grows only while {@code status} is
     *                            {@link Status#RUNNING}, and a scrape job's leaves out the time it waited or was paused
     * @param outcome             one line on how it ended: the first line of a completed item's result (a run's
     *                            reply, a scrape's summary, a task run's output), else why it did not complete; for a
     *                            scrape restarts interrupted, why it waits and where to resume it; null while it runs
     *                            or is paused, or when its kind recorded nothing
     * @param stopping            a stop was asked for and the work is winding down: a scrape job finishes the
     *                            fetches in flight
     * @param chatWaits           the conversation's turn cannot go on until this run ends, so it does not run in the
     *                            background (JF-1847); never true of an ended run, a scrape job or a task run
     * @param thinking            the latest step of a running coding run was its harness's reasoning (JF-1851)
     * @param quietMs             how long a running coding run's harness has sent nothing, as of {@link Listing#asOf};
     *                            null for any other work, or for a run this JVM does not drive
     * @param childConversationId the run's transcript, for a subagent or coding run
     * @param childAgentId        the agent the run ran as, for a subagent or coding run
     * @param taskId              the task, for a task run
     */
    // S107: each component is one field of the item's JSON view; nesting them would change the wire shape.
    @SuppressWarnings("java:S107")
    public record Item(Kind kind, Long id, String name, @Nullable String agentName, Status status,
                       String recordedStatus, String startedAt, @Nullable String endedAt, long elapsedMs,
                       @Nullable String outcome, boolean stopping, boolean chatWaits,
                       boolean thinking, @Nullable Long quietMs, @Nullable Long childConversationId, @Nullable Long childAgentId, @Nullable Long taskId) {}

    /**
     * @param asOf    the server's time the listing was read at, which {@link Item#elapsedMs} counts to
     * @param running work that has not ended: running, waiting or paused, oldest start first; never crowded out
     *                by ended work, each read keeping its {@link #MAX_PER_KIND} oldest
     * @param ended   work that ended within {@link #ENDED_WINDOW} of {@code asOf}, latest end first, each read
     *                keeping its {@link #MAX_PER_KIND} latest
     */
    public record Listing(String asOf, List<Item> running, List<Item> ended) {}

    /**
     * The background work of {@code conversation} as of {@code now}. Must run inside a JPA transaction.
     *
     * @param owner the agent whose items alone are listed, as {@code RequestPrincipal.scopedAgentId} pins a list:
     *              a subagent run's parent agent, a scrape job's or a task's agent; null lists every agent's. Each
     *              query is pinned before its cap, so items the caller cannot reach never crowd out its own.
     */
    public static Listing of(Conversation conversation, Instant now, @Nullable Long owner) {
        var since = now.minus(ENDED_WINDOW);
        // Keyed by item, so work that ends between the two reads is listed once; the reads share a persistence context,
        // so it may still show as running until the read its end announcement triggers.
        var byItem = new LinkedHashMap<String, Entry>();
        Consumer<Entry> add = e -> byItem.put(e.item().kind() + "#" + e.item().id(), e);
        for (var ended : List.of(false, true)) {
            subagentRuns(conversation.id, owner, ended, since).forEach(run -> add.accept(entry(run, now)));
            scrapeJobs(conversation.id, owner, ended, since).forEach(job -> add.accept(entry(job, now)));
            taskRuns(conversation, owner, ended, since).forEach(run -> add.accept(entry(run, now)));
        }
        var entries = byItem.values();
        var tiebreak = Comparator.comparing((Entry e) -> e.item().kind()).thenComparing(e -> e.item().id());
        var running = entries.stream().filter(e -> e.ended() == null)
                .sorted(Comparator.comparing(Entry::started).thenComparing(tiebreak))
                .map(Entry::item).toList();
        var ended = entries.stream().filter(e -> e.ended() != null)
                .sorted(Comparator.comparing((Entry e) -> Objects.requireNonNull(e.ended())).reversed().thenComparing(tiebreak))
                .map(Entry::item).toList();
        return new Listing(now.toString(), running, ended);
    }

    /**
     * How many items of background work are going in each conversation that has any, keyed by its id: subagent, coding
     * and task runs running, and scrape jobs waiting for a slot or running, each linked to a conversation as {@link #of}
     * links it. A paused or interrupted scrape job is left out: it does nothing until resumed, so it would hold the
     * conversation among the running ones until someone acts. Must run inside a JPA transaction.
     *
     * @param owner as {@link #of} takes it
     */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    public static Map<Long, Integer> goingByConversation(@Nullable Long owner) {
        var going = new HashMap<Long, Integer>();
        var runs = JPA.em().createQuery("SELECT r.parentConversation.id, COUNT(r) FROM SubagentRun r WHERE "
                        + ownedBy("r.parentAgent", owner) + "r.status = :running GROUP BY r.parentConversation.id")
                .setParameter("running", SubagentRun.Status.RUNNING);
        countInto(going, owner == null ? runs : runs.setParameter(OWNER, owner));
        var jobs = JPA.em().createQuery("SELECT j.conversation.id, COUNT(j) FROM ScrapeJob j WHERE "
                        + ownedBy("j.agent", owner) + "j.state IN :going GROUP BY j.conversation.id")
                .setParameter("going", List.of(ScrapeJob.State.PENDING, ScrapeJob.State.RUNNING));
        countInto(going, owner == null ? jobs : jobs.setParameter(OWNER, owner));
        var taskRuns = JPA.em().createQuery("SELECT r FROM TaskRun r JOIN FETCH r.task t LEFT JOIN FETCH t.agent WHERE "
                        + ownedBy("t.agent", owner) + "r.status = :running", TaskRun.class)
                .setParameter("running", TaskRun.Status.RUNNING);
        if (owner != null) taskRuns.setParameter(OWNER, owner);
        for (var run : taskRuns.getResultList()) {
            for (var conversationId : conversationsOf(run)) going.merge(conversationId, 1, Integer::sum);
        }
        return going;
    }

    /**
     * {@link #goingByConversation} without the runs a conversation's own turn waits for (JF-1847): the work that goes
     * on without the chat. Must run inside a JPA transaction.
     */
    public static Map<Long, Integer> unattendedByConversation(@Nullable Long owner) {
        var going = goingByConversation(owner);
        var awaited = SubagentRegistry.awaited();
        if (awaited.isEmpty() || going.isEmpty()) return going;
        JPA.em().createQuery("SELECT r FROM SubagentRun r JOIN FETCH r.parentConversation"
                        + " WHERE r.status = :running AND r.id IN :awaited", SubagentRun.class)
                .setParameter("running", SubagentRun.Status.RUNNING)
                .setParameter("awaited", awaited)
                .getResultStream()
                .filter(run -> owner == null || owner.equals(run.parentAgent.id))
                .forEach(run -> going.computeIfPresent(run.parentConversation.id, (_, n) -> n > 1 ? n - 1 : null));
        return going;
    }

    /** Adds each row's count, a {@code (conversation id, count)} pair, to {@code going}; a run of no conversation adds none. */
    private static void countInto(Map<Long, Integer> going, Query grouped) {
        @SuppressWarnings({"unchecked", "java:S1905"}) // getResultList() is raw: the cast gives var its element type
        var rows = (List<Object[]>) grouped.getResultList();
        for (var row : rows) {
            if (row[0] instanceof Long conversationId) going.merge(conversationId, ((Number) row[1]).intValue(), Integer::sum);
        }
    }

    /** An item with the instants it is ordered by; {@code ended} is null while it has not ended. */
    private record Entry(Item item, Instant started, @Nullable Instant ended) {}

    // ==================== announcements ====================

    /** Announce a change to one item of a conversation's background work, once the ambient transaction commits. */
    public static void announce(Long conversationId, Kind kind, Long id, Status status) {
        var data = new LinkedHashMap<String, Object>();
        data.put("conversationId", conversationId);
        data.put("kind", kind.name());
        data.put("id", id);
        data.put("status", status.name());
        NotificationBus.publishDetachedAfterCommit(NotificationBus.BUS_CONVERSATION_BACKGROUND_WORK, data);
    }

    public static void announce(SubagentRun run) {
        if (run.parentConversation != null) {
            announce(run.parentConversation.id, kindOf(run), run.id, statusOf(run.status));
        }
    }

    /**
     * Announce each of {@code runIds} that is still running, whose chat began or stopped waiting for it. Never throws: a
     * missed announcement costs a page a refresh, while a failure here would end the wait.
     */
    static void announceRuns(List<Long> runIds) {
        if (runIds.isEmpty() || EventLogger.isShuttingDown()) return;
        try {
            Tx.run(() -> JPA.em().createQuery("SELECT r FROM SubagentRun r WHERE r.id IN :ids AND r.status = :running",
                            SubagentRun.class)
                    .setParameter("ids", runIds)
                    .setParameter("running", SubagentRun.Status.RUNNING)
                    .getResultList().forEach(BackgroundWork::announce));
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY, "Runs %s: could not announce the chat's wait: %s"
                    .formatted(runIds, e.getMessage()));
        }
    }

    public static void announce(ScrapeJob job) {
        if (job.conversation != null) announce(job.conversation.id, Kind.SCRAPE, job.id, statusOf(job.state));
    }

    /**
     * Announce a task run's change to every conversation it is background work of. Never throws, and never reads in
     * the caller's transaction, where a failed lookup would mark it rollback-only and undo the change it announces: a
     * missed announcement costs a page a refresh, while a failure here would lose the run's close or the operator's
     * cancel. Called inside a transaction, it reads the run once that commits.
     */
    public static void announceTaskRun(Long runId) {
        // Nothing is left to hear it, and the database may already be closing.
        if (EventLogger.isShuttingDown()) return;
        try {
            if (JPA.isInsideTransaction()) {
                // A commit callback is no place to open the next transaction.
                Tx.afterCommit(() -> VirtualThreads.startUnbound("background-work-announce", () -> announceTaskRun(runId)));
                return;
            }
            Tx.run(() -> {
                TaskRun run = TaskRun.findById(runId);
                if (run == null || run.task == null) return null;
                for (var conversationId : conversationsOf(run)) {
                    announce(conversationId, Kind.TASK, run.id, statusOf(run));
                }
                return null;
            });
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY, "Task run %d: could not announce its change: %s"
                    .formatted(runId, e.getMessage()));
        }
    }

    /** The conversations a task run is background work of; {@link #taskRuns} is the same rule read the other way. */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    static Set<Long> conversationsOf(TaskRun run) {
        var ids = new LinkedHashSet<Long>();
        var task = run.task;
        if (REMINDER.equals(task.payloadType)) return ids;
        if (run.ranFromConversationId != null) ids.add(run.ranFromConversationId);
        if (task.delivery == null) return ids;
        var spec = DeliverySpec.parse(task.delivery);
        var target = spec.target();
        if (spec.kind() != DeliverySpec.Kind.CHANNEL || target == null || target.isBlank()) return ids;
        if (WEB.equals(spec.channel())) {
            var id = WebDeliveryScope.conversationId(target);
            Conversation candidate = id == null ? null : Conversation.findById(id);
            if (candidate != null && deliversTo(task, candidate)) ids.add(candidate.id);
            return ids;
        }
        if (task.agent == null) return ids;
        List<Conversation> candidates = JPA.em().createQuery("SELECT c FROM Conversation c WHERE c.agent = :agent"
                        + " AND c.channelType = :channel AND c.peerId = :peer AND " + ConversationService.TOP_LEVEL,
                        Conversation.class)
                .setParameter("agent", task.agent)
                .setParameter("channel", spec.channel())
                .setParameter("peer", target.strip())
                .getResultList();
        ids.addAll(candidates.stream().filter(candidate -> deliversTo(task, candidate)).map(candidate -> candidate.id)
                .toList());
        return ids;
    }

    // A web target names one conversation of any agent's; a channel's peer id is per agent binding.
    private static boolean deliversTo(Task task, Conversation conversation) {
        var spec = DeliveryResolver.specFor(conversation).orElse(null);
        if (spec == null || task.delivery == null || !sendsTo(task.delivery, spec)) return false;
        return WEB.equals(conversation.channelType)
                || task.agent != null && conversation.agent != null && task.agent.id.equals(conversation.agent.id);
    }

    /**
     * Whether {@code delivery} reaches the chat {@code spec} names: {@code DeliveryDispatcher} lowercases a delivery's
     * channel and sends to its target as written, so "Telegram:777" reaches "telegram:777". {@link #taskRuns} asks
     * the same in its query.
     */
    private static boolean sendsTo(String delivery, String spec) {
        int target = spec.indexOf(':') + 1;
        return delivery.length() == spec.length() && delivery.regionMatches(true, 0, spec, 0, target)
                && delivery.startsWith(spec.substring(target), target);
    }

    // ==================== the queries ====================

    // Each kind reads its running and its ended work apart, so that however much ended in the window, a cap counted
    // over both never drops work still running.

    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    private static List<SubagentRun> subagentRuns(Long conversationId, @Nullable Long owner, boolean ended, Instant since) {
        var which = ended ? "r.status <> :running AND r.endedAt >= :since ORDER BY r.endedAt DESC, r.id DESC"
                : "r.status = :running ORDER BY r.startedAt ASC, r.id ASC";
        var query = JPA.em().createQuery("SELECT r FROM SubagentRun r JOIN FETCH r.parentAgent JOIN FETCH r.childAgent "
                        + "JOIN FETCH r.childConversation WHERE r.parentConversation.id = :conversation AND "
                        + ownedBy("r.parentAgent", owner) + which, SubagentRun.class)
                .setParameter("conversation", conversationId)
                .setParameter("running", SubagentRun.Status.RUNNING)
                .setMaxResults(MAX_PER_KIND);
        if (ended) query.setParameter("since", since);
        if (owner != null) query.setParameter(OWNER, owner);
        return query.getResultList();
    }

    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    private static List<ScrapeJob> scrapeJobs(Long conversationId, @Nullable Long owner, boolean ended, Instant since) {
        var which = ended ? "j.state NOT IN :unfinished AND j.completedAt >= :since ORDER BY j.completedAt DESC, j.id DESC"
                : "j.state IN :unfinished ORDER BY COALESCE(j.askedAt, j.createdAt) ASC, j.id ASC";
        var query = JPA.em().createQuery("SELECT j FROM ScrapeJob j JOIN FETCH j.agent "
                        + "WHERE j.conversation.id = :conversation AND " + ownedBy("j.agent", owner) + which, ScrapeJob.class)
                .setParameter("conversation", conversationId)
                .setParameter("unfinished", List.of(ScrapeJob.State.PENDING, ScrapeJob.State.RUNNING,
                        ScrapeJob.State.PAUSED, ScrapeJob.State.INTERRUPTED))
                .setMaxResults(MAX_PER_KIND);
        if (ended) query.setParameter("since", since);
        if (owner != null) query.setParameter(OWNER, owner);
        return query.getResultList();
    }

    @SuppressWarnings("java:S2077") // the JPQL is constant fragments; every value is bound
    private static List<TaskRun> taskRuns(Conversation conversation, @Nullable Long owner, boolean ended, Instant since) {
        // conversationsOf's top-level rule: a child chat copies its parent's peer, and a task fire's child has none.
        var spec = conversation.parentConversation != null && !WEB.equals(conversation.channelType) ? null
                : DeliveryResolver.specFor(conversation).orElse(null);
        int target = spec == null ? 0 : spec.indexOf(':') + 1;
        var linked = "r.ranFromConversationId = :conversation";
        if (spec != null) {
            // sendsTo's rule: the channel in any case, the target as written.
            var sentHere = "LOWER(SUBSTRING(t.delivery, 1, :channelLength)) = :channel"
                    + " AND SUBSTRING(t.delivery, :targetStart) = :target";
            linked = WEB.equals(conversation.channelType)
                    ? "(" + linked + " OR (" + sentHere + "))"
                    : "(" + linked + " OR (" + sentHere + " AND t.agent = :agent))";
        }
        var which = ended ? "r.status <> :running AND r.completedAt >= :since ORDER BY r.completedAt DESC, r.id DESC"
                : "r.status = :running ORDER BY r.startedAt ASC, r.id ASC";
        var query = JPA.em().createQuery("SELECT r FROM TaskRun r JOIN FETCH r.task t LEFT JOIN FETCH t.agent "
                        + "WHERE " + linked + " AND (t.payloadType IS NULL OR t.payloadType <> :reminder) AND "
                        + ownedBy("t.agent", owner) + which, TaskRun.class)
                .setParameter("conversation", conversation.id)
                .setParameter("reminder", REMINDER)
                .setParameter("running", TaskRun.Status.RUNNING)
                .setMaxResults(MAX_PER_KIND);
        if (ended) query.setParameter("since", since);
        if (owner != null) query.setParameter(OWNER, owner);
        if (spec != null) {
            query.setParameter("channelLength", target);
            query.setParameter("channel", spec.substring(0, target).toLowerCase(Locale.ROOT));
            query.setParameter("targetStart", target + 1);
            query.setParameter("target", spec.substring(target));
            if (!WEB.equals(conversation.channelType)) query.setParameter("agent", conversation.agent);
        }
        return query.getResultList();
    }

    /** The clause pinning a query to {@code owner}'s rows, which binds {@link #OWNER}; empty when it lists everyone's. */
    private static String ownedBy(String agentPath, @Nullable Long owner) {
        return owner == null ? "" : agentPath + ".id = :" + OWNER + " AND ";
    }

    // ==================== the items ====================

    private static Entry entry(SubagentRun run, Instant now) {
        var status = statusOf(run.status);
        var ended = status.ended() ? run.endedAt : null;
        var name = run.label != null && !run.label.isBlank() ? run.label : run.childAgent.name;
        var item = new Item(kindOf(run), run.id, name, run.childAgent.name, status, run.status.name(),
                run.startedAt.toString(), iso(ended), Duration.between(run.startedAt, ended != null ? ended : now).toMillis(),
                status.ended() ? oneLine(run.outcome) : null, false,
                !status.ended() && SubagentRegistry.isAwaited(run.id),
                !status.ended() && SubagentRegistry.isThinking(run.id), status.ended() ? null : quietMs(run),
                run.childConversation.id, run.childAgent.id, null);
        return new Entry(item, run.startedAt, ended);
    }

    private static Entry entry(ScrapeJob job, Instant now) {
        var status = statusOf(job.state);
        var ended = status.ended() ? job.completedAt : null;
        var elapsed = ScrapeJobService.runtimeMillis(job, now);
        var outcome = switch (job.state) {
            case SUCCEEDED -> oneLine(job.summary);
            case FAILED -> oneLine(job.errorMessage);
            case CANCELLED -> oneLine(job.stopReason);
            // Not the job's stopReason, which says "resume it to continue" where no Resume is offered.
            case INTERRUPTED -> "Stopped by %d restarts while it ran; resume it on the Scrapes page"
                    .formatted(job.interruptions);
            // A pause records only "paused", which the row's status already says.
            case PAUSED, PENDING, RUNNING -> null;
        };
        var item = new Item(Kind.SCRAPE, job.id, job.url, job.agent.name, status, job.state.name(),
                job.runAskedAt().toString(), iso(ended), elapsed, outcome, ScrapeJobService.stopping(job.id), false,
                false, null, null, null, null);
        return new Entry(item, job.runAskedAt(), ended);
    }

    private static Entry entry(TaskRun run, Instant now) {
        var status = statusOf(run);
        var ended = status.ended() ? run.completedAt : null;
        var end = ended != null ? ended : now;
        long elapsed = ended != null && run.durationMs != null ? run.durationMs
                : Duration.between(run.startedAt, end).toMillis();
        var outcome = switch (run.status) {
            case FAILED -> oneLine(run.error);
            case COMPLETED -> oneLine(run.outputSummary);
            // Says who canceled it, or the limit it hit, without the deadline note's "Canceled:", which a row reading
            // "Timed out" would contradict.
            case CANCELLED -> status == Status.TIMED_OUT
                    ? TaskFireDeadline.timeLimit(run.outputSummary) : oneLine(run.outputSummary);
            case RUNNING -> null;
        };
        var agent = run.task.agent;
        var item = new Item(Kind.TASK, run.id, run.task.name, agent == null ? null : agent.name, status,
                run.status.name(), run.startedAt.toString(), iso(ended), elapsed, outcome, false, false,
                false, null, null, null, run.task.id);
        return new Entry(item, run.startedAt, ended);
    }

    private static @Nullable Long quietMs(SubagentRun run) {
        if (kindOf(run) != Kind.CODING) return null;
        long nanos = SubagentRegistry.nanosSinceActivity(run.id);
        return nanos < 0 ? null : TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    public static Kind kindOf(SubagentRun run) {
        // The workdir arm covers rows written before the runtime column, as the Subagents page's coding filter does.
        return SubagentSpawnTool.RUNTIME_ACP.equals(run.runtime) || run.workdir != null ? Kind.CODING : Kind.SUBAGENT;
    }

    public static Status statusOf(SubagentRun.Status status) {
        return switch (status) {
            case RUNNING -> Status.RUNNING;
            case COMPLETED -> Status.COMPLETED;
            case FAILED -> Status.FAILED;
            case KILLED -> Status.STOPPED;
            case TIMEOUT -> Status.TIMED_OUT;
        };
    }

    public static Status statusOf(ScrapeJob.State state) {
        return switch (state) {
            case PENDING -> Status.WAITING;
            case RUNNING -> Status.RUNNING;
            case PAUSED, INTERRUPTED -> Status.PAUSED;
            case SUCCEEDED -> Status.COMPLETED;
            case FAILED -> Status.FAILED;
            case CANCELLED -> Status.STOPPED;
        };
    }

    public static Status statusOf(TaskRun run) {
        return switch (run.status) {
            case RUNNING -> Status.RUNNING;
            case COMPLETED -> Status.COMPLETED;
            case FAILED -> Status.FAILED;
            case CANCELLED -> TaskFireDeadline.isTimeLimitNote(run.outputSummary) ? Status.TIMED_OUT : Status.STOPPED;
        };
    }

    /** The first line of {@code text}, masked and cut to {@link #OUTCOME_CHARS}; null when it has none. */
    static @Nullable String oneLine(@Nullable String text) {
        if (text == null || text.isBlank()) return null;
        var stripped = text.strip();
        int newline = stripped.indexOf('\n');
        var line = (newline < 0 ? stripped : stripped.substring(0, newline)).strip();
        return Strings.truncate(SecretRedactor.redact(line), OUTCOME_CHARS);
    }

    private static @Nullable String iso(@Nullable Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
