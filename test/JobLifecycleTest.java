import agents.ToolRegistry;
import channels.ChannelTransport;
import channels.TelegramChannel;
import jobs.BrowserCleanupJob;
import jobs.EventLogCleanupJob;
import jobs.TelegramCommandsRegistrationJob;
import jobs.TelegramStreamingRecoveryJob;
import jobs.ToolRegistrationJob;
import models.Agent;
import models.Conversation;
import models.EventLog;
import models.TelegramBinding;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import slash.Commands.Command;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * Phase 5 of the backend test audit: cover Play Job {@code doJob()} invocations
 * that had no direct coverage. Each test drives a real job through its lifecycle
 * and asserts the observable effect, rather than mocking anything.
 */
class JobLifecycleTest extends TransactionalUnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        EventLogger.clear();
    }

    // === EventLogCleanupJob ===

    @Test
    void eventLogCleanupDeletesRowsOlderThanCutoff() {
        // Seed two rows: one well past retention, one recent. Run the job
        // and assert only the old one is deleted.
        Tx.run(() -> {
            var oldLog = new EventLog();
            oldLog.level = "INFO";
            oldLog.category = "cleanup-test";
            oldLog.message = "old";
            oldLog.timestamp = Instant.now().minus(60, ChronoUnit.DAYS);
            oldLog.save();

            var recent = new EventLog();
            recent.level = "INFO";
            recent.category = "cleanup-test";
            recent.message = "recent";
            recent.timestamp = Instant.now();
            recent.save();
        });

        new EventLogCleanupJob().doJob();

        // After cleanup (default retention 30 days), only the recent row remains.
        List<EventLog> remaining = Tx.run(() -> EventLog.find(
                "category = ?1", "cleanup-test").fetch());
        assertEquals(1, remaining.size(),
                "exactly one cleanup-test row must remain (the recent one)");
        assertEquals("recent", remaining.getFirst().message,
                "the recent row must be the survivor, not the old one");
    }

    @Test
    void eventLogCleanupIsNoOpWhenAllRowsWithinRetention() {
        Tx.run(() -> {
            var log = new EventLog();
            log.level = "INFO";
            log.category = "fresh-only";
            log.message = "fresh";
            log.timestamp = Instant.now();
            log.save();
        });

        new EventLogCleanupJob().doJob();

        List<EventLog> remaining = Tx.run(() -> EventLog.find(
                "category = ?1", "fresh-only").fetch());
        assertEquals(1, remaining.size(),
                "a fresh row must survive a cleanup pass");
    }

    // === ToolRegistrationJob ===

    @Test
    void toolRegistrationPublishesBaseTools() throws Exception {
        // The always-on tools must land in the registry after registerAll.
        // This is the smoke test for the job's primary contract.
        ToolRegistryFixture.withCanonicalTools(() -> {
            new ToolRegistrationJob().doJob();

            var names = ToolRegistry.listTools().stream()
                    .map(ToolRegistry.Tool::name)
                    .toList();
            assertTrue(names.contains("filesystem"), "filesystem must always be registered");
            assertTrue(names.contains("datetime"), "datetime must always be registered");
            assertTrue(names.contains("task_manager"), "task_manager tool must always be registered");
            assertTrue(names.contains("web_fetch"), "web_fetch must always be registered");
        });
    }

    @Test
    void toolRegistrationIncludesExecAndBrowserUnconditionally() throws Exception {
        // JCLAW-172: shell.enabled and playwright.enabled used to gate these
        // two tools, but the global toggles are gone — per-agent enable lives
        // on the Tools page (AgentToolConfig) only. Both tools must register
        // every time {@link jobs.ToolRegistrationJob#registerAll} runs,
        // regardless of any config-DB state.
        // The config values are set before registerAll runs: the point of the test
        // is that it ignores them.
        ToolRegistryFixture.withCanonicalTools(() -> {
            ConfigService.set("shell.enabled", "false");
            ConfigService.set("playwright.enabled", "false");
            ToolRegistrationJob.registerAll();

            var names = ToolRegistry.listTools().stream()
                    .map(ToolRegistry.Tool::name)
                    .toList();
            assertTrue(names.contains("exec"),
                    "exec must register unconditionally after JCLAW-172");
            assertTrue(names.contains("browser"),
                    "browser must register unconditionally after JCLAW-172");
        });
    }

    // === BrowserCleanupJob ===

    @Test
    void browserCleanupJobRunsWithoutError() {
        // With no open sessions, the cleanup pass must be a no-op that
        // doesn't throw — it runs every 60s and any exception would flood
        // the logs. The substantive cleanup logic is covered by
        // PlaywrightToolTest.idleSessionCleanupDoesNotThrow; this test
        // locks in that the job wiring itself is sound.
        Assertions.assertDoesNotThrow(() -> new BrowserCleanupJob().doJob());
    }

    // ShutdownJob is deliberately not run (JCLAW-1454): doJob() sets EventLogger's process-global
    // shutdown latch, and until something clears it every later class's MCP allowlist revoke
    // is skipped and its events stay out of event_log.

    // === TelegramStreamingRecoveryJob (JCLAW-95) ===

    @Test
    void streamingRecoveryIsNoOpWithNoOrphans() {
        // Empty DB — nothing to recover. Must not throw; must not log any
        // "recovery: N orphaned..." line.
        Assertions.assertDoesNotThrow(() -> new TelegramStreamingRecoveryJob().doJob());
    }

    @Test
    void streamingRecoveryClearsCheckpointEvenWithoutEnabledBinding() {
        // When a conversation has a dangling checkpoint but no TelegramBinding
        // exists for the agent (e.g. binding was deleted between crash and
        // recovery), the job must still clear the checkpoint columns.
        // Otherwise the next boot re-tries an un-editable placeholder forever.
        var agent = AgentService.create(
                "recovery-agent", "openrouter", "gpt-4.1");
        var convId = Tx.run(() -> {
            var conv = ConversationService.create(
                    agent, "telegram", "999999");
            conv.activeStreamMessageId = 42;
            conv.activeStreamChatId = "999999";
            conv.save();
            return conv.id;
        });

        TelegramStreamingRecoveryJob.recoverAll();

        var after = Tx.run(() ->
                (Conversation) Conversation.findById(convId));
        assertNull(after.activeStreamMessageId,
                "checkpoint columns must be cleared even when no binding exists");
        assertNull(after.activeStreamChatId);
    }

    @Test
    void streamingRecoveryEditsPlaceholderWhenBindingIsEnabled() throws Exception {
        // JCLAW-96 Gap 2: the interesting path — checkpoint + enabled binding
        // — was never wire-verified. This test stands up a MockTelegramServer,
        // routes TelegramChannel at it, seeds a Conversation with a checkpoint
        // and an enabled TelegramBinding, then asserts the recovery pass
        // issues exactly one editMessageText with INTERRUPT_NOTE and clears
        // the checkpoint columns.
        final String botToken = "recovery-bot-token";
        try (MockTelegramServer mockServer = new MockTelegramServer()) {
            mockServer.start();
            TelegramChannel.installForTest(botToken, mockServer.telegramUrl());

            var agent = AgentService.create(
                    "recovery-binding-agent", "openrouter", "gpt-4.1");
            var convId = Tx.run(() -> {
                var conv = ConversationService.create(
                        agent, "telegram", "777");
                conv.activeStreamMessageId = 999;
                conv.activeStreamChatId = "777";
                conv.save();
                var binding = new TelegramBinding();
                binding.agent = agent;
                binding.botToken = botToken;
                binding.telegramUserId = "777";
                binding.transport = ChannelTransport.POLLING;
                binding.enabled = true;
                binding.save();
                return conv.id;
            });

            TelegramStreamingRecoveryJob.recoverAll();

            assertEquals(1, mockServer.countRequests("editMessageText"),
                    "exactly one editMessageText should have landed for the orphan");
            var editRequests = mockServer.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("editMessageText"))
                    .toList();
            assertFalse(editRequests.isEmpty(), "expected at least one editMessageText");
            var body = editRequests.getFirst().body();
            assertTrue(body.contains("interrupted"),
                    "body should contain INTERRUPT_NOTE (\"...interrupted...\"); got: " + body);
            assertTrue(body.contains("\"message_id\":999"),
                    "body should target the seeded messageId; got: " + body);

            var after = Tx.run(() ->
                    (Conversation) Conversation.findById(convId));
            assertNull(after.activeStreamMessageId,
                    "checkpoint columns must be cleared after successful recovery");
            assertNull(after.activeStreamChatId);
        } finally {
            TelegramChannel.clearForTest(botToken);
        }
    }

    @Test
    void streamingRecoveryLeavesOutABindingWhoseBotTokenDidNotDecrypt() {
        // JCLAW-1455: such a token reads as null, which toMap refuses, and this job throwing aborts the boot.
        var unreadable = new TelegramBinding();
        unreadable.agent = new Agent();
        unreadable.agent.id = 1L;
        var readable = new TelegramBinding();
        readable.agent = new Agent();
        readable.agent.id = 2L;
        readable.botToken = "fake-recovery-token";

        assertEquals(Map.of(2L, "fake-recovery-token"),
                TelegramStreamingRecoveryJob.tokensByAgentId(List.of(unreadable, readable)));
    }

    @Test
    void streamingRecoverySkipsConversationsWithoutCheckpoint() {
        // Conversations without a checkpoint (the normal case) must not be
        // touched by the recovery pass — it's selected explicitly by the
        // activeStreamMessageId IS NOT NULL query.
        var agent = AgentService.create(
                "no-checkpoint-agent", "openrouter", "gpt-4.1");
        var convId = Tx.run(() -> {
            var conv = ConversationService.create(
                    agent, "web", "admin");
            return conv.id;
        });

        TelegramStreamingRecoveryJob.recoverAll();

        var after = Tx.run(() ->
                (Conversation) Conversation.findById(convId));
        assertNull(after.activeStreamMessageId);
        assertNull(after.activeStreamChatId);
    }

    // === TelegramCommandsRegistrationJob (JCLAW-99) ===

    @Test
    void commandsRegistrationIsNoOpWithNoBindings() {
        // No bindings in DB → job must run cleanly without throwing or
        // attempting any network calls. Mirrors TelegramStreamingRecoveryJob's
        // empty-DB defensive posture.
        Assertions.assertDoesNotThrow(() -> new TelegramCommandsRegistrationJob().doJob());
    }

    @Test
    void commandsRegistrationMappingCoversEveryRegisteredCommand() {
        // The BotCommand list derived from slash.Commands.Command must
        // have one entry per enum value, with the leading "/" stripped
        // from each name and the description populated. This is the
        // guarantee callers need — adding a new command via the enum
        // automatically makes it show up in Telegram autocomplete on
        // the next restart, no separate registration to update.
        var botCommands = TelegramCommandsRegistrationJob.toBotCommands();
        assertEquals(Command.values().length, botCommands.size(),
                "one BotCommand per enum value");

        for (var cmd : Command.values()) {
            var match = botCommands.stream()
                    .filter(bc -> bc.getCommand().equals(cmd.bareName()))
                    .findFirst();
            assertTrue(match.isPresent(),
                    "missing BotCommand for enum " + cmd.name());
            assertEquals(cmd.shortDescription, match.orElseThrow().getDescription());
            // Telegram's BotCommand.command field must NOT include the
            // leading slash — the client adds it at display time. Bugs
            // here would produce broken "//new" entries in autocomplete.
            assertFalse(match.orElseThrow().getCommand().startsWith("/"),
                    "BotCommand.command must be bare, without leading /");
        }
    }
}
