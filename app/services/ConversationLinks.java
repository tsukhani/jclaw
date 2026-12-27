package services;

import jakarta.persistence.LockModeType;
import jakarta.persistence.Query;
import models.Conversation;
import models.ConversationLink;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Two-way links between top-level conversations, and the groups they form. A group's edges are the stored links plus
 * one implicit edge from each side conversation to the conversation it started from, while that one exists. Every read
 * takes a {@link Reach}, and a conversation outside it is never shown, counted or walked through, so a link never shows
 * a caller more than it could read already.
 */
public final class ConversationLinks {

    /** The agents whose conversations a caller reaches; every agent's when {@code agentIds} is null. */
    public record Reach(@Nullable Set<Long> agentIds) {

        public static Reach everyone() {
            return new Reach(null);
        }

        /** A list route's scope: null, as {@code RequestPrincipal.scopedAgentId} answers the operator, is everyone. */
        public static Reach of(@Nullable Long agentId) {
            return agentId == null ? everyone() : new Reach(Set.of(agentId));
        }

        public static Reach agents(Collection<Long> agentIds) {
            return new Reach(Set.copyOf(agentIds));
        }

        public boolean includes(Long agentId) {
            return agentIds == null || agentIds.contains(agentId);
        }

        /** {@code " AND <path> IN :reach"}, or nothing for everyone; bind with {@link #bind}. */
        String clause(String agentIdPath) {
            return agentIds == null ? "" : " AND " + agentIdPath + " IN :reach";
        }

        <Q extends Query> Q bind(Q query) {
            if (agentIds != null) query.setParameter("reach", agentIds);
            return query;
        }

        void bind(Map<String, Object> named) {
            if (agentIds != null) named.put("reach", agentIds);
        }
    }

    public record LinkView(Long id, String name, String agentName, String channel, String lastActivity,
                           boolean implicit) {}

    /** One group: its members newest activity first, and the oldest member, whose name labels it. */
    public record Group(List<Conversation> members, Conversation oldest) {
        public Instant lastActivity() {
            return members.getFirst().updatedAt;
        }
    }

    /** A link broke a rule; the message names it, for the API's 400 and the tool's answer. */
    public static final class LinkRuleException extends RuntimeException {
        private final String rule;

        public LinkRuleException(String rule) {
            super(rule);
            this.rule = rule;
        }

        public String rule() {
            return rule;
        }
    }

    private record Edge(Long a, Long b) {}

    private static final Comparator<Conversation> NEWEST_ACTIVITY_FIRST =
            Comparator.comparing((Conversation c) -> c.updatedAt).reversed().thenComparing(c -> c.id);

    private ConversationLinks() {}

    /** Link two top-level conversations. A pair already linked, stored or implicitly, is a no-op. */
    public static void link(Conversation a, Conversation b) {
        if (Objects.equals(a.id, b.id)) throw new LinkRuleException("A conversation cannot link to itself.");
        if (!ConversationService.isTopLevel(a.id) || !ConversationService.isTopLevel(b.id)) {
            throw new LinkRuleException("Only the conversations the Conversations page lists link, not a subagent's.");
        }
        if (implicitPair(a, b)) return;
        var lower = a.id < b.id ? a : b;
        var higher = lower == a ? b : a;
        // Two links of one pair in flight, as an agent's parallel tool calls can be, would both pass the check below;
        // the row lock on the pair's lower conversation, held to commit, applies them in turn.
        JPA.em().lock(lower, LockModeType.PESSIMISTIC_WRITE);
        if (ConversationLink.count("lower.id = ?1 AND higher.id = ?2", lower.id, higher.id) > 0) return;
        var row = new ConversationLink();
        row.lower = lower;
        row.higher = higher;
        JPA.em().persist(row);
    }

    /**
     * Remove the stored link between two conversations; a pair not linked is a no-op. The implicit link between a side
     * conversation and the one it started from is not stored, and asking to remove it is refused rather than ignored.
     */
    public static void unlink(Conversation a, Conversation b) {
        int removed = JPA.em().createQuery("DELETE FROM ConversationLink l WHERE l.lower.id = :lower AND l.higher.id = :higher")
                .setParameter("lower", Math.min(a.id, b.id))
                .setParameter("higher", Math.max(a.id, b.id))
                .executeUpdate();
        if (removed == 0 && implicitPair(a, b)) {
            throw new LinkRuleException("A side conversation stays linked to the conversation it started from; that link "
                    + "cannot be removed.");
        }
    }

