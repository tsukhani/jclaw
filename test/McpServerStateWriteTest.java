import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.persistence.CacheRetrieveMode;
import mcp.McpConnectionManager;
import models.McpServer;
import org.hibernate.Interceptor;
import org.hibernate.SessionFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.spi.PostUpdateEventListener;
import org.hibernate.type.Type;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.EventLogger;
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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * What JClaw writes to an MCP server's row reads back as written (JF-1086). McpServer sits in the READ_WRITE
 * second-level cache, so a read that loaded the row before a write committed must not be able to cache what it
 * loaded once the write has. An operator's edit made as JClaw writes the row keeps everything the edit sets.
 */
class McpServerStateWriteTest extends FunctionalTest {

    private static final Instant NOW = Instant.parse("2026-12-16T03:00:00Z");
    private static final String COMMAND = "{\"command\":\"/bin/true\"}";
    private static final String OTHER_COMMAND = "{\"command\":\"/bin/echo\"}";
    private static final String UNREACHABLE = "http://127.0.0.1:1/mcp";
    private static final String EOF = "stdio EOF (exit 1)";
    private static final String TURNED_OFF = "JClaw turned it off.";

    private final List<Long> rows = new ArrayList<>();

    @AfterEach
    void tearDown() {
        var names = Tx.run(() -> {
            var found = new ArrayList<String>();
            for (var id : rows) {
                McpServer row = McpServer.findById(id);
                if (row != null) found.add(row.name);
            }
            return found;
        });
        names.forEach(McpConnectionManager::stop);
        Tx.run(() -> {
            for (var id : rows) {
                McpServer row = McpServer.findById(id);
                if (row != null) row.delete();
            }
        });
    }

    /** One of JClaw's writes of a server's runtime state: the field it changes, its seeded value, and the row it leaves. */
    record Write(String method, Function<Long, Object[]> args, String field, Object before, Consumer<McpServer> check) {}

