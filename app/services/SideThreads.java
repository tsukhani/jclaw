package services;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import org.jspecify.annotations.Nullable;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Each conversation's {@code /btw} thread (JF-213): its side questions and their answers, newest last. Held in server
 * memory only, one store for every channel, so a page reload finds a thread and a restart forgets it; nothing here is
 * ever written to the database. A thread goes when its conversation is deleted, and once {@link #IDLE} passes with no
 * read or write. Each change is published as {@link NotificationBus#BUS_CONVERSATION_BTW}, so every open chat page
 * shows the same thread.
 */
public final class SideThreads {

    private SideThreads() {}

    /** How many exchanges a thread keeps, {@link #DEFAULT_LIMIT} while unset; Settings accepts 1 to {@link #MAX_LIMIT}. */
    public static final String LIMIT_KEY = "chat.btw.threadLimit";
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;

    /** Long enough to outlast a working day's reloads, short enough that an abandoned thread does not stay. */
    public static final Duration IDLE = Duration.ofHours(24);

    /**
     * One side question and its answer. {@code id} is unique in the process, so a page can name the exchange it acts
     * on; {@code answer} is what the model wrote, without the label a channel shows it under.
     */
    public record Exchange(long id, String question, String answer, Instant askedAt) {}

    private static final AtomicLong NEXT_ID = new AtomicLong();

    private static volatile Ticker ticker = Ticker.systemTicker();

    private static final Cache<Long, List<Exchange>> THREADS = Caffeine.newBuilder()
            .expireAfterAccess(IDLE)
            .ticker(() -> ticker.read())
            .build();

    /** Install a clock the idle window reads, or the system's again with null. */
    public static void setTickerForTest(@Nullable Ticker t) {
        ticker = t == null ? Ticker.systemTicker() : t;
    }

    /** The conversation's thread, oldest first, at most {@link #limit()} long; empty when it has none. */
    public static List<Exchange> of(Long conversationId) {
        var thread = THREADS.getIfPresent(conversationId);
        return thread == null ? List.of() : newest(thread, limit());
    }

    /** Append an exchange, dropping the oldest past {@link #limit()}. */
    public static Exchange add(Long conversationId, String question, String answer) {
        var exchange = new Exchange(NEXT_ID.incrementAndGet(), question, answer, AppClock.now());
        int limit = limit();
        THREADS.asMap().merge(conversationId, List.of(exchange), (held, added) -> {
            var all = new ArrayList<>(held);
            all.addAll(added);
            return newest(all, limit);
        });
        changed(conversationId);
        return exchange;
    }

    /** Drop the threads of {@code conversationIds}. */
    public static void forget(Collection<Long> conversationIds) {
        for (var id : conversationIds) {
            if (THREADS.asMap().remove(id) != null) changed(id);
        }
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
