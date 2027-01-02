package tools;

import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionConfigOptionCategory;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionConfigSelect;
import org.jspecify.annotations.Nullable;
import services.ConfigService;

import java.util.List;
import java.util.Locale;

/**
 * How hard the coding agent's model thinks in one run (JF-1852). A run keeps the coding agent's own level unless its spawn
 * names one: a level, or {@value #APP} for the one the operator set for app builds. Medium is the default there: the same
 * app took 26 minutes at the operator's own {@code xhigh} and 12 at medium, with the same correct rules.
 *
 * <p>A level is a wish, not a limit: a harness that does not take it runs the task at its own, and the transcript says so.
 */
public final class HarnessEffort {

    /** The level each app build runs at; unset means {@value #APP_DEFAULT}, {@value #OWN} the coding agent's own. */
    public static final String APP_KEY = "subagent.acp.appEffort";

    /** The spawn's word for the level {@link #APP_KEY} holds. */
    public static final String APP = "app";
    public static final String APP_DEFAULT = "medium";
    /** {@link #APP_KEY}'s word for leaving the coding agent's own level. */
    public static final String OWN = "harness";

    private static final List<String> LEVELS = List.of("low", APP_DEFAULT, "high", "xhigh", "max");
    private static final String LEVELS_SAID = "low, medium, high, xhigh, max";

    private HarnessEffort() {}

    /** Why a spawn's {@code effort} cannot be taken, or null when it can. */
    static @Nullable String argRejection(@Nullable String effort) {
        var e = normalized(effort);
        return e.isEmpty() || e.equals(APP) || LEVELS.contains(e) ? null
                : "'effort' must be " + LEVELS_SAID + " or app, the level set for app builds.";
    }

    /** The refusal for a write of {@code value} to {@link #APP_KEY}, or null when it is blank, a level or {@value #OWN}. */
    public static @Nullable String rejectionFor(@Nullable String value) {
        var v = normalized(value);
        return v.isEmpty() || v.equals(OWN) || LEVELS.contains(v) ? null
                : APP_KEY + " must be " + LEVELS_SAID + ", or harness for the coding agent's own level; blank means "
                        + APP_DEFAULT + ".";
    }

    /** The level a spawn's {@code effort} asks for, or null to leave the coding agent's own. */
    static @Nullable String resolve(@Nullable String effort) {
        var e = normalized(effort);
        if (e.equals(APP)) {
            var set = normalized(ConfigService.get(APP_KEY));
            if (set.equals(OWN)) return null;
            return LEVELS.contains(set) ? set : APP_DEFAULT;
        }
        return LEVELS.contains(e) ? e : null;
    }

    private static String normalized(@Nullable String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    /** The launch arguments that give {@code harnessId} its level; none for one that takes it from its ACP session, or not at all. */
    static List<String> launchArgs(String harnessId, @Nullable String level, boolean overAcp) {
        if (level == null) return List.of();
        return switch (harnessId) {
            case "claude" -> overAcp ? List.of() : List.of("--effort", level);
            case "codex" -> List.of("-c", "model_reasoning_effort=\"" + level + "\"");
            default -> List.of();
        };
    }

    /** The transcript's line for a level the launch arguments {@code args} carry, or that a launch without ACP cannot. */
    static String describeLaunch(String harnessId, String level, List<String> args) {
        return args.isEmpty() ? "harness " + harnessId + " takes no effort level from JClaw; it keeps its own, not " + level
                : "harness effort " + level + " (" + String.join(" ", args) + ")";
    }

    /** Sets {@code session} to {@code level} where it offers that, and says what came of it, for the run's transcript. */
    static String apply(AcpSyncClient client, AcpSchema.NewSessionResponse session, String level) {
        var option = optionFor(session.configOptions(), level);
        if (option == null) return "harness does not offer effort " + level + "; it keeps its own";
        try {
            client.setSessionConfigOption(AcpSchema.SetSessionConfigOptionRequest.select(session.sessionId(), option, level));
        } catch (RuntimeException e) {
            return "harness refused effort " + level + " and keeps its own: " + e.getMessage();
        }
        return "harness effort " + level + " (session/set_config_option)";
    }

    /** The id of the select option in ACP's {@code thought_level} category that lists {@code level}, or null. */
    private static @Nullable String optionFor(@Nullable List<AcpSchema.SessionConfigOption> options, String level) {
        if (options == null) return null;
        return options.stream().filter(SessionConfigSelect.class::isInstance).map(SessionConfigSelect.class::cast)
                .filter(select -> SessionConfigOptionCategory.THOUGHT_LEVEL.equals(select.category()))
                .filter(select -> select.options().allOptions().stream().anyMatch(o -> level.equals(o.value())))
                .map(SessionConfigSelect::id).findFirst().orElse(null);
    }
}
