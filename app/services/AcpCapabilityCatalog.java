package services;

import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Curated catalog of which coding harnesses speak Zed's Agent Client Protocol
 * (ACP), and how. Used by {@link AcpHarnessProbe} to badge each detected
 * harness in Settings → Subagents, and by the subagent runtime
 * to pick the ACP launch command over the stdin/stdout wrapper.
 *
 * <p>The classification is a hand-maintained catalog, NOT derived from
 * {@code HarnessAdapter.capabilities().bidirectional()} — that flag describes a
 * harness's own line protocol (e.g. Pi's JSONL), which is unrelated to ACP and
 * would mislabel. Verified against the installed CLIs: {@code gemini --acp},
 * {@code opencode acp} and {@code agy acp} are native ACP servers; {@code codex app-server} is
 * Codex's near-ACP JSON-RPC (drivable via a shim); Claude Code and Pi need a
 * separate adapter binary ({@code claude-agent-acp} / {@code pi-acp}).
 */
public final class AcpCapabilityCatalog {

    /** Wire values for the per-harness ACP badge. */
    public static final String NATIVE = "native";
    public static final String ADAPTER = "adapter";
    public static final String ADAPTER_MISSING = "adapter-missing";
    public static final String NONE = "none";

    /** How a known harness reaches ACP. {@code acpCommand} is the ACP launch
     *  form (Stage 2). {@code adapterBinary} is a separate CLI to probe on PATH
     *  ({@code null} = ACP rides the harness's own binary, e.g. {@code codex
     *  app-server}). {@code installHint} names how to get a missing adapter.
     *  {@code note} is an optional caveat appended to the tooltip. {@code
     *  transport} is how the runtime speaks ACP to it — {@link #STDIO}
     *  (subprocess) or {@link #WEBSOCKET} (a listening server). */
    private record Cap(String base, String acpCommand, @Nullable String adapterBinary, @Nullable String installHint,
                       @Nullable String note, String transport) {}

    /** ACP transports (how the runtime connects for Stage 2). */
    public static final String STDIO = "stdio";
    public static final String WEBSOCKET = "websocket";

    private static final Map<String, Cap> CATALOG = Map.of(
            // Native ACP, but Google retired it for personal accounts (2025) — the
            // gemini --acp handshake succeeds yet session/new is rejected on the
            // free tier. Keep it native (it implements ACP) but warn.
            "gemini", new Cap(NATIVE, "gemini --acp", null, null,
                    "retired for personal Google accounts — needs a Gemini API key / Vertex auth", STDIO),
            // opencode acp speaks JSON-RPC over stdin/stdout (verified v2.7.0); --standalone
            // is rejected. It takes only --login, so there is no per-launch model flag:
            // the model is the session's `model` select option.
            "opencode", new Cap(NATIVE, "opencode acp", null, null, null, STDIO),
            // agy acp speaks JSON-RPC over stdin/stdout (verified v1.6.5).
            "antigravity", new Cap(NATIVE, "agy acp", null, null, null, STDIO),
            "codex", new Cap(ADAPTER, "codex app-server", null, null, null, STDIO),
            // The maintained adapter (@zed-industries/claude-code-acp is deprecated +
            // has a newSession bug; the renamed package works end-to-end — verified
            // full round-trip via the acp-core SDK).
            "claude", new Cap(ADAPTER, "claude-agent-acp", "claude-agent-acp",
                    "npm i -g @agentclientprotocol/claude-agent-acp", null, STDIO),
            "pi", new Cap(ADAPTER, "pi-acp", "pi-acp", "install the pi-acp adapter", null, STDIO));

    /** The effective ACP support for a harness plus a human-readable tooltip. */
    public record Classification(String support, String detail) {}

    private static final Classification NO_ACP =
            new Classification(NONE, "No ACP — runs via the stdin/stdout wrapper");

    /** {@link #setLaunchCommandForTest}'s commands by harness id, an empty one meaning none. */
    private static final Map<String, String> LAUNCH_COMMANDS_FOR_TEST = new ConcurrentHashMap<>();

    private AcpCapabilityCatalog() {}

    /**
     * Test seam: {@code id}'s installed-probe launch is {@code command}, or none where it is empty, until
     * {@link #clearLaunchCommandsForTest}; the catalog's transport gate still applies. Process-wide, since a coding run
     * starts on a thread of its own, where a scoped binding would not reach; one test class runs at a time in a test JVM.
     */
    public static void setLaunchCommandForTest(String id, String command) {
        LAUNCH_COMMANDS_FOR_TEST.put(id, command);
    }

    /** Test seam: undoes every {@link #setLaunchCommandForTest}. */
    public static void clearLaunchCommandsForTest() {
        LAUNCH_COMMANDS_FOR_TEST.clear();
    }

    /** The ACP launch command for a harness id, or {@code null} if it has none. */
    public static @Nullable String acpCommand(String id) {
        var cap = CATALOG.get(id);
        return cap == null ? null : cap.acpCommand();
    }

    /**
     * The ACP launch command to drive a harness over STDIO on THIS host, or
     * {@code null} when it isn't stdio-ACP-usable: not in the catalog,
     * its transport isn't stdio, or its ACP binary/adapter isn't installed.
     * This is the runtime's Stage-2 gate — a non-null result means "speak real
     * ACP via this command instead of the stdin/stdout wrapper."
     */
    public static @Nullable String stdioAcpLaunchCommand(String id) {
        var cap = CATALOG.get(id);
        if (cap == null || !STDIO.equals(cap.transport())) return null;
        var forTest = LAUNCH_COMMANDS_FOR_TEST.get(id);
        if (forTest != null) return forTest.isEmpty() ? null : forTest;
        var binary = cap.acpCommand().strip().split("\\s+")[0];
        return ExecutableProbeSupport.probeOnPath(binary, "--version", "AcpCapabilityCatalog", "").available()
                ? cap.acpCommand() : null;
    }

    /**
     * Classify a harness's ACP support for the badge. {@code harnessAvailable}
     * is whether the harness's own binary is on PATH — it gates the "codex
     * app-server" style adapter that reuses the harness binary. Separate adapter
     * binaries are probed here; a missing one yields {@link #ADAPTER_MISSING}
     * with an install hint.
     */
    public static Classification classify(String id, boolean harnessAvailable) {
        var cap = CATALOG.get(id);
        if (cap == null) return NO_ACP;
        if (NATIVE.equals(cap.base())) {
            var detail = "Speaks ACP natively — " + cap.acpCommand();
            if (cap.note() != null) detail += " (" + cap.note() + ")";
            return new Classification(NATIVE, detail);
        }
        if (cap.adapterBinary() == null) {
            // ACP rides the harness's own binary (codex app-server).
            return harnessAvailable
                    ? new Classification(ADAPTER, "ACP via " + cap.acpCommand())
                    : NO_ACP;
        }
        var probe = ExecutableProbeSupport.probeOnPath(cap.adapterBinary(), "--version", "AcpCapabilityCatalog", "");
        if (probe.available()) {
            return new Classification(ADAPTER, "ACP via the " + cap.adapterBinary() + " adapter");
        }
        return new Classification(ADAPTER_MISSING,
                "Needs the " + cap.adapterBinary() + " adapter — " + cap.installHint());
    }
}
