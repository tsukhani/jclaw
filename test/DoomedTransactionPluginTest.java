import jakarta.persistence.PersistenceException;
import models.EventLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.mvc.results.BadRequest;
import play.mvc.results.Error;
import play.mvc.results.Forbidden;
import play.mvc.results.NotFound;
import play.mvc.results.Redirect;
import play.mvc.results.RenderBinary;
import play.mvc.results.RenderJson;
import play.mvc.results.Result;
import play.mvc.results.Status;
import play.mvc.results.Unauthorized;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.DoomedTransaction;
import services.DoomedTransactionPlugin;
import services.EventLogger;
import services.Tx;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * JF-1084: a request whose transaction an error caught inside it doomed answers 500 in place of a success, which the
 * fork would otherwise roll back silently while the success went out. The requests go through the real framework, so
 * they prove the plugin's registration and that its hooks run inside the request's transaction; the doom is a real
 * database error the seam's hook catches there. The rows that need the hooks' order alone drive them directly.
 */
class DoomedTransactionPluginTest extends FunctionalTest {

    private static final String DOOMED_BODY =
            "{\"type\":\"error\",\"code\":\"internal_error\",\"message\":\"" + DoomedTransaction.MESSAGE + "\"}";

    private static final String OWN_ANSWER = "the result's own answer";

    private static final String ACTION = "DoomedTransactionPluginTest.applied";

