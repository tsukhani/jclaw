package llm;

import com.google.gson.JsonObject;
import org.jspecify.annotations.Nullable;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How OpenRouter is asked not to reason, by a chat turn with Think off and by a caption alike.
 *
 * <p>{@code enabled: false} is the setting DeepSeek honors: measured on 2026-12-16 (JF-1171), deepseek-v4.1-flash
 * spent 0 reasoning tokens with it in 10 of 10 calls and still 182–400 at {@code effort: minimal}, and every stored
 * Think-off reply from deepseek-v3.2 on OpenRouter, sent {@code minimal}, had reasoned (JF-1172). Gemini 3.5 Flash
 * Lite and 3.6 Flash refuse it with HTTP 400 ("Reasoning is mandatory for this endpoint and cannot be disabled") and
 * reason 0 tokens at {@code minimal}, so a model refused once is asked at {@code minimal} for the rest of the run.
 */
public final class OpenRouterReasoning {

    private static final String MANDATORY = "Reasoning is mandatory";

    /** Models refused {@code enabled: false} this run: as many as agents and {@code caption.model} have named. */
    private static final Set<String> REASONING_REQUIRED = ConcurrentHashMap.newKeySet();

    private OpenRouterReasoning() {}

    /** The {@code reasoning} object that asks {@code model} not to reason. */
    public static JsonObject off(String model) {
        var reasoning = new JsonObject();
        if (REASONING_REQUIRED.contains(model)) reasoning.addProperty("effort", "minimal");
        else reasoning.addProperty("enabled", false);
        return reasoning;
    }

    /**
     * Whether a reply refused with {@code status} and {@code body} is {@code model} refusing to stop reasoning. True
     * also remembers it, so {@link #off} asks {@code model} at {@code minimal} from then on.
     */
    public static boolean refusedOff(String model, int status, @Nullable String body) {
        if (status != 400 || body == null || !body.contains(MANDATORY)) return false;
        REASONING_REQUIRED.add(model);
        return true;
    }

    /** {@link #refusedOff(String, int, String)} for a failed call: {@code failure} or one of its causes. */
    public static boolean refusedOff(String model, Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof LlmProvider.LlmException.ClientError refused
                    && refusedOff(model, refused.status(), refused.body())) {
                return true;
            }
        }
        return false;
    }
}
