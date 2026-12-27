package services;

import agents.SideConversations;
import channels.QuotedReply;
import models.Conversation;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The chat's outline of a conversation (JF-232): the operator's prompts, each with its 1-based row among all the
 * conversation's rows, as the chat's context meter counts them, and the time it was sent. It needs no model, so every
 * open tab reads the same outline from the rows themselves.
 */
public final class ConversationOutline {

    /**
     * The preview clamps to six lines, but the accessible description reads the prompt whole (M1-45), so only a paste
     * past this is cut.
     */
    static final int PREVIEW_CHARS = 4_000;
    /** The chat cuts a line by its width; this only bounds what travels. */
    static final int LINE_CHARS = 200;
    /**
     * How much of each prompt is read: the preview's cap with room for the Markdown and blank lines that come off, so
     * every refetch does not read a long conversation's pastes whole. A prompt opening with more code than this shows
     * the code's first line.
     */
    static final int READ_CHARS = 2 * PREVIEW_CHARS;

    private static final Pattern FENCE = Pattern.compile("^(```|~~~)");
    // Repeated groups are possessive: a backtracking one recurses per repetition, and about 4,500 of them (a line of
    // "- - -" or ">>>" within the read cap) overflowed the stack (measured).
    private static final Pattern RULE = Pattern.compile("^(?:[-*_]\\s*+){3,}+$");
    private static final String QUOTES = "(?:>\\s?)*+";
    private static final String HEADING = "(?:#{1,6}\\s+)?";
    private static final String LIST_MARKER = "(?:(?:[-*+]|\\d{1,9}[.)])\\s+)?";
    private static final String TASK_BOX = "(?:\\[[ xX]]\\s+)?";
    private static final Pattern LEAD = Pattern.compile("^" + QUOTES + HEADING + LIST_MARKER + TASK_BOX);
    // The preview shows a prompt's lines as lines, so a list keeps its markers.
    private static final Pattern PREVIEW_LEAD = Pattern.compile("^" + QUOTES + HEADING);
    private static final Pattern IMAGE = Pattern.compile("!\\[([^\\]]*)]\\([^)]*\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)]\\([^)]*\\)");
    private static final Pattern AUTOLINK = Pattern.compile("<(https?://[^>\\s]+)>");
    // From a run's first backtick and with all of it, as Markdown reads one, so a run nothing closes is tried once.
    private static final Pattern CODE_SPAN = Pattern.compile("(?<!`)(`++)(.+?)\\1");
    private static final Pattern STRONG = Pattern.compile("(\\*\\*|__|~~)(?=\\S)(.+?)(?<=\\S)\\1");
    // A lone * or _ only where it wraps words, so snake_case and 2*3 keep theirs.
    private static final Pattern EMPHASIS = Pattern.compile("(?<![\\w*])([*_])(?=\\S)(.+?)(?<=\\S)\\1(?![\\w*])");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    /** Ends every {@link #version} from before a restart: a commit H2 lost to a hard stop can reuse its ids. */
    private static final String BOOT = UUID.randomUUID().toString();

    private ConversationOutline() {}

    /**
     * One of the operator's prompts.
     *
     * @param row         its 1-based position among every row of the conversation
     * @param receivedAt  when it arrived, for a prompt that waited in the queue; null for one saved as it arrived
     * @param line        its first line as plain text ({@link #line}); empty for a prompt of attachments only
     * @param text        its words without a quoted reply's quote, as {@link #preview} shows them
     * @param attachments the names of its files, in the order attached
     */
    public record Prompt(long id, int row, String createdAt, @Nullable String receivedAt, String line, String text,
                         List<String> attachments) {}

    /**
     * A topic a summary model named (JF-691), over the rows still there in its stretch of the conversation.
     *
     * @param from    the 1-based row its first remaining row is at
     * @param to      the row its last remaining row is at
     * @param firstId that first row's message id, a heading's jump target
     * @param lastId  its last remaining row's message id, so the chat can tell which topic the row in view is in
     */
    public record Topic(long id, String heading, int from, int to, long firstId, long lastId) {}

