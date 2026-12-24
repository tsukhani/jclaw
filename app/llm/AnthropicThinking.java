package llm;

import com.google.gson.JsonObject;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How a request to an Anthropic Messages model asks for thinking, and which settings a model refused this run (JF-1464).
 *
 * <p>From the Claude API's thinking configuration reference, read 2026-12-25: {@code adaptive} thinking with
 * {@code output_config.effort} is what every 5.x model and Opus 4.6 to 4.8 take, while Opus 4.5 and Haiku 4.5 refuse it
 * and take only {@code enabled} with a {@code budget_tokens} of at least 1024 and below {@code max_tokens};
 * {@code disabled} is a 400 on most 5.x models. A model refused one setting is sent the other for the rest of the run,
 * as {@link OpenRouterReasoning} does for a model that cannot stop reasoning.
 */
final class AnthropicThinking {

    static final String FIELD_THINKING = "thinking";
    static final String FIELD_OUTPUT_CONFIG = "output_config";
    private static final int MIN_BUDGET = 1_024;

    /** Models that refused {@code adaptive} this run: as many as agents and settings have named. */
    private static final Set<String> ADAPTIVE_REFUSED = ConcurrentHashMap.newKeySet();
    /** Models that refused {@code disabled} this run. */
    private static final Set<String> OFF_REFUSED = ConcurrentHashMap.newKeySet();

    private AnthropicThinking() {}

    /**
     * Add to {@code request} the thinking setting for {@code level}, the effort JClaw chose, or none when thinking is
     * off; {@code sayOff} is whether to say so, which only a model known to think needs. {@code maxTokens} is the
     * request's output cap, which an {@code enabled} budget must stay below.
     */
    static void apply(JsonObject request, String model, @Nullable String level, boolean sayOff, int maxTokens) {
        if (level == null || isOff(level)) {
            if (sayOff && !OFF_REFUSED.contains(model)) request.add(FIELD_THINKING, type("disabled"));
            return;
        }
        var effort = effort(level);
        if (ADAPTIVE_REFUSED.contains(model)) {
            var budget = Math.min(budgetFor(effort), maxTokens - 1);
            // Below the floor there is no room to think beside the output cap, so the request asks for none.
            if (budget < MIN_BUDGET) return;
            var thinking = type("enabled");
            thinking.addProperty("budget_tokens", budget);
            request.add(FIELD_THINKING, thinking);
            return;
        }
        var thinking = type("adaptive");
        // Recent models omit the thinking text unless asked for a summary, which leaves the reasoning view empty.
        thinking.addProperty("display", "summarized");
        request.add(FIELD_THINKING, thinking);
        var outputConfig = new JsonObject();
        outputConfig.addProperty("effort", effort);
        request.add(FIELD_OUTPUT_CONFIG, outputConfig);
    }

    /** The API's effort level for JClaw's, its range being {@code low} to {@code max}. */
    static String effort(String level) {
        return switch (level) {
            case "minimal" -> "low";
            case "ultra" -> "max";
            case "low", "medium", "high", "xhigh", "max" -> level;
            default -> "high";
        };
    }

    private static int budgetFor(String effort) {
        return switch (effort) {
            case "low" -> 2_048;
            case "medium" -> 8_192;
            case "high" -> 16_384;
            case "xhigh" -> 24_576;
            default -> 32_000;
        };
    }

    /**
     * Whether {@code failure} refused the setting {@link #apply} gave {@code model} for {@code level}. True also
     * remembers it, so the next request sends the other setting. The API documents no wording for the refusal, so a
     * 400 naming the refused type beside "thinking" counts as one, and a model refused once is not asked twice.
     */
    static boolean refused(String model, @Nullable String level, Throwable failure) {
        var off = isOff(level);
        var memo = off ? OFF_REFUSED : ADAPTIVE_REFUSED;
        if (memo.contains(model)) return false;
        var type = off ? "disabled" : "adaptive";
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof LlmProvider.LlmException.ClientError refusal && refusal.status() == 400
                    && names(refusal.body(), type)) {
                memo.add(model);
                return true;
            }
        }
        return false;
    }

    static boolean isOff(@Nullable String level) {
        return level == null || level.isBlank() || "none".equals(level);
    }

    private static boolean names(@Nullable String body, String type) {
        if (body == null) return false;
        var lower = body.toLowerCase(Locale.ROOT);
        return lower.contains(FIELD_THINKING) && lower.contains(type);
    }

    private static JsonObject type(String type) {
        var obj = new JsonObject();
        obj.addProperty("type", type);
        return obj;
    }
}
