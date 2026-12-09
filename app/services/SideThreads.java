package services;

import com.github.benmanes.caffeine.cache.Ticker;
import org.jspecify.annotations.Nullable;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Each conversation's {@code /btw} thread (JF-213): its side questions and their answers, newest last. Held in server
 * memory only, one store for every channel, so a page reload finds a thread and a restart forgets it; nothing here is
 * ever written to the database. A thread goes when its conversation is reset or deleted, {@link #IDLE} after its last
 * exchange however often it is read, and, past {@link #MAX_THREADS}, least recently used first. Each change is published
 * as {@link NotificationBus#BUS_CONVERSATION_BTW}, so every open chat page shows the same thread.
 */
public final class SideThreads {

    private SideThreads() {}

    /** How many exchanges a thread keeps, {@link #DEFAULT_LIMIT} while unset; Settings accepts 1 to {@link #MAX_LIMIT}. */
    public static final String LIMIT_KEY = "chat.btw.threadLimit";
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;

    /** How long a thread outlives its last exchange: through a working day, but an abandoned thread does not stay. */
    public static final Duration IDLE = Duration.ofHours(24);

    /** The most threads held at once, so memory stays bounded however many conversations ask. */
    public static final int MAX_THREADS = 500;

    /**
     * One side question and its answer. {@code id} counts up from the process's start in milliseconds, so a page can
     * name the exchange it acts on, across a restart too; {@code answer} is what the model wrote, without the label a
     * channel shows it under; {@code sideId} is the side conversation it was continued as (JF-693), null until then.
     */
    public record Exchange(long id, String question, String answer, Instant askedAt, @Nullable Long sideId) {}

    /** {@code lastAskedNanos} is the ticker's reading when the newest exchange was added, which the day counts from. */
    private record Held(List<Exchange> exchanges, long lastAskedNanos) {}

    /**
     * A side question being answered, from {@link #asking} until {@link #add} or {@link #end}. A {@link #forget}
     * meanwhile marks it, since its answer comes from the context the reset or delete just cleared.
     */
    public static final class Asking {
        private final Long conversationId;
        private boolean forgotten; // guarded by THREADS

        private Asking(Long conversationId) {
            this.conversationId = conversationId;
        }
    }

    // From the process's start in milliseconds, so an id issued after a restart is above any a page open across it
    // holds, which it would otherwise read as an exchange already seen; an earlier process would have had to ask more
    // side questions than the milliseconds it ran. The start, not the clock, which a test may hold in the past.
    private static final AtomicLong NEXT_ID = new AtomicLong(
            ProcessHandle.current().info().startInstant().orElseGet(AppClock::now).toEpochMilli());

    private static volatile Ticker ticker = Ticker.systemTicker();

    // Access-ordered, so the eldest entry is the least recently used thread; every access synchronizes on the map.
    private static final LinkedHashMap<Long, Held> THREADS = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Held> eldest) {
            return size() > MAX_THREADS;
        }
    };

    // Only the questions in flight, so it stays as small as the calls running.
    private static final Set<Asking> ASKING = new HashSet<>(); // guarded by THREADS

    /** Install a clock the idle window reads, or the system's again with null. */
    public static void setTickerForTest(@Nullable Ticker t) {
        ticker = t == null ? Ticker.systemTicker() : t;
    }

    /**
     * The conversation's thread, oldest first, at most {@link #limit()} long; empty when it has none. A thread longer
     * than the limit is cut here, not only shown cut, so a limit raised again never brings dropped exchanges back.
     */
    public static List<Exchange> of(Long conversationId) {
        int limit = limit();
        synchronized (THREADS) {
            var held = THREADS.get(conversationId);
            if (held == null) return List.of();
            if (expired(held)) {
                THREADS.remove(conversationId);
                return List.of();
            }
            if (held.exchanges().size() > limit) {
                held = new Held(newest(held.exchanges(), limit), held.lastAskedNanos());
                THREADS.put(conversationId, held);
            }
            return held.exchanges();
        }
    }

    /** Start a side question on {@code conversationId}, for {@link #add} to keep its answer; {@link #end} it. */
    public static Asking asking(Long conversationId) {
        var asking = new Asking(conversationId);
        synchronized (THREADS) {
            ASKING.add(asking);
        }
        return asking;
    }

    /**
     * Append the exchange {@code asking} asked at {@code askedAt}, dropping the oldest past {@link #limit()}, and end
     * it; null, keeping nothing, when its conversation was forgotten meanwhile.
     */
    public static @Nullable Exchange add(Asking asking, String question, String answer, Instant askedAt) {
        var exchange = new Exchange(NEXT_ID.incrementAndGet(), question, answer, askedAt, null);
        int limit = limit();
        synchronized (THREADS) {
            ASKING.remove(asking);
            if (asking.forgotten) return null;
            THREADS.values().removeIf(SideThreads::expired);
            var held = THREADS.get(asking.conversationId);
            var all = new ArrayList<Exchange>();
            if (held != null) all.addAll(held.exchanges());
            all.add(exchange);
            THREADS.put(asking.conversationId, new Held(newest(all, limit), ticker.read()));
        }
        changed(asking.conversationId);
        return exchange;
    }

    /** End {@code asking} with no exchange; once {@link #add} ended it, nothing. */
    public static void end(Asking asking) {
        synchronized (THREADS) {
            ASKING.remove(asking);
        }
    }

    /**
     * Drop the threads of {@code conversationIds}, which a reset or a delete cleared, and keep no answer to a question
     * already being asked about one.
     */
    public static void forget(Collection<Long> conversationIds) {
        var ids = Set.copyOf(conversationIds);
        synchronized (THREADS) {
            for (var asking : ASKING) {
                if (ids.contains(asking.conversationId)) asking.forgotten = true;
            }
        }
        drop(conversationIds);
    }

    /**
     * Drop the thread of {@code conversationId} at the operator's Dismiss. A question already being asked still keeps
     * its answer: the conversation it was asked about is unchanged.
     */
    public static void dismiss(Long conversationId) {
        drop(List.of(conversationId));
    }

    /** {@code conversationId}'s exchange {@code exchangeId} as {@link #of} holds it; null when the thread holds none. */
    public static @Nullable Exchange exchange(Long conversationId, long exchangeId) {
        for (var exchange : of(conversationId)) {
            if (exchange.id() == exchangeId) return exchange;
        }
        return null;
    }

    /**
     * Mark {@code conversationId}'s exchange {@code exchangeId} continued as the side conversation {@code sideId}, which
     * leaves it in the thread with a link to the side (M1 D21); false, marking nothing, when the thread no longer holds
     * it.
     */
    public static boolean continued(Long conversationId, long exchangeId, long sideId) {
        synchronized (THREADS) {
            var held = THREADS.get(conversationId);
            if (held == null || expired(held) || held.exchanges().stream().noneMatch(x -> x.id() == exchangeId)) {
                return false;
            }
            var marked = held.exchanges().stream().map(x -> x.id() == exchangeId ? withSide(x, sideId) : x).toList();
            THREADS.put(conversationId, new Held(marked, held.lastAskedNanos()));
        }
        changed(conversationId);
        return true;
    }

    /**
     * Unmark each exchange continued as one of {@code sideIds}, conversations just deleted, so none links to a side
     * that is gone and each can be continued again.
     */
    public static void sidesDeleted(Collection<Long> sideIds) {
        var gone = Set.copyOf(sideIds);
        var unmarked = new ArrayList<Long>();
        synchronized (THREADS) {
            // setValue, not put: a put reorders this access-ordered map, which would throw in the middle of the walk.
            for (var entry : THREADS.entrySet()) {
                var exchanges = entry.getValue().exchanges();
                if (exchanges.stream().noneMatch(x -> x.sideId() != null && gone.contains(x.sideId()))) continue;
                var cleared = exchanges.stream()
                        .map(x -> x.sideId() != null && gone.contains(x.sideId()) ? withSide(x, null) : x).toList();
                entry.setValue(new Held(cleared, entry.getValue().lastAskedNanos()));
                unmarked.add(entry.getKey());
            }
        }
        unmarked.forEach(SideThreads::changed);
    }

    private static Exchange withSide(Exchange exchange, @Nullable Long sideId) {
        return new Exchange(exchange.id(), exchange.question(), exchange.answer(), exchange.askedAt(), sideId);
    }

    private static void drop(Collection<Long> conversationIds) {
        var dropped = new ArrayList<Long>();
        synchronized (THREADS) {
            for (var id : conversationIds) {
                if (THREADS.remove(id) != null) dropped.add(id);
            }
        }
        dropped.forEach(SideThreads::changed);
    }

    private static boolean expired(Held held) {
        return ticker.read() - held.lastAskedNanos() >= IDLE.toNanos();
    }

    private static void changed(Long conversationId) {
        NotificationBus.publishDetached(NotificationBus.BUS_CONVERSATION_BTW, Map.of("conversationId", conversationId));
    }

    /**
     * The configured limit; a stored value outside 1 to {@link #MAX_LIMIT} reads as the default, as a typo would.
     * Stripped before it is parsed, since Settings accepts a number with spaces around it.
     */
    public static int limit() {
        var stored = ConfigService.get(LIMIT_KEY);
        if (stored == null) return DEFAULT_LIMIT;
        try {
            int configured = Integer.parseInt(stored.strip());
            return configured >= 1 && configured <= MAX_LIMIT ? configured : DEFAULT_LIMIT;
        } catch (NumberFormatException _) {
            return DEFAULT_LIMIT;
        }
    }

    private static List<Exchange> newest(List<Exchange> thread, int limit) {
        return List.copyOf(thread.size() <= limit ? thread : thread.subList(thread.size() - limit, thread.size()));
    }
}
