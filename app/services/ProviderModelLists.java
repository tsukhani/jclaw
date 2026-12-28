package services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.ReportedWindows;
import org.jspecify.annotations.Nullable;
import utils.GsonHolder;
import utils.JsonArgs;

import java.util.HashSet;
import java.util.Set;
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

    /**
     * A stored model's array of the price fields the operator entered. A price refresh replaces every other price
     * with the current one and never these (JF-1267). A model stored before the key existed names none, so all its
     * prices are replaceable: the operator's ruling of 2026-12-18.
     */
    public static final String OPERATOR_PRICES = "operatorPrices";

    private ProviderModelLists() {}

    /** Whether {@code model} has {@code field} on; a flag it does not name is off. */
    public static boolean flag(JsonObject model, String field) {
        return JsonArgs.optBool(model, field);
    }

    /** The price fields {@code model} records as entered by the operator. */
    public static Set<String> operatorPrices(JsonObject model) {
        var out = new HashSet<String>();
        if (model.get(OPERATOR_PRICES) instanceof JsonArray fields) {
            for (var field : fields) {
                if (field.isJsonPrimitive() && field.getAsJsonPrimitive().isString()) out.add(field.getAsString());
            }
        }
        return out;
    }

    /** Record whether the operator entered {@code field}'s price, dropping the array once it names none. */
    public static void markOperatorPrice(JsonObject model, String field, boolean entered) {
        var fields = operatorPrices(model);
        if (entered ? !fields.add(field) : !fields.remove(field)) return;
        if (fields.isEmpty()) {
            model.remove(OPERATOR_PRICES);
            return;
        }
        var array = new JsonArray();
        fields.stream().sorted().forEach(array::add);
        model.add(OPERATOR_PRICES, array);
    }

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
     * stores nothing. A stored change forgets the windows the provider reported ({@link ReportedWindows}): the operator
     * may have set the server's window and the model's to agree, and a request fitted to the old report is never
     * refused, so no new one would come.
     */
    public static <T> Written<T> update(String provider, Function<JsonArray, T> change) {
        return locked(provider, () -> {
            var models = read(provider);
            var value = change.apply(models);
            var rejection = ConfigService.setWithSideEffects(key(provider), GsonHolder.GSON.toJson(models));
            if (rejection == null) ReportedWindows.forget(provider);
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