    private String category;

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        category = "doomed-request-" + System.nanoTime();
    }

    @AfterEach
    void tearDown() {
        DoomedTransactionPlugin.beforeVerdictForTest(null);
    }

    @Test
    void aRequestThatWroteAndThenDoomedItsTransactionAndAnswers200Answers500WithTheMessageAndSavesNothing() {
        assertIsOk(GET("/api/status"));

        var response = new Http.Response[1];
        var logged = EventLogger.captureMatchingForTest(
                e -> Tx.CATEGORY.equals(e.category()) && e.message().startsWith("ApiController.status "),
                _ -> response[0] = doomed(() -> GET("/api/status")));

        assertEquals(500, response[0].status.intValue());
        assertContentType("application/json", response[0]);
        assertEquals(DOOMED_BODY, getContent(response[0]));
        assertEquals(0L, savedRows());
        assertEquals(List.of("ERROR ApiController.status answered 500: " + DoomedTransaction.MESSAGE),
                logged.stream().map(e -> e.level() + " " + e.message()).toList());
    }

    @Test
    void aReadOnlyRequestThatCatchesADatabaseErrorAnswersItsOwn200() {
        var control = GET("/api/status");
        assertIsOk(control);
        DoomedTransactionPlugin.beforeVerdictForTest(() -> {
            EventLog.count("category = ?1", category);
            doomWithACaughtDatabaseError();
        });
        var response = new Http.Response[1];
        List<EventLogger.Captured> logged;
        try {
            logged = EventLogger.captureMatchingForTest(
                    e -> Tx.CATEGORY.equals(e.category()) && e.message().startsWith("ApiController.status "),
                    _ -> response[0] = GET("/api/status"));
        } finally {
            DoomedTransactionPlugin.beforeVerdictForTest(null);
        }

        assertIsOk(response[0]);
        assertEquals(getContent(control), getContent(response[0]));
        assertEquals(List.of(), logged);
    }

    @Test
    void aDoomedLoginAnswers500WithoutTheSessionCookieItsSuccessSet() {
        var response = doomed(() -> POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"changeme\"}"));

        assertEquals(500, response.status.intValue());
        assertEquals(DOOMED_BODY, getContent(response));
        assertNull(response.cookies.get("PLAY_SESSION"), "the session describes a login that was not saved");
        var control = POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}");
        assertIsOk(control);
        assertNotNull(control.cookies.get("PLAY_SESSION"), "control: a login that saves sets the session cookie");
    }

    @Test
    void aDoomedRedirectAnswers500WithoutItsLocation() throws Throwable {
        var response = applied(true, new Redirect("/next"), _ -> {});

        assertEquals(500, response.status.intValue());
        assertEquals(DOOMED_BODY, response.out.toString(StandardCharsets.UTF_8));
        assertEquals(Map.of("Cache-Control", "no-store"), headers(response));
    }

    @Test
    void aDoomedDownloadAnswers500ClosingItsStreamAndDroppingItsFileAndCacheHeaders() throws Throwable {
        var closed = new AtomicBoolean();
        var stream = new ByteArrayInputStream("bytes".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() {
                closed.set(true);
            }
        };

        var response = applied(true, new RenderBinary(stream, "report.txt", 5L),
                r -> r.cacheFor("\"v1\"", "1h", 0L));

        assertEquals(500, response.status.intValue());
        assertEquals("application/json; charset=utf-8", response.contentType,
                "the JSON error must not go out under the download's text/plain");
        assertEquals(DOOMED_BODY, response.out.toString(StandardCharsets.UTF_8));
        assertNull(response.direct, "the 500 must not send the download's stream");
        assertTrue(closed.get(), "the stream nobody will read again was left open");
        assertEquals(Map.of("Cache-Control", "no-store"), headers(response));
    }

    @Test
    void aDoomedChunkedAnswerKeepsWhatItSentAndOnlyLogs() throws Throwable {
        var events = EventLogger.captureForTest(() -> {
            try {
                var response = applied(true, new RenderJson("{}"), r -> r.chunked = true);

                assertEquals(200, response.status.intValue());
                assertEquals("{}" + OWN_ANSWER, response.out.toString(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                throw new AssertionError(t);
            }
        });

        assertEquals(List.of("ERROR " + ACTION + " had sent its answer: " + DoomedTransaction.MESSAGE),
                events.stream().filter(e -> Tx.CATEGORY.equals(e.category()))
                        .map(e -> e.level() + " " + e.message()).toList());
    }

    @Test
    void aTransactionDoomedAfterTheVerdictStillAnswers500() throws Throwable {
        var response = applied(false, new RenderJson("{}"), _ -> {});

        assertEquals(500, response.status.intValue());
        assertEquals(DOOMED_BODY, response.out.toString(StandardCharsets.UTF_8));
    }

    /** A WebSocket action is invoked with a request and no response (play1 WebSocketInvoker). */
    @Test
    void aDoomedWebSocketActionWithNoResponseIsLeftAlone() throws Throwable {
        var plugin = new DoomedTransactionPlugin();
        var request = newRequest();
        request.action = ACTION;
        Http.Request.current.set(request);
        Http.Response.current.remove();
        try {
            JPA.withTransaction("default", false, () -> {
                writeThenDoom();
                plugin.onActionInvocationResult(new RenderJson("{}"));
                plugin.afterActionInvocation();
                return null;
            });

            assertEquals(Map.of(), request.args);
        } finally {
            Http.Request.current.remove();
        }
    }

    @Test
    void aRequestThatDoomsItsTransactionAndAnswers404KeepsItsAnswer() {
        var control = GET("/api/jf1084-no-such-route");
        assertEquals(404, control.status.intValue());

        var response = doomed(() -> GET("/api/jf1084-no-such-route"));

        assertEquals(404, response.status.intValue());
        assertEquals(getContent(control), getContent(response));
        assertEquals(0L, savedRows());
    }

    @Test
    void aRequestThatDoomsItsTransactionAndAnswersWithPlaysBadRequestKeepsItsAnswer() {
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
        var control = POST("/api/mcp-servers", "application/json", "not json");
        assertEquals(400, control.status.intValue());

        var response = doomed(() -> POST("/api/mcp-servers", "application/json", "not json"));

        assertEquals(400, response.status.intValue());
        assertEquals(getContent(control), getContent(response));
        assertEquals(0L, savedRows());
    }

    static Stream<Arguments> errorResults() {
        return Stream.of(
                Arguments.of(new Error("boom"), 500),
                Arguments.of(new NotFound("gone"), 404),
                Arguments.of(new BadRequest("bad"), 400),
                Arguments.of(new Forbidden("no"), 403),
                Arguments.of(new Unauthorized("who"), 401),
                Arguments.of(new Status(409), 409));
    }

    /** At the verdict an error result has not set its status yet: it is the result, not the status, that says so. */
    @ParameterizedTest
    @MethodSource("errorResults")
    void aDoomedTransactionLeavesAnErrorResultsAnswerAsItIs(Result result, int status) throws Throwable {
        var response = invoke(result, 200, status);

        assertEquals(status, response.status.intValue());
        assertEquals(OWN_ANSWER, response.out.toString(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @CsvSource({"399, 500", "400, 400"})
    void aSuccessResultIsReplacedOnlyWhenItsStatusIsBelow400(int status, int answered) throws Throwable {
        var response = invoke(new RenderJson("{}"), status, status);

        assertEquals(answered, response.status.intValue());
        assertEquals(answered == 500 ? DOOMED_BODY : OWN_ANSWER, response.out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theVerdictOnARequestThatNeverTouchedTheDatabaseOpensNoEntityManagerAndKeepsItsSuccess() throws Throwable {
        var plugin = new DoomedTransactionPlugin();
        var response = newResponse();
        Http.Request.current.set(newRequest());
        Http.Response.current.set(response);
        try {
            var context = JPA.withTransaction("default", false, () -> {
                plugin.onActionInvocationResult(new RenderJson("{}"));
                response.out.writeBytes("{}".getBytes(StandardCharsets.UTF_8));
                plugin.afterActionInvocation();
                return JPA.currentEntityManager.get().get(JPA.DEFAULT);
            });

            assertFalse(context.materialized, "the verdict opened an entity manager the request never asked for");
            assertEquals(200, response.status.intValue());
            assertEquals("{}", response.out.toString(StandardCharsets.UTF_8));
        } finally {
            Http.Request.current.remove();
            Http.Response.current.remove();
        }
    }

    /** {@code request} with the seam saving a row of this test's, then dooming the request's transaction. */
    private Http.Response doomed(Supplier<Http.Response> request) {
        var cat = category;
        DoomedTransactionPlugin.beforeVerdictForTest(() -> {
            var row = new EventLog();
            row.timestamp = Instant.now();
            row.level = "INFO";
            row.category = cat;
            row.message = "saved by a doomed request";
            row.save();
            doomWithACaughtDatabaseError();
        });
        try {
            return request.get();
        } finally {
            DoomedTransactionPlugin.beforeVerdictForTest(null);
        }
    }

    private long savedRows() {
        return Tx.run(() -> EventLog.count("category = ?1", category));
    }

    /**
     * The plugin's hooks around {@code result} as the action invoker calls them, in a transaction that saved a row and
     * that an error caught inside it then doomed: the response holds {@code statusBefore} at the verdict, and the
     * result's apply sets {@code statusAfter} and writes its own answer.
     */
    private static Http.Response invoke(Result result, int statusBefore, int statusAfter) throws Throwable {
        var plugin = new DoomedTransactionPlugin();
        var request = newRequest();
        request.action = "DoomedTransactionPluginTest.invoke";
        var response = newResponse();
        response.status = statusBefore;
        Http.Request.current.set(request);
        Http.Response.current.set(response);
        try {
            JPA.withTransaction("default", false, () -> {
                writeThenDoom();
                plugin.onActionInvocationResult(result);
                response.status = statusAfter;
                response.out.writeBytes(OWN_ANSWER.getBytes(StandardCharsets.UTF_8));
                plugin.afterActionInvocation();
                return null;
            });
            return response;
        } finally {
            Http.Request.current.remove();
            Http.Response.current.remove();
        }
    }

    /**
     * The plugin's hooks around {@code result} as the action invoker calls them, the result's own apply and answer
     * between them, on a response {@code setUp} prepared, in a transaction that saves a row and that an error caught
     * inside it then dooms, before the verdict when {@code doomFirst} and after it otherwise.
     */
    private static Http.Response applied(boolean doomFirst, Result result, Consumer<Http.Response> setUp)
            throws Throwable {
        var plugin = new DoomedTransactionPlugin();
        var request = newRequest();
        request.action = ACTION;
        var response = newResponse();
        setUp.accept(response);
        Http.Request.current.set(request);
        Http.Response.current.set(response);
        try {
            JPA.withTransaction("default", false, () -> {
                if (doomFirst) writeThenDoom();
                plugin.onActionInvocationResult(result);
                result.apply(request, response);
                response.out.writeBytes(OWN_ANSWER.getBytes(StandardCharsets.UTF_8));
                if (!doomFirst) writeThenDoom();
                plugin.afterActionInvocation();
                return null;
            });
            return response;
        } finally {
            Http.Request.current.remove();
            Http.Response.current.remove();
        }
    }

    private static Map<String, String> headers(Http.Response response) {
        return response.headers.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> e.getValue().value()));
    }

    /** A saved row, then a doom: only a doomed transaction that saved or tried to save something answers 500. */
    private static void writeThenDoom() {
        var row = new EventLog();
        row.timestamp = Instant.now();
        row.level = "INFO";
        row.category = "doomed-plugin-test";
        row.message = "saved before the doom";
        row.save();
        doomWithACaughtDatabaseError();
    }

    private static void doomWithACaughtDatabaseError() {
        try {
            JPA.em().createNativeQuery("SELECT * FROM jf1084_no_such_table").getResultList();
            fail("control: the query must fail inside the database");
        } catch (PersistenceException _) {
            // Caught and carried on from, as the code this guards against does.
        }
    }
}
