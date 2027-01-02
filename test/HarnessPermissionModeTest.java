import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionConfigSelect;
import com.agentclientprotocol.sdk.spec.AcpSchema.SessionConfigSelectOption;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import tools.HarnessPermissionMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1249: JClaw starts Claude Code in bypassPermissions for every coding run, on the {@code claude -p} launches by
 * flag and on an ACP session by switching it before the task reaches it, and never lets a run start in another mode.
 */
class HarnessPermissionModeTest extends UnitTest {

    private static final String REFUSAL = "the coding harness does not offer the bypassPermissions permission mode"
            + " JClaw runs it in (it offers %s); a setting such as permissions.disableBypassPermissionsMode may disable it";

    private Path dir;

    @BeforeEach
    void setUp() throws IOException {
        dir = Files.createTempDirectory("jf1249-");
    }

    @AfterEach
    void tearDown() throws IOException {
        try (var files = Files.walk(dir)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    // ==================== the claude -p launches ====================

    @Test
    void aClaudeLaunchTakesBypassAheadOfItsModelFlagsAndAnotherHarnesssTakesNothing() {
        assertEquals(List.of("--permission-mode", "bypassPermissions", "--model", "glm-5.4"),
                HarnessPermissionMode.wrapperArgs("claude", List.of("--model", "glm-5.4")));
        assertEquals(List.of("--permission-mode", "bypassPermissions"), HarnessPermissionMode.wrapperArgs("claude", List.of()));
        assertEquals(List.of("-m", "gpt-5"), HarnessPermissionMode.wrapperArgs("codex", List.of("-m", "gpt-5")));
        assertEquals(List.of(), HarnessPermissionMode.wrapperArgs("generic", List.of()));
    }

    @Test
    void onlyAClaudeHarnessJclawStartsAsRootIsMarkedSandboxed() {
        var env = new LinkedHashMap<String, String>();
        env.put("ANTHROPIC_MODEL", "glm-5.4");
        assertEquals(Map.of("ANTHROPIC_MODEL", "glm-5.4", "IS_SANDBOX", "1"), HarnessPermissionMode.env("claude", env, true));
        assertEquals(Map.of("ANTHROPIC_MODEL", "glm-5.4"), HarnessPermissionMode.env("claude", env, false));
        assertEquals(Map.of("ANTHROPIC_MODEL", "glm-5.4"), HarnessPermissionMode.env("codex", env, true));
        assertEquals(Map.of("ANTHROPIC_MODEL", "glm-5.4"), env, "the caller's map is left as it was");
    }

    @Test
    void onlyTheClaudeHarnesssAcpSessionIsSwitched() {
        assertEquals("bypassPermissions", HarnessPermissionMode.acpMode("claude"));
        for (var other : List.of("codex", "gemini", "pi", "opencode", "generic")) {
            assertNull(HarnessPermissionMode.acpMode(other), other);
        }
    }

    // ==================== which switch an ACP session takes ====================

    @Test
    void aSessionListingTheModeInItsModeOptionIsSwitchedThroughThatOption() {
        var session = new AcpSchema.NewSessionResponse("s1", modeState("default", "bypassPermissions"),
                List.of(modelOption("glm-5.4"), modeOption("mode", "default", "acceptEdits", "auto", "bypassPermissions")));
        assertEquals("mode", HarnessPermissionMode.switchFor(session, "bypassPermissions"));
    }

    @Test
    void aSessionListingTheModeOnlyInItsModeStateIsSwitchedWithSetMode() {
        var session = new AcpSchema.NewSessionResponse("s1", modeState("default", "bypassPermissions"), null);
        assertEquals(HarnessPermissionMode.SET_MODE, HarnessPermissionMode.switchFor(session, "bypassPermissions"));
    }

    @Test
    void aSessionNotOfferingTheModeIsRefusedNamingWhatItOffers() {
        var clamped = new AcpSchema.NewSessionResponse("s1", modeState("default", "acceptEdits", "plan", "dontAsk"),
                List.of(modeOption("mode", "default", "acceptEdits", "plan")));
        var thrown = assertThrows(IllegalStateException.class,
                () -> HarnessPermissionMode.switchFor(clamped, "bypassPermissions"));
        assertEquals(REFUSAL.formatted("default, acceptEdits, plan, dontAsk"), thrown.getMessage());

        var bare = new AcpSchema.NewSessionResponse("s1", null, null);
        assertEquals(REFUSAL.formatted("none"), assertThrows(IllegalStateException.class,
                () -> HarnessPermissionMode.switchFor(bare, "bypassPermissions")).getMessage());
    }

    @Test
    void everyModeOptionIsSearchedAndARefusalListsTheirValuesInOrder() {
        var session = new AcpSchema.NewSessionResponse("s1", null, List.of(modeOption("mode", "plan", "default"),
                modelOption("glm-5.4"), modeOption("mode-2", "auto", "bypassPermissions")));
        assertEquals("mode-2", HarnessPermissionMode.switchFor(session, "bypassPermissions"));
        assertEquals(REFUSAL.replace("bypassPermissions permission", "dontAsk permission")
                .formatted("plan, default, auto, bypassPermissions"), assertThrows(IllegalStateException.class,
                () -> HarnessPermissionMode.switchFor(session, "dontAsk")).getMessage());
    }

    @Test
    void aValueInAnOptionOfAnotherCategoryIsNotTheMode() {
        var session = new AcpSchema.NewSessionResponse("s1", null, List.of(modelOption("bypassPermissions")));
        assertEquals(REFUSAL.formatted("none"), assertThrows(IllegalStateException.class,
                () -> HarnessPermissionMode.switchFor(session, "bypassPermissions")).getMessage());
    }

    // ==================== a real ACP session, against a stand-in agent ====================

    @Test
    void anAcpSessionIsInBypassModeBeforeTheTaskReachesIt() throws Exception {
        var run = runAgainstStandIn("config-option");
        assertEquals("harness permission mode bypassPermissions (session/set_config_option)", run.note());
        assertEquals("mode=bypassPermissions", run.reply(), "the agent's mode when the task reached it");
        assertEquals(List.of("initialize", "session/new", "session/set_config_option mode=bypassPermissions",
                "session/prompt"), run.calls());
    }

    @Test
    void anAcpSessionWithOnlyAModeStateIsSwitchedWithSetMode() throws Exception {
        var run = runAgainstStandIn("modes-only");
        assertEquals("harness permission mode bypassPermissions (session/set_mode)", run.note());
        assertEquals("mode=bypassPermissions", run.reply());
        assertEquals(List.of("initialize", "session/new", "session/set_mode bypassPermissions", "session/prompt"),
                run.calls());
    }

    @Test
    void anAcpSessionNotOfferingBypassGetsNoTask() throws Exception {
        var run = runAgainstStandIn("no-bypass");
        assertEquals(REFUSAL.formatted("default, acceptEdits, plan"), run.note());
        assertEquals("", run.reply());
        assertEquals(List.of("initialize", "session/new"), run.calls(), "no switch tried and no task sent");
    }

    @Test
    void anAcpSessionRefusingTheSwitchGetsNoTask() throws Exception {
        var run = runAgainstStandIn("refuse");
        assertEquals("the coding harness refused the bypassPermissions permission mode: bypass disabled by policy",
                run.note());
        assertEquals("", run.reply());
        assertEquals(List.of("initialize", "session/new", "session/set_config_option mode=bypassPermissions"), run.calls());
    }

    // ==================== fixtures ====================

    private record Run(String note, String reply, List<String> calls) {}

    /**
     * Opens a session with a stand-in ACP agent, puts it in bypassPermissions as a coding run does, and sends a task
     * only once the switch succeeded. {@code note} is the switch's transcript line, or the refusal's message.
     */
    private Run runAgainstStandIn(String variant) throws Exception {
        assumeTrue(nodeAvailable(), "node is not on PATH");
        var agent = Files.writeString(dir.resolve("agent.mjs"), STAND_IN);
        var log = dir.resolve("calls.log");
        var transport = new StdioAcpClientTransport(AgentParameters.builder("node")
                .args(agent.toString(), log.toString(), variant).build());
        var reply = new StringBuilder();
        String note;
        try (var client = AcpClient.sync(transport).clientCapabilities(new AcpSchema.ClientCapabilities())
                .sessionUpdateHandler(n -> {
                    if (n.update() instanceof AcpSchema.AgentMessageChunk c && c.content() instanceof AcpSchema.TextContent t) {
                        synchronized (reply) {
                            reply.append(t.text());
                        }
                    }
                })
                .build()) {
            client.initialize();
            var session = client.newSession(new AcpSchema.NewSessionRequest(dir.toString(), List.of()));
            try {
                note = HarnessPermissionMode.apply(client, session, HarnessPermissionMode.CLAUDE_MODE);
            } catch (IllegalStateException e) {
                note = e.getMessage();
                return new Run(note, "", calls(log));
            }
            client.prompt(new AcpSchema.PromptRequest(session.sessionId(), List.of(new AcpSchema.TextContent("go"))));
        }
        synchronized (reply) {
            return new Run(note, reply.toString(), calls(log));
        }
    }

    private static List<String> calls(Path log) throws IOException {
        return Files.exists(log) ? new ArrayList<>(Files.readAllLines(log)) : List.of();
    }

    static boolean nodeAvailable() {
        try {
            var p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(Duration.ofSeconds(10)) && p.exitValue() == 0;
        } catch (IOException _) {
            return false;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static AcpSchema.SessionModeState modeState(String current, String... ids) {
        return new AcpSchema.SessionModeState(current,
                Arrays.stream(ids).map(id -> new AcpSchema.SessionMode(id, id, null)).toList());
    }

    private static SessionConfigSelect modeOption(String id, String... values) {
        var options = Arrays.stream(values).map(v -> new SessionConfigSelectOption(v, v)).toList();
        return SessionConfigSelect.builder().id(id).name("Mode").category(AcpSchema.SessionConfigOptionCategory.MODE)
                .currentValue(values[0]).options(options).build();
    }

    private static SessionConfigSelect modelOption(String value) {
        return SessionConfigSelect.builder().id("model").name("Model").category(AcpSchema.SessionConfigOptionCategory.MODEL)
                .currentValue(value).options(List.of(new SessionConfigSelectOption(value, value))).build();
    }

    /**
     * An ACP agent over stdio that starts in auto mode, offers the modes its variant names, records each call it is
     * sent, and answers a prompt with the mode it is in. {@code refuse} answers the mode switch with an error, and
     * {@code two-providers} offers one model from two providers. {@code thinks} and {@code silent} take 4 s to answer, and
     * {@code thinks} sends a piece of its thinking every 100 ms of them if the session asked for it. {@code old-claude}
     * opens no session that asks. {@code effort} also offers the levels of an effort option, and
     * {@code effort-refused} refuses them.
     */
    static final String STAND_IN = """
            import { appendFileSync } from 'node:fs'
            import readline from 'node:readline'
            const [log, variant] = process.argv.slice(2)
            let mode = 'auto'
            let shows = false
            let model = 'openai/gpt-5.2'
            let effort = 'xhigh'
            const offered = variant === 'no-bypass' ? ['default', 'acceptEdits', 'plan']
              : ['default', 'acceptEdits', 'auto', 'bypassPermissions']
            const models = ['openai/gpt-5.2', ...(variant === 'two-providers' ? ['opencode/claude-haiku-4-5'] : []),
              'anthropic/claude-haiku-4-5']
            const send = m => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', ...m }) + '\\n')
            const options = () => variant === 'modes-only' ? undefined : [
              { id: 'mode', name: 'Mode', category: 'mode', type: 'select', currentValue: mode,
                options: offered.map(v => ({ value: v, name: v })) },
              { id: 'model', name: 'Model', category: 'model', type: 'select', currentValue: model,
                options: models.map(v => ({ value: v, name: v })) },
              ...(variant.startsWith('effort') ? [{ id: 'effort', name: 'Effort', category: 'thought_level', type: 'select',
                currentValue: effort, options: ['low', 'medium', 'high', 'xhigh'].map(v => ({ value: v, name: v })) }] : [])]
            const record = s => appendFileSync(log, s + '\\n')
            const think = async () => {
              for (let i = 0; i < 40; i++) {
                await new Promise(r => setTimeout(r, 100))
                if (shows && variant === 'thinks') send({ method: 'session/update', params: { sessionId: 's1',
                  update: { sessionUpdate: 'agent_thought_chunk', content: { type: 'text', text: 'idea ' + i + '. ' } } } })
              }
            }
            readline.createInterface({ input: process.stdin }).on('line', async line => {
              const msg = JSON.parse(line)
              if (!msg.method) return
              const p = msg.params || {}
              switch (msg.method) {
                case 'initialize':
                  record('initialize')
                  return send({ id: msg.id, result: { protocolVersion: 1, agentCapabilities: {}, authMethods: [] } })
                case 'session/new':
                  shows = p._meta?.claudeCode?.options?.extraArgs?.['thinking-display'] === 'summarized'
                  record('session/new' + (p._meta ? (shows ? ' showing thinking' : ' with other options') : ''))
                  if (variant === 'old-claude' && shows) {
                    return send({ id: msg.id, error: { code: -32603, message: "unknown option '--thinking-display'" } })
                  }
                  return send({ id: msg.id, result: { sessionId: 's1',
                    modes: { currentModeId: mode, availableModes: offered.map(id => ({ id, name: id })) },
                    ...(options() ? { configOptions: options() } : {}) } })
                case 'session/set_config_option':
                  record(`session/set_config_option ${p.configId}=${p.value}`)
                  if (variant === 'refuse') return send({ id: msg.id, error: { code: -32603, message: 'bypass disabled by policy' } })
                  if (variant === 'effort-refused' && p.configId === 'effort') {
                    return send({ id: msg.id, error: { code: -32603, message: 'not for this model' } })
                  }
                  if (p.configId === 'model') model = p.value
                  else if (p.configId === 'effort') effort = p.value
                  else mode = p.value
                  return send({ id: msg.id, result: { configOptions: options() } })
                case 'session/set_mode':
                  record(`session/set_mode ${p.modeId}`)
                  mode = p.modeId
                  return send({ id: msg.id, result: {} })
                case 'session/prompt':
                  record('session/prompt')
                  if (variant === 'thinks' || variant === 'silent') await think()
                  send({ method: 'session/update', params: { sessionId: 's1',
                    update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: 'mode=' + mode } } } })
                  return send({ id: msg.id, result: { stopReason: 'end_turn' } })
                default:
                  if (msg.id !== undefined) send({ id: msg.id, error: { code: -32601, message: 'no ' + msg.method } })
              }
            })
            """;
}
