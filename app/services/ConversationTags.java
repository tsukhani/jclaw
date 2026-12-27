package services;

import jakarta.persistence.LockModeType;
import models.Conversation;
import models.ConversationTag;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Free-form tags on top-level conversations, the ones the Conversations page lists. A tag is stored normalized: trimmed,
 * lowercased and its whitespace runs collapsed, so {@code "Q3  Launch"} and {@code "q3 launch"} are one tag. Every
 * write runs in the caller's transaction and never touches the conversation row's {@code updatedAt}, which the list
 * shows as its last activity.
 */
public final class ConversationTags {

    public static final int MAX_LENGTH = 40;
    public static final int MAX_PER_CONVERSATION = 20;

    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    public record TagCount(String tag, long count) {}

    /** A tag broke a rule; the message names the rule, for the API's 400 and the tool's answer. */
    public static final class TagRuleException extends RuntimeException {
        private final String rule;

        public TagRuleException(String rule) {
            super(rule);
            this.rule = rule;
        }

        public String rule() {
            return rule;
        }
    }

    /**
     * A list filter's tags: a conversation matches when it carries every one. Each is normalized and a repeat counts
     * once. More than a conversation can carry match nothing, which also caps the subqueries {@link #clause} builds.
     */
    public record Filter(List<String> tags) {

        /** The filter {@code raw} asks for, blanks skipped; null when none is left, so the caller adds no constraint. */
        public static @Nullable Filter of(@Nullable Collection<String> raw) {
            if (raw == null) return null;
            var tags = raw.stream().filter(Objects::nonNull).map(ConversationTags::normalize)
                    .filter(t -> !t.isEmpty()).distinct().toList();
            return tags.isEmpty() ? null : new Filter(tags);
        }

        public boolean matchesNothing() {
            return tags.size() > MAX_PER_CONVERSATION;
        }

        /** One {@code AND EXISTS} per tag over the conversation alias {@code c}, each tag bound into {@code named}. */
        public String clause(Map<String, Object> named) {
            var out = new StringBuilder();
            IntStream.range(0, tags.size()).forEach(i -> {
                out.append(" AND EXISTS (SELECT 1 FROM ConversationTag t").append(i).append(" WHERE t").append(i)
                        .append(".conversation = c AND t").append(i).append(".tag = :tag").append(i).append(')');
                named.put("tag" + i, tags.get(i));
            });
            return out.toString();
        }
    }

    private ConversationTags() {}

    public static String normalize(String raw) {
        return WHITESPACE.matcher(raw.strip()).replaceAll(" ").toLowerCase(Locale.ROOT);
    }

    /** {@code raw} normalized, deduplicated and sorted, or a {@link TagRuleException} naming the first rule broken. */
    public static List<String> normalizeAll(Collection<String> raw) {
        var out = new TreeSet<String>();
        for (var r : raw) {
            var tag = normalize(r);
            if (tag.isEmpty()) throw new TagRuleException("A tag cannot be empty.");
            if (tag.length() > MAX_LENGTH) {
                throw new TagRuleException("A tag is at most " + MAX_LENGTH + " characters: \"" + tag + "\" has "
                        + tag.length() + ".");
            }
            if (tag.indexOf(',') >= 0) throw new TagRuleException("A tag cannot contain a comma: \"" + tag + "\".");
            out.add(tag);
        }
        if (out.size() > MAX_PER_CONVERSATION) {
            throw new TagRuleException("A conversation holds at most " + MAX_PER_CONVERSATION + " tags; this would give it "
                    + out.size() + ".");
        }
        return List.copyOf(out);
    }

    /** The conversation's tags, sorted. */
    public static List<String> of(Long conversationId) {
        return JPA.em().createQuery("SELECT t.tag FROM ConversationTag t WHERE t.conversation.id = :id ORDER BY t.tag",
                        String.class)
                .setParameter("id", conversationId)
                .getResultList();
    }

    /** Each conversation's sorted tags in one query; a conversation with none is absent from the map. */
    public static Map<Long, List<String>> byConversation(Collection<Long> conversationIds) {
        if (conversationIds.isEmpty()) return Map.of();
        var rows = JPA.em().createQuery("SELECT t.conversation.id, t.tag FROM ConversationTag t "
                        + "WHERE t.conversation.id IN :ids ORDER BY t.tag", Object[].class)
                .setParameter("ids", conversationIds)
                .getResultList();
        var out = HashMap.<Long, List<String>>newHashMap(rows.size());
        for (var row : rows) {
            out.computeIfAbsent((Long) row[0], _ -> new ArrayList<>()).add((String) row[1]);
        }
        return out;
    }

    /**
     * The distinct tags on the conversations of {@code agentId}, or of every agent when null, each with how many
     * conversations carry it: the most used first, then by name.
     */
    public static List<TagCount> inUse(@Nullable Long agentId) {
        var query = JPA.em().createQuery("SELECT t.tag, COUNT(t) FROM ConversationTag t"
                + (agentId == null ? "" : " WHERE t.conversation.agent.id = :agentId")
                + " GROUP BY t.tag ORDER BY COUNT(t) DESC, t.tag", Object[].class);
        if (agentId != null) query.setParameter("agentId", agentId);
        return query.getResultList().stream().map(row -> new TagCount((String) row[0], (Long) row[1])).toList();
    }

    /** Make {@code raw} the conversation's whole tag set; answers the set as stored. */
    public static List<String> replace(Conversation conversation, Collection<String> raw) {
        var wanted = normalizeAll(raw);
        requireTopLevel(conversation);
        return write(conversation, _ -> wanted);
    }

    /** Add {@code raw} to the conversation's tags; one already there is a no-op. Answers the set as stored. */
    public static List<String> add(Conversation conversation, Collection<String> raw) {
        var adding = normalizeAll(raw);
        requireTopLevel(conversation);
        return write(conversation, current -> {
            var union = new TreeSet<>(current);
            union.addAll(adding);
            return normalizeAll(union);
        });
    }

    /** Take {@code raw} off the conversation's tags; one it does not carry is a no-op. Answers the set as stored. */
    public static List<String> remove(Conversation conversation, Collection<String> raw) {
        var removing = raw.stream().map(ConversationTags::normalize).toList();
        return write(conversation, current -> current.stream().filter(t -> !removing.contains(t)).toList());
    }

    /**
     * Locks the conversation row until the caller's transaction commits, so two edits in flight, such as an agent's
     * parallel tool calls, apply one after the other: neither can pass the cap the other filled, nor insert the tag the
     * other is inserting into the unique pair.
     */
    private static List<String> write(Conversation conversation, UnaryOperator<List<String>> edit) {
        var em = JPA.em();
        em.lock(conversation, LockModeType.PESSIMISTIC_WRITE);
        var current = of(conversation.id);
        var wanted = edit.apply(current);
        var dropping = current.stream().filter(t -> !wanted.contains(t)).toList();
        if (!dropping.isEmpty()) {
            em.createQuery("DELETE FROM ConversationTag t WHERE t.conversation.id = :id AND t.tag IN :tags")
                    .setParameter("id", conversation.id)
                    .setParameter("tags", dropping)
                    .executeUpdate();
        }
        for (var tag : wanted) {
            if (current.contains(tag)) continue;
            var row = new ConversationTag();
            row.conversation = conversation;
            row.tag = tag;
            em.persist(row);
        }
        return wanted.stream().sorted().toList();
    }

    private static void requireTopLevel(Conversation conversation) {
        if (!ConversationService.isTopLevel(conversation.id)) {
            throw new TagRuleException("Only the conversations the Conversations page lists take tags, not a subagent's.");
        }
    }
}
