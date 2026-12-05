package services;

import com.github.benmanes.caffeine.cache.Ticker;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Each conversation's {@code /btw} thread (JF-213): its side questions and their answers, newest last. Held in server
 * memory only, one store for every channel, so a page reload finds a thread and a restart forgets it; nothing here is
 * ever written to the database. A thread goes when its conversation is deleted, {@link #IDLE} after its last exchange
 * however often it is read, and, past {@link #MAX_THREADS}, least recently used first. Each change is published as
 * {@link NotificationBus#BUS_CONVERSATION_BTW}, so every open chat page shows the same thread.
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
     * One side question and its answer. {@code id} is unique in the process, so a page can name the exchange it acts
     * on; {@code answer} is what the model wrote, without the label a channel shows it under.
     */
    public record Exchange(long id, String question, String answer, Instant askedAt) {}

    /** {@code lastAskedNanos} is the ticker's reading when the newest exchange was added, which the day counts from. */
    private record Held(List<Exchange> exchanges, long lastAskedNanos) {}

    private static final AtomicLong NEXT_ID = new AtomicLong();

    private static volatile Ticker ticker = Ticker.systemTicker();

    // Access-ordered, so the eldest entry is the least recently used thread; every access synchronizes on the map.
    private static final LinkedHashMap<Long, Held> THREADS = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Held> eldest) {
            return size() > MAX_THREADS;
        }
    };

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

    /** Append an exchange asked at {@code askedAt}, dropping the oldest past {@link #limit()}. */
    public static Exchange add(Long conversationId, String question, String answer, Instant askedAt) {
        var exchange = new Exchange(NEXT_ID.incrementAndGet(), question, answer, askedAt);
        int limit = limit();
        synchronized (THREADS) {
            THREADS.values().removeIf(SideThreads::expired);
            var held = THREADS.get(conversationId);
            var all = new ArrayList<Exchange>();
            if (held != null) all.addAll(held.exchanges());
            all.add(exchange);
            THREADS.put(conversationId, new Held(newest(all, limit), ticker.read()));
        }
        changed(conversationId);
        return exchange;
    }

    /** Drop the threads of {@code conversationIds}. */
    public static void forget(Collection<Long> conversationIds) {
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
