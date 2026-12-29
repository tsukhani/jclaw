package tools;

import org.jspecify.annotations.Nullable;
import services.AcpCapabilityCatalog;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What a {@code runtime="acp"} spawn launches under the current Settings: the configured
 * {@code subagent.acp.command} plus the permission mode and the {@code subagent.acp.model*} override.
 * Read-only — the Coding panel renders it beside the editable command.
 *
 * <p>The override is deliberately not written back into {@code subagent.acp.command}:
 * {@link HarnessModelBinding} appends the flags per launch path, so a stored copy would be
 * passed twice, and codex's form is an inline TOML block whose quoted strings would not
 * survive the whitespace split in {@link SubagentAcpRunner#resolveAcpCommand()}.
 *
 * @param command    the configured base command, blank when ACP is disabled
 * @param harness    the resolved {@code subagent.acp.harness} adapter id
 * @param effective  the argv a spawn actually launches, or blank when ACP is disabled
 * @param env        names of the environment variables the override and a root launch add, never values
 * @param rejection  why this harness cannot take the override, or {@code null} when it can
 * @param acpAdapter whether real ACP over stdio replaces {@code command} at launch
 * @param permissionMode the permission mode JClaw starts the harness in ({@link HarnessPermissionMode}), whatever the
 *                   harness's own settings say, or {@code null} where it leaves the harness's own: a flag in
 *                   {@code effective} on a {@code claude -p} launch, a switch of the session over ACP
 */
public record AcpCommandPreview(String command, String harness, String effective,
                                List<String> env, @Nullable String rejection, boolean acpAdapter,
                                @Nullable String permissionMode) {

    public static AcpCommandPreview current() {
        var base = SubagentAcpRunner.resolveAcpCommand();
        var harnessId = SubagentAcpRunner.resolveHarnessId();
        // An unset command refuses every acp spawn (SubagentAcpRunner.acpRuntimeError), so
        // there is no launch to probe the adapter for.
        var acpLaunch = base.isEmpty() ? null : AcpCapabilityCatalog.stdioAcpLaunchCommand(harnessId);
        return of(harnessId, base, SubagentAcpRunner.settingsModel(), acpLaunch);
    }

    /**
     * The preview for one resolved configuration. Split from {@link #current()} so the
     * composition is testable without a host whose PATH decides {@code acpLaunch}.
     *
     * @param acpLaunch the harness's stdio ACP command when one is installed — it replaces
     *                  {@code base} at launch ({@link SubagentAcpRunner#runAcpSdk}) — else {@code null}
     */
    public static AcpCommandPreview of(String harnessId, List<String> base, @Nullable HarnessModel model,
                                       @Nullable String acpLaunch) {
        return of(harnessId, base, model, acpLaunch, HarnessSandbox.runsAsRoot());
    }

    /** {@link #of(String, List, HarnessModel, String)} for a JClaw that runs as root, or not. */
    public static AcpCommandPreview of(String harnessId, List<String> base, @Nullable HarnessModel model,
                                       @Nullable String acpLaunch, boolean runsAsRoot) {
        var command = String.join(" ", base);
        var launch = acpLaunch == null ? base : List.of(acpLaunch.strip().split("\\s+"));
        var mode = base.isEmpty() ? null : HarnessPermissionMode.acpMode(harnessId);
        var modeArgs = mode == null || acpLaunch != null ? List.<String>of()
                : HarnessPermissionMode.wrapperArgs(harnessId, List.of());
        var rootEnv = base.isEmpty() ? List.<String>of()
                : List.copyOf(HarnessPermissionMode.env(harnessId, Map.of(), runsAsRoot).keySet());
        var rejection = model == null ? null : HarnessModelBinding.rejection(harnessId, model, acpLaunch != null);
        var argv = new ArrayList<>(launch);
        argv.addAll(modeArgs);
        var env = new ArrayList<String>();
        if (model != null && rejection == null) {
            argv.addAll(acpLaunch == null ? HarnessModelBinding.wrapperArgs(harnessId, model)
                    : HarnessModelBinding.acpArgs(harnessId, model));
            env.addAll(HarnessModelBinding.env(harnessId, model).keySet());
        }
        env.addAll(rootEnv);
        return new AcpCommandPreview(command, harnessId, String.join(" ", argv), List.copyOf(env), rejection,
                acpLaunch != null, mode);
    }
}
