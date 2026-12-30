import channels.ChannelTransport;
import channels.TelegramChannel;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.RestartService;
import services.SystemEvents;
import services.Tx;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
        savedChats.forEach(ConversationQueue::forgetForTest);
        SkillsPathFixture.restore();
        deleteRecursively(SystemEvents.file());
    }

    @Test
    void aFailedLaunchLeavesNoEvent() {
        RestartService.spawnerForTest = _ -> {
            throw new IllegalStateException("the helper did not start");
        };

        assertThrows(IllegalStateException.class, () -> RestartService.requestRestart("main", 42L, Set.of()));

        assertEquals(List.of(), SystemEvents.allForTest(),
                "JClaw stays up, so no later boot tells anyone about a restart that never ran");
    }

    @Test
    void aRestartRefusedInsideAnotherAskersHoldKeepsThatAskersEvent() throws Exception {
        RestartService.spawnerForTest = _ -> { };
        at(HANDED_OFF, () -> RestartService.requestRestart("main", 7L, Set.of()));

        var insideTheHold = HANDED_OFF.plusSeconds(1);
        assertThrows(IllegalStateException.class,
                () -> at(insideTheHold, () -> RestartService.requestRestart("main", 42L, Set.of())));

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
                RestartService.requestRestart("main", 42L, Set.of());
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
        RestartService.spawnerForTest = _ -> { };

        at(HANDED_OFF, () -> RestartService.requestRestart("main", 42L, Set.of()));

        assertEquals(List.of(recorded(SystemEvents.Kind.RESTART, "main", 42L, null)), described(SystemEvents.allForTest()));
    }

    @Test
    void theOperatorsRestartRecordsNoAgentAndNoConversation() throws Exception {
        RestartService.spawnerForTest = _ -> { };

        at(HANDED_OFF, () -> RestartService.requestRestart(null, null, Set.of()));

        assertEquals(List.of(recorded(SystemEvents.Kind.RESTART, null, null, null)), described(SystemEvents.allForTest()));
    }

    @Test
    void eachMaintenanceHandOffRecordsItsKindAndARestoreItsBackup() throws Exception {
        RestartService.spawnerForTest = _ -> { };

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
        RestartService.spawnerForTest = _ -> { };

        RestartService.requestMaintenance("jf351-no-such-subcommand", List.of());

        assertEquals(List.of(), SystemEvents.allForTest());
    }

    @Test
    void aRefusedHandOffRecordsNothing() throws Exception {
        RestartService.spawnerForTest = _ -> { };
        at(HANDED_OFF, () -> RestartService.requestRestart(null, null, Set.of()));

        var insideTheHold = HANDED_OFF.plusSeconds(1);
        assertThrows(IllegalStateException.class,
                () -> at(insideTheHold, () -> RestartService.requestRestart("main", 42L, Set.of())));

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

        at(HANDED_OFF, () -> RestartService.requestRestart(null, null, Set.of()));
        var insideTheHold = HANDED_OFF.plus(HOLD).minusSeconds(1);
        var refused = assertThrows(IllegalStateException.class,
                () -> at(insideTheHold, () -> RestartService.requestRestart("main", null, Set.of())));

        assertEquals("A restart is already under way: JClaw is about to stop.", refused.getMessage());
        assertEquals(1, captured.size());
    }

    @Test
    void aHandOffOnceTheHoldHasPassedGoesAhead() throws Exception {
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        at(HANDED_OFF, () -> RestartService.requestRestart(null, null, Set.of()));
        at(HANDED_OFF.plus(HOLD), () -> RestartService.requestRestart(null, null, Set.of()));

        assertEquals(2, captured.size(), "a helper that died before stopping JClaw no longer blocks the next restart");
    }

    @Test
    void aRefusedHandOffLeavesNoHoldBehind() throws Exception {
        assertThrows(IllegalStateException.class,
                () -> RestartService.requestMaintenance("jf350-no-such-subcommand", List.of()));
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        RestartService.requestRestart(null, null, Set.of());

        assertEquals(1, captured.size());
    }

    @Test
    void theRestartsLastLogLineNamesWhoAskedForIt() {
        RestartService.spawnerForTest = _ -> { };

        var events = EventLogger.captureForTest(() -> {
            try {
                RestartService.requestRestart("main", null, Set.of());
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
                RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, 9000).restartNote(false));
    }

    @Test
    void anAgentsRestartSaysJclawStopsOnceItsTurnEndsAndPromisesNoCheckOfItsOwn() {
        assertEquals("JClaw stops when the turn that asked for the restart ends, or 60 s from now if it is still "
                        + "running, so that turn's closing reply is saved. Another chat that starts a reply before then "
                        + "has until those 60 s are over to finish it, or JClaw is not restarted and the conversation "
                        + "that asked gets a notice saying so. Once JClaw is back, the conversation that "
                        + "asked gets a notice that begins \"JClaw is back after the restart you asked for.\" and "
                        + "says when JClaw went down and came back and how the restart went. No turn of yours runs "
                        + "then, so never say you will check on the restart or report back: say the user can ask you "
                        + "how it went, which GET /api/system/restart/progress then reports.",
                RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, 9000).restartNote(true));
    }

    @Test
    void anAgentsDevRestartPromisesNoCheckOfItsOwnAndSaysItRecordsNoProgress() {
        assertEquals("JClaw stops when the turn that asked for the restart ends, or 60 s from now if it is still "
                        + "running, so that turn's closing reply is saved. Another chat that starts a reply before then "
                        + "has until those 60 s are over to finish it, or JClaw is not restarted and the conversation "
                        + "that asked gets a notice saying so. Once JClaw is back, the conversation that "
                        + "asked gets a notice that begins \"JClaw is back after the restart you asked for.\" and "
                        + "says when JClaw went down and came back. No turn of yours runs then, so never say you will "
                        + "check on the restart or report back: say the user can ask you how it went. A dev-mode "
                        + "restart records no progress.",
                RestartService.planFor("/opt/jclaw/jclaw.sh", true, true, 9000).restartNote(true));
    }

    @Test
    void aDevRestartSaysItRecordsNoProgress() {
        assertEquals("JClaw stops within a few seconds, and the turn that asked for the restart ends with it. Once "
                        + "JClaw is back, the conversation that asked gets a notice that begins \"JClaw is back after "
                        + "the restart you asked for.\" and says when JClaw went down and came back. A dev-mode "
                        + "restart records no progress.",
                RestartService.planFor("/opt/jclaw/jclaw.sh", true, true, 9000).restartNote(false));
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

    /** Far from any conversation id a test's database hands out, one per test so no queue state carries over. */
    private static final long ASKING = 9_118_800_000L;

    /** Starts a turn in {@code conversationId}, as a send to main does, and returns the generation that ends it. */
    private static long holdTurn(long conversationId) {
        var generation = ConversationQueue.tryAcquireOwnership(conversationId,
                new ConversationQueue.QueuedMessage("restart JClaw", "web", "admin", main()), null);
        assertTrue(generation >= 0, "the turn owns the conversation");
        return generation;
    }

    /** Main unsaved: the queue then keeps its messages in memory only, as no test transaction is open. */
    private static Agent main() {
        var main = new Agent();
        main.name = "main";
        return main;
    }

    /** Sends {@code text} to {@code conversationId} while a turn or a hold owns it, so it waits in line. */
    private static void queue(long conversationId, String text) {
        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(conversationId,
                new ConversationQueue.QueuedMessage(text, "web", "admin", main()), null));
    }

    private static List<String> waiting(long conversationId) {
        return ConversationQueue.waitingLine(conversationId, null, null, null).stream()
                .map(w -> w.message().text()).toList();
    }

    /** The recorded hand-offs as kind, agent and conversation: a deferred one is stamped by the real clock. */
    private static List<String> events() {
        return SystemEvents.allForTest().stream().map(e -> e.kind() + " " + e.agent() + " " + e.conversationId())
                .toList();
    }

    private static void awaitSize(List<?> list, int size) {
        AwaitFixture.await()
                .failFastWithReason(() -> "more than " + size + ": " + list, () -> list.size() > size)
                .untilAsserted(() -> assertEquals(size, list.size(), "never " + size + ": " + list));
    }

    /** {@code list} stays at {@code size} for 400 ms, twice the 200 ms a waiting restart leaves between looks at its turn. */
    private static void assertStaysAt(List<?> list, int size, String why) {
        AwaitFixture.await().during(Duration.ofMillis(400))
                .failFastWithReason(() -> why + ": " + list, () -> list.size() != size)
                .untilAsserted(() -> assertEquals(size, list.size(), why));
    }

    /**
     * {@code main}'s restart for the turn running in {@code conversation}, and a latch its wait counts down each time it
     * looks at that turn: each look asks the stop probe first, so a second look means the first saw the turn running.
     */
    private static CountDownLatch restartCountingLooks(long conversation, int looks) throws IOException {
        var looked = new CountDownLatch(looks);
        RestartService.callWithStopProbeForTest(() -> {
            looked.countDown();
            return false;
        }, () -> RestartService.requestRestart("main", conversation, Set.of()));
        return looked;
    }

    private static final String DROPPED = "JClaw is stopping, so the restart that waited for its turn is dropped";
    private static final String HANDED_OFF_BY_MAIN = "Restarting at the request of agent main — handing off to jclaw.sh";

    private interface Step {
        void run() throws Exception;
    }

    /** The drop and hand-off lines logged while {@code body} runs and until the first of them. */
    private static List<String> dropOrHandOff(Step body) {
        return EventLogger.captureMatchingForTest(e -> "restart".equals(e.category())
                && (DROPPED.equals(e.message()) || HANDED_OFF_BY_MAIN.equals(e.message())), seen -> {
                    try {
                        body.run();
                        awaitSize(seen, 1);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }).stream().map(EventLogger.Captured::message).toList();
    }

    @Test
    void prodRestartBouncesTheWholeInstance() {
        var plan = RestartService.planFor("/opt/jclaw/jclaw.sh", false, false, 9100);

        assertEquals(List.of("/opt/jclaw/jclaw.sh", "--backend-port", "9100", "restart"), plan.command());
        assertEquals("PROD", plan.mode());
        // Prod is one JVM serving both API and SPA, so there is no second
        // process to spare — backendOnly is meaningless here and stays false.
        assertFalse(plan.backendOnly());
        assertFalse(plan.mayRebuild());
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
        assertTrue(RestartService.planFor("/src/jclaw.sh", false, true, 9000).mayRebuild());
        assertFalse(RestartService.planFor("/opt/jclaw.sh", false, false, 9000).mayRebuild());

        // Dev never rebuilds the SPA — Nuxt is untouched and Play recompiles
        // lazily on the next request.
        assertFalse(RestartService.planFor("/src/jclaw.sh", true, true, 9000).mayRebuild());
    }

    @Test
    void requestRestartHandsOffThePlanWithoutSpawning() throws Exception {
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        var returned = RestartService.requestRestart(null, null, Set.of());

        assertEquals(1, captured.size());
        assertEquals(returned.command(), captured.getFirst().command());
        assertTrue(captured.getFirst().command().getFirst().endsWith("jclaw.sh"));
        assertTrue(captured.getFirst().command().contains("restart"));
    }

    @Test
    void aRestartHandsJclawShThePortThisInstanceListensOn() throws Exception {
        var captured = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = captured::add;

        RestartService.requestRestart(null, null, Set.of());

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

    // --- JF-1188: an agent's restart waits for the turn that asked, so that turn's closing reply is saved ---

    @Test
    void anAgentsRestartHandsOffOnlyOnceTheTurnThatAskedEnds() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 1;
        var generation = holdTurn(conversation);
        try {
            var looks = restartCountingLooks(conversation, 2);
            assertTrue(looks.await(30, TimeUnit.SECONDS), "the restart never looked at its turn twice");

            assertEquals(List.of(), spawned, "JClaw keeps serving while the turn that asked writes its reply");
        } finally {
            ConversationQueue.releaseOwnership(conversation, generation);
        }

        awaitSize(spawned, 1);
        assertStaysAt(spawned, 1, "the turn's end hands off once");
        assertEquals(List.of("RESTART main " + conversation), events());
    }

    @Test
    void whatWaitsBehindTheAskingTurnStaysInLineForTheNextBoot() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 2;
        var generation = holdTurn(conversation);
        queue(conversation, "queued behind");
        var looks = restartCountingLooks(conversation, 2);
        assertTrue(looks.await(30, TimeUnit.SECONDS), "the restart never looked at its turn twice");
        assertEquals(List.of(), spawned, "the turn that asked still runs");

        var next = ConversationQueue.drain(conversation, generation);

        assertEquals(List.of(), next, "the asking turn's end starts nothing the stop would cut off");
        awaitSize(spawned, 1);
        queue(conversation, "sent before the stop");
        assertEquals(List.of("queued behind", "sent before the stop"), waiting(conversation));
        assertTrue(ConversationQueue.isBusy(conversation), "held, so a send queues rather than starts a turn");
    }

    @Test
    void theAskingTurnStoppedWhileTheRestartWaitsLeavesWhatWaitsInLine() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 7;
        holdTurn(conversation);
        queue(conversation, "queued behind");
        RestartService.requestRestart("main", conversation, Set.of());

        assertTrue(ConversationQueue.stop(conversation));

        awaitSize(spawned, 1);
        assertEquals(List.of("queued behind"), waiting(conversation), "the stop handed the conversation to nothing");
        assertTrue(ConversationQueue.isBusy(conversation));
    }

    @Test
    void aRestartWhoseTurnNeverEndsHandsOffWhenTheWaitRunsOut() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 3;
        var generation = holdTurn(conversation);
        try {
            RestartService.callWithTurnWaitForTest(Duration.ofMillis(800),
                    () -> RestartService.requestRestart("main", conversation, Set.of()));
            assertEquals(List.of(), spawned, "the wait has only begun");

            awaitSize(spawned, 1);

            assertTrue(ConversationQueue.isBusy(conversation), "the turn still runs, and the stop cuts it off");
            assertEquals(List.of("RESTART main " + conversation), events());
        } finally {
            ConversationQueue.releaseOwnership(conversation, generation);
        }
        queue(conversation, "sent as the turn ended");
        assertEquals(List.of("sent as the turn ended"), waiting(conversation),
                "a turn ending after the wait ran out still holds what waits");
    }

    // --- JF-1751: a chat that starts replying while main's restart waits is not cut off unconfirmed ---

    private static final String NOT_RESTARTED = "JClaw was not restarted: another chat was still writing a reply, which "
            + "the restart would have cut off. Ask again and I will say which one.";

    /** Every {@link #savedChat}, whose queue teardown forgets: a hand-off leaves its asker held, and so live. */
    private final List<Long> savedChats = new ArrayList<>();

    /** A saved web chat of a new agent, which a waiting restart finds in the database. */
    private long savedChat() {
        return savedChat("web", "admin");
    }

    private long savedChat(String channel, String peer) {
        long id = Tx.run(() -> {
            var agent = AgentService.create("jf1751-" + UUID.randomUUID().toString().substring(0, 8), "openrouter",
                    "gpt-4.1");
            return ConversationService.create(agent, channel, peer).id;
        });
        savedChats.add(id);
        return id;
    }

    /** What {@code conversation} holds, as role and text. */
    private static List<String> rows(long conversation) {
        return Tx.run(() -> ConversationService.loadRecentMessages(Conversation.findById(conversation)).stream()
                .map(m -> m.role + ": " + m.content).toList());
    }

    @Test
    void aChatThatStartsReplyingWhileTheRestartWaitsFinishesItsReplyFirst() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long asking = savedChat();
        long other = savedChat();
        var askingTurn = holdTurn(asking);
        RestartService.requestRestart("main", asking, Set.of());
        var otherTurn = holdTurn(other);
        try {
            ConversationQueue.releaseOwnership(asking, askingTurn);

            assertStaysAt(spawned, 0, "the restart waits for the chat nobody confirmed");
            assertTrue(ConversationQueue.isBusy(asking), "held meanwhile, so a send queues rather than starts a turn");
        } finally {
            ConversationQueue.releaseOwnership(other, otherTurn);
        }

        awaitSize(spawned, 1);
        assertEquals(List.of("RESTART main " + asking), events());
        assertEquals(List.of(), rows(asking), "a restart that goes ahead is told by the notice after it");
    }

    @Test
    void aRestartAChatStillBlocksWhenTheWaitRunsOutIsDroppedAndTheChatThatAskedIsTold() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long asking = savedChat();
        long other = savedChat();
        var askingTurn = holdTurn(asking);
        var otherTurn = holdTurn(other);
        try {
            RestartService.callWithTurnWaitForTest(Duration.ofMillis(800),
                    () -> RestartService.requestRestart("main", asking, Set.of()));
            ConversationQueue.releaseOwnership(asking, askingTurn);

            AwaitFixture.await().untilAsserted(() -> assertFalse(ConversationQueue.isBusy(asking), "let go"));

            assertEquals(List.of("assistant: " + NOT_RESTARTED), rows(asking));
            assertEquals(List.of(), spawned, "the chat still replying is not cut off");
            assertEquals(List.of(), events(), "no later boot tells anyone about a restart that never ran");
            RestartService.requestRestart(null, null, Set.of());
            assertEquals(1, spawned.size(), "the dropped restart no longer holds the next one back");
        } finally {
            ConversationQueue.releaseOwnership(other, otherTurn);
        }
    }

    @Test
    void anAskerOnTelegramIsToldThereThatTheRestartIsDropped() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        var token = "jf1751-token";
        long asking = savedChat("telegram", "111");
        Tx.run(() -> {
            Conversation chat = Conversation.findById(asking);
            var binding = new TelegramBinding();
            binding.agent = chat.agent;
            binding.botToken = token;
            binding.telegramUserId = "111";
            binding.transport = ChannelTransport.POLLING;
            binding.enabled = true;
            binding.save();
        });
        long other = savedChat();
        var askingTurn = holdTurn(asking);
        var otherTurn = holdTurn(other);
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            RestartService.callWithTurnWaitForTest(Duration.ofMillis(1),
                    () -> RestartService.requestRestart("main", asking, Set.of()));
            ConversationQueue.releaseOwnership(asking, askingTurn);

            AwaitFixture.await().untilAsserted(() -> assertFalse(ConversationQueue.isBusy(asking), "let go"));

            assertEquals(List.of("111: " + NOT_RESTARTED), telegram.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                    .map(r -> JsonParser.parseString(r.body()).getAsJsonObject())
                    .map(json -> json.get("chat_id").getAsString() + ": " + json.get("text").getAsString()).toList());
            assertEquals(List.of("assistant: " + NOT_RESTARTED), rows(asking));
            assertEquals(List.of(), spawned);
        } finally {
            TelegramChannel.clearForTest(token);
            ConversationQueue.releaseOwnership(other, otherTurn);
            Tx.run(() -> {
                TelegramBinding.delete("botToken", token);
            });
        }
    }

    @Test
    void aRestartGoesAheadOverAChatThatWasConfirmed() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long asking = savedChat();
        long other = savedChat();
        var askingTurn = holdTurn(asking);
        var otherTurn = holdTurn(other);
        try {
            RestartService.requestRestart("main", asking, Set.of(other));
            ConversationQueue.releaseOwnership(asking, askingTurn);

            awaitSize(spawned, 1);

            assertTrue(ConversationQueue.isBusy(other), "the confirmed chat still replies, and the stop cuts it off");
        } finally {
            ConversationQueue.releaseOwnership(other, otherTurn);
        }
    }

    @Test
    void theChatThatAskedIsToldOnlyOnceItsOwnTurnHasEnded() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long asking = savedChat();
        long other = savedChat();
        var askingTurn = holdTurn(asking);
        var otherTurn = holdTurn(other);
        try {
            RestartService.callWithTurnWaitForTest(Duration.ofMillis(1),
                    () -> RestartService.requestRestart("main", asking, Set.of()));
            // The operator's restart is refused until the waiting one is dropped, and goes ahead from then on.
            AwaitFixture.await().ignoreExceptionsInstanceOf(IllegalStateException.class).untilAsserted(() -> {
                RestartService.requestRestart(null, null, Set.of());
                assertEquals(1, spawned.size());
            });
            assertStaysAt(rowsView(asking), 0, "a row saved now would land among the running turn's own");

            ConversationQueue.releaseOwnership(asking, askingTurn);

            AwaitFixture.await().untilAsserted(() -> assertFalse(ConversationQueue.isBusy(asking), "let go"));
            assertEquals(List.of("assistant: " + NOT_RESTARTED), rows(asking));
        } finally {
            ConversationQueue.releaseOwnership(asking, askingTurn);
            ConversationQueue.releaseOwnership(other, otherTurn);
        }
    }

    /** {@link #rows} read afresh at each look, for {@link #assertStaysAt}. */
    private static List<String> rowsView(long conversation) {
        return new AbstractList<>() {
            @Override
            public String get(int index) {
                return rows(conversation).get(index);
            }

            @Override
            public int size() {
                return rows(conversation).size();
            }
        };
    }

    @Test
    void aSecondRestartIsRefusedWhileOneWaitsForItsTurn() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 4;
        var generation = holdTurn(conversation);
        try {
            RestartService.requestRestart("main", conversation, Set.of());

            var refused = assertThrows(IllegalStateException.class, () -> RestartService.requestRestart(null, null, Set.of()));
            assertEquals("A restart is already under way: JClaw is about to stop.", refused.getMessage());
        } finally {
            ConversationQueue.releaseOwnership(conversation, generation);
        }
        awaitSize(spawned, 1);
        assertStaysAt(spawned, 1, "only the waiting restart hands off");
        assertEquals(List.of("RESTART main " + conversation), events());
    }

    @Test
    void theOperatorsRestartHandsOffAtOnceWhileAnAgentsTurnRuns() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 5;
        var generation = holdTurn(conversation);
        try {
            RestartService.requestRestart(null, null, Set.of());

            assertEquals(1, spawned.size(), "the operator's restart waits for no turn");
        } finally {
            ConversationQueue.releaseOwnership(conversation, generation);
        }
    }

    @Test
    void aHandOffThatFailsOnceTheTurnEndsLeavesNoEventAndFreesTheNextRestart() throws Exception {
        var attempts = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = plan -> {
            attempts.add(plan);
            throw new IllegalStateException("the helper did not start");
        };
        long conversation = ASKING + 6;
        var generation = holdTurn(conversation);

        var errors = EventLogger.captureMatchingForTest(
                e -> "restart".equals(e.category()) && "ERROR".equals(e.level()), seen -> {
                    try {
                        RestartService.requestRestart("main", conversation, Set.of());
                        ConversationQueue.releaseOwnership(conversation, generation);
                        awaitSize(seen, 1);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });

        assertEquals(List.of("The restart could not start after the turn that asked for it ended, so JClaw stays up"),
                errors.stream().map(EventLogger.Captured::message).toList());
        assertEquals(1, attempts.size());
        assertEquals(List.of(), events(),
                "JClaw stays up, so no later boot tells anyone about a restart that never ran");
        assertFalse(ConversationQueue.isBusy(conversation), "JClaw stays up, so the held conversation is let go");
        var spawned = new ArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        RestartService.requestRestart(null, null, Set.of());
        assertEquals(1, spawned.size(), "the failed hand-off no longer holds the next restart back");
    }

    /** The turn that asked may have run commands since, and JClaw's next start would follow what they left. */
    @Test
    void aLinkChangedBeforeTheAskingTurnEndsKeepsJClawUp(@TempDir Path tmp) throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        var root = tmp.toRealPath();
        var skills = Files.createDirectory(root.resolve("skills"));
        var link = Files.createSymbolicLink(root.resolve("link"), skills);
        SkillsPathFixture.point(link);
        long conversation = ASKING + 12;
        var generation = holdTurn(conversation);

        var errors = EventLogger.captureMatchingForTest(
                e -> "restart".equals(e.category()) && "ERROR".equals(e.level()), seen -> {
                    try {
                        RestartService.requestRestart("main", conversation, Set.of());
                        Files.delete(link);
                        Files.createDirectory(link);
                        ConversationQueue.releaseOwnership(conversation, generation);
                        awaitSize(seen, 1);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });

        assertEquals(List.of("The restart could not start after the turn that asked for it ended, so JClaw stays up"
                + " | java.lang.IllegalStateException: " + link + " led to " + skills + " when JClaw started and leads to "
                + link + " now. JClaw still uses " + skills + ", and neither restarts nor upgrades itself until you settle"
                + " this. If you changed the link, run jclaw.sh restart in a terminal, and JClaw uses the new folder. If you did"
                + " not, point the link at " + skills + " again."),
                errors.stream().map(e -> e.message() + " | " + e.details()).toList());
        assertEquals(List.of(), spawned);
        assertFalse(ConversationQueue.isBusy(conversation), "JClaw stays up, so the held conversation is let go");
    }

    @Test
    void aStopDuringTheWaitDropsTheRestartWhenTheAskingTurnEnds() {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 8;
        var generation = holdTurn(conversation);
        queue(conversation, "queued behind");
        var stopping = new AtomicBoolean();
        try {
            var logged = dropOrHandOff(() -> {
                RestartService.callWithStopProbeForTest(stopping::get,
                        () -> RestartService.requestRestart("main", conversation, Set.of()));
                // The stop ends the asking turn too, so the turn ends after it.
                stopping.set(true);
                ConversationQueue.releaseOwnership(conversation, generation);
            });

            assertEquals(List.of(DROPPED), logged);
            assertEquals(List.of(), spawned, "no helper starts JClaw again against the stop");
            assertEquals(List.of(), events(), "no later boot tells anyone about a restart that never ran");
            assertEquals(List.of("queued behind"), waiting(conversation), "what waits stays in line for the next boot");
            assertTrue(ConversationQueue.isBusy(conversation), "held, so a send queues rather than starts a turn");
        } finally {
            ConversationQueue.clearWaiting(conversation, null, null);
            ConversationQueue.releaseTurnEndHold(conversation);
        }
    }

    @Test
    void aStopDuringTheWaitDropsTheRestartWhoseTurnNeverEnds() {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 9;
        var generation = holdTurn(conversation);
        var stopping = new AtomicBoolean();
        try {
            var logged = dropOrHandOff(() -> {
                RestartService.callWithStopProbeForTest(stopping::get,
                        () -> RestartService.callWithTurnWaitForTest(Duration.ofSeconds(5),
                                () -> RestartService.requestRestart("main", conversation, Set.of())));
                stopping.set(true);
            });

            assertEquals(List.of(DROPPED), logged);
            assertEquals(List.of(), spawned, "no helper starts JClaw again while the asking turn still runs");
            assertEquals(List.of(), events(), "no later boot tells anyone about a restart that never ran");
        } finally {
            ConversationQueue.releaseTurnEndHold(conversation);
            ConversationQueue.releaseOwnership(conversation, generation);
        }
    }

    @Test
    void aStopSeenOnceTheWaitHasRunOutStillDropsTheRestart() {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 10;
        var generation = holdTurn(conversation);
        // Set before the request, so a stalled test thread cannot let the first look see the deadline without the stop.
        var stopping = new AtomicBoolean(true);
        try {
            var logged = dropOrHandOff(() -> RestartService.callWithStopProbeForTest(stopping::get,
                    () -> RestartService.callWithTurnWaitForTest(Duration.ofMillis(1),
                            () -> RestartService.requestRestart("main", conversation, Set.of()))));

            assertEquals(List.of(DROPPED), logged);
            assertEquals(List.of(), spawned, "the wait running out starts no helper against the stop");
            assertEquals(List.of(), events(), "no later boot tells anyone about a restart that never ran");
        } finally {
            ConversationQueue.releaseTurnEndHold(conversation);
            ConversationQueue.releaseOwnership(conversation, generation);
        }
    }

    @Test
    void aStopThatBeginsAfterTheWaitHasLookedAtTheTurnStillDropsTheRestart() {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        RestartService.spawnerForTest = spawned::add;
        long conversation = ASKING + 11;
        var generation = holdTurn(conversation);
        var stopping = new AtomicBoolean();
        var looked = new CountDownLatch(2);
        try {
            var logged = dropOrHandOff(() -> {
                RestartService.callWithStopProbeForTest(() -> {
                    looked.countDown();
                    return stopping.get();
                }, () -> RestartService.requestRestart("main", conversation, Set.of()));
                assertTrue(looked.await(30, TimeUnit.SECONDS), "the restart never looked at its turn twice");
                assertEquals(List.of(), spawned, "the turn that asked still runs");
                stopping.set(true);
            });

            assertEquals(List.of(DROPPED), logged);
            assertEquals(List.of(), spawned, "no helper starts JClaw again against the stop");
            assertEquals(List.of(), events(), "no later boot tells anyone about a restart that never ran");
        } finally {
            ConversationQueue.releaseTurnEndHold(conversation);
            ConversationQueue.releaseOwnership(conversation, generation);
        }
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
