import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.EventLogger;
import services.RestartService;
import services.SystemEvents;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Covers what a restart WOULD run. The spawn itself is never exercised — this
 * test JVM is the one it would reboot — so {@code spawnerForTest} intercepts
 * the handoff and the assertions land on the composed command.
 */
class RestartServiceTest extends UnitTest {

    private static final Instant HANDED_OFF = Instant.parse("2026-11-12T12:00:00Z");
    private static final Duration HOLD = Duration.ofMinutes(2);

    @AfterEach
    void clearSeam() throws IOException {
        RestartService.spawnerForTest = null;
        RestartService.resetHandOffForTest();
        deleteRecursively(SystemEvents.file());
    }

    @Test
    void aFailedLaunchLeavesNoEvent() {
        RestartService.spawnerForTest = plan -> {
            throw new IllegalStateException("the helper did not start");
        };

        assertThrows(IllegalStateException.class, () -> RestartService.requestRestart("main", 42L));

        assertEquals(List.of(), SystemEvents.allForTest(),
                "JClaw stays up, so no later boot tells anyone about a restart that never ran");
    }

    @Test
    void aRestartRefusedInsideAnotherAskersHoldKeepsThatAskersEvent() throws Exception {
        RestartService.spawnerForTest = plan -> { };
        at(HANDED_OFF, () -> RestartService.requestRestart("main", 7L));

        assertThrows(IllegalStateException.class,
                () -> at(HANDED_OFF.plusSeconds(1), () -> RestartService.requestRestart("main", 42L)));

        assertEquals(List.of(recorded(SystemEvents.Kind.RESTART, "main", 7L, null)), described(SystemEvents.allForTest()));
    }