    /**
     * @param rows        every row of the conversation, the last row an End jump reaches
     * @param lastId      its newest row's id, 0 for none: a row the chat holds past it is one this outline has not
     *                    counted
     * @param timezone    the zone Settings shows times in (JCLAW-438), so the chat need not resolve it again
     * @param topics      its topics in order; every prompt after the last one's rows is under Latest
     * @param summarizing a summary model is reading its next part now (M1-50)
     * @param unavailable why no headings come, the model that failed ({@code compaction}, {@code compaction_and_agent}
     *                    when its failover failed too, {@code router} or {@code agent}) or {@code none} when it has no
     *                    model to ask; null otherwise
     */
    public record Outline(int rows, long lastId, String timezone, List<Prompt> prompts, List<Topic> topics,
                          boolean summarizing, @Nullable String unavailable) {}

    /**
     * Whether a row of this role, kind and inline run may be one of the operator's prompts: a request, or one they
     * steered into a running reply. A side conversation's answer they included and then steered passes too, since only
     * its metadata tells it apart: the caller drops it by {@link Content#side()}.
     */
    static boolean isPrompt(@Nullable Object role, @Nullable Object kind, @Nullable Object subagentRunId) {
        return MessageRole.USER.value.equals(role) && (kind == null || isSteered(kind)) && subagentRunId == null;
    }

    /** Whether a row of this role, kind and inline run is a side conversation's answer queued as a request (JF-692). */
    static boolean isIncluded(@Nullable Object role, @Nullable Object kind, @Nullable Object subagentRunId) {
        return MessageRole.USER.value.equals(role) && SideConversations.MESSAGE_KIND_INCLUDED.equals(kind)
                && subagentRunId == null;
    }

    /** Whether a row of this kind was steered into a running turn (JF-205), so it joined that turn's exchange. */
    static boolean isSteered(@Nullable Object kind) {
        return kind instanceof String k && ConversationQueue.SteerForm.ofKind(k) != null;
    }

    /**
     * The outline of {@code conversation}. Its prompts are its USER rows the operator wrote, the requests steered into
     * a reply among them: a subagent's result, an agent's message to it and an inline child's rows are USER rows too,
     * and a command the server answers saves no USER row, so neither is listed.
     */
    public static Outline of(Conversation conversation) {
        var em = JPA.em();
        // One statement for every row, so a row a running turn commits meanwhile cannot shift or lose a prompt's row.
        List<Object[]> all = em.createQuery("SELECT m.id, m.role, m.messageKind, m.subagentRunId, m.createdAt,"
                        + " m.receivedAt FROM Message m WHERE m.conversation = :c ORDER BY m.id", Object[].class)
                .setParameter("c", conversation)
                .getResultList();
        var userRows = new ArrayList<Object[]>();
        var rows = new ArrayList<Integer>();
        for (int i = 0; i < all.size(); i++) {
            var r = all.get(i);
            if (!isPrompt(r[1], r[2], r[3])) continue;
            userRows.add(r);
            rows.add(i + 1);
        }
        var ids = userRows.stream().map(u -> (Long) u[0]).toList();
        var contents = contents(ids);
        var files = attachmentNames(ids);
        var prompts = new ArrayList<Prompt>(userRows.size());
        for (int i = 0; i < userRows.size(); i++) {
            var u = userRows.get(i);
            long id = (Long) u[0];
            var content = contents.get(id);
            // Deleted since the rows were read, or a side's answer steered in: the operator did not write it.
            if (content == null || content.side() != null) continue;
            var names = files.getOrDefault(id, List.of());
            var words = words(content.text());
            if (words.isEmpty() && names.isEmpty()) continue;
            var text = preview(words);
            if (content.cut() && !text.endsWith("…")) text += "…";
            var receivedAt = (Instant) u[5];
            prompts.add(new Prompt(id, rows.get(i), u[4].toString(),
                    receivedAt == null ? null : receivedAt.toString(), line(words), text, names));
        }
        var unavailable = ConversationTopics.unavailable(conversation.id);
        return new Outline(all.size(), all.isEmpty() ? 0L : (Long) all.getLast()[0],
                TimezoneResolver.browserId(TimezoneResolver.appZone()), prompts,
                topics(storedTopics(conversation), all), ConversationTopics.isSummarizing(conversation.id),
                unavailable != null ? unavailable.wire() : null);
    }

