package services;

import channels.QuotedReply;
import models.Conversation;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The chat's outline of a conversation (JF-232): the operator's prompts, each with its 1-based row among all the
 * conversation's rows, as the chat's context meter counts them, and the time it was sent. It needs no model, so every
 * open tab reads the same outline from the rows themselves.
 */
public final class ConversationOutline {

    /** The chat clamps a preview to six lines, so the rest of a long paste would only travel. */
    static final int PREVIEW_CHARS = 600;
    /** The chat cuts a line by its width; this only bounds what travels. */
    static final int LINE_CHARS = 200;

    private static final Pattern FENCE = Pattern.compile("^(```|~~~)");
    private static final Pattern RULE = Pattern.compile("^([-*_]\\s*){3,}$");
    private static final Pattern LEAD = Pattern.compile(
            "^(?:>\\s?)*(?:#{1,6}\\s+)?(?:(?:[-*+]|\\d{1,9}[.)])\\s+)?(?:\\[[ xX]]\\s+)?");
    private static final Pattern IMAGE = Pattern.compile("!\\[([^\\]]*)]\\([^)]*\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)]\\([^)]*\\)");
    private static final Pattern AUTOLINK = Pattern.compile("<(https?://[^>\\s]+)>");
    private static final Pattern CODE_SPAN = Pattern.compile("(`+)(.+?)\\1");
    private static final Pattern STRONG = Pattern.compile("(\\*\\*|__|~~)(?=\\S)(.+?)(?<=\\S)\\1");
    // A lone * or _ only where it wraps words, so snake_case and 2*3 keep theirs.
    private static final Pattern EMPHASIS = Pattern.compile("(?<![\\w*])([*_])(?=\\S)(.+?)(?<=\\S)\\1(?![\\w*])");
    private static final Pattern SPACE = Pattern.compile("\\s+");

    private ConversationOutline() {}

    /**
     * One of the operator's prompts.
     *
     * @param row         its 1-based position among every row of the conversation
     * @param receivedAt  when it arrived, for a prompt that waited in the queue; null for one saved as it arrived
     * @param line        its first line as plain text ({@link #line}); empty for a prompt of attachments only
     * @param text        its words without a quoted reply's quote, cut at {@value #PREVIEW_CHARS} characters
     * @param attachments the names of its files, in the order attached
     */
    public record Prompt(long id, int row, String createdAt, @Nullable String receivedAt, String line, String text,
                         List<String> attachments) {}

    /**
     * @param rows     every row of the conversation, the last row an End jump reaches
     * @param timezone the zone Settings shows times in (JCLAW-438), so the chat need not resolve it again
     */
    public record Outline(int rows, String timezone, List<Prompt> prompts) {}

    /**
     * The outline of {@code conversation}. Its prompts are its USER rows the operator wrote: a subagent's result, an
     * agent's message to it and an inline child's rows are USER rows too, and a command the server answers saves no
     * USER row, so neither is listed.
     */
    public static Outline of(Conversation conversation) {
        var em = JPA.em();
        List<Long> ids = em.createQuery("SELECT m.id FROM Message m WHERE m.conversation = :c ORDER BY m.id", Long.class)
                .setParameter("c", conversation)
                .getResultList();
        List<Object[]> users = em.createQuery("SELECT m.id, m.content, m.createdAt, m.receivedAt FROM Message m"
                        + " WHERE m.conversation = :c AND m.role = :role AND m.messageKind IS NULL"
                        + " AND m.subagentRunId IS NULL ORDER BY m.id", Object[].class)
                .setParameter("c", conversation)
                .setParameter("role", MessageRole.USER.value)
                .getResultList();
        var files = attachmentNames(users.stream().map(u -> (Long) u[0]).toList());
        var prompts = new ArrayList<Prompt>(users.size());
        for (var u : users) {
            long id = (Long) u[0];
            var names = files.getOrDefault(id, List.of());
            var words = words((String) u[1]);
            if (words.isEmpty() && names.isEmpty()) continue;
            var receivedAt = (Instant) u[3];
            prompts.add(new Prompt(id, Collections.binarySearch(ids, id) + 1, u[2].toString(),
                    receivedAt == null ? null : receivedAt.toString(), line(words), cap(words, PREVIEW_CHARS), names));
        }
        return new Outline(ids.size(), TimezoneResolver.appZone().getId(), prompts);
    }

    private static Map<Long, List<String>> attachmentNames(List<Long> messageIds) {
        if (messageIds.isEmpty()) return Map.of();
        List<Object[]> rows = JPA.em().createQuery("SELECT a.message.id, a.originalFilename FROM MessageAttachment a"
                        + " WHERE a.message.id IN :ids ORDER BY a.id", Object[].class)
                .setParameter("ids", messageIds)
                .getResultList();
        var out = new HashMap<Long, List<String>>();
        for (var r : rows) out.computeIfAbsent((Long) r[0], _ -> new ArrayList<>()).add((String) r[1]);
        return out;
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

    private static String plain(String line) {
        if (RULE.matcher(line).matches()) return "";
        var s = LEAD.matcher(line).replaceFirst("");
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
