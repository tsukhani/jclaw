package tools;

import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import services.EventLogger;

import java.util.List;
import java.util.Map;

/**
 * Asks Claude Code to send its reasoning as it thinks (JF-1851). Current Claude models leave the text of their reasoning
 * out unless asked, and claude-agent-acp drops the empty pieces, so a run that thought for nine minutes sent JClaw
 * nothing: it looked dead, and the idle limit could stop it while it worked.
 */
final class HarnessThinking {

    /**
     * claude-agent-acp's session option for the flag Claude's own SDK shows summaries with. Its {@code thinking} option
     * would show them too, but turns thinking on for an operator who turned it off.
     */
    private static final Map<String, Object> SHOW_SUMMARIES = Map.of("claudeCode",
            Map.of("options", Map.of("extraArgs", Map.of("thinking-display", "summarized"))));

    private HarnessThinking() {}

    /** Opens {@code harnessId}'s session in {@code cwd}, asking Claude Code for its reasoning. */
    static AcpSchema.NewSessionResponse newSession(AcpSyncClient client, String harnessId, String cwd) {
        var plain = new AcpSchema.NewSessionRequest(cwd, List.of());
        if (!"claude".equals(harnessId)) return client.newSession(plain);
        try {
            return client.newSession(new AcpSchema.NewSessionRequest(cwd, List.of(), List.of(), SHOW_SUMMARIES));
        } catch (RuntimeException e) {
            // Claude Code does not document the flag, and a version without it refuses to start a session.
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL, null, null, "The coding harness opened no session that shows its thinking, so JClaw asks for"
                    + " a plain one: " + e.getMessage());
            return client.newSession(plain);
        }
    }
}