    static Stream<Named<Write>> jclawWrites() {
        return Stream.of(
                Named.of("the turn-off", new Write("persistTurnedOff", id -> new Object[] {id, "JClaw turned it off."},
                        "enabled", true, row -> {
                            assertFalse(row.enabled);
                            assertEquals(McpServer.Status.ERROR, row.status);
                            assertEquals("JClaw turned it off.", row.lastError);
                            assertEquals(NOW, row.lastDisconnectedAt);
                            assertEquals(NOW, row.turnedOffAt);
                        })),
                Named.of("a status", new Write("persistStatus", id -> new Object[] {id, McpServer.Status.ERROR, EOF},
                        "status", McpServer.Status.CONNECTING, row -> {
                            assertEquals(McpServer.Status.ERROR, row.status);
                            assertEquals(EOF, row.lastError);
                        })),
                Named.of("the connect stamp", new Write("persistTimestamp", id -> new Object[] {id, "lastConnectedAt"},
                        "lastConnectedAt", null, row -> assertEquals(NOW, row.lastConnectedAt))),
                Named.of("the disconnect stamp", new Write("persistTimestamp",
                        id -> new Object[] {id, "lastDisconnectedAt"},
                        "lastDisconnectedAt", null, row -> assertEquals(NOW, row.lastDisconnectedAt))),
                Named.of("the protocol version", new Write("persistProtocolVersion", id -> new Object[] {id, "2026-07-28"},
                        "protocolVersion", null, row -> assertEquals("2026-07-28", row.protocolVersion))),
                Named.of("the probe timeout", new Write("persistProbeTimedOut", id -> new Object[] {id},
                        "probeTimedOutAt", null, row -> assertEquals(NOW, row.probeTimedOutAt))),
                Named.of("the protocol switch", new Write("saveProtocolSwitch", id -> new Object[] {id, "discover refused"},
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

        var loaded = readHeldAcross(id, () -> AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC),
                () -> write(write.method(), write.args().apply(id))));

        assertEquals(write.before(), loaded.get(write.field()), "control: the held read loaded the row the write replaced");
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

        assertEquals(true, loaded.get("enabled"), "control: the held read loaded the row the update replaced");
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

        var answer = editWhileAWriteHoldsTheRow(id, "persistTurnedOff", new Object[] {id, TURNED_OFF},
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
        loginAsOperator();

        var answer = editWhileAWriteHoldsTheRow(id, "persistStatus", new Object[] {id, status, error},
                "{\"enabled\":false}");

        assertIsOk(answer);
        for (var row : List.of(reload(id), stored(id))) {
            assertFalse(row.enabled, "the edit's enabled");
            assertEquals(McpServer.Status.DISCONNECTED, row.status, "the disable's status");
            assertNull(row.lastError, "the disable's error");
        }
    }

    /** An operator's edit that resets what JClaw stamps, and the stamp JClaw writes as the edit is made. */
    record Reset(String body, String method, Function<Long, Object[]> args, Consumer<McpServer> check) {}

    static Stream<Named<Reset>> resets() {
        return Stream.of(
                Named.of("a transport edit as JClaw stamps the probe timeout",
                        new Reset("{\"url\":\"http://127.0.0.1:2/mcp\"}", "persistProbeTimedOut", id -> new Object[] {id},
                                row -> {
                                    assertNull(row.probeTimedOutAt, "the edit's probe reset");
                                    assertEquals("http://127.0.0.1:2/mcp",
                                            JsonParser.parseString(row.configJson).getAsJsonObject().get("url").getAsString());
                                })),
                Named.of("a protocol edit as JClaw switches the protocol",
                        new Reset("{\"protocol\":\"AUTOMATIC\"}", "saveProtocolSwitch",
                                id -> new Object[] {id, "discover refused"}, row -> {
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

        var answer = editWhileAWriteHoldsTheRow(id, reset.method(), reset.args().apply(id), reset.body());

        assertIsOk(answer);
        reset.check().accept(reload(id));
        reset.check().accept(stored(id));
    }

    @Test
    void anOperatorEditCommittedWhileAStatusWriteWaitsForTheRowKeepsBoth() throws InterruptedException {
        var id = seed();
        var renamed = "renamed-" + UUID.randomUUID().toString().substring(0, 8);
        var statusWrite = new AtomicReference<Thread>();

        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.name = renamed;
            row.configJson = OTHER_COMMAND;
            row.save();
            statusWrite.set(Thread.ofPlatform().start(() -> write("persistStatus", id, McpServer.Status.ERROR, EOF)));
            awaitAWriteWaitingOnThisTransaction();
        });
        statusWrite.get().join(TimeUnit.SECONDS.toMillis(10));

        assertFalse(statusWrite.get().isAlive(), "the status write finished");
        assertBothKept(renamed, "as read", reload(id));
        assertBothKept(renamed, "as stored", stored(id));
    }

    @Test
    void aStatusWriteCommittedWhileAnOperatorEditIsOpenIsKeptBesideTheEdit() {
        var id = seed();
        var renamed = "renamed-" + UUID.randomUUID().toString().substring(0, 8);

        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.name = renamed;
            row.configJson = OTHER_COMMAND;
            // Called inside a transaction, the write runs in one of its own and commits before the edit is saved.
            write("persistStatus", id, McpServer.Status.ERROR, EOF);
            row.save();
        });

        assertBothKept(renamed, "as read", reload(id));
        assertBothKept(renamed, "as stored", stored(id));
    }

    @Test
    void aStatusWriteWaitingOnAnotherWriteOfTheRowIsAppliedAfterIt() throws InterruptedException {
        var id = seed();
        write("persistStatus", id, McpServer.Status.ERROR, EOF);
        var statusWrite = new AtomicReference<Thread>();

        Tx.run(() -> {
            McpServer row = McpServer.findById(id);
            row.status = McpServer.Status.DISCONNECTED;
            row.lastError = null;
            row.save();
            statusWrite.set(Thread.ofPlatform().start(() -> write("persistStatus", id, McpServer.Status.ERROR, EOF)));
            awaitAWriteWaitingOnThisTransaction();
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

        AppClock.runWith(Clock.fixed(NOW, ZoneOffset.UTC),
                () -> write("persistStatus", id, McpServer.Status.CONNECTED, null));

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

        write("persistStatus", id, McpServer.Status.ERROR, fits + "b".repeat(past));

        assertEquals(fits, reload(id).lastError, "through the cache");
        assertEquals(fits, stored(id).lastError, "as stored");
    }

    @Test
    void aWriteForAServerDeletedBeforeItLeavesNoRow() {
        var id = seed();
        Tx.run(() -> ((McpServer) McpServer.findById(id)).delete());

        write("persistStatus", id, McpServer.Status.ERROR, EOF);
        var lines = EventLogger.captureForTest(() -> write("persistTurnedOff", id, TURNED_OFF));

        assertEquals(List.of(), lines.stream().filter(e -> e.category().equals("MCP_CONNECT")).toList(),
                "a server deleted first is no failed turn-off");
        assertNull(Tx.run(() -> McpServer.findById(id)));
        assertNull(Tx.run(() -> JPA.em().find(McpServer.class, id,
                Map.of("jakarta.persistence.cache.retrieveMode", CacheRetrieveMode.BYPASS))));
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
        Interceptor holdAfterLoad = new Interceptor() {
            @Override
            public boolean onLoad(Object entity, Object entityId, Object[] state, String[] names, Type[] types) {
                if (entity instanceof McpServer && Long.valueOf(id).equals(entityId)) {
                    var row = new HashMap<String, Object>();
                    for (int i = 0; i < names.length; i++) row.put(names[i], state[i]);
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

    /** Waits until another session waits on a row this transaction holds; H2 gives up such a wait after 2 s. */
    private void awaitAWriteWaitingOnThisTransaction() {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (((Number) JPA.em().createNativeQuery(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = SESSION_ID()")
                .getSingleResult()).intValue() == 0) {
            if (System.nanoTime() > deadline) fail("the status write never waited for the row");
            pause(5);
        }
    }

    private static void write(String method, Object... args) {
        var target = Arrays.stream(McpConnectionManager.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(method) && m.getParameterCount() == args.length)
                .findFirst().orElseThrow(() -> new AssertionError("no " + method + " taking " + args.length));
        target.setAccessible(true);
        try {
            target.invoke(null, args);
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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertFalse(thread.isAlive(), thread.getName() + " finished");
    }
}
