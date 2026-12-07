package services;

import agents.MessageHydrator;
import agents.SummaryModels;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import io.opentelemetry.context.Context;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.Usage;
import models.Agent;
import models.Conversation;
import models.ConversationTopic;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import utils.AppClock;

import java.io.IOException;
import java.io.StringReader;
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
 * once, so a conversation's cost grows with its new exchanges only. The model is the one {@link SummaryModels#resolve}
 * picks for the agent, as compaction's, so a conversation never reaches a provider its agent was not set up to use;
 * nothing it writes goes into the conversation or its prompt.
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

    /** A failed part and when it failed; {@code why} is null for a failure that is not a model's, which no reason shows. */
    private record Failure(@Nullable Unavailable why, Instant at) {}

    /**
     * The nudge's clock, which decided a part was due, run on by the time since: a failure late in a long call or a
     * backfill is stamped when it happened, so its retry waits from there, and a test's frozen clock still decides.
     */
    private record Started(Instant at, long nanos) {
        Instant now() {
            return at.plusNanos(System.nanoTime() - nanos);
        }
    }

    private static final Map<Long, CompletableFuture<Void>> RUNNING = new ConcurrentHashMap<>();
    private static final Map<Long, Failure> FAILED = new ConcurrentHashMap<>();
    private static final Set<Long> SHOWN = lastUsed(SHOWN_KEPT);
    /** Conversations known to have topics, so the bus listener passes over every other turn's end in memory. */
    private static final Set<Long> OUTLINED = lastUsed(SHOWN_KEPT);
    private static final Map<Long, ScheduledFuture<?>> QUIET_CHECKS = new ConcurrentHashMap<>();
    // A platform thread waits out the quiet minutes, not a parked virtual thread per conversation (JDK-8373224).
    private static final ScheduledExecutorService QUIET_TIMER = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("outline-quiet").daemon().factory());
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    /** Markdown a model may wrap a heading in, and only that: a heading's own words keep their #, >, _ and *. */
    private static final Pattern LEAD = Pattern.compile("^(?:[#>]+\\s*)+");
    private static final Pattern EMPHASIS = Pattern.compile("(\\*{1,3}|`+)(?=\\S)(.+?)(?<=\\S)\\1");
    // Markdown reads an underscore as emphasis only outside a word, so web_search and snake_case keep theirs.
    private static final Pattern UNDERSCORES = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])(_{1,3})(?=\\S)(.+?)(?<=\\S)\\1(?![\\p{L}\\p{N}_])");
    private static final Pattern EDGES = Pattern.compile("^[*`]+|[*`]+$");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern LABEL = Pattern.compile("^(?i:heading|topic|title)\\s*:\\s*");
    /** Reasoning a model writes inline ahead of its answer, up to its last close; a template that opens the block in the
     *  prompt leaves only the close. */
    private static final Pattern THOUGHT = Pattern.compile("(?is)^.*</(?:think|thinking|reasoning)>");
    /** A reasoning block never closed: the answer was cut off inside it. */
    private static final Pattern UNCLOSED_THOUGHT = Pattern.compile("(?is)<(?:think|thinking|reasoning)>.*");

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
        var started = new Started(AppClock.now(), System.nanoTime());
        var plan = Tx.run(() -> plan(conversationId, started.at()));
        if (plan == null || plan.next() == null) return false;
        var mine = new CompletableFuture<Void>();
        if (RUNNING.putIfAbsent(conversationId, mine) != null) return false;
        announce(conversationId, true);
        // Never interrupted or canceled: it writes through H2 (AGENTS.md, Known pitfalls), and its model call ends on its
        // own timeout. Not the caller's trust either: it starts no turn.
        Thread.ofVirtual().name("outline-" + conversationId).inheritInheritableThreadLocals(false)
                .start(Context.current().wrap(() -> {
                    try {
                        summarizeDue(conversationId, started);
                    } catch (RuntimeException e) {
                        // Not the model's failure, so no reason shows, but the next part still waits: each run's end
                        // reloads an open chat's outline, whose nudge would otherwise run a lasting fault again at once.
                        if (recordFailure(conversationId, new Failure(null, started.now()))) {
                            EventLogger.warn(CATEGORY, null, null, "Outlining conversation %d failed: %s"
                                    .formatted(conversationId, e.getMessage()));
                        }
                    } finally {
                        RUNNING.remove(conversationId, mine);
                        mine.complete(null);
                        announce(conversationId, false);
                    }
                }));
        return true;
    }

    /** The summary running for {@code conversationId}, completing when it ends; null when none is. */
    public static @Nullable CompletableFuture<Void> runningForTest(Long conversationId) {
        var running = RUNNING.get(conversationId);
        return running != null ? running.copy() : null;
    }

    /** Forgets what is kept in memory for {@code conversationId}, its failure, shown outline and quiet check: it was deleted. */
    public static void forget(Long conversationId) {
        FAILED.remove(conversationId);
        SHOWN.remove(conversationId);
        OUTLINED.remove(conversationId);
        var check = QUIET_CHECKS.remove(conversationId);
        if (check != null) check.cancel(false);
    }

    /**
     * The bus listener: a conversation gone idle has ended an exchange, so a part may be due now, and D32's quiet
     * minutes are counted from here. Only a conversation a chat has shown or that has topics is worked on, so every other
     * turn's end, a task's or a subagent's, costs no thread, query or timer.
     */
    public static BiConsumer<String, Map<String, Object>> listener() {
        return (type, data) -> {
            if (!NotificationBus.BUS_CONVERSATION_BUSY.equals(type) || !Boolean.FALSE.equals(data.get("busy"))) return;
            if (!(data.get("conversationId") instanceof Number id)) return;
            long conversationId = id.longValue();
            if (!SHOWN.contains(conversationId) && !OUTLINED.contains(conversationId)) return;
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

    /**
     * Runs {@code conversationId}'s armed quiet check now, on the caller's thread at its clock, in place of the timer;
     * tests only.
     *
     * @return true when a check was armed
     */
    public static boolean runQuietCheckForTest(Long conversationId) {
        var check = QUIET_CHECKS.remove(conversationId);
        if (check == null || !check.cancel(false)) return false;
        nudge(conversationId, false);
        return true;
    }

    /** Subscribes {@link #listener} to the bus, once per application start. */
    public static void install() {
        if (INSTALLED.compareAndSet(false, true)) NotificationBus.subscribeEvents(listener());
    }

    // The publisher's thread, or the timer's, must not wait on the database.
    private static void startNudge(long conversationId) {
        Thread.ofVirtual().name("outline-nudge-" + conversationId).inheritInheritableThreadLocals(false)
                .start(Context.current().wrap(() -> {
                    try {
                        nudge(conversationId, false);
                    } catch (RuntimeException e) {
                        EventLogger.warn(CATEGORY, null, null, "Checking the outline of conversation %d failed: %s"
                                .formatted(conversationId, e.getMessage()));
                    }
                }));
    }

    private static Set<Long> lastUsed(int kept) {
        return Collections.synchronizedSet(Collections.newSetFromMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
                return size() > kept;
            }
        }));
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

    /**
     * {@code conversationId}'s plan at {@code now}; null when the conversation is gone. It only reads, so it can run in a
     * request's transaction. A failure is forgotten once its ended exchanges no longer make a part, as after deleting the
     * rows it failed on, but not while a reply runs: that leaves them a part, which the reply's end must not ask the
     * model for before its retry is due.
     */
    static @Nullable Plan plan(Long conversationId, Instant now) {
        var em = JPA.em();
        if (em.find(Conversation.class, conversationId) == null) return null;
        List<Object[]> newest = em.createQuery("SELECT t.id, t.heading, t.throughMessageId FROM ConversationTopic t"
                        + " WHERE t.conversation.id = :c ORDER BY t.throughMessageId DESC, t.id DESC", Object[].class)
                .setParameter("c", conversationId)
                .setMaxResults(2)
                .getResultList();
        if (newest.isEmpty() && !SHOWN.contains(conversationId)) return new Plan(null, 0L, List.of(), null);
        if (!newest.isEmpty()) OUTLINED.add(conversationId);
        long through = newest.isEmpty() ? 0L : (Long) newest.getFirst()[2];
        LastTopic last = null;
        // D33 and D37: a topic whose rows were all deleted stays stored, never shown, so no part continues it or rewrites
        // the heading of the closed topic before it; the next part starts a topic of its own.
        if (!newest.isEmpty() && hasRows(conversationId, newest.size() > 1 ? (Long) newest.get(1)[2] : 0L, through)) {
            last = new LastTopic((Long) newest.getFirst()[0], (String) newest.getFirst()[1]);
        }
        var ended = endedExchanges(conversationId, through);
        List<Exchange> due = null;
        if (ended.size() >= PART_EXCHANGES) due = ended.subList(0, PART_EXCHANGES);
        else if (ended.size() >= QUIET_EXCHANGES && quiet(conversationId, ended, now)) due = ended;
        var failure = FAILED.get(conversationId);
        if (ended.size() < QUIET_EXCHANGES && failure != null) FAILED.remove(conversationId, failure);
        boolean retryWaits = failure != null && now.isBefore(failure.at().plus(RETRY_AFTER));
        return new Plan(last, through, ended, retryWaits ? null : due);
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

    /**
     * Summarizes each part due at the nudge's clock, oldest first, until none is or the model fails. Each stored part is
     * announced, so an open chat shows a backfill's topics as they are written, not once all of them are.
     */
    private static void summarizeDue(Long conversationId, Started started) {
        while (true) {
            var plan = Tx.run(() -> plan(conversationId, started.at()));
            if (plan == null || plan.next() == null) return;
            if (!summarize(conversationId, plan, Objects.requireNonNull(plan.next()), started)) return;
            announce(conversationId, true);
        }
    }

    private record Request(Agent agent, String channel, SummaryModels models, List<ChatMessage> messages) {}

    /** One part: the model's answer stored as a new topic or as the last one extended. False when it failed. */
    private static boolean summarize(Long conversationId, Plan plan, List<Exchange> part, Started started) {
        long lastId = part.getLast().lastId();
        var request = Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            if (conversation == null) return null;
            var agent = conversation.agent;
            // D30's last fallback is the agent's own model: a chat's model override, often a costlier one, is never
            // asked for a heading.
            var agentsOwn = ModelOverrideResolver.configured(null, agent);
            var models = SummaryModels.resolve(agent, null, () -> SummaryModels.ownModel(agent, agentsOwn),
                    conversation.channelType);
            var transcript = transcript(conversationId, plan.through(), lastId);
            var lastHeading = plan.last() != null ? Objects.requireNonNull(plan.last()).heading() : null;
            return new Request(agent, conversation.channelType, models, List.of(ChatMessage.system(INSTRUCTIONS),
                    ChatMessage.user(userMessage(lastHeading, plan.through() == 0L, transcript))));
        });
        if (request == null) return false;
        if (request.models().isEmpty()) {
            fail(conversationId, request, Unavailable.NONE, "no model can write its headings", started);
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
            fail(conversationId, request, unavailableOf(request.models()), e.getMessage(), started);
            return false;
        }
        var parsed = parse(answer);
        if (parsed == null) {
            // The model answered, so it is not unavailable: the part waits for its retry with no reason shown.
            fail(conversationId, request, null, "its answer held no heading", started);
            return false;
        }
        var label = Objects.requireNonNullElse(request.models().answeredBy(), request.models().first().label());
        var stored = Tx.run(() -> store(conversationId, plan.last(), parsed, lastId, label));
        // Deleted while its model answered: nothing was stored, and its delete already forgot it.
        if (stored == null) return false;
        boolean extended = stored;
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

    private static void fail(Long conversationId, Request request, @Nullable Unavailable why, @Nullable String reason,
                             Started started) {
        if (!recordFailure(conversationId, new Failure(why, started.now()))) return;
        EventLogger.warn(CATEGORY, Agent.nameOf(request.agent()), request.channel(),
                "Outlining conversation %d stopped: %s; its prompts stay under Latest".formatted(conversationId, reason));
    }

    /**
     * Keeps {@code failure} for a conversation that still exists; false when it is gone. Its delete's {@link #forget}
     * runs once the delete commits, so a failure put before this reads the conversation is forgotten by one or the other.
     */
    private static boolean recordFailure(Long conversationId, Failure failure) {
        FAILED.put(conversationId, failure);
        boolean exists;
        try {
            exists = Boolean.TRUE.equals(Tx.run(() -> JPA.em().find(Conversation.class, conversationId) != null));
        } catch (RuntimeException _) {
            // The database could not say: keep the failure, so the part waits its retry.
            return true;
        }
        if (!exists) FAILED.remove(conversationId, failure);
        return exists;
    }

    /** The model's answer: whether the part continues the last topic, and its heading. */
    public record Heading(boolean continues, String heading) {}

    /**
     * Null when {@code answer} names no heading. Its first JSON object with a heading is read, whatever follows it; with
     * none, its first line, unless that line is JSON or markup that did not parse, which would be stored as the heading
     * for good (D36).
     */
    public static @Nullable Heading parse(String answer) {
        var text = UNCLOSED_THOUGHT.matcher(THOUGHT.matcher(answer).replaceFirst("")).replaceFirst("");
        for (int open = text.indexOf('{'); open >= 0; open = text.indexOf('{', open + 1)) {
            var json = jsonObjectAt(text, open);
            var heading = json != null ? headingOf(json) : null;
            if (heading != null) return heading;
        }
        for (var line : text.split("\n")) {
            var heading = line.strip().startsWith("```") ? "" : clean(line);
            if (heading.isEmpty()) continue;
            return heading.startsWith("{") || heading.startsWith("<") ? null : new Heading(false, heading);
        }
        return null;
    }

    /** The JSON object starting at {@code open}, read leniently to its end and no further; null when none starts there. */
    private static @Nullable JsonObject jsonObjectAt(String text, int open) {
        try (var reader = new JsonReader(new StringReader(text.substring(open)))) {
            var json = JsonParser.parseReader(reader);
            return json.isJsonObject() ? json.getAsJsonObject() : null;
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    private static @Nullable Heading headingOf(JsonObject o) {
        var heading = o.has("heading") && o.get("heading").isJsonPrimitive() ? clean(o.get("heading").getAsString()) : "";
        boolean continues = o.has("continues") && o.get("continues").isJsonPrimitive() && o.get("continues").getAsBoolean();
        return heading.isEmpty() ? null : new Heading(continues, heading);
    }

    /** A heading as plain words: no Markdown, label, quotes or final period, on one line, cut at a word. */
    public static String clean(String raw) {
        var s = LEAD.matcher(SPACE.matcher(raw).replaceAll(" ").strip()).replaceFirst("");
        s = UNDERSCORES.matcher(EMPHASIS.matcher(s).replaceAll("$2")).replaceAll("$2");
        s = EDGES.matcher(s).replaceAll("").strip();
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
        OUTLINED.add(conversationId);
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
        var files = ConversationOutline.attachmentNames(rows.stream().filter(ConversationTopics::isPrompt)
                .map(r -> (Long) r[0]).toList());
        var out = new ArrayList<String>();
        ExchangeText exchange = null;
        for (var r : rows) {
            if (isPrompt(r)) {
                if (exchange != null) out.add(exchange.text());
                exchange = new ExchangeText(promptWords(r, files.getOrDefault((Long) r[0], List.of())));
            } else if (exchange != null) {
                exchange.add(r);
            }
        }
        if (exchange != null) out.add(exchange.text());
        return out;
    }

    private static boolean isPrompt(Object[] row) {
        return ConversationOutline.isPrompt(row[1], row[2], row[3]);
    }

    private static String promptWords(Object[] row, List<String> files) {
        var words = cut(ConversationOutline.words((String) row[4]), PROMPT_CHARS);
        return files.isEmpty() ? words : (words + " [attached: " + String.join(", ", files) + "]").strip();
    }

    /** One exchange as the model reads it: the prompt, the start of the reply, and the reply's tools by name only. */
    private static final class ExchangeText {
        private final String prompt;
        private final StringBuilder reply = new StringBuilder();
        private final Set<String> tools = new LinkedHashSet<>();

        ExchangeText(String prompt) {
            this.prompt = prompt;
        }

        void add(Object[] row) {
            // An inline child's rows and the server's own rows are not the reply's words.
            if (row[3] != null || !MessageRole.ASSISTANT.value.equals(row[1])) return;
            var words = row[4] == null ? "" : ((String) row[4]).strip();
            if (!words.isEmpty() && reply.length() < REPLY_CHARS) {
                if (!reply.isEmpty()) reply.append('\n');
                reply.append(words);
            }
            if (row[5] instanceof String calls && !calls.isBlank()) {
                for (var call : MessageHydrator.parseToolCalls(calls)) {
                    var function = call.function();
                    var name = function != null ? function.name() : null;
                    if (name != null) tools.add(name);
                }
            }
        }

        String text() {
            var text = new StringBuilder("User: ").append(prompt.isEmpty() ? "(no text)" : prompt);
            var said = cut(reply.toString(), REPLY_CHARS);
            if (!said.isEmpty()) text.append("\nAssistant: ").append(said);
            if (!tools.isEmpty()) text.append("\nTools used: ").append(String.join(", ", tools));
            return text.toString();
        }
    }

    /**
     * @param first the conversation's first part, with no topic before it; otherwise its last topic's rows were all
     *              deleted, and the part starts a topic of its own all the same
     */
    static String userMessage(@Nullable String lastHeading, boolean first, List<String> exchanges) {
        String opening;
        if (lastHeading != null) opening = "The last topic's heading: " + lastHeading;
        else if (first) opening = "There is no last topic: these are the conversation's first exchanges, so they start a new topic.";
        else opening = "There is no last topic to continue: these exchanges start a new topic.";
        var text = new StringBuilder(opening);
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
