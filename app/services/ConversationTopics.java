package services;

import agents.MessageHydrator;
import agents.SummaryModels;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.Usage;
import models.Agent;
import models.Conversation;
import models.ConversationTopic;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * The topic headings of a conversation's outline (JF-691): a summary model reads each closed part of the conversation,
 * a few exchanges cut down, and either names a new topic or extends the last one (M1 D30 to D33). Each part is read
 * once, so a conversation's cost grows with its new exchanges only. The model is {@link SummaryModels#resolve}'s, the
 * one compaction uses, so a conversation never reaches a provider its agent was not set up to use; nothing it writes
 * goes into the conversation or its prompt.
 */
public final class ConversationTopics {

    /** D32: a part closes once this many exchanges have ended since the last summarized one... */
    public static final int PART_EXCHANGES = 5;
    /** ...or once the conversation has been quiet this long with at least {@link #QUIET_EXCHANGES} of them. */
    public static final Duration QUIET = Duration.ofMinutes(10);
    public static final int QUIET_EXCHANGES = 2;
    /** A model that failed is asked again on the first part due after this long, not on every turn's end. */
    public static final Duration RETRY_AFTER = Duration.ofMinutes(5);
    /** D31's estimate A: the prompt to this many characters... */
    public static final int PROMPT_CHARS = 600;
    /** ...and the reply to its first this many, tool calls as names only. */
    public static final int REPLY_CHARS = 1_200;
    public static final int HEADING_CHARS = 120;
    /** How many conversations' shown outlines are remembered, as the chat remembers its last 200 (D42). */
    private static final int SHOWN_KEPT = 200;
    private static final String CATEGORY = "outline";

    public static final String INSTRUCTIONS = """
            You write the topic headings of a chat's outline. A heading names what one stretch of the conversation \
            is about, the way a section title does: plain words, 3 to 8 of them, sentence case, no quotes, no final \
            period, and never a list of keywords.

            You are given the heading of the topic the conversation was last on, if there is one, and the exchanges \
            that came after it: each is the user's prompt, the start of the reply, and the names of any tools the \
            reply used. Decide whether these exchanges continue that topic or start a new one.

            Answer with one JSON object and nothing else:
            {"continues": true, "heading": "..."} when they continue the last topic, with its heading kept, or \
            rewritten to cover the new exchanges too;
            {"continues": false, "heading": "..."} when they start a new topic, with a heading for the new one.""";

    /** Why the outline's headings are not coming: which model failed, or that there is none to ask. */
    public enum Unavailable {
        COMPACTION, ROUTER, AGENT, NONE;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private record Failure(Unavailable why, Instant at) {}

