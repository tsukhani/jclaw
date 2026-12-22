package llm;

import llm.LlmTypes.ModelInfo;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import utils.LlmErrorTemplates.Failure;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The context window each provider's model reported when it refused a request as longer than that window, as
 * llama.cpp's {@code n_ctx} does, kept until JClaw restarts (JF-1275). A slot can run a model on less than its catalog
 * window, under a smaller {@code -c} or a pool shared by several slots; once one has said so, every later request to it
 * is fitted to the smaller of the two windows before it is sent, instead of being refused once each turn.
 *
 * <p>Kept in memory only, by the operator's decision of 2026-12-19: a restart forgets it, and the next refusal teaches
 * it again. The catalog window is left as Settings → Providers lists it, which a refusal's message names beside the
 * reported one ({@link utils.LlmErrorTemplates#forFailure}).
 */
public final class ReportedWindows {

    private record Key(String provider, String model) {}

    private static final Map<Key, Integer> WINDOWS = new ConcurrentHashMap<>();

    private ReportedWindows() {}

    /**
     * Remembers the window {@code failure} reports for its provider and model. The latest report replaces an earlier
     * one: the server may have been restarted with another window since.
     */
    public static void learn(Failure failure) {
        var window = failure.reportedWindow();
        var model = failure.model();
        if (window == null || model == null) return;
        var previous = WINDOWS.put(new Key(failure.provider(), model), window);
        if (window.equals(previous)) return;
        EventLogger.info("llm", ("%s / %s reported a context window of %,d tokens; until JClaw restarts, each request "
                + "to it is fitted to that window when it is below the one in Settings → Providers")
                .formatted(failure.provider(), model, window));
    }

    /** The window {@code provider}'s {@code model} last reported, or null when it has reported none. */
    public static @Nullable Integer of(String provider, String model) {
        return WINDOWS.get(new Key(provider, model));
    }

    /**
     * {@code model}, listed by {@code provider}, with the window it reported in place of its own when that is smaller,
     * or when the catalog gives none; itself otherwise.
     */
    public static @Nullable ModelInfo applyTo(String provider, @Nullable ModelInfo model) {
        if (model == null) return null;
        var reported = of(provider, model.id());
        if (reported == null || (model.contextWindow() > 0 && model.contextWindow() <= reported)) return model;
        return model.withContextWindow(reported);
    }

    /** Forgets every window {@code provider} reported. */
    public static void clearForTest(String provider) {
        WINDOWS.keySet().removeIf(k -> k.provider().equals(provider));
    }
}
