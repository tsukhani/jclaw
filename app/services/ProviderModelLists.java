package services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import utils.GsonHolder;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Every change to a provider's stored model list ({@code provider.<name>.models}) rewrites the whole JSON array, so
 * two changes run at once both start from the same list and the later write drops the earlier one's change. Every
 * edit of a stored list goes through {@link #update} or {@link #locked}, which run one edit per provider at a time; a
 * list sent whole, as the Settings form sends it through {@code POST /api/config}, replaces it without the lock.
 */
public final class ProviderModelLists {

    private static final ConcurrentHashMap<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private ProviderModelLists() {}

    /** What {@link #update} stored, with what its change returned, or the config write rules' reason for refusing it. */
    public record Written<T>(JsonArray models, T value, @Nullable String rejection) {}

    public static String key(String provider) {
        return "provider." + provider + ".models";
    }

    /** The stored list; one unset or not a JSON array reads as empty. */
    public static JsonArray read(String provider) {
        return parse(ConfigService.get(key(provider)));
    }

    /**
     * Read {@code provider}'s list, let {@code change} edit it in place, and store the result through
     * {@link ConfigService#setWithSideEffects}, with no other change to that list running. A change that throws
     * stores nothing.
     */
    public static <T> Written<T> update(String provider, Function<JsonArray, T> change) {
        return locked(provider, () -> {
            var models = read(provider);
            var value = change.apply(models);
            var rejection = ConfigService.setWithSideEffects(key(provider), GsonHolder.GSON.toJson(models));
            return new Written<>(models, value, rejection);
        });
    }

    /**
     * Run {@code body}, a writer that reads and stores the list itself, with no other change to that list running. A
     * write still uncommitted when the lock passes on is read all the same: {@link ConfigService#set} caches it first.
     */
    public static <T> T locked(String provider, Supplier<T> body) {
        var lock = LOCKS.computeIfAbsent(provider, _ -> new ReentrantLock());
        lock.lock();
        try {
            return body.get();
        } finally {
            lock.unlock();
        }
    }

    public static void locked(String provider, Runnable body) {
        locked(provider, () -> {
            body.run();
            return Boolean.TRUE;
        });
    }

    private static JsonArray parse(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return new JsonArray();
        try {
            JsonElement el = JsonParser.parseString(raw);
            return el.isJsonArray() ? el.getAsJsonArray() : new JsonArray();
        } catch (Exception _) {
            return new JsonArray();
        }
    }
}