    /**
     * A tag of {@code conversation}'s outline that reads no row's text: its rows' and their files' counts and newest
     * ids, its topics, and the summary state and zone the outline reports. Ids only grow and nothing the outline shows
     * of a saved row is edited in place, so the counts and newest ids move with every row or file saved or deleted.
     * Read it before {@link #of}: a row saved between the two then costs the next read its 304, never shows it a stale
     * outline.
     */
    public static String version(Conversation conversation) {
        var em = JPA.em();
        var rows = em.createQuery("SELECT COUNT(m.id), MAX(m.id) FROM Message m WHERE m.conversation = :c",
                        Object[].class)
                .setParameter("c", conversation)
                .getSingleResult();
        var files = em.createQuery("SELECT COUNT(a.id), MAX(a.id) FROM MessageAttachment a"
                        + " WHERE a.message.conversation = :c", Object[].class)
                .setParameter("c", conversation)
                .getSingleResult();
        var state = new StringBuilder(BOOT);
        for (var part : List.of(rows, files)) state.append('|').append(part[0]).append(',').append(part[1]);
        for (var t : storedTopics(conversation)) {
            var heading = (String) t[1];
            state.append('|').append(t[0]).append(',').append(t[2]).append(',').append(heading.length()).append(':')
                    .append(heading);
        }
        var unavailable = ConversationTopics.unavailable(conversation.id);
        state.append('|').append(ConversationTopics.isSummarizing(conversation.id))
                .append('|').append(unavailable != null ? unavailable.wire() : "")
                .append('|').append(TimezoneResolver.browserId(TimezoneResolver.appZone()));
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(state.toString().getBytes(StandardCharsets.UTF_8));
            return '"' + HexFormat.of().formatHex(digest, 0, 16) + '"';
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Object[]> storedTopics(Conversation conversation) {
        return JPA.em().createQuery("SELECT t.id, t.heading, t.throughMessageId FROM ConversationTopic t"
                        + " WHERE t.conversation = :c ORDER BY t.throughMessageId, t.id", Object[].class)
                .setParameter("c", conversation)
                .getResultList();
    }

    /** The topics with rows left in their stretch, each stretch running on from the topic before it (D37). */
    private static List<Topic> topics(List<Object[]> stored, List<Object[]> all) {
        var out = new ArrayList<Topic>(stored.size());
        int next = 0;
        for (var t : stored) {
            long through = (Long) t[2];
            int first = next;
            while (next < all.size() && (Long) all.get(next)[0] <= through) next++;
            if (next > first) {
                out.add(new Topic((Long) t[0], (String) t[1], first + 1, next, (Long) all.get(first)[0],
                        (Long) all.get(next - 1)[0]));
            }
        }
        return out;
    }

    /**
     * The part of a prompt read, and whether more of it was left unread.
     *
     * @param side the side conversation's title when the row holds its answer the operator included, the answer alone
     *             then being {@code text}; null for the operator's own words
     */
    record Content(String text, boolean cut, @Nullable String side) {}

    /** Each prompt's start, read on past a quoted reply's quote so the operator's words after it are read too. */
    static Map<Long, Content> contents(List<Long> messageIds) {
        if (messageIds.isEmpty()) return Map.of();
        var out = read(messageIds, READ_CHARS);
        // A reply's quote comes ahead of the operator's words and can fill the part read: read on past the longest quote
        // under its header line, so the words after it get as much as an unquoted prompt's and a paste is not read whole.
        var quoted = new ArrayList<Long>();
        int header = 0;
        for (var e : out.entrySet()) {
            var text = e.getValue().text();
            if (!e.getValue().cut() || QuotedReply.wordsAfterBlock(text) == null) continue;
            quoted.add(e.getKey());
            header = Math.max(header, text.indexOf('\n'));
        }
        if (!quoted.isEmpty()) out.putAll(read(quoted, header + QuotedReply.MAX_QUOTE_CHARS + "\n\n".length() + READ_CHARS));
        return out;
    }

    /**
     * The first {@code chars} characters of each message's content, never ending on half a surrogate pair. For a request
     * steered into a reply they are the operator's words, which its metadata keeps: an Ask's content is the framing the
     * model was sent around them. For a side conversation's included answer they are the answer, without the line
     * naming the side.
     */
    private static Map<Long, Content> read(List<Long> messageIds, int chars) {
        List<Object[]> rows = JPA.em().createQuery("SELECT m.id, SUBSTRING(m.content, 1, :n), LENGTH(m.content),"
                        + " m.messageKind, m.metadata FROM Message m WHERE m.id IN :ids", Object[].class)
                .setParameter("n", chars)
                .setParameter("ids", messageIds)
                .getResultList();
        var out = new HashMap<Long, Content>();
        for (var r : rows) {
            var included = ConversationService.includedAnswer((String) r[3], (String) r[4]);
            var words = included != null && included.text() != null ? included.text()
                    : ConversationService.steeredWords((String) r[3], (String) r[4]);
            var text = words != null
                    ? words.substring(0, Math.min(words.length(), chars))
                    : Objects.requireNonNullElse((String) r[1], "");
            boolean cut = words != null ? words.length() > chars : r[2] != null && ((Number) r[2]).longValue() > chars;
            if (cut && Character.isHighSurrogate(text.charAt(text.length() - 1))) text = text.substring(0, text.length() - 1);
            out.put((Long) r[0], new Content(text, cut, included != null ? included.title() : null));
        }
        return out;
    }

    static Map<Long, List<String>> attachmentNames(List<Long> messageIds) {
        if (messageIds.isEmpty()) return Map.of();
        List<Object[]> rows = JPA.em().createQuery("SELECT a.message.id, a.originalFilename FROM MessageAttachment a"
                        + " WHERE a.message.id IN :ids ORDER BY a.id", Object[].class)
                .setParameter("ids", messageIds)
                .getResultList();
        return rows.stream().collect(Collectors.groupingBy(r -> (Long) r[0], HashMap::new,
                Collectors.mapping(r -> (String) r[1], Collectors.toUnmodifiableList())));
    }

    /** What the operator wrote, without the quote a reply carries ahead of it. */
    public static String words(@Nullable String content) {
        if (content == null) return "";
        var after = QuotedReply.wordsAfterBlock(content);
        return (after != null ? after : content).strip();
    }

    /**
     * A prompt's first line as plain text (M1 D34): the first line of prose with its Markdown taken off and its
     * whitespace collapsed, else, for a prompt of code alone, the code's first line. Code blocks are passed over
     * because the question usually follows the pasted code.
     */
    public static String line(String words) {
        String code = null;
        boolean fenced = false;
        for (var raw : words.split("\n", -1)) {
            var trimmed = raw.strip();
            if (FENCE.matcher(trimmed).lookingAt()) {
                fenced = !fenced;
                continue;
            }
            if (trimmed.isEmpty()) continue;
            if (fenced) {
                if (code == null) code = trimmed;
                continue;
            }
            var plain = plain(trimmed);
            if (!plain.isEmpty()) return cap(plain, LINE_CHARS);
        }
        return code == null ? "" : cap(SPACE.matcher(code).replaceAll(" "), LINE_CHARS);
    }

    /**
     * A prompt's words as its preview and its accessible description show them (M1-45): each line of prose with its
     * Markdown taken off as the line's is, though a list keeps its markers, the code inside a fence as written without
     * the fences, and at most one blank line between paragraphs, cut at {@value #PREVIEW_CHARS} characters.
     */
    public static String preview(String words) {
        var lines = new ArrayList<String>();
        boolean fenced = false;
        for (var raw : words.split("\n", -1)) {
            var trimmed = raw.strip();
            if (FENCE.matcher(trimmed).lookingAt()) {
                fenced = !fenced;
                continue;
            }
            String shown;
            if (fenced) shown = raw.stripTrailing();
            else if (RULE.matcher(trimmed).matches()) shown = "";
            else shown = inline(PREVIEW_LEAD.matcher(trimmed).replaceFirst(""));
            if (shown.isEmpty() && (lines.isEmpty() || lines.getLast().isEmpty())) continue;
            lines.add(shown);
        }
        while (!lines.isEmpty() && lines.getLast().isEmpty()) lines.removeLast();
        return cap(String.join("\n", lines), PREVIEW_CHARS);
    }

    private static String plain(String line) {
        if (RULE.matcher(line).matches()) return "";
        return inline(LEAD.matcher(line).replaceFirst(""));
    }

    private static String inline(String s) {
        s = IMAGE.matcher(s).replaceAll("$1");
        s = LINK.matcher(s).replaceAll("$1");
        s = AUTOLINK.matcher(s).replaceAll("$1");
        s = CODE_SPAN.matcher(s).replaceAll("$2");
        s = STRONG.matcher(s).replaceAll("$2");
        s = EMPHASIS.matcher(s).replaceAll("$2");
        return SPACE.matcher(s).replaceAll(" ").strip();
    }

    private static String cap(String s, int max) {
        if (s.length() <= max) return s;
        int cut = Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max;
        return s.substring(0, cut).stripTrailing() + "…";
    }
}