    /** The conversation's links within {@code reach}, newest activity first, the implicit side links marked. */
    public static List<LinkView> linksOf(Conversation conversation, Reach reach) {
        var implicitById = new LinkedHashMap<Long, Boolean>();
        var stored = JPA.em().createQuery("SELECT l.lower.id, l.higher.id FROM ConversationLink l "
                        + "WHERE l.lower.id = :id OR l.higher.id = :id", Object[].class)
                .setParameter("id", conversation.id)
                .getResultList();
        for (var row : stored) {
            implicitById.put(conversation.id.equals(row[0]) ? (Long) row[1] : (Long) row[0], false);
        }
        if (conversation.sideOfId != null) implicitById.put(conversation.sideOfId, true);
        JPA.em().createQuery("SELECT s.id FROM Conversation s WHERE s.sideOfId = :id", Long.class)
                .setParameter("id", conversation.id)
                .getResultList()
                .forEach(id -> implicitById.put(id, true));
        if (implicitById.isEmpty()) return List.of();
        return fetch(implicitById.keySet()).stream()
                .filter(c -> reach.includes(c.agent.id))
                .sorted(NEWEST_ACTIVITY_FIRST)
                .map(c -> new LinkView(c.id, c.preview == null ? "" : c.preview, c.agent.name, c.channelType,
                        c.updatedAt.toString(), Boolean.TRUE.equals(implicitById.get(c.id))))
                .toList();
    }

    /** Each conversation's stored links whose other end is within {@code reach}; one with none is absent. */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments and Reach.clause's literal paths; every value is bound
    public static Map<Long, Long> linkCounts(Collection<Long> conversationIds, Reach reach) {
        if (conversationIds.isEmpty()) return Map.of();
        // One arm per end, not an OR across both: H2 scans every link for the OR, once per InListChunks chunk, while
        // each arm finds its rows through that end's index (JF-1056). (lower, higher) is unique, so UNION drops only a
        // link both arms found.
        var ends = reach.clause("l.lower.agent.id") + reach.clause("l.higher.agent.id");
        var rows = reach.bind(JPA.em().createQuery("SELECT l.lower.id, l.higher.id FROM ConversationLink l "
                        + "WHERE l.lower.id IN :ids" + ends + " UNION SELECT l.lower.id, l.higher.id FROM ConversationLink l "
                        + "WHERE l.higher.id IN :ids" + ends, Object[].class)
                .setParameter("ids", conversationIds))
                .getResultList();
        var out = new HashMap<Long, Long>();
        for (var row : rows) {
            for (var end : row) {
                if (conversationIds.contains(end)) out.merge((Long) end, 1L, Long::sum);
            }
        }
        return out;
    }

    /**
     * The top-level conversations within {@code reach} whose name holds {@code text}, case-insensitively and taken
     * literally, newest activity first, at most {@code limit}.
     */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments and Reach.clause's literal paths; every value is bound
    public static List<Conversation> findLinkable(String text, Reach reach, int limit) {
        return reach.bind(JPA.em().createQuery("SELECT c FROM Conversation c JOIN FETCH c.agent WHERE "
                                + ConversationService.TOP_LEVEL + reach.clause("c.agent.id")
                                + " AND LOCATE(:text, LOWER(c.preview)) > 0 ORDER BY c.updatedAt DESC, c.id DESC",
                        Conversation.class))
                .setParameter("text", text.toLowerCase(Locale.ROOT))
                .setMaxResults(limit)
                .getResultList();
    }