    private static final Map<Long, CompletableFuture<Void>> RUNNING = new ConcurrentHashMap<>();
    private static final Map<Long, Failure> FAILED = new ConcurrentHashMap<>();
    private static final Set<Long> SHOWN = Collections.synchronizedSet(Collections.newSetFromMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
                    return size() > SHOWN_KEPT;
                }
            }));
    private static final Map<Long, ScheduledFuture<?>> QUIET_CHECKS = new ConcurrentHashMap<>();
    // A platform thread waits out the quiet minutes, not a parked virtual thread per conversation (JDK-8373224).
    private static final ScheduledExecutorService QUIET_TIMER = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("outline-quiet").daemon().factory());
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private static final Pattern MARKUP = Pattern.compile("[*_`#>]+");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern LABEL = Pattern.compile("^(?i:heading|topic|title)\\s*:\\s*");

    private ConversationTopics() {}

    /** True while a part of {@code conversationId} is being summarized: M1-50's mark on Latest. */
    public static boolean isSummarizing(Long conversationId) {
        return RUNNING.containsKey(conversationId);
    }

    /** Why the headings stopped, while no summary runs; null once a part was summarized or none was due. */
    public static @Nullable Unavailable unavailable(Long conversationId) {
        if (isSummarizing(conversationId)) return null;
        var failure = FAILED.get(conversationId);
        return failure != null ? failure.why() : null;
    }

    /**
     * Starts summarizing {@code conversationId}'s due parts on a thread of its own when one is due and none runs yet;
     * {@code shown} when a chat shows its outline (D41's threshold, which only the chat measures). Until a chat has shown
     * it, or a topic exists, a conversation is not summarized: the short ones that never show an outline cost nothing,
     * and one first shown long after it began is backfilled then, five exchanges a call (D32). The clock is read here,
     * so a caller's frozen clock decides what the thread summarizes.
     *
     * @return true when it started
     */
    public static boolean nudge(Long conversationId, boolean shown) {
        if (shown) SHOWN.add(conversationId);
        if (RUNNING.containsKey(conversationId)) return false;
        var now = AppClock.now();
        var plan = Tx.run(() -> plan(conversationId, now));
        if (plan == null || plan.next() == null) return false;
        var mine = new CompletableFuture<Void>();
        if (RUNNING.putIfAbsent(conversationId, mine) != null) return false;
        announce(conversationId, true);
        // Never interrupted or canceled: it writes through H2 (AGENTS.md, Known pitfalls), and its model call ends on its
        // own timeout. Not the caller's trust either: it starts no turn.
        Thread.ofVirtual().name("outline-" + conversationId).inheritInheritableThreadLocals(false).start(() -> {
            try {
                summarizeDue(conversationId, now);
            } catch (RuntimeException e) {
                EventLogger.warn(CATEGORY, null, null, "Outlining conversation %d failed: %s"
                        .formatted(conversationId, e.getMessage()));
            } finally {
                RUNNING.remove(conversationId, mine);
                mine.complete(null);
                announce(conversationId, false);
            }
        });
        return true;
    }

    /** The summary running for {@code conversationId}, completing when it ends; null when none is. */
    public static @Nullable CompletableFuture<Void> runningForTest(Long conversationId) {
        var running = RUNNING.get(conversationId);
        return running != null ? running.copy() : null;
    }

    /** Forgets a conversation's failure and shown outline, as a restart does; tests only. */
    public static void forgetForTest(Long conversationId) {
        FAILED.remove(conversationId);
        SHOWN.remove(conversationId);
    }

    /**
     * The bus listener: a conversation gone idle has ended an exchange, so a part may be due now, and D32's quiet
     * minutes are counted from here.
     */
    public static BiConsumer<String, Map<String, Object>> listener() {
        return (type, data) -> {
            if (!NotificationBus.BUS_CONVERSATION_BUSY.equals(type) || !Boolean.FALSE.equals(data.get("busy"))) return;
            if (!(data.get("conversationId") instanceof Number id)) return;
            long conversationId = id.longValue();
            startNudge(conversationId);
            var holder = new AtomicReference<ScheduledFuture<?>>();
            var check = QUIET_TIMER.schedule(() -> {
                QUIET_CHECKS.remove(conversationId, holder.get());
                startNudge(conversationId);
            }, QUIET.toSeconds() + 5, TimeUnit.SECONDS);
            holder.set(check);
            var earlier = QUIET_CHECKS.put(conversationId, check);
            if (earlier != null) earlier.cancel(false);
        };
    }

    /** Subscribes {@link #listener} to the bus, once per application start. */
    public static void install() {
        if (INSTALLED.compareAndSet(false, true)) NotificationBus.subscribeEvents(listener());
    }

    // The publisher's thread, or the timer's, must not wait on the database.
    private static void startNudge(long conversationId) {
        Thread.ofVirtual().name("outline-nudge-" + conversationId).inheritInheritableThreadLocals(false).start(() -> {
            try {
                nudge(conversationId, false);
            } catch (RuntimeException e) {
                EventLogger.warn(CATEGORY, null, null, "Checking the outline of conversation %d failed: %s"
                        .formatted(conversationId, e.getMessage()));
            }
        });
    }

    private static void announce(Long conversationId, boolean summarizing) {
        NotificationBus.publishDetached(NotificationBus.BUS_CONVERSATION_OUTLINE,
                Map.of("conversationId", conversationId, "summarizing", summarizing));
    }

    /** One exchange: an operator's prompt and every row after it up to the next one. */
    record Exchange(long promptId, long lastId, Instant endedAt) {}

    /**
     * What is left to summarize: the rows after the last topic, as the exchanges that have ended.
     *
     * @param next the exchanges of the part due now, or null when none is
     */
    record Plan(@Nullable LastTopic last, long through, List<Exchange> ended, @Nullable List<Exchange> next) {}

    record LastTopic(long id, String heading) {}

    /** {@code conversationId}'s plan at {@code now}; null when the conversation is gone. */
    static @Nullable Plan plan(Long conversationId, Instant now) {
        var em = JPA.em();
        if (em.find(Conversation.class, conversationId) == null) return null;
        List<Object[]> stored = em.createQuery("SELECT t.id, t.heading, t.throughMessageId FROM ConversationTopic t"
                        + " WHERE t.conversation.id = :c ORDER BY t.throughMessageId DESC, t.id DESC", Object[].class)
                .setParameter("c", conversationId)
                .getResultList();
        LastTopic last = null;
        long through = 0L;
        for (int i = 0; i < stored.size() && last == null; i++) {
            long upTo = (Long) stored.get(i)[2];
            long after = i + 1 < stored.size() ? (Long) stored.get(i + 1)[2] : 0L;
            if (hasRows(conversationId, after, upTo)) {
                last = new LastTopic((Long) stored.get(i)[0], (String) stored.get(i)[1]);
                through = upTo;
            } else {
                // D37: a topic left with no rows goes. Kept, a part could continue it, and extending the topic before it
                // instead would put that one's range past it.
                em.createQuery("DELETE FROM ConversationTopic t WHERE t.id = :id").setParameter("id", stored.get(i)[0])
                        .executeUpdate();
            }
        }
        if (last == null && !SHOWN.contains(conversationId)) return new Plan(null, 0L, List.of(), null);
        var ended = endedExchanges(conversationId, through);
        var failure = FAILED.get(conversationId);
        boolean retryWaits = failure != null && now.isBefore(failure.at().plus(RETRY_AFTER));
        List<Exchange> next = null;
        if (!retryWaits && ended.size() >= PART_EXCHANGES) next = ended.subList(0, PART_EXCHANGES);
        else if (!retryWaits && ended.size() >= QUIET_EXCHANGES && quiet(conversationId, ended, now)) next = ended;
        return new Plan(last, through, ended, next);
    }

    private static boolean hasRows(Long conversationId, long after, long upTo) {
        return !JPA.em().createQuery("SELECT m.id FROM Message m WHERE m.conversation.id = :c AND m.id > :a AND m.id <= :u",
                        Long.class)
                .setParameter("c", conversationId)
                .setParameter("a", after)
                .setParameter("u", upTo)
                .setMaxResults(1)
                .getResultList()
                .isEmpty();
    }

    // A conversation whose reply still runs is never quiet: its last exchange has not ended.
    private static boolean quiet(Long conversationId, List<Exchange> ended, Instant now) {
        return !ConversationQueue.isBusy(conversationId) && !now.isBefore(ended.getLast().endedAt().plus(QUIET));
    }

    /**
     * The exchanges after row {@code through} that have ended: all but the last, and the last too unless a reply runs.
     * Rows ahead of the first prompt, a reply's late row among them, go with it.
     */
    private static List<Exchange> endedExchanges(Long conversationId, long through) {
        List<Object[]> rows = JPA.em().createQuery("SELECT m.id, m.role, m.messageKind, m.subagentRunId, m.createdAt"
                        + " FROM Message m WHERE m.conversation.id = :c AND m.id > :t ORDER BY m.id", Object[].class)
                .setParameter("c", conversationId)
                .setParameter("t", through)
                .getResultList();
        var out = new ArrayList<Exchange>();
        Long prompt = null;
        long lastId = 0;
        Instant endedAt = Instant.EPOCH;
        for (var r : rows) {
            if (ConversationOutline.isPrompt(r[1], r[2], r[3]) && prompt != null) {
                out.add(new Exchange(prompt, lastId, endedAt));
                prompt = null;
            }
            if (prompt == null && ConversationOutline.isPrompt(r[1], r[2], r[3])) prompt = (Long) r[0];
            lastId = (Long) r[0];
            endedAt = (Instant) r[4];
        }
        if (prompt != null && !ConversationQueue.isBusy(conversationId)) out.add(new Exchange(prompt, lastId, endedAt));
        return out;
    }

    /** Summarizes each part due at {@code now}, oldest first, until none is or the model fails. */
    private static void summarizeDue(Long conversationId, Instant now) {
        while (true) {
            var plan = Tx.run(() -> plan(conversationId, now));
            if (plan == null || plan.next() == null) return;
            if (!summarize(conversationId, plan, Objects.requireNonNull(plan.next()), now)) return;
        }
    }

    private record Request(Agent agent, String channel, SummaryModels models, List<ChatMessage> messages) {}

    /** One part: the model's answer stored as a new topic or as the last one extended. False when it failed. */
    private static boolean summarize(Long conversationId, Plan plan, List<Exchange> part, Instant now) {
        long lastId = part.getLast().lastId();
        var request = Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            if (conversation == null) return null;
            var agent = conversation.agent;
            var configured = ModelOverrideResolver.configured(conversation, agent);
            var models = SummaryModels.resolve(agent, conversation, () -> SummaryModels.ownModel(agent, configured),
                    conversation.channelType);
            var transcript = transcript(conversationId, plan.through(), lastId);
            var lastHeading = plan.last() != null ? Objects.requireNonNull(plan.last()).heading() : null;
            return new Request(agent, conversation.channelType, models,
                    List.of(ChatMessage.system(INSTRUCTIONS), ChatMessage.user(userMessage(lastHeading, transcript))));
        });
        if (request == null) return false;
        if (request.models().isEmpty()) {
            fail(conversationId, request, Unavailable.NONE, "no model can write its headings", now);
            return false;
        }
        long start = System.nanoTime();
        String answer;
        @Nullable Usage usage;
        try {
            var response = request.models().call(request.messages(), List.of());
            answer = Objects.requireNonNullElse(SessionCompactor.firstChoiceText(response), "");
            usage = response.usage();
        } catch (RuntimeException e) {
            fail(conversationId, request, unavailableOf(request.models()), e.getMessage(), now);
            return false;
        }
        var parsed = parse(answer);
        if (parsed == null) {
            fail(conversationId, request, unavailableOf(request.models()), "its answer held no heading", now);
            return false;
        }
        var label = Objects.requireNonNullElse(request.models().answeredBy(), request.models().first().label());
        boolean extended = Boolean.TRUE.equals(Tx.run(() -> store(conversationId, plan.last(), parsed, lastId, label)));
        FAILED.remove(conversationId);
        EventLogger.info(CATEGORY, Agent.nameOf(request.agent()), request.channel(),
                "Outlined %d exchange%s of conversation %d as %s via %s in %d ms (%d prompt and %d completion tokens)"
                        .formatted(part.size(), part.size() == 1 ? "" : "s", conversationId,
                                extended ? "its last topic, continued" : "a new topic", label,
                                (System.nanoTime() - start) / 1_000_000L,
                                usage != null ? usage.promptTokens() : 0, usage != null ? usage.completionTokens() : 0));
        return true;
    }

    private static Unavailable unavailableOf(SummaryModels models) {
        return switch (models.source()) {
            case COMPACTION -> Unavailable.COMPACTION;
            case ROUTER -> Unavailable.ROUTER;
            case OWN -> Unavailable.AGENT;
        };
    }

    // At the nudge's clock, which decided the part was due, so the retry waits from there.
    private static void fail(Long conversationId, Request request, Unavailable why, @Nullable String reason,
                             Instant now) {
        FAILED.put(conversationId, new Failure(why, now));
        EventLogger.warn(CATEGORY, Agent.nameOf(request.agent()), request.channel(),
                "Outlining conversation %d stopped: %s; its prompts stay under Latest".formatted(conversationId, reason));
    }

    /** The model's answer: whether the part continues the last topic, and its heading. */
    public record Heading(boolean continues, String heading) {}

    /** Null when {@code answer} names no heading. A first line with no JSON is read as a new topic's heading. */
    public static @Nullable Heading parse(String answer) {
        int open = answer.indexOf('{');
        int close = answer.lastIndexOf('}');
        if (open >= 0 && close > open) {
            try {
                var json = JsonParser.parseString(answer.substring(open, close + 1));
                if (json.isJsonObject()) {
                    JsonObject o = json.getAsJsonObject();
                    var heading = o.has("heading") && o.get("heading").isJsonPrimitive() ? clean(o.get("heading").getAsString()) : "";
                    boolean continues = o.has("continues") && o.get("continues").isJsonPrimitive()
                            && o.get("continues").getAsBoolean();
                    return heading.isEmpty() ? null : new Heading(continues, heading);
                }
            } catch (RuntimeException _) {
                // Not JSON after all: read it as a line below.
            }
        }
        for (var line : answer.split("\n")) {
            var heading = clean(line);
            if (!heading.isEmpty()) return new Heading(false, heading);
        }
        return null;
    }

    /** A heading as plain words: no Markdown, label, quotes or final period, on one line, cut at a word. */
    public static String clean(String raw) {
        var s = SPACE.matcher(MARKUP.matcher(raw).replaceAll("")).replaceAll(" ").strip();
        s = LABEL.matcher(s).replaceFirst("");
        s = s.replaceAll("^[\"'“‘]+|[\"'”’]+$", "").strip();
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1).stripTrailing();
        if (s.length() <= HEADING_CHARS) return s;
        int cut = s.lastIndexOf(' ', HEADING_CHARS);
        return (cut > HEADING_CHARS / 2 ? s.substring(0, cut) : s.substring(0, HEADING_CHARS)).stripTrailing() + "…";
    }

    /** True when the stored topic is the last one extended, false when a new one was added. */
    private static @Nullable Boolean store(Long conversationId, @Nullable LastTopic last, Heading parsed, long lastId,
                                           String label) {
        Conversation conversation = Conversation.findById(conversationId);
        if (conversation == null) return null;
        // A first part has no topic to continue, whatever the model answers.
        ConversationTopic topic = parsed.continues() && last != null ? ConversationTopic.findById(last.id()) : null;
        boolean extended = topic != null;
        if (topic == null) {
            topic = new ConversationTopic();
            topic.conversation = conversation;
        }
        topic.heading = parsed.heading();
        topic.throughMessageId = lastId;
        topic.model = label;
        topic.save();
        return extended;
    }

    /** The part's rows after {@code through} up to {@code lastId}, cut down as D31's estimate A sends them. */
    static List<String> transcript(Long conversationId, long through, long lastId) {
        List<Object[]> rows = JPA.em().createQuery("SELECT m.id, m.role, m.messageKind, m.subagentRunId,"
                        + " SUBSTRING(m.content, 1, :n), m.toolCalls FROM Message m WHERE m.conversation.id = :c"
                        + " AND m.id > :t AND m.id <= :l ORDER BY m.id", Object[].class)
                .setParameter("n", ConversationOutline.READ_CHARS)
                .setParameter("c", conversationId)
                .setParameter("t", through)
                .setParameter("l", lastId)
                .getResultList();
        var promptIds = rows.stream().filter(r -> ConversationOutline.isPrompt(r[1], r[2], r[3])).map(r -> (Long) r[0]).toList();
        var files = ConversationOutline.attachmentNames(promptIds);
        var out = new ArrayList<String>();
        var reply = new StringBuilder();
        var tools = new LinkedHashSet<String>();
        String prompt = null;
        for (var r : rows) {
            if (ConversationOutline.isPrompt(r[1], r[2], r[3])) {
                if (prompt != null) out.add(exchange(prompt, reply, tools));
                var words = cut(ConversationOutline.words((String) r[4]), PROMPT_CHARS);
                var names = files.getOrDefault((Long) r[0], List.of());
                if (!names.isEmpty()) words = (words + " [attached: " + String.join(", ", names) + "]").strip();
                prompt = words;
                reply.setLength(0);
                tools.clear();
                continue;
            }
            // An inline child's rows and the server's own rows are not the reply's words.
            if (prompt == null || r[3] != null || !MessageRole.ASSISTANT.value.equals(r[1])) continue;
            var text = r[4] == null ? "" : ((String) r[4]).strip();
            if (!text.isEmpty() && reply.length() < REPLY_CHARS) {
                if (!reply.isEmpty()) reply.append('\n');
                reply.append(text);
            }
            if (r[5] instanceof String calls && !calls.isBlank()) {
                for (var call : MessageHydrator.parseToolCalls(calls)) {
                    var name = call.function() != null ? call.function().name() : null;
                    if (name != null) tools.add(name);
                }
            }
        }
        if (prompt != null) out.add(exchange(prompt, reply, tools));
        return out;
    }

    private static String exchange(String prompt, StringBuilder reply, Set<String> tools) {
        var text = new StringBuilder("User: ").append(prompt.isEmpty() ? "(no text)" : prompt);
        var said = cut(reply.toString(), REPLY_CHARS);
        if (!said.isEmpty()) text.append("\nAssistant: ").append(said);
        if (!tools.isEmpty()) text.append("\nTools used: ").append(String.join(", ", tools));
        return text.toString();
    }

    static String userMessage(@Nullable String lastHeading, List<String> exchanges) {
        var text = new StringBuilder(lastHeading != null
                ? "The last topic's heading: " + lastHeading
                : "There is no last topic: these are the conversation's first exchanges, so they start a new topic.");
        for (int i = 0; i < exchanges.size(); i++) {
            text.append("\n\nExchange ").append(i + 1).append('\n').append(exchanges.get(i));
        }
        return text.toString();
    }

    private static String cut(String s, int max) {
        var t = s.strip();
        if (t.length() <= max) return t;
        int end = Character.isHighSurrogate(t.charAt(max - 1)) ? max - 1 : max;
        return t.substring(0, end).stripTrailing() + "…";
    }
}
