package services;

import llm.LlmTypes.Usage;
import models.OutOfTurnCall;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * The provider calls no turn's usage record counts (JF-1437), which {@link SubscriptionValue}'s account share counts on
 * this instance's side. A turn's own calls are never recorded here: the streaming loop and the sync loop's
 * {@code chatStreamed} rounds fold into the turn's record, and only a plain chat call or a search lands here.
 */
public final class OutOfTurnCalls {

    /** The model Ollama bills its web search under, which this instance's own Ollama searches are recorded as. */
    public static final String WEB_SEARCH = "web_search";

    /** When the first call was recorded: nothing before it is, so a share that starts earlier counts them from then. */
    public static final String SINCE_KEY = "usage.outOfTurn.since";

    private OutOfTurnCalls() {}

    /** One recorded call. A search has no tokens. */
    public record Call(Instant at, String provider, String modelId, long promptTokens, long cachedTokens,
                       long completionTokens) {

        public boolean search() {
            return WEB_SEARCH.equals(modelId);
        }
    }

    /** A plain chat call's usage; nothing when the provider answered with none. */
    public static void recordChat(String provider, String modelId, @Nullable Usage usage) {
        if (usage == null) return;
        record(provider, modelId, usage.promptTokens(), Math.min(usage.cachedTokens(), usage.promptTokens()),
                usage.completionTokens());
    }

    /** One web search that {@code provider}'s account is billed for. */
    public static void recordWebSearch(String provider) {
        record(provider, WEB_SEARCH, 0, 0, 0);
    }

    private static void record(String provider, String modelId, long prompt, long cached, long completion) {
        try {
            Tx.inOwnTransaction(() -> {
                var call = new OutOfTurnCall();
                call.provider = provider;
                call.modelId = modelId;
                call.promptTokens = Math.max(0, prompt);
                call.cachedTokens = Math.max(0, cached);
                call.completionTokens = Math.max(0, completion);
                call.save();
                if (ConfigService.get(SINCE_KEY) == null) ConfigService.set(SINCE_KEY, call.createdAt.toString());
            });
        } catch (RuntimeException e) {
            // A lost record only makes the share read low; the call it would have described must not fail for it.
            EventLogger.warn("usage", "Could not record a %s call to %s outside a turn (%s)"
                    .formatted(provider, modelId, e.getClass().getSimpleName()));
        }
    }

    /** When the first call was recorded, or null before one was. */
    public static @Nullable Instant recordingSince() {
        var value = ConfigService.get(SINCE_KEY);
        if (value == null) return null;
        try {
            return Instant.parse(value.trim());
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    /** Every call recorded at or after {@code from}, oldest first; the caller holds a transaction. */
    public static List<Call> since(Instant from) {
        var rows = JPA.em().createQuery("SELECT c.createdAt, c.provider, c.modelId, c.promptTokens, c.cachedTokens, "
                        + "c.completionTokens FROM OutOfTurnCall c WHERE c.createdAt >= :from ORDER BY c.createdAt, c.id",
                        Object[].class)
                .setParameter("from", from)
                .getResultList();
        var out = new ArrayList<Call>(rows.size());
        for (var r : rows) {
            out.add(new Call((Instant) r[0], (String) r[1], (String) r[2], (Long) r[3], (Long) r[4], (Long) r[5]));
        }
        return out;
    }

    /** Deletes every call recorded before {@code cutoff}, in a transaction of its own, and returns how many went. */
    public static int deleteBefore(Instant cutoff) {
        return Tx.inOwnTransaction(() -> JPA.em().createQuery("DELETE FROM OutOfTurnCall c WHERE c.createdAt < :cutoff")
                .setParameter("cutoff", cutoff)
                .executeUpdate());
    }
}