    /**
     * JPQL predicate over conversation alias {@code c}: it is in a group within {@code reach}, an end of one of the
     * edges {@link #clusters} walks; {@code reach} is bound into {@code named}. Correlated {@code EXISTS} rather than
     * {@code c.id IN} the ids of every group member, which H2 checks against each row one id at a time (JF-1056).
     */
    public static String linkedClause(Reach reach, Map<String, Object> named) {
        reach.bind(named);
        return "(EXISTS (SELECT 1 FROM ConversationLink l WHERE l.lower = c AND " + storedEdge("l", reach) + ")"
                + " OR EXISTS (SELECT 1 FROM ConversationLink l WHERE l.higher = c AND " + storedEdge("l", reach) + ")"
                + " OR (" + sideEdge("c", reach) + ")"
                + " OR EXISTS (SELECT 1 FROM Conversation s WHERE s.sideOfId = c.id AND " + sideEdge("s", reach) + "))";
    }

    /** The groups within {@code reach}, each the ids of a connected cluster of two or more conversations. */
    public static List<Set<Long>> clusters(Reach reach) {
        var parent = new HashMap<Long, Long>();
        for (var edge : edges(reach)) {
            parent.putIfAbsent(edge.a(), edge.a());
            parent.putIfAbsent(edge.b(), edge.b());
            parent.put(root(parent, edge.a()), root(parent, edge.b()));
        }
        return List.copyOf(parent.keySet().stream().collect(Collectors.groupingBy(id -> root(parent, id),
                LinkedHashMap::new, Collectors.toCollection(LinkedHashSet::new))).values());
    }

    /**
     * {@code clusters} as groups of the conversations in {@code byId}, the groups with the newest member activity first.
     * A member missing from {@code byId} is left out.
     */
    public static List<Group> assemble(Collection<Set<Long>> clusters, Map<Long, Conversation> byId) {
        var out = new ArrayList<Group>();
        for (var cluster : clusters) {
            var members = cluster.stream().map(byId::get).filter(Objects::nonNull).sorted(NEWEST_ACTIVITY_FIRST).toList();
            if (members.isEmpty()) continue;
            var oldest = members.stream()
                    .min(Comparator.comparing((Conversation c) -> c.createdAt).thenComparing(c -> c.id))
                    .orElseThrow();
            out.add(new Group(members, oldest));
        }
        out.sort(Comparator.comparing(Group::lastActivity).reversed()
                .thenComparing(g -> g.members().getFirst().id));
        return out;
    }

    /** Stored links with both ends within {@code reach}, then each side's link to the one it started from. */
    @SuppressWarnings("java:S2077") // the JPQL is constant fragments and Reach.clause's literal paths; every value is bound
    private static List<Edge> edges(Reach reach) {
        var out = new ArrayList<Edge>();
        reach.bind(JPA.em().createQuery("SELECT l.lower.id, l.higher.id FROM ConversationLink l WHERE "
                        + storedEdge("l", reach), Object[].class))
                .getResultList()
                .forEach(row -> out.add(new Edge((Long) row[0], (Long) row[1])));
        reach.bind(JPA.em().createQuery("SELECT c.id, c.sideOfId FROM Conversation c WHERE " + sideEdge("c", reach),
                        Object[].class))
                .getResultList()
                .forEach(row -> out.add(new Edge((Long) row[0], (Long) row[1])));
        return out;
    }

    private static String storedEdge(String link, Reach reach) {
        return "1 = 1" + reach.clause(link + ".lower.agent.id") + reach.clause(link + ".higher.agent.id");
    }

    private static String sideEdge(String side, Reach reach) {
        return side + ".sideOfId IS NOT NULL AND " + ConversationService.topLevel(side) + reach.clause(side + ".agent.id")
                + " AND EXISTS (SELECT 1 FROM Conversation o WHERE o.id = " + side + ".sideOfId"
                + reach.clause("o.agent.id") + ")";
    }

    private static Long root(Map<Long, Long> parent, Long id) {
        var r = id;
        var up = parent.getOrDefault(r, r);
        while (!up.equals(r)) {
            r = up;
            up = parent.getOrDefault(r, r);
        }
        return r;
    }

    private static boolean implicitPair(Conversation a, Conversation b) {
        return Objects.equals(a.sideOfId, b.id) || Objects.equals(b.sideOfId, a.id);
    }

    private static List<Conversation> fetch(Collection<Long> ids) {
        return JPA.em().createQuery("SELECT c FROM Conversation c JOIN FETCH c.agent WHERE c.id IN :ids", Conversation.class)
                .setParameter("ids", ids)
                .getResultList();
    }
}
