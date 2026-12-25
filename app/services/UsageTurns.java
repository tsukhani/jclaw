package services;

import com.google.gson.JsonParser;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Every usage record Chat Cost counts: chat replies, {@code /btw} answers (JF-213) and scheduled task replies (JF-150),
 * each under the provider it counts for. Chat Cost's rows and the subscriptions' value both read them here, so the turn
 * sources and their provider attribution have one implementation.
 *
 * <p>Usage is recorded only on assistant replies, so the chat and task reads ask for that role: H2 then reads the window
 * through a {@code (role, created_at)} index and decodes only replies. Without it, it decoded every message in the
 * window, tool results and all, to test {@code usage_json}: 98-236 MB a request on a used install (JF-1512).
 */
public final class UsageTurns {

    private UsageTurns() {}

    /** The {@code channelType} a scheduled task run's records carry. */
    public static final String TASK_CHANNEL = "task";

    /**
     * One usage record. {@code provider} is a chat reply's conversation's provider, as the database has it, and a task
     * reply's or {@code /btw} answer's recorded one ({@link #recordedProvider}), since a task's model pin or a failover
     * can make it differ from its agent's or conversation's. A caller that needs a chat reply's recorded provider reads
     * it with {@link #recordedProvider}.
     */
    public record Row(Instant at, Long agentId, String channelType, String usageJson, String provider) {}

    // Each answer carries the usage tables' stamp, so a reply recorded or deleted is read at once; a change those tables
    // do not see, such as a conversation's provider override, shows within the TTL.
    private record Key(Instant since, @Nullable Long agentId, @Nullable String channelType) {}

    /**
     * Chat Cost reads the same window from both of its panels on every page load, and each read decodes every assistant
     * reply of it: 99-179 MB a read on a used install (JF-1512). An answer holds every usage row of its window, several MB
     * on a used install, so few are kept.
     */
    private static final SingleFlightCache<Key, List<Row>> READS = new SingleFlightCache<>(Duration.ofSeconds(60), 8);

    /**
     * The records since {@code since}, oldest first, narrowed to an agent and a channel when given; channel {@code task}
     * reads only the task replies. The list is shared with other callers of the same window: do not change it.
     */
    public static List<Row> since(Instant since, @Nullable Long agentId, @Nullable String channelType) {
        // Read from the minute, so the panels' starts a few milliseconds apart share one read, then cut to the exact start.
        var from = since.truncatedTo(ChronoUnit.MINUTES);
        var rows = READS.get(new Key(from, agentId, channelType), stamp(), () -> List.copyOf(read(from, agentId, channelType)));
        return from.equals(since) ? rows : rows.stream().filter(r -> !r.at().isBefore(since)).toList();
    }

    /** Each usage table's newest id and row count, which H2 answers by a direct lookup, reading no row. */
    private static List<@Nullable Object> stamp() {
        var stamp = (Object[]) JPA.em().createNativeQuery("SELECT (SELECT MAX(id) FROM message), (SELECT COUNT(*) FROM message), "
                + "(SELECT MAX(id) FROM task_run_message), (SELECT COUNT(*) FROM task_run_message), "
                + "(SELECT MAX(id) FROM side_answer_usage), (SELECT COUNT(*) FROM side_answer_usage)").getSingleResult();
        return Arrays.asList(stamp);
    }

    private static List<Row> read(Instant since, @Nullable Long agentId, @Nullable String channelType) {
        var rows = new ArrayList<Row>();
        if (!TASK_CHANNEL.equals(channelType)) {
            rows.addAll(chat(since, agentId, channelType));
            rows.addAll(sideAnswers(since, agentId, channelType));
        }
        if (channelType == null || TASK_CHANNEL.equals(channelType)) rows.addAll(tasks(since, agentId));
        // By instant, not by the ISO text: Instant.toString drops a zero fraction, so the text misorders one second.
        rows.sort(Comparator.comparing(Row::at));
        return rows;
    }

