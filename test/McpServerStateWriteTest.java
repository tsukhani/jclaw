import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.persistence.CacheRetrieveMode;
import jakarta.transaction.Synchronization;
import mcp.McpConnectionManager;
import models.McpServer;
import org.hibernate.Interceptor;
import org.hibernate.SessionFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerGroup;
import org.hibernate.event.spi.PostUpdateEventListener;
import org.hibernate.type.Type;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.ConfigService;
import services.EventLogger;
import services.McpServerService;
import services.OperatorAlerts;
import services.Tx;
import utils.AppClock;

import java.lang.reflect.InvocationTargetException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * What JClaw writes to an MCP server's row reads back as written (JF-1086). McpServer sits in the READ_WRITE
 * second-level cache, so a read that loaded the row before a write committed must not be able to cache what it
 * loaded once the write has. An operator's edit made as JClaw writes the row keeps everything the edit sets, and a
 * write decided by a connection the edit replaced or stopped is not saved after it (JF-1198).
 */
class McpServerStateWriteTest extends FunctionalTest {

    private static final Instant NOW = Instant.parse("2026-12-16T03:00:00Z");
    private static final String COMMAND = "{\"command\":\"/bin/true\"}";
    private static final String OTHER_COMMAND = "{\"command\":\"/bin/echo\"}";
    private static final String UNREACHABLE = "http://127.0.0.1:1/mcp";
    private static final String EOF = "stdio EOF (exit 1)";
    private static final String TURNED_OFF = "JClaw turned it off.";

    private final List<Long> rows = new ArrayList<>();
    private final List<String> seededNames = new ArrayList<>();
    private @Nullable String priorAlertDestination;

    @BeforeEach
    void setUp() {
        // A turn-off waits for its alert to be delivered; with no destination there is none to wait for.
        priorAlertDestination = ConfigService.get(OperatorAlerts.KEY);
        ConfigService.delete(OperatorAlerts.KEY);
    }

    @AfterEach
    void tearDown() {
        var names = Tx.run(() -> {
            var found = new ArrayList<>(seededNames);
            for (var id : rows) {
                McpServer row = McpServer.findById(id);
                if (row != null) found.add(row.name);
            }
            return found;
        });
        names.forEach(McpConnectionManager::stop);
        if (priorAlertDestination == null) ConfigService.delete(OperatorAlerts.KEY);
        else ConfigService.set(OperatorAlerts.KEY, priorAlertDestination);
        Tx.run(() -> {
            for (var id : rows) {
                McpServer row = McpServer.findById(id);
                if (row != null) row.delete();
            }
        });
    }

    /**
     * One of JClaw's writes of a server's runtime state, made by the server's current connection, where it has one: the
     * field it changes, its seeded value, and the row it leaves.
     */
    record Write(String method, Function<McpServer, Object[]> args, String field, Object before,
                 Consumer<McpServer> check) {}

    static Stream<Named<Write>> jclawWrites() {
        return Stream.of(
                Named.of("the turn-off", new Write("persistTurnedOff", s -> new Object[] {s, "JClaw turned it off."},
                        "enabled", true, row -> {
                            assertFalse(row.enabled);
                            assertEquals(McpServer.Status.ERROR, row.status);
                            assertEquals("JClaw turned it off.", row.lastError);
                            assertEquals(NOW, row.lastDisconnectedAt);
                            assertEquals(NOW, row.turnedOffAt);
                        })),
                Named.of("a status", new Write("persistStatus",
                        s -> new Object[] {connection(s), s, McpServer.Status.ERROR, EOF},
                        "status", McpServer.Status.CONNECTING, row -> {
                            assertEquals(McpServer.Status.ERROR, row.status);
                            assertEquals(EOF, row.lastError);
                        })),
                Named.of("the connect stamp", new Write("persistTimestamp",
                        s -> new Object[] {connection(s), s, "lastConnectedAt"},
                        "lastConnectedAt", null, row -> assertEquals(NOW, row.lastConnectedAt))),
                Named.of("the disconnect stamp", new Write("persistTimestamp",
                        s -> new Object[] {connection(s), s, "lastDisconnectedAt"},
                        "lastDisconnectedAt", null, row -> assertEquals(NOW, row.lastDisconnectedAt))),
                Named.of("the protocol version", new Write("persistProtocolVersion",
                        s -> new Object[] {connection(s), s, "2026-07-28"},
                        "protocolVersion", null, row -> assertEquals("2026-07-28", row.protocolVersion))),
                Named.of("the probe timeout", new Write("persistProbeTimedOut", s -> new Object[] {connection(s), s},
                        "probeTimedOutAt", null, row -> assertEquals(NOW, row.probeTimedOutAt))),
                Named.of("the protocol switch", new Write("saveProtocolSwitch",
                        s -> new Object[] {connection(s), s, "discover refused"},
                        "protocol", McpServer.Protocol.AUTOMATIC, row -> {
                            assertEquals(McpServer.Protocol.HANDSHAKE, row.protocol);
                            assertEquals(NOW, row.protocolSwitchedAt);
                            assertEquals("discover refused", row.protocolSwitchReason);
                        })));
    }