    @Test
    void anEventThatCannotBeWrittenDoesNotStopTheRestart() throws Exception {
        // A directory where the file goes, with a file in it, so it can be neither read nor replaced.
        Files.createDirectories(SystemEvents.file());
        Files.writeString(SystemEvents.file().resolve("blocker"), "x");
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        var events = EventLogger.captureForTest(() -> {
            try {
                RestartService.requestRestart("main", 42L);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(1, captured.size(), "the restart goes ahead");
        assertEquals(List.of("WARN The restart could not be recorded, so nobody will be told JClaw is back",
                        "WARN Restarting at the request of agent main — handing off to jclaw.sh"),
                events.stream().filter(e -> "restart".equals(e.category()) && "WARN".equals(e.level()))
                        .map(e -> e.level() + " " + e.message()).toList());
    }

    @Test
    void aRestartAskedForFromAConversationRecordsWhoAskedWhereAndWhen() throws Exception {
        RestartService.spawnerForTest = plan -> { };

        at(HANDED_OFF, () -> RestartService.requestRestart("main", 42L));

        assertEquals(List.of(recorded(SystemEvents.Kind.RESTART, "main", 42L, null)), described(SystemEvents.allForTest()));
    }

    @Test
    void theOperatorsRestartRecordsNoAgentAndNoConversation() throws Exception {
        RestartService.spawnerForTest = plan -> { };

        at(HANDED_OFF, () -> RestartService.requestRestart(null, null));

        assertEquals(List.of(recorded(SystemEvents.Kind.RESTART, null, null, null)), described(SystemEvents.allForTest()));
    }

    @Test
    void eachMaintenanceHandOffRecordsItsKindAndARestoreItsBackup() throws Exception {
        RestartService.spawnerForTest = plan -> { };

        at(HANDED_OFF, () -> RestartService.requestMaintenance("restore", List.of("jclaw-20261112T115900Z.zip", "--yes")));
        RestartService.resetHandOffForTest();
        at(HANDED_OFF, () -> RestartService.requestMaintenance("repair", List.of("--yes")));
        RestartService.resetHandOffForTest();
        at(HANDED_OFF, () -> RestartService.requestMaintenance("compact", List.of("--yes")));

        assertEquals(List.of(recorded(SystemEvents.Kind.RESTORE, null, null, "jclaw-20261112T115900Z.zip"),
                        recorded(SystemEvents.Kind.REPAIR, null, null, null),
                        recorded(SystemEvents.Kind.COMPACT, null, null, null)),
                described(SystemEvents.allForTest()));
    }

    @Test
    void aSubcommandWithNoEventRecordsNone() throws Exception {
        RestartService.spawnerForTest = plan -> { };

        RestartService.requestMaintenance("jf351-no-such-subcommand", List.of());

        assertEquals(List.of(), SystemEvents.allForTest());
    }

    @Test
    void aRefusedHandOffRecordsNothing() throws Exception {
        RestartService.spawnerForTest = plan -> { };
        at(HANDED_OFF, () -> RestartService.requestRestart(null, null));

        assertThrows(IllegalStateException.class,
                () -> at(HANDED_OFF.plusSeconds(1), () -> RestartService.requestRestart("main", 42L)));

        assertEquals(List.of(recorded(SystemEvents.Kind.RESTART, null, null, null)), described(SystemEvents.allForTest()),
                "the restart under way was the operator's");
    }

    @Test
    void aHandOffThatForgetsTheStubInTestModeIsRefused() {
        // A subcommand jclaw.sh does not have: were the guard gone, the helper would only print its usage.
        var refused = assertThrows(IllegalStateException.class,
                () -> RestartService.requestMaintenance("jf350-no-such-subcommand", List.of()));

        assertEquals("Refusing to spawn the restart helper in test mode without spawnerForTest", refused.getMessage());
    }

    @Test
    void aSecondHandOffInsideTheHoldIsRefusedAndSpawnsNothing() throws Exception {
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        at(HANDED_OFF, () -> RestartService.requestRestart(null, null));
        var refused = assertThrows(IllegalStateException.class,
                () -> at(HANDED_OFF.plus(HOLD).minusSeconds(1), () -> RestartService.requestRestart("main", null)));

        assertEquals("A restart is already under way: JClaw is about to stop.", refused.getMessage());
        assertEquals(1, captured.size());
    }

    @Test
    void aHandOffOnceTheHoldHasPassedGoesAhead() throws Exception {
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        at(HANDED_OFF, () -> RestartService.requestRestart(null, null));
        at(HANDED_OFF.plus(HOLD), () -> RestartService.requestRestart(null, null));

        assertEquals(2, captured.size(), "a helper that died before stopping JClaw no longer blocks the next restart");
    }

    @Test
    void aRefusedHandOffLeavesNoHoldBehind() throws Exception {
        assertThrows(IllegalStateException.class,
                () -> RestartService.requestMaintenance("jf350-no-such-subcommand", List.of()));
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        RestartService.requestRestart(null, null);

        assertEquals(1, captured.size());
    }

    @Test
    void theRestartsLastLogLineNamesWhoAskedForIt() {
        RestartService.spawnerForTest = plan -> { };

        var events = EventLogger.captureForTest(() -> {
            try {
                RestartService.requestRestart("main", null);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });

        var restart = events.stream().filter(e -> "restart".equals(e.category())).toList();
        assertEquals(1, restart.size());
        assertEquals("WARN", restart.getFirst().level());
        assertEquals("Restarting at the request of agent main — handing off to jclaw.sh", restart.getFirst().message());
    }

    @Test
    void aProdRestartTellsTheCallerWhatTheNoticeSaysOnceJClawIsBack() {
        assertEquals("JClaw stops within a few seconds, and the turn that asked for the restart ends with it. Once "
                        + "JClaw is back, the conversation that asked gets a notice that begins \"JClaw is back after "
                        + "the restart you asked for.\" and says when JClaw went down and came back and how the "
                        + "restart went, which GET /api/system/restart/progress also reports.",
                RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, 9000).restartNote());
    }

    @Test
    void aDevRestartSaysItRecordsNoProgress() {
        assertEquals("JClaw stops within a few seconds, and the turn that asked for the restart ends with it. Once "
                        + "JClaw is back, the conversation that asked gets a notice that begins \"JClaw is back after "
                        + "the restart you asked for.\" and says when JClaw went down and came back. A dev-mode "
                        + "restart records no progress.",
                RestartService.planFor("/opt/jclaw/jclaw.sh", true, true, 9000).restartNote());
    }

    /** An event as {@link #HANDED_OFF}'s hand-off records it, its random id aside. */
    private static String recorded(SystemEvents.Kind kind, @Nullable String agent, @Nullable Long conversationId,
                                   @Nullable String detail) {
        return described(List.of(new SystemEvents.SystemEvent("", kind, HANDED_OFF, agent, conversationId, detail,
                null, null, List.of(), null, null))).getFirst();
    }

    private static List<String> described(List<SystemEvents.SystemEvent> events) {
        return events.stream().map(e -> new SystemEvents.SystemEvent("", e.kind(), e.occurredAt(), e.agent(),
                e.conversationId(), e.detail(), e.stoppedAt(), e.claimedBy(), e.deliveredTo(), e.supersededBy(),
                e.deliveredAt()).toString()).toList();
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var walk = Files.walk(path)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    private static <R> R at(Instant instant, ScopedValue.CallableOp<R, Exception> op) throws Exception {
        return AppClock.callWith(Clock.fixed(instant, ZoneOffset.UTC), op);
    }

    @Test
    void prodRestartBouncesTheWholeInstance() {
        var plan = RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, 9100);

        assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", "9100", "restart"), plan.command());
        assertEquals("PROD", plan.mode());
        // Prod is one JVM serving both API and SPA, so there is no second
        // process to spare — backendOnly is meaningless here and stays false.
        assertFalse(plan.backendOnly());
        assertFalse(plan.rebuildExpected());
    }

    @Test
    void maintenanceHandoffsCarryTheSubcommandAndItsArguments() {
        // Restore and repair (JCLAW-1165) ride the same helper: the subcommand and its
        // arguments sit where "restart" would, and dev mode still spares the Nuxt server.
        var prod = RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, 9100, "restore",
                List.of("jclaw-1.zip", "--yes"));
        assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", "9100", "restore", "jclaw-1.zip", "--yes"),
                prod.command());
        assertEquals("PROD", prod.mode());

        var dev = RestartService.planFor("/src/jclaw/jclaw.sh", true, true, 9100, "repair", List.of("--yes"));
        assertEquals(List.of("/src/jclaw/jclaw.sh", "--backend-port", "9100", "--dev", "repair", "--yes",
                "--backend-only"), dev.command());
        assertTrue(dev.backendOnly());
    }

    @Test
    void everyHandOffNamesThePortOnAnotherPortAndOnTheDefault() {
        for (var port : List.of(9100, 9000)) {
            var p = Integer.toString(port);
            assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", p, "restart"),
                    RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, port).command());
            assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", p, "restore", "jclaw-1.zip", "--yes"),
                    RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, port, "restore",
                            List.of("jclaw-1.zip", "--yes")).command());
            assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", p, "repair", "--yes"),
                    RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, port, "repair", List.of("--yes"))
                            .command());
            assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", p, "compact", "--yes"),
                    RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, port, "compact", List.of("--yes"))
                            .command());
        }
    }

    @Test
    void devRestartSparesTheNuxtDevServer() {
        var plan = RestartService.planFor("/src/jclaw/jclaw.sh", true, true, 9000);

        // --backend-only is the whole point in dev: bouncing Nuxt would kill
        // the dev server that served the page issuing the restart, so the
        // browser could never observe the result.
        assertEquals(List.of("/src/jclaw/jclaw.sh", "--backend-port", "9000", "--dev", "restart", "--backend-only"),
                plan.command());
        assertEquals("DEV", plan.mode());
        assertTrue(plan.backendOnly());
    }

    @Test
    void developerCloneWarnsThatProdRestartRebuilds() {
        // A source tree pays precompile + SPA build on a prod restart (minutes);
        // a dist install boots straight from precompiled/ (seconds). The UI
        // words its warning off this flag, so the two must not be conflated.
        assertTrue(RestartService.planFor("/src/jclaw.sh", false, true, 9000).rebuildExpected());
        assertFalse(RestartService.planFor("/opt/jclaw.sh", false, false, 9000).rebuildExpected());

        // Dev never rebuilds the SPA — Nuxt is untouched and Play recompiles
        // lazily on the next request.
        assertFalse(RestartService.planFor("/src/jclaw.sh", true, true, 9000).rebuildExpected());
    }

    @Test
    void requestRestartHandsOffThePlanWithoutSpawning() throws Exception {
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        var returned = RestartService.requestRestart(null, null);

        assertEquals(1, captured.size());
        assertEquals(returned.command(), captured.getFirst().command());
        assertTrue(captured.getFirst().command().getFirst().endsWith("jclaw.sh"));
        assertTrue(captured.getFirst().command().contains("restart"));
    }

    @Test
    void aRestartHandsJclawShThePortThisInstanceListensOn() throws Exception {
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        RestartService.requestRestart(null, null);

        assertEquals(List.of("--backend-port", Play.configuration.getProperty("http.port")),
                captured.getFirst().command().subList(1, 3));
    }

    @Test
    void aMaintenanceHandOffHandsJclawShThePortThisInstanceListensOn() throws Exception {
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        RestartService.requestMaintenance("compact", List.of("--yes"));

        assertEquals(List.of("--backend-port", Play.configuration.getProperty("http.port")),
                captured.getFirst().command().subList(1, 3));
    }

    @Test
    void thisCheckoutCanRestartItself() {
        // The repo ships an executable jclaw.sh at the application root, so the
        // preflight must report the button as available. Guards against a
        // packaging change that strips or de-executables the script — which
        // would otherwise only surface as a dead button in production.
        assertNull(RestartService.unavailableReason());
        assertTrue(RestartService.script().isFile());
        assertNotNull(RestartService.plan().command());
    }
}