    /** The provider {@code usageJson} names, else {@code otherwise}. */
    public static String recordedProvider(String usageJson, String otherwise) {
        if (!usageJson.contains("\"modelProvider\"")) return otherwise;
        try {
            var recorded = JsonParser.parseString(usageJson).getAsJsonObject().get("modelProvider");
            return recorded != null && recorded.isJsonPrimitive() ? recorded.getAsString() : otherwise;
        } catch (RuntimeException _) {
            return otherwise;
        }
    }

    // The JPQL is constant fragments; since, agentId and channelType are bound.
    @SuppressWarnings("java:S2077")
    private static List<Row> chat(Instant since, @Nullable Long agentId, @Nullable String channelType) {
        var query = JPA.em().createQuery("SELECT m.createdAt, c.agent.id, c.channelType, m.usageJson, "
                        + "COALESCE(c.modelProviderOverride, c.agent.modelProvider) "
                        + "FROM Message m JOIN m.conversation c WHERE m.role = :assistant AND m.createdAt >= :since"
                        + " AND m.usageJson IS NOT NULL"
                        + (agentId != null ? " AND c.agent.id = :agentId" : "")
                        + (channelType != null ? " AND c.channelType = :channelType" : ""), Object[].class)
                .setParameter("assistant", MessageRole.ASSISTANT.value)
                .setParameter("since", since);
        if (agentId != null) query.setParameter("agentId", agentId);
        if (channelType != null) query.setParameter("channelType", channelType);
        var rows = new ArrayList<Row>();
        for (var r : query.getResultList()) {
            rows.add(new Row((Instant) r[0], (Long) r[1], (String) r[2], (String) r[3], (String) r[4]));
        }
        return rows;
    }

    @SuppressWarnings("java:S2077")
    private static List<Row> sideAnswers(Instant since, @Nullable Long agentId, @Nullable String channelType) {
        var query = JPA.em().createQuery("SELECT u.createdAt, c.agent.id, c.channelType, u.usageJson, "
                        + "COALESCE(c.modelProviderOverride, c.agent.modelProvider) "
                        + "FROM SideAnswerUsage u JOIN u.conversation c WHERE u.createdAt >= :since"
                        + (agentId != null ? " AND c.agent.id = :agentId" : "")
                        + (channelType != null ? " AND c.channelType = :channelType" : ""), Object[].class)
                .setParameter("since", since);
        if (agentId != null) query.setParameter("agentId", agentId);
        if (channelType != null) query.setParameter("channelType", channelType);
        return rows(query.getResultList());
    }

    @SuppressWarnings("java:S2077")
    private static List<Row> tasks(Instant since, @Nullable Long agentId) {
        var query = JPA.em().createQuery("SELECT m.createdAt, t.agent.id, m.usageJson, t.agent.modelProvider "
                        + "FROM TaskRunMessage m JOIN m.taskRun r JOIN r.task t "
                        + "WHERE m.role = :assistant AND m.createdAt >= :since AND m.usageJson IS NOT NULL"
                        + (agentId != null ? " AND t.agent.id = :agentId" : ""), Object[].class)
                .setParameter("assistant", MessageRole.ASSISTANT)
                .setParameter("since", since);
        if (agentId != null) query.setParameter("agentId", agentId);
        var rows = new ArrayList<Row>();
        for (var r : query.getResultList()) {
            var usageJson = (String) r[2];
            rows.add(new Row((Instant) r[0], (Long) r[1], TASK_CHANNEL, usageJson,
                    recordedProvider(usageJson, (String) r[3])));
        }
        return rows;
    }

    private static List<Row> rows(List<Object[]> results) {
        var rows = new ArrayList<Row>();
        for (var r : results) {
            var usageJson = (String) r[3];
            rows.add(new Row((Instant) r[0], (Long) r[1], (String) r[2], usageJson,
                    recordedProvider(usageJson, (String) r[4])));
        }
        return rows;
    }
}
