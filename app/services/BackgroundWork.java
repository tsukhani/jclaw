package services;

import models.Agent;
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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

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

    /** How long an ended item stays listed, so a page opened or refreshed just after it ended can show how it ended. */
    public static final Duration ENDED_WINDOW = Duration.ofSeconds(60);
    /** Most items of one kind a listing carries; each kind's own page lists the rest. */
    public static final int MAX_PER_KIND = 100;
    /** Longest {@link Item#reason}, cut to one line. */
    public static final int REASON_CHARS = 200;

    private static final String REMINDER = "reminder";
    private static final String WEB = "web";
    private static final String EVENT_CATEGORY = "background";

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
        /** Killed or canceled, by the operator, an agent or a time limit the kind counts as a cancel. */
        STOPPED,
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
     * @param name                the spawn's label (else its agent's name), the scrape's URL or the task's name
     * @param recordedStatus      the kind's own status, as its page and its routes name it
     * @param startedAt           when the work was started; a scrape job's is when it was asked for
     * @param elapsedMs           time spent on it as of {@link Listing#asOf}; it grows only while {@code status} is
     *                            {@link Status#RUNNING}, and a scrape job's leaves out the time it waited or was paused
     * @param reason              one line on why it did not complete, or why it is paused; null otherwise
     * @param stopping            a stop was asked for and the work is winding down: a scrape job finishes the
     *                            fetches in flight
     * @param childConversationId the run's transcript, for a subagent or coding run
     * @param childAgentId        the agent the run ran as, for a subagent or coding run
     * @param taskId              the task, for a task run
     */
    // S107: each component is one field of the item's JSON view; nesting them would change the wire shape.
    @SuppressWarnings("java:S107")
    public record Item(Kind kind, Long id, String name, Status status, String recordedStatus, String startedAt,
                       @Nullable String endedAt, long elapsedMs, @Nullable String reason, boolean stopping,
                       @Nullable Long childConversationId, @Nullable Long childAgentId, @Nullable Long taskId) {}

    /**
     * @param asOf    the server's time the listing was read at, which {@link Item#elapsedMs} counts to
     * @param running work that has not ended: running, waiting or paused, oldest start first
     * @param ended   work that ended within {@link #ENDED_WINDOW} of {@code asOf}, latest end first
     */
    public record Listing(String asOf, List<Item> running, List<Item> ended) {}

    /**
     * The background work of {@code conversation} as of {@code now}, leaving out items whose owning agent
     * {@code reachable} refuses. Must run inside a JPA transaction.
     */
    public static Listing of(Conversation conversation, Instant now, Predicate<@Nullable Agent> reachable) {
        var since = now.minus(ENDED_WINDOW);
        var entries = new ArrayList<Entry>();
        for (var run : subagentRuns(conversation.id, since)) {
            if (reachable.test(run.parentAgent)) entries.add(entry(run, now));
        }
        for (var job : scrapeJobs(conversation.id, since)) {
            if (reachable.test(job.agent)) entries.add(entry(job, now));
        }
        for (var run : taskRuns(conversation, since)) {
            if (reachable.test(run.task.agent)) entries.add(entry(run, now));
        }
        var tiebreak = Comparator.comparing((Entry e) -> e.item().kind()).thenComparing(e -> e.item().id());
        var running = entries.stream().filter(e -> e.ended() == null)
                .sorted(Comparator.comparing(Entry::started).thenComparing(tiebreak))
                .map(Entry::item).toList();
        var ended = entries.stream().filter(e -> e.ended() != null)
                .sorted(Comparator.comparing((Entry e) -> Objects.requireNonNull(e.ended())).reversed().thenComparing(tiebreak))
                .map(Entry::item).toList();
        return new Listing(now.toString(), running, ended);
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

    public static void announce(ScrapeJob job) {
        if (job.conversation != null) announce(job.conversation.id, Kind.SCRAPE, job.id, statusOf(job.state));
    }

    /**
     * Announce a task run's change to every conversation it is background work of. Never throws: a missed
     * announcement costs a page a refresh, while a failure here would fail the run's own close.
     */
    public static void announceTaskRun(Long runId) {
        // Nothing is left to hear it, and the database may already be closing.
        if (EventLogger.isShuttingDown()) return;
        try {
            Tx.run(() -> {
                TaskRun run = TaskRun.findById(runId);
                if (run == null || run.task == null) return null;
                for (var conversationId : conversationsOf(run)) {
                    announce(conversationId, Kind.TASK, run.id, statusOf(run.status));
                }
                return null;
            });
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY, "Task run %d: could not announce its change: %s"
                    .formatted(runId, e.getMessage()));
        }
    }

    /** The conversations a task run is background work of; {@link #taskRuns} is the same rule read the other way. */
    static Set<Long> conversationsOf(TaskRun run) {
        var ids = new LinkedHashSet<Long>();
        if (run.ranFromConversationId != null) ids.add(run.ranFromConversationId);
        var task = run.task;
        if (task.delivery == null || REMINDER.equals(task.payloadType)) return ids;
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
        List<Conversation> candidates = JPA.em().createQuery("SELECT c FROM Conversation c "
                        + "WHERE c.agent = :agent AND c.channelType = :channel AND c.peerId = :peer", Conversation.class)
                .setParameter("agent", task.agent)
                .setParameter("channel", spec.channel())
                .setParameter("peer", target.strip())
                .getResultList();
        for (var candidate : candidates) {
            if (deliversTo(task, candidate)) ids.add(candidate.id);
        }
        return ids;
    }

    // A web target names one conversation of any agent's; a channel's peer id is per agent binding.
    private static boolean deliversTo(Task task, Conversation conversation) {
        var spec = DeliveryResolver.specFor(conversation).orElse(null);
        if (spec == null || !spec.equals(task.delivery)) return false;
        return WEB.equals(conversation.channelType)
                || task.agent != null && conversation.agent != null && task.agent.id.equals(conversation.agent.id);
    }

    // ==================== the queries ====================

    private static List<SubagentRun> subagentRuns(Long conversationId, Instant since) {
        return JPA.em().createQuery("SELECT r FROM SubagentRun r JOIN FETCH r.parentAgent JOIN FETCH r.childAgent "
                        + "JOIN FETCH r.childConversation WHERE r.parentConversation.id = :conversation "
                        + "AND (r.status = :running OR r.endedAt >= :since) ORDER BY r.startedAt ASC, r.id ASC",
                        SubagentRun.class)
                .setParameter("conversation", conversationId)
                .setParameter("running", SubagentRun.Status.RUNNING)
                .setParameter("since", since)
                .setMaxResults(MAX_PER_KIND)
                .getResultList();
    }

    private static List<ScrapeJob> scrapeJobs(Long conversationId, Instant since) {
        return JPA.em().createQuery("SELECT j FROM ScrapeJob j JOIN FETCH j.agent WHERE j.conversation.id = :conversation "
                        + "AND (j.state IN :unfinished OR j.completedAt >= :since) ORDER BY j.createdAt ASC, j.id ASC",
                        ScrapeJob.class)
                .setParameter("conversation", conversationId)
                .setParameter("unfinished", List.of(ScrapeJob.State.PENDING, ScrapeJob.State.RUNNING,
                        ScrapeJob.State.PAUSED, ScrapeJob.State.INTERRUPTED))
                .setParameter("since", since)
                .setMaxResults(MAX_PER_KIND)
                .getResultList();
    }

    private static List<TaskRun> taskRuns(Conversation conversation, Instant since) {
        var spec = DeliveryResolver.specFor(conversation).orElse(null);
        var linked = "r.ranFromConversationId = :conversation";
        if (spec != null) {
            linked = WEB.equals(conversation.channelType)
                    ? "(" + linked + " OR :spec = t.delivery)"
                    : "(" + linked + " OR (:spec = t.delivery AND t.agent = :agent))";
        }
        var query = JPA.em().createQuery("SELECT r FROM TaskRun r JOIN FETCH r.task t LEFT JOIN FETCH t.agent "
                        + "WHERE " + linked + " AND (t.payloadType IS NULL OR t.payloadType <> :reminder) "
                        + "AND (r.status = :running OR r.completedAt >= :since) ORDER BY r.startedAt ASC, r.id ASC",
                        TaskRun.class)
                .setParameter("conversation", conversation.id)
                .setParameter("reminder", REMINDER)
                .setParameter("running", TaskRun.Status.RUNNING)
                .setParameter("since", since)
                .setMaxResults(MAX_PER_KIND);
        if (spec != null) {
            query.setParameter("spec", spec);
            if (!WEB.equals(conversation.channelType)) query.setParameter("agent", conversation.agent);
        }
        return query.getResultList();
    }

    // ==================== the items ====================

    private static Entry entry(SubagentRun run, Instant now) {
        var status = statusOf(run.status);
        var ended = status.ended() ? run.endedAt : null;
        var name = run.label != null && !run.label.isBlank() ? run.label : run.childAgent.name;
        var item = new Item(kindOf(run), run.id, name, status, run.status.name(), run.startedAt.toString(),
                iso(ended), Duration.between(run.startedAt, ended != null ? ended : now).toMillis(),
                status == Status.COMPLETED || !status.ended() ? null : oneLine(run.outcome), false,
                run.childConversation.id, run.childAgent.id, null);
        return new Entry(item, run.startedAt, ended);
    }

    private static Entry entry(ScrapeJob job, Instant now) {
        var status = statusOf(job.state);
        var ended = status.ended() ? job.completedAt : null;
        long elapsed = job.runtimeMillis;
        if (job.state == ScrapeJob.State.RUNNING && job.startedAt != null) {
            // The row holds the time earlier runs took until this one finishes.
            elapsed += Duration.between(job.startedAt, now).toMillis();
        }
        var reason = switch (job.state) {
            case FAILED -> oneLine(job.errorMessage);
            case CANCELLED, PAUSED, INTERRUPTED -> oneLine(job.stopReason);
            case PENDING, RUNNING, SUCCEEDED -> null;
        };
        var item = new Item(Kind.SCRAPE, job.id, job.url, status, job.state.name(), job.createdAt.toString(),
                iso(ended), elapsed, reason, ScrapeJobService.stopping(job.id), null, null, null);
        return new Entry(item, job.createdAt, ended);
    }

    private static Entry entry(TaskRun run, Instant now) {
        var status = statusOf(run.status);
        var ended = status.ended() ? run.completedAt : null;
        long elapsed = ended != null && run.durationMs != null ? run.durationMs
                : Duration.between(run.startedAt, ended != null ? ended : now).toMillis();
        var reason = switch (run.status) {
            case FAILED -> oneLine(run.error);
            // The executor writes who canceled it, or the time limit it hit, as the run's summary.
            case CANCELLED -> oneLine(run.outputSummary);
            case RUNNING, COMPLETED -> null;
        };
        var item = new Item(Kind.TASK, run.id, run.task.name, status, run.status.name(), run.startedAt.toString(),
                iso(ended), elapsed, reason, false, null, null, run.task.id);
        return new Entry(item, run.startedAt, ended);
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

    public static Status statusOf(TaskRun.Status status) {
        return switch (status) {
            case RUNNING -> Status.RUNNING;
            case COMPLETED -> Status.COMPLETED;
            case FAILED -> Status.FAILED;
            case CANCELLED -> Status.STOPPED;
        };
    }

    /** The first line of {@code text}, masked and cut to {@link #REASON_CHARS}; null when it has none. */
    static @Nullable String oneLine(@Nullable String text) {
        if (text == null || text.isBlank()) return null;
        var stripped = text.strip();
        int newline = stripped.indexOf('\n');
        var line = (newline < 0 ? stripped : stripped.substring(0, newline)).strip();
        return Strings.truncate(SecretRedactor.redact(line), REASON_CHARS);
    }

    private static @Nullable String iso(@Nullable Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