    @ParameterizedTest(name = "a read that loaded the row before {0} committed leaves every later read seeing it")
    @MethodSource("jclawWrites")
    void aReadThatLoadedTheRowBeforeAWriteCommittedLeavesEveryLaterReadSeeingTheWrite(Write write) {
        var id = seed();
        var args = write.args().apply(reload(id));
        var skipped = new AtomicReference<@Nullable Object>();

        var loaded = readHeldAcross(id, () -> AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC),
                () -> skipped.set(write(write.method(), args))));

        assertEquals(write.before(), loaded.get(write.field()), "control: the held read loaded the row the write replaced");
        assertEquals(Boolean.FALSE, skipped.get(), "no edit retired the write's connection, so it reports no skip");
        write.check().accept(reload(id));
        write.check().accept(stored(id));
    }

    @Test
    void aBulkUpdateCommittedWhileAReadIsHeldLeavesTheReadsOldRowCached() {
        var id = seed();

        var loaded = readHeldAcross(id, () -> Tx.run(() -> JPA.em()
                .createQuery("UPDATE McpServer s SET s.enabled = false WHERE s.id = :id")
                .setParameter("id", id)
                .executeUpdate()));

        assertTrue((Boolean) loaded.get("enabled"), "control: the held read loaded the row the update replaced");
        assertTrue(reload(id).enabled, "the held read cached the row from before the update. This pins Hibernate, not"
                + " JClaw: red after a Hibernate upgrade means the premise the race tests stand on changed, not that JClaw"
                + " regressed");
        assertFalse(stored(id).enabled, "the update was stored");
    }

    @Test
    void anOperatorEditResendingEnabledAsJClawTurnsTheServerOffIsWrittenAndConnects() {
        var id = seedHttp(true);
        var name = Tx.run(() -> ((McpServer) McpServer.findById(id)).name);
        loginAsOperator();

        var answer = editWhileAWriteHoldsTheRow(id, "persistTurnedOff", new Object[] {reload(id), TURNED_OFF},
                "{\"enabled\":true}");

        assertIsOk(answer);
        assertTrue(json(answer).get("enabled").getAsBoolean(), "the edit's answer");
        for (var row : List.of(reload(id), stored(id))) {
            assertTrue(row.enabled, "the edit's enabled");
            assertNull(row.turnedOffAt, "cleared once the server is on");
        }
        assertTrue(McpConnectionManager.connectedServerNames().contains(name), "the edit started a connection");
    }

    @ParameterizedTest(name = "an operator disable as JClaw writes {0} leaves the row disconnected with no error")
    @CsvSource({"CONNECTING,", "ERROR," + EOF})
    void anOperatorDisableAsJClawWritesAStatusLeavesTheRowDisconnectedWithNoError(McpServer.Status status,
                                                                                  String error) {
        var id = seedHttp(true);
        var server = reload(id);
        loginAsOperator();

        var answer = editWhileAWriteHoldsTheRow(id, "persistStatus",
                new Object[] {connection(server), server, status, error}, "{\"enabled\":false}");

        assertIsOk(answer);
        for (var row : List.of(reload(id), stored(id))) {
            assertFalse(row.enabled, "the edit's enabled");
            assertEquals(McpServer.Status.DISCONNECTED, row.status, "the disable's status");
            assertNull(row.lastError, "the disable's error");
        }
    }

    /** An operator's edit that resets what JClaw stamps, and the stamp JClaw writes as the edit is made. */
    record Reset(String body, String method, Function<McpServer, Object[]> args, Consumer<McpServer> check) {}

    static Stream<Named<Reset>> resets() {
        return Stream.of(
                Named.of("a transport edit as JClaw stamps the probe timeout",
                        new Reset("{\"url\":\"http://127.0.0.1:2/mcp\"}", "persistProbeTimedOut",
                                s -> new Object[] {connection(s), s},
                                row -> {
                                    assertNull(row.probeTimedOutAt, "the edit's probe reset");
                                    assertEquals("http://127.0.0.1:2/mcp",
                                            JsonParser.parseString(row.configJson).getAsJsonObject().get("url").getAsString());
                                })),
                Named.of("a protocol edit as JClaw switches the protocol",
                        new Reset("{\"protocol\":\"AUTOMATIC\"}", "saveProtocolSwitch",
                                s -> new Object[] {connection(s), s, "discover refused"}, row -> {
                                    assertEquals(McpServer.Protocol.AUTOMATIC, row.protocol, "the edit's protocol");
                                    assertNull(row.protocolSwitchedAt, "the edit's switch reset");
                                    assertNull(row.protocolSwitchReason, "the edit's switch reset");
                                })));
    }

    @ParameterizedTest(name = "{0} writes the edit's resets")
    @MethodSource("resets")
    void anOperatorEditAsJClawStampsTheRowWritesTheEditsResets(Reset reset) {
        var id = seedHttp(false);
        loginAsOperator();

        var answer = editWhileAWriteHoldsTheRow(id, reset.method(), reset.args().apply(reload(id)), reset.body());

        assertIsOk(answer);
        reset.check().accept(reload(id));
        reset.check().accept(stored(id));
    }

    @Test
    void anOperatorEditCommittedWhileAStatusWriteWaitsForTheRowKeepsBoth() throws InterruptedException {
        var id = seed();
        var server = reload(id);
        var decided = connection(server);
        var renamed = "renamed-" + UUID.randomUUID().toString().substring(0, 8);
        var statusWrite = new AtomicReference<Thread>();

        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.name = renamed;
            row.configJson = OTHER_COMMAND;
            row.save();
            statusWrite.set(Thread.ofPlatform().start(
                    () -> write("persistStatus", decided, server, McpServer.Status.ERROR, EOF)));
            RaceFixture.awaitASessionWaitingOnThisTransaction();
        });
        statusWrite.get().join(TimeUnit.SECONDS.toMillis(10));

        assertFalse(statusWrite.get().isAlive(), "the status write finished");
        assertBothKept(renamed, "as read", reload(id));
        assertBothKept(renamed, "as stored", stored(id));
    }

    @Test
    void aStatusWriteCommittedWhileAnOperatorEditIsOpenIsKeptBesideTheEdit() {
        var id = seed();
        var server = reload(id);
        var decided = connection(server);
        var renamed = "renamed-" + UUID.randomUUID().toString().substring(0, 8);

        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.name = renamed;
            row.configJson = OTHER_COMMAND;
            // Called inside a transaction, the write runs in one of its own and commits before the edit is saved.
            write("persistStatus", decided, server, McpServer.Status.ERROR, EOF);
            row.save();
        });

        assertBothKept(renamed, "as read", reload(id));
        assertBothKept(renamed, "as stored", stored(id));
    }

    @Test
    void aStatusWriteWaitingOnAnotherWriteOfTheRowIsAppliedAfterIt() throws InterruptedException {
        var id = seed();
        var server = reload(id);
        var decided = connection(server);
        write("persistStatus", decided, server, McpServer.Status.ERROR, EOF);
        var statusWrite = new AtomicReference<Thread>();

        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.status = McpServer.Status.DISCONNECTED;
            row.lastError = null;
            row.save();
            statusWrite.set(Thread.ofPlatform().start(
                    () -> write("persistStatus", decided, server, McpServer.Status.ERROR, EOF)));
            RaceFixture.awaitASessionWaitingOnThisTransaction();
        });
        statusWrite.get().join(TimeUnit.SECONDS.toMillis(10));

        assertFalse(statusWrite.get().isAlive(), "the status write finished");
        for (var row : List.of(reload(id), stored(id))) {
            assertEquals(McpServer.Status.ERROR, row.status);
            assertEquals(EOF, row.lastError);
        }
    }

    @Test
    void aStatusWriteWithNoReadBesideItChangesTheStatusErrorAndUpdateTimeAndNothingElse() {
        var id = seed();
        var before = stored(id);
        var server = reload(id);
        var decided = connection(server);

        AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC),
                () -> write("persistStatus", decided, server, McpServer.Status.CONNECTED, null));

        for (var row : List.of(reload(id), stored(id))) {
            assertEquals(McpServer.Status.CONNECTED, row.status);
            assertNull(row.lastError);
            assertEquals(NOW, row.updatedAt);
            assertEquals(before.name, row.name);
            assertEquals(COMMAND, row.configJson);
            assertTrue(row.enabled);
            assertEquals(before.createdAt, row.createdAt);
            assertNull(row.lastConnectedAt);
            assertNull(row.turnedOffAt);
        }
    }

    @ParameterizedTest(name = "{0} character(s) past the column")
    @ValueSource(ints = {0, 1})
    void aStatusErrorKeepsAsMuchOfItsStartAsTheColumnHolds(int past) {
        var id = seed();
        var fits = "a".repeat(McpServer.LAST_ERROR_MAX_CHARS - 1) + "z";
        var server = reload(id);

        write("persistStatus", connection(server), server, McpServer.Status.ERROR, fits + "b".repeat(past));

        assertEquals(fits, reload(id).lastError, "through the cache");
        assertEquals(fits, stored(id).lastError, "as stored");
    }

    @Test
    void aWriteForAServerDeletedBeforeItLeavesNoRow() {
        var id = seed();
        var server = reload(id);
        var decided = connection(server);
        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.delete();
        });

        write("persistStatus", decided, server, McpServer.Status.ERROR, EOF);
        var lines = EventLogger.captureForTest(() -> write("persistTurnedOff", server, TURNED_OFF));

        assertEquals(List.of(), lines.stream().filter(e -> e.category().equals("MCP_CONNECT")).toList(),
                "a server deleted first is no failed turn-off");
        assertNull(Tx.run(() -> McpServer.findById(id)));
        assertNull(Tx.run(() -> JPA.em().find(McpServer.class, id,
                Map.of("jakarta.persistence.cache.retrieveMode", CacheRetrieveMode.BYPASS))));
    }

    @Test
    void aTurnOffThatWaitedBehindAReEnableLeavesTheServerOnWithItsNewConnection() {
        var id = seedHttp(true);
        var server = reload(id);
        var decided = connection(server);

        var lines = serverLines(server, () -> writeWaitingBehindAnEdit(id, turnOff(decided, server), row -> {
            row.enabled = true;
            McpServerService.syncRuntime(row);
        }));

        for (var row : List.of(reload(id), stored(id))) {
            assertTrue(row.enabled, "the operator's enabled");
            assertNull(row.turnedOffAt, "never turned off");
        }
        assertTrue(McpConnectionManager.connectedServerNames().contains(server.name), "the edit's connection runs");
        assertEquals(List.of(notSaved("the turn-off", server)), lines);
    }

    /**
     * An operator's update replaces the server's connection before its commit frees the row's lock, so a turn-off that
     * waited on that lock finds the update's connection. The turn-off starts once the update has saved the row and
     * before it replaces the connection.
     */
    @Test
    void aTurnOffWaitingBehindAnOperatorsUpdateFindsTheUpdatesConnectionAndIsNotSaved() {
        var id = seedHttp(true);
        var server = reload(id);
        var decided = connection(server);
        loginAsOperator();
        var turnedOff = new AtomicReference<CompletableFuture<@Nullable Void>>();
        var atCommit = new AtomicReference<@Nullable Object>();
        hookUpdates();
        onUpdate.set(event -> {
            if (!(event.getEntity() instanceof McpServer) || !Long.valueOf(id).equals(event.getId())) return;
            onUpdate.set(null);
            turnedOff.set(RaceFixture.fork(() -> {
                turnOff(decided, server).run();
                return null;
            }));
            RaceFixture.awaitASessionWaitingOnThisTransaction();
            event.getSession().getTransaction().registerSynchronization(new Synchronization() {
                @Override
                public void beforeCompletion() {
                    atCommit.set(connections().get(server.name));
                }

                @Override
                public void afterCompletion(int status) {
                    // only what the commit's start finds is wanted
                }
            });
        });
        var answer = new AtomicReference<Http.Response>();
        List<String> lines;
        try {
            lines = serverLines(server, () -> {
                answer.set(PUT("/api/mcp-servers/" + id, "application/json", "{\"url\":\"http://127.0.0.1:2/mcp\"}"));
                try {
                    turnedOff.get().get(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                } catch (ExecutionException | TimeoutException e) {
                    throw new AssertionError("the turn-off failed or never finished", e);
                }
            });
        } finally {
            onUpdate.set(null);
        }

        assertIsOk(answer.get());
        var current = atCommit.get();
        assertNotNull(current, "a connection held the server's name as the update committed");
        assertNotSame(decided, current, "the update's own connection");
        for (var row : List.of(reload(id), stored(id))) {
            assertTrue(row.enabled, "still on");
            assertNull(row.turnedOffAt, "never turned off");
        }
        assertEquals(List.of(notSaved("the turn-off", server)), lines);
    }

    /**
     * A delete that arrives while an operator's update holds the row waits for that update, then stops the connection
     * the update started, so none outlives the server's row.
     */
    @Test
    void aDeleteArrivingDuringAnUpdateStopsTheConnectionTheUpdateStarted() throws Exception {
        var id = seedHttp(true);
        var server = reload(id);
        connection(server);
        loginAsOperator();
        var locked = new CountDownLatch(1);
        // An update as PUT makes it; functional-test requests run one at a time, so the two cannot both be requests.
        var updated = RaceFixture.fork(() -> Tx.run(() -> {
            var row = McpServerService.findByIdForUpdate(id);
            row.configJson = "{\"url\":\"http://127.0.0.1:2/mcp\"}";
            row.save();
            locked.countDown();
            RaceFixture.awaitASessionWaitingOnThisTransaction();
            McpServerService.syncRuntime(row);
            return row.id;
        }));
        RaceFixture.awaitLatch(locked);

        assertIsOk(DELETE("/api/mcp-servers/" + id));
        assertEquals(id, updated.get(10, TimeUnit.SECONDS));
        assertNull(stored(id), "the delete's");
        assertFalse(connections().containsKey(server.name), "no connection outlives the deleted server");
    }

    @Test
    void aTurnOffThatWaitedBehindADisableLeavesTheOperatorsDisconnectedWithNoError() {
        var id = seedHttp(true);
        var server = reload(id);
        var decided = connection(server);

        var lines = serverLines(server,
                () -> writeWaitingBehindAnEdit(id, turnOff(decided, server), McpServerStateWriteTest::disable));

        for (var row : List.of(reload(id), stored(id))) {
            assertFalse(row.enabled, "the operator's enabled");
            assertEquals(McpServer.Status.DISCONNECTED, row.status, "the disable's status");
            assertNull(row.lastError, "the disable's error");
            assertNull(row.turnedOffAt, "never turned off");
        }
        assertEquals(List.of(notSaved("the turn-off", server)), lines);
    }

    @Test
    void aTurnOffWithNoEditBesideItTurnsTheServerOffAndSaysSo() {
        var id = seedHttp(true);
        var server = reload(id);
        var decided = connection(server);

        var lines = serverLines(server, turnOff(decided, server));

        assertEquals(List.of("WARN MCP server '" + server.name + "' failed 3 connects in a row, so JClaw turned it off"),
                lines);
        for (var row : List.of(reload(id), stored(id))) {
            assertFalse(row.enabled);
            assertEquals(McpServer.Status.ERROR, row.status);
            assertEquals("JClaw turned this server off after it failed 3 connects in a row. The last one failed:\n" + EOF,
                    row.lastError);
            assertEquals(NOW, row.lastDisconnectedAt);
            assertEquals(NOW, row.turnedOffAt);
        }
        assertFalse(McpConnectionManager.connectedServerNames().contains(server.name), "the connection is gone");
    }

    @Test
    void aTurnOffThatWaitedBehindADeleteLeavesNoRowAndSaysNothing() {
        var id = seedHttp(true);
        var server = reload(id);
        var decided = connection(server);

        var lines = serverLines(server, () -> writeWaitingBehindAnEdit(id, turnOff(decided, server), row -> {
            McpConnectionManager.stop(row.name);
            row.delete();
        }));

        assertNull(stored(id));
        assertEquals(List.of(), lines, "a server deleted meanwhile was not turned off");
    }

    @Test
    void anErrorThatWaitedBehindADisableLeavesTheRowDisconnectedWithNoError() {
        var id = seedHttp(true);
        var server = reload(id);
        var decided = connection(server);

        var lines = serverLines(server, () -> writeWaitingBehindAnEdit(id,
                () -> write("persistStatus", decided, server, McpServer.Status.ERROR, EOF), McpServerStateWriteTest::disable));

        for (var row : List.of(reload(id), stored(id))) {
            assertFalse(row.enabled, "the operator's enabled");
            assertEquals(McpServer.Status.DISCONNECTED, row.status, "the disable's status");
            assertNull(row.lastError, "the disable's error");
        }
        assertEquals(List.of(notSaved("status ERROR", server)), lines);
    }

    /** A connect's move to Handshake, as {@code doConnect} records it once its probe was refused. */
    @Test
    void aMoveToHandshakeThatWaitedBehindTheOperatorsProtocolKeepsTheOperatorsProtocolAndIsNotAnnounced() {
        var id = seedHttp(true);
        var server = reload(id);
        var decided = connection(server);
        var lines = new AtomicReference<List<String>>();

        var alerts = OperatorAlerts.captureMcpAlertsForTest(() -> lines.set(serverLines(server,
                () -> writeWaitingBehindAnEdit(id, () -> AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC),
                        () -> write("recordProtocolSwitch", decided, server, "discover refused")), row -> {
                            row.protocol = McpServer.Protocol.AUTOMATIC;
                            McpServerService.syncRuntime(row);
                        }))));

        for (var row : List.of(reload(id), stored(id))) {
            assertEquals(McpServer.Protocol.AUTOMATIC, row.protocol, "the operator's protocol");
            assertNull(row.protocolSwitchedAt, "never switched");
            assertNull(row.protocolSwitchReason, "never switched");
        }
        assertEquals(List.of(notSaved("the move to Handshake", server)), lines.get());
        assertEquals(List.of(), alerts.stream().filter(a -> a.contains("'" + server.name + "'")).toList());
    }

    @Test
    void aTurnOffWhoseSaveFailsStillSaysJClawTurnedTheServerOff() {
        var id = seedHttp(true);
        var server = reload(id);
        var decided = connection(server);
        var failure = assertThrows(RuntimeException.class, () -> Tx.inOwnTransaction(() -> JPA.em()
                .createNativeQuery("SELECT * FROM mcp_turn_off_unwritable_in_test").getResultList())).getMessage();

        List<String> lines;
        McpConnectionManager.failTurnOffWritesForTest(true);
        try {
            lines = serverLines(server, turnOff(decided, server));
        } finally {
            McpConnectionManager.failTurnOffWritesForTest(false);
        }

        assertEquals(List.of("WARN Could not save MCP server '" + server.name + "' as turned off: " + failure,
                "WARN MCP server '" + server.name + "' failed 3 connects in a row, so JClaw turned it off"), lines);
        for (var row : List.of(reload(id), stored(id))) {
            assertTrue(row.enabled, "on until a restart connects it again");
            assertNull(row.turnedOffAt, "never saved as turned off");
        }
        assertFalse(McpConnectionManager.connectedServerNames().contains(server.name), "off in memory");
    }

    /** A write JClaw decided before an edit renamed its server, and the change it is logged as. */
    record Renamed(BiFunction<Object, McpServer, Runnable> write, String change) {}

    static Stream<Named<Renamed>> writesWaitingBehindARename() {
        return Stream.of(
                Named.of("the turn-off", new Renamed(McpServerStateWriteTest::turnOff, "the turn-off")),
                Named.of("an error", new Renamed(
                        (c, s) -> () -> write("persistStatus", c, s, McpServer.Status.ERROR, EOF), "status ERROR")));
    }

    /** The turn-off judges the row's new name, which the edit's connection holds, and an ordinary write its old one. */
    @ParameterizedTest(name = "{0}, decided before an edit renamed the server, is not saved")
    @MethodSource("writesWaitingBehindARename")
    void aWriteThatWaitedBehindARenameIsNotSaved(Renamed write) {
        var id = seedHttp(true);
        var server = reload(id);
        var renamed = "renamed-" + UUID.randomUUID().toString().substring(0, 8);
        var waiting = write.write().apply(connection(server), server);

        var lines = serverLines(server, () -> writeWaitingBehindAnEdit(id, waiting, row -> {
            row.name = renamed;
            row.save();
            McpConnectionManager.stop(server.name);
            connection(row);
        }));

        for (var row : List.of(reload(id), stored(id))) {
            assertEquals(renamed, row.name, "the operator's name");
            assertTrue(row.enabled, "still on");
            assertNull(row.turnedOffAt, "never turned off");
            assertEquals(McpServer.Status.DISCONNECTED, row.status, "as seeded");
            assertNull(row.lastError, "as seeded");
        }
        assertEquals(List.of(notSaved(write.change(), server)), lines);
    }

    /**
     * A write other than an error, the turn-off or a protocol switch, made by a connection an edit replaced: the change
     * it is logged as, and a check that it left the row's field as seeded.
     */
    record Stale(String method, BiFunction<Object, McpServer, Object[]> args, String change, Consumer<McpServer> unchanged) {}

    static Stream<Named<Stale>> staleWrites() {
        return Stream.of(
                Named.of("status CONNECTING", new Stale("persistStatus",
                        (c, s) -> new Object[] {c, s, McpServer.Status.CONNECTING, null}, "status CONNECTING",
                        row -> assertEquals(McpServer.Status.DISCONNECTED, row.status))),
                Named.of("status CONNECTED", new Stale("persistStatus",
                        (c, s) -> new Object[] {c, s, McpServer.Status.CONNECTED, null}, "status CONNECTED",
                        row -> assertEquals(McpServer.Status.DISCONNECTED, row.status))),
                Named.of("the connect stamp", new Stale("persistTimestamp", (c, s) -> new Object[] {c, s, "lastConnectedAt"},
                        "the connect time", row -> assertNull(row.lastConnectedAt))),
                Named.of("the disconnect stamp", new Stale("persistTimestamp",
                        (c, s) -> new Object[] {c, s, "lastDisconnectedAt"}, "the disconnect time",
                        row -> assertNull(row.lastDisconnectedAt))),
                Named.of("the protocol version", new Stale("persistProtocolVersion",
                        (c, s) -> new Object[] {c, s, "2026-07-28"}, "the protocol version",
                        row -> assertNull(row.protocolVersion))),
                Named.of("the probe timeout", new Stale("persistProbeTimedOut", (c, s) -> new Object[] {c, s},
                        "the probe timeout", row -> assertNull(row.probeTimedOutAt))));
    }

    @ParameterizedTest(name = "{0}, decided by a connection an edit replaced while it waited, is not saved")
    @MethodSource("staleWrites")
    void aWriteThatWaitedBehindAnEditReplacingItsConnectionIsNotSaved(Stale write) {
        var id = seedHttp(true);
        var server = reload(id);
        var args = write.args().apply(connection(server), server);
        var skipped = new AtomicReference<@Nullable Object>();

        var lines = serverLines(server, () -> writeWaitingBehindAnEdit(id,
                () -> AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC), () -> skipped.set(write(write.method(), args))),
                _ -> connection(server)));

        assertEquals(Boolean.TRUE, skipped.get(), "the skip a connect ends on");
        write.unchanged().accept(reload(id));
        write.unchanged().accept(stored(id));
        assertEquals(List.of(notSaved(write.change(), server)), lines);
    }

    private long seed() {
        var name = "state-" + UUID.randomUUID().toString().substring(0, 8);
        long id = Tx.run(() -> {
            var row = new McpServer();
            row.name = name;
            row.enabled = true;
            row.transport = McpServer.Transport.STDIO;
            row.configJson = COMMAND;
            row.status = McpServer.Status.CONNECTING;
            row.lastError = "earlier error";
            row.save();
            return row.id;
        });
        rows.add(id);
        seededNames.add(name);
        return id;
    }

    /** An HTTP server whose connects fail at once, disconnected, with no error and nothing stamped. */
    private long seedHttp(boolean enabled) {
        var name = "state-" + UUID.randomUUID().toString().substring(0, 8);
        long id = Tx.run(() -> {
            var row = new McpServer();
            row.name = name;
            row.enabled = enabled;
            row.transport = McpServer.Transport.HTTP;
            row.configJson = "{\"url\":\"" + UNREACHABLE + "\"}";
            row.status = McpServer.Status.DISCONNECTED;
            row.save();
            return row.id;
        });
        rows.add(id);
        seededNames.add(name);
        return id;
    }

    private static void loginAsOperator() {
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    /**
     * Sends {@code body} as the operator's edit of row {@code id} while JClaw's write {@code method}, at {@link #NOW},
     * holds its transaction open with the row updated; lets the write commit once the edit waits on the row or has
     * answered, and returns the answer.
     */
    private Http.Response editWhileAWriteHoldsTheRow(long id, String method, Object[] args, String body) {
        var updates = Tx.run(() -> JPA.em().getEntityManagerFactory().unwrap(SessionFactoryImplementor.class))
                .getEventListenerGroups().eventListenerGroup_POST_UPDATE;
        var originals = new ArrayList<PostUpdateEventListener>();
        updates.fireEventOnEachListener(originals, (listener, list) -> list.add(listener));
        var writer = Thread.ofPlatform().name("held-write")
                .unstarted(() -> AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC), () -> write(method, args)));
        var writerSession = new CompletableFuture<Integer>();
        var commit = new CountDownLatch(1);
        // After the UPDATE and before the commit, so the write holds the row's lock and its new values are uncommitted.
        PostUpdateEventListener holdBeforeCommit = event -> {
            if (Thread.currentThread() != writer || !(event.getEntity() instanceof McpServer)
                    || !Long.valueOf(id).equals(event.getId())) return;
            writerSession.complete(event.getSession().doReturningWork(connection -> {
                try (var statement = connection.createStatement();
                     var result = statement.executeQuery("SELECT SESSION_ID()")) {
                    result.next();
                    return result.getInt(1);
                }
            }));
            awaitUninterruptibly(commit);
        };
        var editor = new AtomicReference<Thread>();
        updates.appendListener(holdBeforeCommit);
        try {
            writer.start();
            int session = writerSession.get(10, TimeUnit.SECONDS);
            var answer = CompletableFuture.supplyAsync(() -> PUT("/api/mcp-servers/" + id, "application/json", body),
                    edit -> editor.set(Thread.ofPlatform().name("operator-edit").start(edit)));
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!answer.isDone() && !aSessionWaitsOn(session)) {
                if (System.nanoTime() > deadline) fail("the edit neither waited on the row nor answered");
                pause(5);
            }
            commit.countDown();
            join(writer);
            return answer.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("the write never reached its commit, or the edit never answered", e);
        } finally {
            commit.countDown();
            updates.clearListeners();
            updates.appendListeners(originals.toArray(PostUpdateEventListener[]::new));
            if (editor.get() != null) join(editor.get());
        }
    }

    /**
     * A connection of {@code server}'s, made its current one, as {@code connect} makes it: it decides the writes it is
     * passed to. It has no client, so it reaches no server and writes nothing of its own.
     */
    private static Object connection(McpServer server) {
        try {
            var made = Class.forName("mcp.McpConnectionManager$Entry").getDeclaredConstructor();
            made.setAccessible(true);
            var entry = made.newInstance();
            connections().put(server.name, entry);
            return entry;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> connections() {
        try {
            var field = McpConnectionManager.class.getDeclaredField("connections");
            field.setAccessible(true);
            return (Map<String, Object>) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** JClaw turning {@code server} off at {@link #NOW}, decided by {@code decidedBy} after 3 failed connects. */
    private static Runnable turnOff(Object decidedBy, McpServer server) {
        return () -> AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC),
                () -> write("turnOff", decidedBy, server, 3, EOF));
    }

    /** The operator's disable, as an update makes it. */
    private static void disable(McpServer row) {
        row.enabled = false;
        McpServerService.syncRuntime(row);
    }

    /**
     * Starts JClaw's {@code write} on a thread of its own while an operator's edit holds row {@code id}'s lock, as an
     * update holds it from its read; once the write waits on the row, makes {@code edit} to the locked row and commits,
     * then waits for the write to finish.
     */
    private void writeWaitingBehindAnEdit(long id, Runnable write, Consumer<McpServer> edit) {
        var written = new AtomicReference<CompletableFuture<Void>>();
        Tx.run(() -> {
            var row = McpServerService.findByIdForUpdate(id);
            assertNotNull(row, "the edit read the row");
            written.set(CompletableFuture.runAsync(write, w -> Thread.ofPlatform().name("waiting-write").start(w)));
            RaceFixture.awaitASessionWaitingOnThisTransaction();
            edit.accept(row);
        });
        try {
            written.get().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("the write failed or never finished", e);
        }
    }

    /**
     * The MCP_CONNECT and MCP_PROTOCOL lines naming {@code server}, as {@code LEVEL message}, logged on any thread while
     * {@code body} runs, bar the connect attempts of a connection an edit started, which fail on the unreachable address.
     */
    private static List<String> serverLines(McpServer server, Runnable body) {
        return EventLogger.captureMatchingForTest(e -> Set.of("MCP_CONNECT", "MCP_PROTOCOL").contains(e.category())
                        && e.message().contains("'" + server.name + "'") && !e.message().contains("' connect attempt "),
                _ -> body.run()).stream().map(e -> e.level() + " " + e.message()).toList();
    }

    private static String notSaved(String change, McpServer server) {
        return "INFO Did not save " + change + " for MCP server '" + server.name
                + "': its connection was replaced or stopped after JClaw decided it";
    }

    /** What {@link #hookUpdates}'s listener runs for each update, while a test sets it. */
    private static final AtomicReference<@Nullable PostUpdateEventListener> onUpdate = new AtomicReference<>();
    private static final AtomicReference<@Nullable EventListenerGroup<PostUpdateEventListener>> hookedUpdates =
            new AtomicReference<>();

    /**
     * Appends, once per session factory, the listener that runs {@link #onUpdate}, and never takes it out: a group is put
     * back only by clearing it and appending its listeners again, and an update made in between runs none of them.
     */
    private static void hookUpdates() {
        var updates = Tx.run(() -> JPA.em().getEntityManagerFactory().unwrap(SessionFactoryImplementor.class))
                .getEventListenerGroups().eventListenerGroup_POST_UPDATE;
        if (hookedUpdates.getAndSet(updates) == updates) return;
        updates.appendListener(event -> {
            var hook = onUpdate.get();
            if (hook != null) hook.onPostUpdate(event);
        });
    }

    private static boolean aSessionWaitsOn(int session) {
        return Tx.run(() -> ((Number) JPA.em().createNativeQuery(
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = ?1")
                .setParameter(1, session)
                .getSingleResult()).intValue() > 0);
    }

    private static JsonObject json(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    /**
     * Runs {@code write} while a read of row {@code id}, in a session of its own, waits after loading the row from the
     * database and before caching it, then lets the read finish; returns the row as that read loaded it.
     */
    private static Map<String, Object> readHeldAcross(long id, Runnable write) {
        var factory = Tx.run(() -> JPA.em().getEntityManagerFactory().unwrap(SessionFactory.class));
        // A miss, so the read goes to the database and offers what it loads to the cache.
        factory.getCache().evictEntityData(McpServer.class, id);
        var loaded = new CompletableFuture<Map<String, Object>>();
        var resume = new CountDownLatch(1);
        var holdAfterLoad = new Interceptor() {
            @Override
            public boolean onLoad(Object entity, Object entityId, Object[] state, String[] names, Type[] types) {
                if (entity instanceof McpServer && Long.valueOf(id).equals(entityId)) {
                    var row = new HashMap<String, Object>();
                    IntStream.range(0, names.length).forEach(i -> row.put(names[i], state[i]));
                    loaded.complete(row);
                    awaitUninterruptibly(resume);
                }
                return false;
            }
        };
        var reader = Thread.ofPlatform().name("held-read").start(() -> {
            try (var session = factory.withOptions().interceptor(holdAfterLoad).openSession()) {
                session.beginTransaction();
                session.find(McpServer.class, id);
                session.getTransaction().commit();
            }
        });
        try {
            var row = loaded.get(10, TimeUnit.SECONDS);
            write.run();
            return row;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("the held read never loaded the row", e);
        } finally {
            resume.countDown();
            join(reader);
        }
    }

    private static @Nullable Object write(String method, Object... args) {
        var target = Arrays.stream(McpConnectionManager.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(method) && m.getParameterCount() == args.length)
                .findFirst().orElseThrow(() -> new AssertionError("no " + method + " taking " + args.length));
        target.setAccessible(true);
        try {
            return target.invoke(null, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new AssertionError(e.getCause());
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    /** The row as a reader through the second-level cache sees it. */
    private static McpServer reload(long id) {
        return Tx.run(() -> (McpServer) McpServer.findById(id));
    }

    /** The row as stored, past the second-level cache. */
    private static McpServer stored(long id) {
        return Tx.run(() -> JPA.em().find(McpServer.class, id,
                Map.of("jakarta.persistence.cache.retrieveMode", CacheRetrieveMode.BYPASS)));
    }

    private static void assertBothKept(String renamed, String as, McpServer row) {
        assertEquals(renamed, row.name, "the operator's name, " + as);
        assertEquals(OTHER_COMMAND, row.configJson, "the operator's command, " + as);
        assertEquals(McpServer.Status.ERROR, row.status, "JClaw's status, " + as);
        assertEquals(EOF, row.lastError, "JClaw's error, " + as);
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                if (latch.await(10, TimeUnit.SECONDS)) break;
                throw new AssertionError("the held read was never let go");
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static void join(Thread thread) {
        try {
            thread.join(TimeUnit.SECONDS.toMillis(10));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        assertFalse(thread.isAlive(), thread.getName() + " finished");
    }
}
