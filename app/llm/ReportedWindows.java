package llm;

import llm.LlmTypes.ModelInfo;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import utils.LlmErrorTemplates.Failure;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The context window each provider's model reported when it refused a request as longer than that window, as
 * llama.cpp's {@code n_ctx} does, kept until JClaw restarts (JF-1275). A slot can run a model on less than its catalog
 * window, under a smaller {@code -c} or a pool shared by several slots; once one has said so, a turn, a summary or a
 * side answer that runs on that model is fitted to the smaller of the two windows before it is sent, instead of being
 * refused once each turn. A request built for another model and sent to this one as its fallback is not.
 *
 * <p>Kept in memory only, by the operator's decision of 2026-12-19: a restart forgets it, and the next refusal teaches
 * it again. Saving or clearing the provider's base URL, or adding, editing or deleting one of its models in Settings →
 * Providers, forgets it too ({@link #forget}), since the server may have been given another window: requests sized to
 * a learned window are never refused, so no larger report would ever come. Another write of the model list, such as
 * the price refresh's, forgets nothing.
 * The catalog window is left as Settings → Providers lists it, which a refusal's message names beside the reported one
 * ({@link utils.LlmErrorTemplates#forFailure}).
 */
public final class ReportedWindows {

    private record Key(String provider, String model) {}

    /**
     * A window in the provider's tokens; the estimator's tokens per token the provider counted in the request it
     * refused, {@link Double#NaN} until a caller that estimated that request says ({@link #counted}); and the safety
     * multiplier that estimate was scaled by.
     */
    private record Report(int window, double estimatePerToken, double multiplier) {}

    private static final Map<Key, Report> WINDOWS = new ConcurrentHashMap<>();

    private ReportedWindows() {}

    /**
     * Remembers the window {@code failure} reports for its provider and model. The latest report replaces an earlier
     * one: the server may have been restarted with another window since. A count kept for the model stays, as it
     * describes the provider's tokenizer, not its window.
     */
    public static void learn(Failure failure) {
        var window = failure.reportedWindow();
        var model = failure.model();
        if (window == null || window <= 0 || model == null) return;
        var key = new Key(failure.provider(), model);
        var previous = WINDOWS.get(key);
        WINDOWS.merge(key, new Report(window, Double.NaN, 1.0),
                (old, report) -> new Report(report.window(), old.estimatePerToken(), old.multiplier()));
        if (previous != null && previous.window() == window) return;
        EventLogger.info("llm", String.format(Locale.ROOT, "%s / %s reported a context window of %,d tokens. Requests "
                + "built for it are fitted to that window when Settings → Providers lists a larger one or none, until "
                + "JClaw restarts or the provider's base URL is saved or one of its models is added, edited or deleted "
                + "there", failure.provider(), model, window));
    }

    /**
     * Records that {@code provider} counted {@code counted} tokens in a request of {@code model}'s it refused, which the
     * estimator puts at {@code estimate} once scaled by the safety {@code multiplier} (1 when its tokenizer is the
     * model's), so a window learned for that model converts into the estimator's tokens ({@link #estimatePerToken}).
     * Ignored when the model has reported no window, or either count or the multiplier is not positive.
     */
    public static void counted(String provider, String model, int estimate, int counted, double multiplier) {
        // !(multiplier > 0) rather than multiplier <= 0, so a NaN multiplier is refused too.
        if (estimate <= 0 || counted <= 0 || !(multiplier > 0)) return;
        WINDOWS.computeIfPresent(new Key(provider, model),
                (_, report) -> new Report(report.window(), (double) estimate / counted, multiplier));
    }

    /** The window {@code provider}'s {@code model} last reported, or null when it has reported none. */
    public static @Nullable Integer of(String provider, String model) {
        var report = WINDOWS.get(new Key(provider, model));
        return report != null ? report.window() : null;
    }

    /**
     * The estimator's tokens per token {@code provider} counts for {@code model}, in an estimate scaled by the safety
     * {@code multiplier}, as the request it last refused measured them ({@link #counted}); 1 when none was measured,
     * which leaves a window as it is. TokenizerCalibrationJob rewrites a model's multiplier while JClaw runs, so the
     * measured ratio is scaled by the change: the request's images, which no multiplier scales, are scaled with the
     * rest.
     */
    public static double estimatePerToken(String provider, String model, double multiplier) {
        var report = WINDOWS.get(new Key(provider, model));
        if (report == null || Double.isNaN(report.estimatePerToken())) return 1.0;
        return report.estimatePerToken() * (multiplier / report.multiplier());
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

    /** Forgets every window {@code provider} reported, and what was counted with them. */
    public static void forget(String provider) {
        WINDOWS.keySet().removeIf(k -> k.provider().equals(provider));
    }
}
