package tools;

import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionConfigOptionCategory;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionConfigSelect;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The permission mode JClaw starts Claude Code in for a coding run, whatever the operator's own
 * {@code permissions.defaultMode} says (JF-1249): {@value #CLAUDE_MODE}, so JClaw's sandbox around the run
 * ({@link HarnessSandbox}) is its limit (the operator's ruling of 2026-12-18). The runs had inherited the operator's
 * auto mode, whose reviews, measured through Ollama Cloud that day, ran on the session's own model because Claude
 * Sonnet 5 answered 404, cost more input tokens than the work they reviewed, and denied every action once they failed.
 */
public final class HarnessPermissionMode {

    /** The mode Claude Code runs in. */
    public static final String CLAUDE_MODE = "bypassPermissions";

    /** {@link #switchFor}'s answer for a session that takes the mode through {@code session/set_mode}. */
    public static final String SET_MODE = "session/set_mode";

    private static final String HARNESS_CLAUDE = "claude";

    private HarnessPermissionMode() {}

    /** The flags a {@code claude -p} launch of {@code harnessId} (batch, json and rpc modes) takes, then {@code modelArgs}. */
    public static List<String> wrapperArgs(String harnessId, List<String> modelArgs) {
        if (!HARNESS_CLAUDE.equals(harnessId)) return modelArgs;
        var out = new ArrayList<String>(List.of("--permission-mode", CLAUDE_MODE));
        out.addAll(modelArgs);
        return List.copyOf(out);
    }

    /**
     * {@code environment} with {@code IS_SANDBOX=1} on top for a Claude Code JClaw starts as root: Claude Code and
     * claude-agent-acp refuse {@value #CLAUDE_MODE} to a root process not marked sandboxed, and a coding run always
     * starts inside JClaw's sandbox (JF-1241).
     */
    public static Map<String, String> env(String harnessId, Map<String, String> environment, boolean runsAsRoot) {
        if (!HARNESS_CLAUDE.equals(harnessId) || !runsAsRoot) return environment;
        var out = new LinkedHashMap<>(environment);
        out.put("IS_SANDBOX", "1");
        return out;
    }

    /** The mode {@code harnessId}'s ACP session switches to, or null where JClaw leaves the harness's own. */
    public static @Nullable String acpMode(String harnessId) {
        return HARNESS_CLAUDE.equals(harnessId) ? CLAUDE_MODE : null;
    }

    /**
     * Put {@code session} in {@code mode} before the task reaches it, and say how, for the run's transcript. A harness
     * that does not offer the mode, or refuses the switch, fails the run: it would otherwise run in the operator's own
     * default mode.
     *
     * @throws IllegalStateException where the harness does not offer {@code mode} ({@link #switchFor}) or refuses it
     */
    public static String apply(AcpSyncClient client, AcpSchema.NewSessionResponse session, String mode) {
        var via = switchFor(session, mode);
        try {
            if (SET_MODE.equals(via)) {
                client.setSessionMode(new AcpSchema.SetSessionModeRequest(session.sessionId(), mode));
            } else {
                client.setSessionConfigOption(AcpSchema.SetSessionConfigOptionRequest.select(session.sessionId(), via, mode));
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException("the coding harness refused the " + mode + " permission mode: "
                    + e.getMessage(), e);
        }
        return "harness permission mode " + mode + " (" + (SET_MODE.equals(via) ? SET_MODE : "session/set_config_option")
                + ")";
    }

    /**
     * How to put {@code session} in {@code mode}: the id of its mode config option, set with
     * {@code session/set_config_option}, where that option lists the mode, else {@link #SET_MODE} where its mode state
     * does.
     *
     * @throws IllegalStateException naming the modes it does offer, where it offers neither, so a run never starts in a
     *         mode JClaw did not choose: claude-agent-acp leaves {@value #CLAUDE_MODE} out where a setting disables it
     *         ({@code permissions.disableBypassPermissionsMode}) or it runs as root not marked sandboxed
     */
    public static String switchFor(AcpSchema.NewSessionResponse session, String mode) {
        var offered = new ArrayList<String>();
        for (var select : modeOptions(session.configOptions())) {
            for (var o : select.options().allOptions()) {
                if (mode.equals(o.value())) return select.id();
                offered.add(o.value());
            }
        }
        var modes = session.modes();
        if (modes != null && modes.availableModes() != null) {
            for (var m : modes.availableModes()) {
                if (mode.equals(m.id())) return SET_MODE;
                if (!offered.contains(m.id())) offered.add(m.id());
            }
        }
        throw new IllegalStateException(("the coding harness does not offer the %s permission mode JClaw runs it in"
                + " (it offers %s); a setting such as permissions.disableBypassPermissionsMode may disable it")
                .formatted(mode, offered.isEmpty() ? "none" : String.join(", ", offered)));
    }

    /** The session's select options in the {@code mode} category. */
    private static List<SessionConfigSelect> modeOptions(@Nullable List<AcpSchema.SessionConfigOption> options) {
        if (options == null) return List.of();
        var selects = new ArrayList<SessionConfigSelect>();
        for (var option : options) {
            if (option instanceof SessionConfigSelect select
                    && SessionConfigOptionCategory.MODE.equals(select.category())) {
                selects.add(select);
            }
        }
        return selects;
    }
}
