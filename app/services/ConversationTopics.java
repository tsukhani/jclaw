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
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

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
    /**
     * A timer asks again after each of a streak's first this many failures; past them only a turn's end or a chat's read
     * does, so a model that stays down is not called every five minutes for every conversation it failed in.
     */
    public static final int TIMED_RETRIES = 3;
    /** A part whose model answers this many times in a row with no heading is headed by its first prompt, so the parts after it go on. */
    public static final int UNREAD_ANSWERS = 3;
    /** D31's estimate A: the prompt to this many characters... */
    public static final int PROMPT_CHARS = 600;
    /** ...and the reply to its first this many, tool calls as names only. */
    public static final int REPLY_CHARS = 1_200;
    public static final int HEADING_CHARS = 120;
    /** The heading of a part with no words in its prompts or replies, once its model named none (D36 allows no renaming). */
    public static final String UNTITLED = "Untitled topic";
    /**
     * Ended exchanges past this many parts' worth, as a conversation first shown long after it began has, are read for
     * their newest this many parts only: the older ones become one topic headed {@link #FOLDED}, so one backlog costs at
     * most this many model calls whatever its length.
     */
    public static final int BACKLOG_PARTS = 10;
    /** The heading of a backlog's older exchanges, which no model reads or continues. */
    public static final String FOLDED = "Earlier messages (not summarized)";
    /** {@link #FOLDED}'s topic's model: JClaw wrote it, and every model's {@code provider/model} label has a slash. */
    public static final String FOLDED_BY = "jclaw";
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
        COMPACTION,
        /** The Compaction model failed, and so did the agent's own model it fails over to. */
        COMPACTION_AND_AGENT,
        ROUTER, AGENT, NONE;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * A failed part and when it failed; {@code why} is null for a failure that is not a model's, which no reason shows.
     * {@code streak} counts the failures since the last part stored, and {@code unread} the answers in a row that named no
     * heading for the part after topic row {@code through}.
     */
    private record Failure(@Nullable Unavailable why, Instant at, long through, int unread, int streak) {}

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
    /** Turns' ends heard while the start's {@link #reload} runs, which it answers once done. */
    private static final Set<Long> ENDED_IN_RELOAD = lastUsed(SHOWN_KEPT);
    private static volatile boolean reloading;
    private static final AtomicReference<CompletableFuture<Void>> RELOADED =
            new AtomicReference<>(CompletableFuture.completedFuture(null));
    private static final Map<Long, ScheduledFuture<?>> QUIET_CHECKS = new ConcurrentHashMap<>();
    private static final Map<Long, ScheduledFuture<?>> RETRY_CHECKS = new ConcurrentHashMap<>();
    // A platform thread waits out the quiet minutes, not a parked virtual thread per conversation (JDK-8373224).
    private static final ScheduledExecutorService QUIET_TIMER = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("outline-quiet").daemon().factory());
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    /** Markdown a model may wrap a heading in, and only that: a heading's own words keep their #, >, _ and *. */
    private static final Pattern LEAD = Pattern.compile("^[#>][#>\\s]*+");
    private static final Pattern EMPHASIS = Pattern.compile("(\\*{1,3}|`+)(?=\\S)(.+?)(?<=\\S)\\1");
    // Markdown reads an underscore as emphasis only outside a word, so web_search and snake_case keep theirs.
    private static final Pattern UNDERSCORES = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])(_{1,3})(?=\\S)(.+?)(?<=\\S)\\1(?![\\p{L}\\p{N}_])");
    private static final Pattern LEADING_MARKS = Pattern.compile("^[*`]++");
    private static final Pattern TRAILING_MARKS = Pattern.compile("[*`]++$");
    private static final Pattern LEADING_QUOTES = Pattern.compile("^[\"'“‘]++");
    private static final Pattern TRAILING_QUOTES = Pattern.compile("[\"'”’]++$");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern LABEL = Pattern.compile("^(?i:heading|topic|title)\\s*:\\s*");
    /** Reasoning a model writes inline opens its answer with one of these... */
    private static final Pattern OPENS_WITH_THOUGHT = Pattern.compile("(?i)\\s*<(?:think|thinking|reasoning)>");
    private static final Pattern THOUGHT_CLOSE = Pattern.compile("(?i)</(?:think|thinking|reasoning)>");
    /** ...and closes it at a line's end: a close inside a sentence or a JSON string is a heading's own words. */
    private static final Pattern THOUGHT_CLOSE_LINE = Pattern.compile("(?i)</(?:think|thinking|reasoning)>[ \\t]*(?:\\r?\\n|$)");
    private static final Pattern THOUGHT_TAG = Pattern.compile("(?i)</?(?:think|thinking|reasoning)>");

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
     * and one first shown long after it began is backfilled then, five exchanges a call (D32), its newest
     * {@link #BACKLOG_PARTS} parts only. The clock is read here, so a caller's frozen clock decides what the thread
     * summarizes.
     *
     * @return true when it started
     */
    public static boolean nudge(Long conversationId, boolean shown) {
        if (shown) SHOWN.add(conversationId);
        if (RUNNING.containsKey(conversationId)) return false;
        var started = new Started(AppClock.now(), System.nanoTime());
        var plan = Tx.run(() -> plan(conversationId, started.at()));
        if (plan == null) return false;
        if (plan.next() == null) {
            // A turn's end arms the quiet check, but one that ended before this JVM started armed none here.
            var quietAt = plan.quietAt();
            if (quietAt != null && !QUIET_CHECKS.containsKey(conversationId)) {
                arm(QUIET_CHECKS, conversationId, Duration.between(started.at(), quietAt));
            }
            return false;
        }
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
                        if (recordFailure(conversationId, failure(conversationId, null, started.now(), -1L, false))) {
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

    /** Forgets what is kept in memory for {@code conversationId}, its failure, shown outline and checks: it was deleted. */
    public static void forget(Long conversationId) {
        FAILED.remove(conversationId);
        SHOWN.remove(conversationId);
        OUTLINED.remove(conversationId);
        for (var checks : List.of(QUIET_CHECKS, RETRY_CHECKS)) {
            var check = checks.remove(conversationId);
            if (check != null) check.cancel(false);
        }
    }

    /**
     * The bus listener: a conversation gone idle has ended an exchange, so a part may be due now, and D32's quiet
     * minutes are counted from here. Only a conversation a chat has shown or that has topics is worked on, so every other
     * turn's end, a task's or a subagent's, costs no thread, query or timer. Those with topics are known from the start's
     * {@link #reload} on, and a turn's end heard before it is done waits for it.
     */
    public static BiConsumer<String, Map<String, Object>> listener() {
        return (type, data) -> {
            if (!NotificationBus.BUS_CONVERSATION_BUSY.equals(type) || !Boolean.FALSE.equals(data.get("busy"))) return;
            if (!(data.get("conversationId") instanceof Number id)) return;
            long conversationId = id.longValue();
            if (reloading) {
                at(ReloadStep.END_HEARD);
                ENDED_IN_RELOAD.add(conversationId);
                at(ReloadStep.END_KEPT);
                // Whichever takes it from the set answers it: the reload, or this listener once the reload has ended.
                if (reloading || !ENDED_IN_RELOAD.remove(conversationId)) return;
            }
            turnEnded(conversationId);
        };
    }

    private static void turnEnded(long conversationId) {
        if (!SHOWN.contains(conversationId) && !OUTLINED.contains(conversationId)) return;
        startNudge(conversationId);
        arm(QUIET_CHECKS, conversationId, QUIET);
    }

    /** Nudges {@code conversationId} once {@code after} has passed, in place of a check {@code checks} holds for it. */
    private static void arm(Map<Long, ScheduledFuture<?>> checks, long conversationId, Duration after) {
        var holder = new AtomicReference<ScheduledFuture<?>>();
        // Past the boundary by a margin, so the nudge's clock is too.
        var check = QUIET_TIMER.schedule(() -> {
            checks.remove(conversationId, holder.get());
            startNudge(conversationId);
        }, after.toSeconds() + 5, TimeUnit.SECONDS);
        holder.set(check);
        var earlier = checks.put(conversationId, check);
        if (earlier != null) earlier.cancel(false);
    }

    /**
     * Runs {@code conversationId}'s armed quiet check now, on the caller's thread at its clock, in place of the timer;
     * tests only.
     *
     * @return true when a check was armed
     */
    public static boolean runQuietCheckForTest(Long conversationId) {
        return runCheckForTest(QUIET_CHECKS, conversationId);
    }

    /**
     * Runs {@code conversationId}'s armed retry check now, on the caller's thread at its clock, in place of the timer;
     * tests only.
     *
     * @return true when a check was armed
     */
    public static boolean runRetryCheckForTest(Long conversationId) {
        return runCheckForTest(RETRY_CHECKS, conversationId);
    }

    /** How long until {@code conversationId}'s armed quiet check runs; null when none is armed. Tests only. */
    public static @Nullable Duration quietCheckDueInForTest(Long conversationId) {
        return dueIn(QUIET_CHECKS.get(conversationId));
    }

    /** How long until {@code conversationId}'s armed retry check runs; null when none is armed. Tests only. */
    public static @Nullable Duration retryCheckDueInForTest(Long conversationId) {
        return dueIn(RETRY_CHECKS.get(conversationId));
    }

    private static @Nullable Duration dueIn(@Nullable ScheduledFuture<?> check) {
        return check != null ? Duration.ofMillis(check.getDelay(TimeUnit.MILLISECONDS)) : null;
    }

    private static boolean runCheckForTest(Map<Long, ScheduledFuture<?>> checks, Long conversationId) {
        var check = checks.remove(conversationId);
        if (check == null || !check.cancel(false)) return false;
        nudge(conversationId, false);
        return true;
    }

    public static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        reloading = true;
        NotificationBus.subscribeEvents(listener());
        RELOADED.set(reload());
    }

    /**
     * Learns again, on a thread of its own, which conversations have topics, the {@link #SHOWN_KEPT} most recently active
     * as {@link #OUTLINED} holds while running, so a channel's conversation no chat shows after a restart is still
     * outlined as its turns end, not folded once one does; then answers the turns' ends heard meanwhile.
     */
    private static CompletableFuture<Void> reload() {
        var done = new CompletableFuture<Void>();
        // Off the start's thread, which jclaw.sh waits on for a limited time (JF-892); never interrupted, as it reads H2.
        Thread.ofVirtual().name("outline-reload").inheritInheritableThreadLocals(false)
                .start(Context.current().wrap(() -> {
                    try {
                        long start = System.nanoTime();
                        var ids = Tx.run(ConversationTopics::recentlyOutlined);
                        // The least active first, so the set drops it first.
                        OUTLINED.addAll(ids.reversed());
                        EventLogger.info(CATEGORY, null, null, "Outlining %d conversation%s with topics as their turns end, found in %d ms"
                                .formatted(ids.size(), ids.size() == 1 ? "" : "s", (System.nanoTime() - start) / 1_000_000L));
                    } catch (RuntimeException e) {
                        EventLogger.warn(CATEGORY, null, null,
                                "Finding the conversations with topics failed: %s; each is outlined again once a chat shows it"
                                        .formatted(e.getMessage()));
                    } finally {
                        reloading = false;
                        at(ReloadStep.RELOAD_ENDED);
                        List<Long> heard;
                        synchronized (ENDED_IN_RELOAD) {
                            heard = List.copyOf(ENDED_IN_RELOAD);
                            at(ReloadStep.ENDS_COPIED);
                            ENDED_IN_RELOAD.clear();
                        }
                        heard.forEach(ConversationTopics::turnEnded);
                        done.complete(null);
                    }
                }));
        return done;
    }

    /**
     * The conversations with topics, the most recently active first, at most {@link #SHOWN_KEPT}: one pass over the
     * topics' index and a key lookup per conversation with topics, whatever the messages or the other conversations.
     */
    private static List<Long> recentlyOutlined() {
        return JPA.em().createQuery("SELECT c.id FROM Conversation c WHERE c.id IN"
                        + " (SELECT t.conversation.id FROM ConversationTopic t) ORDER BY c.updatedAt DESC, c.id DESC", Long.class)
                .setMaxResults(SHOWN_KEPT)
                .getResultList();
    }

    /**
     * Forgets what a restart forgets, every conversation's failure, shown outline, topics known and checks, runs
     * {@code beforeReload} as the turns that end before the start's {@link #reload} is done, then starts it; tests only.
     *
     * @return completes once the reload is done and has answered those turns' ends
     */
    public static CompletableFuture<Void> restartForTest(Runnable beforeReload) {
        Objects.requireNonNull(RELOADED.get()).join();
        FAILED.clear();
        SHOWN.clear();
        OUTLINED.clear();
        for (var checks : List.of(QUIET_CHECKS, RETRY_CHECKS)) {
            checks.values().forEach(check -> check.cancel(false));
            checks.clear();
        }
        reloading = true;
        CompletableFuture<Void> started;
        try {
            beforeReload.run();
        } finally {
            started = reload();
            RELOADED.set(started);
        }
        return started.copy();
    }

    /** Where a turn's end heard during the start's {@link #reload} and that reload's own end can pass each other. */
    public enum ReloadStep {
        /** On the publisher's thread: the end was heard as the reload ran, and is not kept for it yet. */
        END_HEARD,
        /** On the publisher's thread: the end is kept, and its listener has not yet looked whether the reload ended. */
        END_KEPT,
        /** On the reload's thread: it has ended, and has not yet taken the ends kept for it. */
        RELOAD_ENDED,
        /** On the reload's thread, holding the lock on the ends kept: it has copied them, and not cleared them yet. */
        ENDS_COPIED
    }

    @SuppressWarnings("java:S3077") // a test seam swapped whole, never changed in place
    private static volatile @Nullable Consumer<ReloadStep> reloadStepHook;

    /**
     * Test seam: runs {@code hook} at each {@link ReloadStep}, on the thread that reached it, so a test can hold either
     * side there; null runs nothing. A test puts null back.
     */
    public static void hookReloadStepsForTest(@Nullable Consumer<ReloadStep> hook) {
        reloadStepHook = hook;
    }

    private static void at(ReloadStep step) {
        var hook = reloadStepHook;
        if (hook != null) hook.accept(step);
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

    /**
     * One exchange: an operator's prompt and every row after it up to the next, the requests steered into its reply
     * among them.
     */
    record Exchange(long promptId, long lastId, Instant endedAt) {}

    /**
     * What is left to summarize: the rows after the last topic, as the exchanges that have ended.
     *
     * @param through the row the part due starts after: the last topic's, or the last folded exchange's
     * @param folded  how many of the oldest ended exchanges go under {@link #FOLDED}, a topic not yet stored up to
     *                {@code through}; 0 when they make {@link #BACKLOG_PARTS} parts or fewer
     * @param ended   the ended exchanges after {@code through}
     * @param next    the exchanges of the part due now, or null when none is
     * @param quietAt when D32's quiet minutes close the part not yet due, or null when none waits for them
     */
    record Plan(@Nullable LastTopic last, long through, int folded, List<Exchange> ended, @Nullable List<Exchange> next,
                @Nullable Instant quietAt) {}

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
        List<Object[]> newest = em.createQuery("SELECT t.id, t.heading, t.throughMessageId, t.model FROM ConversationTopic t"
                        + " WHERE t.conversation.id = :c ORDER BY t.throughMessageId DESC, t.id DESC", Object[].class)
                .setParameter("c", conversationId)
                .setMaxResults(2)
                .getResultList();
        if (newest.isEmpty() && !SHOWN.contains(conversationId)) return new Plan(null, 0L, 0, List.of(), null, null);
        if (!newest.isEmpty()) OUTLINED.add(conversationId);
        long through = newest.isEmpty() ? 0L : (Long) newest.getFirst()[2];
        LastTopic last = null;
        // D33 and D37: a topic whose rows were all deleted stays stored, never shown, so no part continues it or rewrites
        // the heading of the closed topic before it; the next part starts a topic of its own, as it does after a fold.
        if (!newest.isEmpty() && !FOLDED_BY.equals(newest.getFirst()[3])
                && hasRows(conversationId, newest.size() > 1 ? (Long) newest.get(1)[2] : 0L, through)) {
            last = new LastTopic((Long) newest.getFirst()[0], (String) newest.getFirst()[1]);
        }
        var ended = endedExchanges(conversationId, through);
        int folded = Math.max(0, ended.size() - BACKLOG_PARTS * PART_EXCHANGES);
        if (folded > 0) {
            through = ended.get(folded - 1).lastId();
            last = null;
            ended = ended.subList(folded, ended.size());
        }
        List<Exchange> due = null;
        Instant quietAt = null;
        if (ended.size() >= PART_EXCHANGES) due = ended.subList(0, PART_EXCHANGES);
        // A conversation whose reply still runs is never quiet: its last exchange has not ended.
        else if (ended.size() >= QUIET_EXCHANGES && !ConversationQueue.isBusy(conversationId)) {
            quietAt = ended.getLast().endedAt().plus(QUIET);
            if (!now.isBefore(quietAt)) {
                due = ended;
                quietAt = null;
            }
        }
        var failure = FAILED.get(conversationId);
        if (ended.size() < QUIET_EXCHANGES && failure != null) FAILED.remove(conversationId, failure);
        boolean retryWaits = failure != null && now.isBefore(failure.at().plus(RETRY_AFTER));
        return new Plan(last, through, folded, ended, retryWaits ? null : due, quietAt);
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
            if (opensExchange(r) && prompt != null) {
                out.add(new Exchange(prompt, lastId, endedAt));
                prompt = null;
            }
            if (prompt == null && opensExchange(r)) prompt = (Long) r[0];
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

    /**
     * One part: the model's answer stored as a new topic or as the last one extended, after the plan's folded exchanges
     * as {@link #FOLDED}'s topic. False when it failed.
     */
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
                    conversation.channelType, SummaryModels.Writes.OUTLINE);
            var transcript = transcript(conversationId, plan.through(), lastId);
            var lastHeading = plan.last() != null ? Objects.requireNonNull(plan.last()).heading() : null;
            return new Request(agent, conversation.channelType, models, List.of(ChatMessage.system(INSTRUCTIONS),
                    ChatMessage.user(userMessage(lastHeading, plan.through() == 0L, transcript))));
        });
        if (request == null) return false;
        if (request.models().isEmpty()) {
            fail(conversationId, request, failure(conversationId, Unavailable.NONE, started.now(), plan.through(), false),
                    "no model can write its headings");
            return false;
        }
        // Stored ahead of the call, so a part that fails is asked again after the fold, not after the whole backlog.
        if (plan.folded() > 0) {
            if (Tx.run(() -> store(conversationId, null, new Heading(false, FOLDED), plan.through(), FOLDED_BY)) == null) {
                return false;
            }
            EventLogger.info(CATEGORY, Agent.nameOf(request.agent()), request.channel(),
                    "Outlined %d exchange%s of conversation %d as one topic of earlier messages with no model call, leaving the newest %d to its model"
                            .formatted(plan.folded(), plan.folded() == 1 ? "" : "s", conversationId, plan.ended().size()));
        }
        long start = System.nanoTime();
        String answer;
        @Nullable Usage usage;
        try {
            var response = request.models().call(request.messages(), List.of());
            answer = Objects.requireNonNullElse(SessionCompactor.firstChoiceText(response), "");
            usage = response.usage();
        } catch (RuntimeException e) {
            fail(conversationId, request,
                    failure(conversationId, unavailableOf(request.models()), started.now(), plan.through(), false),
                    e.getMessage());
            return false;
        }
        var read = parse(answer);
        // The model answered, so it is not unavailable: the part waits for its retry with no reason shown.
        var unread = read == null ? failure(conversationId, null, started.now(), plan.through(), true) : null;
        if (unread != null && unread.unread() < UNREAD_ANSWERS) {
            fail(conversationId, request, unread, "its answer held no heading");
            return false;
        }
        var own = unread != null ? Tx.run(() -> ownHeading(conversationId, plan.through(), lastId)) : null;
        var parsed = read != null ? read : new Heading(false, Objects.requireNonNull(own).heading());
        var label = Objects.requireNonNullElse(request.models().answeredBy(), request.models().first().label());
        var stored = Tx.run(() -> store(conversationId, plan.last(), parsed, lastId, label));
        // Deleted while its model answered: nothing was stored, and its delete already forgot it.
        if (stored == null) return false;
        boolean extended = stored;
        FAILED.remove(conversationId);
        String as;
        if (extended) as = "its last topic, continued";
        else if (read != null) as = "a new topic";
        else as = "a new topic headed by %s after %d answers named none"
                    .formatted(Objects.requireNonNull(own).from(), Objects.requireNonNull(unread).unread());
        EventLogger.info(CATEGORY, Agent.nameOf(request.agent()), request.channel(),
                "Outlined %d exchange%s of conversation %d as %s via %s in %d ms (%d prompt and %d completion tokens)"
                        .formatted(part.size(), part.size() == 1 ? "" : "s", conversationId, as, label,
                                (System.nanoTime() - start) / 1_000_000L,
                                usage != null ? usage.promptTokens() : 0, usage != null ? usage.completionTokens() : 0));
        return true;
    }

    private static Unavailable unavailableOf(SummaryModels models) {
        return switch (models.source()) {
            // The failover is named the answering model before it is asked, so a failure after that is both models'.
            case COMPACTION -> models.first().label().equals(models.answeredBy())
                    ? Unavailable.COMPACTION : Unavailable.COMPACTION_AND_AGENT;
            case ROUTER -> Unavailable.ROUTER;
            case OWN -> Unavailable.AGENT;
        };
    }

    /**
     * A failure following the one kept for {@code conversationId}: one more of its streak, and one more answer with no
     * heading when {@code unreadAnswer} and the last failure was one for the same part.
     */
    private static Failure failure(Long conversationId, @Nullable Unavailable why, Instant at, long through,
                                   boolean unreadAnswer) {
        var prior = FAILED.get(conversationId);
        int unread = 0;
        if (unreadAnswer) unread = prior != null && prior.unread() > 0 && prior.through() == through ? prior.unread() + 1 : 1;
        return new Failure(why, at, through, unread, prior != null ? prior.streak() + 1 : 1);
    }

    private static void fail(Long conversationId, Request request, Failure failure, @Nullable String reason) {
        if (!recordFailure(conversationId, failure)) return;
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
            exists = true;
        }
        if (!exists) {
            FAILED.remove(conversationId, failure);
            return false;
        }
        // An idle chat has no turn's end or read to ask again on.
        if (failure.streak() <= TIMED_RETRIES) arm(RETRY_CHECKS, conversationId, RETRY_AFTER);
        return true;
    }

    /** The model's answer: whether the part continues the last topic, and its heading. */
    public record Heading(boolean continues, String heading) {}

    /**
     * Null when {@code answer} names no heading. Its first JSON object with a heading after the reasoning ahead of it is
     * read, whatever follows; with none, its first line, unless what is left could store a wrong heading for good (D36).
     */
    public static @Nullable Heading parse(String answer) {
        int start = afterThought(answer);
        if (start < 0) return null;
        for (int open = answer.indexOf('{', start); open >= 0; open = answer.indexOf('{', open + 1)) {
            var json = jsonObjectAt(answer, open);
            var heading = json != null ? headingOf(json) : null;
            if (heading != null) return heading;
        }
        return firstLine(answer.substring(start));
    }

    /**
     * Where the answer starts after the reasoning a model writes inline ahead of it; -1 when it was cut off inside that
     * reasoning. A block the answer opens ends at its first close that ends a line, else at its first close; a chat
     * template that opens the block in the prompt leaves only a close ending its line. A tag anywhere else is the
     * heading's own words.
     */
    private static int afterThought(String answer) {
        var lineClose = THOUGHT_CLOSE_LINE.matcher(answer);
        if (OPENS_WITH_THOUGHT.matcher(answer).lookingAt()) {
            if (lineClose.find()) return lineClose.end();
            var close = THOUGHT_CLOSE.matcher(answer);
            return close.find() ? close.end() : -1;
        }
        int end = 0;
        while (lineClose.find()) end = lineClose.end();
        return end;
    }

    /**
     * The first line as a heading, though JSON was asked for; null for JSON or markup that did not parse, a line leading
     * into JSON, or a reasoning tag left over, where nothing tells a heading's words from the model's other text.
     */
    private static @Nullable Heading firstLine(String text) {
        if (THOUGHT_TAG.matcher(text).find()) return null;
        int from = 0;
        while (from < text.length()) {
            int end = text.indexOf('\n', from);
            if (end < 0) end = text.length();
            var line = text.substring(from, end);
            from = end + 1;
            var heading = line.strip().startsWith("```") ? "" : clean(line);
            if (heading.isEmpty()) continue;
            boolean notAHeading = heading.startsWith("{") || heading.startsWith("<") || heading.endsWith(":")
                    || text.indexOf('{', end) >= 0;
            return notAHeading ? null : new Heading(false, heading);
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
        s = TRAILING_MARKS.matcher(LEADING_MARKS.matcher(s).replaceAll("")).replaceAll("").strip();
        s = LABEL.matcher(s).replaceFirst("");
        s = TRAILING_QUOTES.matcher(LEADING_QUOTES.matcher(s).replaceAll("")).replaceAll("").strip();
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

    /**
     * The part's rows after {@code through} up to {@code lastId}: id, role, kind, run, the content's start, tool calls. A
     * request's words are read through {@link ConversationOutline#contents}, since a quote ahead of them can fill this
     * start.
     */
    private static List<Object[]> partRows(Long conversationId, long through, long lastId) {
        return JPA.em().createQuery("SELECT m.id, m.role, m.messageKind, m.subagentRunId,"
                        + " SUBSTRING(m.content, 1, :n), m.toolCalls FROM Message m WHERE m.conversation.id = :c"
                        + " AND m.id > :t AND m.id <= :l ORDER BY m.id", Object[].class)
                .setParameter("n", ConversationOutline.READ_CHARS)
                .setParameter("c", conversationId)
                .setParameter("t", through)
                .setParameter("l", lastId)
                .getResultList();
    }

    /** A heading taken from the part's own rows, and which of them, for the log. */
    private record OwnHeading(String heading, String from) {}

    /**
     * The heading of a part whose model never named one: its first prompt's line, else its first file's name, else its
     * first reply's line, else {@link #UNTITLED}, so the parts after it are still summarized.
     */
    private static OwnHeading ownHeading(Long conversationId, long through, long lastId) {
        var rows = partRows(conversationId, through, lastId);
        var ids = rows.stream().filter(ConversationTopics::isPrompt).map(r -> (Long) r[0]).toList();
        var prompts = ConversationOutline.contents(ids);
        for (var id : ids) {
            var content = prompts.get(id);
            if (content == null || content.side() != null) continue;
            var heading = clean(ConversationOutline.line(ConversationOutline.words(content.text())));
            if (!heading.isEmpty()) return new OwnHeading(heading, "its first prompt");
        }
        var files = ConversationOutline.attachmentNames(ids);
        for (var id : ids) {
            var names = files.getOrDefault(id, List.of());
            if (!names.isEmpty()) return new OwnHeading(clean(names.getFirst()), "its first file");
        }
        for (var r : rows) {
            if (!isReply(r) || r[4] == null) continue;
            var heading = clean(ConversationOutline.line(((String) r[4]).strip()));
            if (!heading.isEmpty()) return new OwnHeading(heading, "its first reply");
        }
        return new OwnHeading(UNTITLED, "a fixed heading");
    }

    // An inline child's rows and the server's own rows are not the reply's words.
    private static boolean isReply(Object[] row) {
        return row[3] == null && MessageRole.ASSISTANT.value.equals(row[1]);
    }

    /** The part's rows after {@code through} up to {@code lastId}, cut down as D31's estimate A sends them. */
    static List<String> transcript(Long conversationId, long through, long lastId) {
        var rows = partRows(conversationId, through, lastId);
        var ids = rows.stream().filter(ConversationTopics::isRequest).map(r -> (Long) r[0]).toList();
        var requests = ConversationOutline.contents(ids);
        var files = ConversationOutline.attachmentNames(ids);
        var out = new ArrayList<String>();
        ExchangeText exchange = null;
        for (var r : rows) {
            long id = (Long) r[0];
            if (opensExchange(r) || (exchange == null && isRequest(r))) {
                if (exchange != null) out.add(exchange.text());
                exchange = new ExchangeText(opening(requests.get(id), files.getOrDefault(id, List.of())));
            } else if (exchange != null) {
                if (isRequest(r)) exchange.steered(joining(requests.get(id)));
                else exchange.add(r);
            }
        }
        if (exchange != null) out.add(exchange.text());
        return out;
    }

    private static boolean isPrompt(Object[] row) {
        return ConversationOutline.isPrompt(row[1], row[2], row[3]);
    }

    /** A row the transcript gives as a request: a prompt, or a side conversation's answer the operator included. */
    private static boolean isRequest(Object[] row) {
        return isPrompt(row) || ConversationOutline.isIncluded(row[1], row[2], row[3]);
    }

    /** A request that starts an exchange: one steered into a reply joins the exchange of the turn it joined. */
    private static boolean opensExchange(Object[] row) {
        return isRequest(row) && !ConversationOutline.isSteered(row[2]);
    }

    /** The line an exchange opens with: the operator's words and files, or the side's answer they included. */
    private static String opening(ConversationOutline.@Nullable Content request, List<String> files) {
        var side = sideLine(request);
        if (side != null) return side;
        var words = cut(wordsOf(request), PROMPT_CHARS);
        if (!files.isEmpty()) words = (words + " [attached: " + String.join(", ", files) + "]").strip();
        return "User: " + (words.isEmpty() ? "(no text)" : words);
    }

    /** The line a request steered into the exchange's reply adds; null for one with no words. */
    private static @Nullable String joining(ConversationOutline.@Nullable Content request) {
        var side = sideLine(request);
        if (side != null) return side;
        var words = cut(wordsOf(request), PROMPT_CHARS);
        return words.isEmpty() ? null : "User: " + words;
    }

    /**
     * A side conversation's answer the operator included (JF-692), under the line the parent's model read it under, so
     * the summary model never takes the side's words for theirs.
     */
    private static @Nullable String sideLine(ConversationOutline.@Nullable Content request) {
        return request == null || request.side() == null ? null
                : "From side conversation \u201c" + request.side() + "\u201d: " + cut(wordsOf(request), PROMPT_CHARS);
    }

    private static String wordsOf(ConversationOutline.@Nullable Content request) {
        return request == null ? "" : ConversationOutline.words(request.text());
    }

    /**
     * One exchange as the model reads it: the request that opened it, those steered into its reply, the start of the
     * reply, and the reply's tools by name only.
     */
    private static final class ExchangeText {
        private final String opening;
        private final List<String> steered = new ArrayList<>();
        private final StringBuilder reply = new StringBuilder();
        private final Set<String> tools = new LinkedHashSet<>();

        ExchangeText(String opening) {
            this.opening = opening;
        }

        void steered(@Nullable String line) {
            if (line != null) steered.add(line);
        }

        void add(Object[] row) {
            if (!isReply(row)) return;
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
            var text = new StringBuilder(opening);
            for (var line : steered) text.append('\n').append(line);
            var said = cut(reply.toString(), REPLY_CHARS);
            if (!said.isEmpty()) text.append("\nAssistant: ").append(said);
            if (!tools.isEmpty()) text.append("\nTools used: ").append(String.join(", ", tools));
            return text.toString();
        }
    }

    /**
     * @param first the conversation's first part, with no topic before it; otherwise its last topic's rows were all
     *              deleted or it follows a fold, and the part starts a topic of its own all the same
     */
    static String userMessage(@Nullable String lastHeading, boolean first, List<String> exchanges) {
        String opening;
        if (lastHeading != null) opening = "The last topic's heading: " + lastHeading;
        else if (first) opening = "There is no last topic: these are the conversation's first exchanges, so they start a new topic.";
        else opening = "There is no last topic to continue: these exchanges start a new topic.";
        var text = new StringBuilder(opening);
        IntStream.range(0, exchanges.size())
                .forEach(i -> text.append("\n\nExchange ").append(i + 1).append('\n').append(exchanges.get(i)));
        return text.toString();
    }

    private static String cut(String s, int max) {
        var t = s.strip();
        if (t.length() <= max) return t;
        int end = Character.isHighSurrogate(t.charAt(max - 1)) ? max - 1 : max;
        return t.substring(0, end).stripTrailing() + "…";
    }
}
