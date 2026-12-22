import com.zaxxer.hikari.HikariDataSource;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.test.UnitTest;
import services.telemetry.OtelRuntime;
import services.telemetry.TelemetryDataSource;
import utils.LatencyTrace;

import javax.sql.DataSource;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;


/**
 * JDBC spans through {@code db.factory} (JCLAW-1164): the pool draws from the raw driver
 * datasource while export is off and from the instrumented one while it is on, and a
 * statement run under a turn is a CLIENT span beneath it.
 */
class JdbcSpansTest extends UnitTest {

    private static final AttributeKey<String> DB_SYSTEM_NAME = AttributeKey.stringKey("db.system.name");
    private static final AttributeKey<String> DB_QUERY_TEXT = AttributeKey.stringKey("db.query.text");

    @BeforeEach
    void lock() {
        TelemetryDefaults.reset();
        OtelRuntime.init();
    }

    @AfterEach
    void unlock() {
        TelemetryDefaults.reset();
    }

    private static TelemetryDataSource inner() {
        var pool = (HikariDataSource) DB.getDataSource();
        return (TelemetryDataSource) pool.getDataSource();
    }

    private static void selectOnce() {
        selectOnce(DB.getDataSource());
    }

    private static void selectOnce(DataSource pool) {
        try (var connection = pool.getConnection();
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT CURRENT_DATE")) {
            assertTrue(rows.next());
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void thePoolDrawsFromTheRawDatasourceWhileExportIsOff() {
        assertFalse(inner().instrumented());
    }

    @Test
    void aStatementUnderATurnIsAClientSpanBeneathIt() {
        var spans = OtelRuntime.captureForTest(() -> {
            assertTrue(inner().instrumented(), "export on switches the pool to instrumented connections");
            var trace = LatencyTrace.forTurn("web", null);
            try (var _ = LatencyTrace.bind(trace)) {
                selectOnce();
            }
            trace.end();
        });
        assertFalse(inner().instrumented(), "export off again switches it back");

        var turn = spans.stream().filter(s -> s.getName().equals("turn")).findFirst().orElseThrow();
        var queries = spans.stream()
                .filter(s -> s.getKind() == SpanKind.CLIENT
                        && "SELECT CURRENT_DATE".equals(s.getAttributes().get(DB_QUERY_TEXT))
                        && turn.getSpanContext().getSpanId().equals(s.getParentSpanContext().getSpanId()))
                .toList();
        assertEquals(1, queries.size(), () -> "query spans under the turn in " + describe(spans));
        assertEquals("h2database", queries.getFirst().getAttributes().get(DB_SYSTEM_NAME), "the semconv well-known name for H2");
    }

    /** JF-648: the pool a DEV restart keeps still follows the switch, on and off. */
    @Test
    void aPoolWhoseDatasourceIsAnOlderClassLoadersIsSwitchedOnAndOff() throws Exception {
        var exporter = InMemorySpanExporter.create();
        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                     .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build();
             // The switch holds one connection while it opens the next.
             var kept = DevReloadPool.open(2)) {
            assertFalse(kept.getDataSource() instanceof TelemetryDataSource, "the class must be another loader's, or the test proves nothing");

            selectOnce(kept);
            assertEquals(List.of(), queries(exporter), "no span before the switch");

            TelemetryDataSource.attachTo(kept, sdk);
            selectOnce(kept);
            assertEquals(List.of("SELECT CURRENT_DATE"), queries(exporter), "one span while it is on");

            TelemetryDataSource.attachTo(kept, null);
            selectOnce(kept);
            assertEquals(List.of("SELECT CURRENT_DATE"), queries(exporter), "no further span once it is off");
        }
    }

    /** JF-921: a connection Hikari starts making while tracing is on, and finishes after it is off, joins untraced. */
    @Test
    void aConnectionMadeAcrossASwitchOffJoinsThePoolUntraced() throws Exception {
        var exporter = InMemorySpanExporter.create();
        var refill = new HeldRefill();
        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                     .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build();
             var kept = DevReloadPool.open(2, refill::around)) {
            refill.pool = kept;
            selectOnce(kept);

            TelemetryDataSource.attachTo(kept, sdk);
            assertTrue(refill.held.await(10, TimeUnit.SECONDS),
                    "Hikari started no traced connection in the background, so the switch-off below races nothing");
            selectOnce(kept);

            TelemetryDataSource.attachTo(kept, null);
            selectOnce(kept);
            assertNull(refill.holdFailed.get(), "the switch-off waited for the held connection");
            assertEquals(List.of("SELECT CURRENT_DATE"), queries(exporter), "only the statement run while it was on is a span");
        }
    }

    /**
     * A {@link DevReloadPool}'s driver datasource that holds the first connection Hikari makes in the background while
     * tracing is on until a thread waits for a connection, as a switch-off does: what a stalled CI agent did by chance.
     */
    private static final class HeldRefill implements DataSource {
        final CountDownLatch held = new CountDownLatch(1);
        final AtomicReference<Throwable> holdFailed = new AtomicReference<>();
        volatile HikariDataSource pool;
        private volatile DataSource raw;
        private final AtomicBoolean armed = new AtomicBoolean(true);

        DataSource around(DataSource driver) {
            raw = driver;
            return this;
        }

        @Override
        public Connection getConnection() throws SQLException {
            holdABackgroundTracedConnection();
            return raw.getConnection();
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            holdABackgroundTracedConnection();
            return raw.getConnection(username, password);
        }

        private void holdABackgroundTracedConnection() throws SQLException {
            var p = pool;
            // Hikari's own adder thread, with nobody waiting: a refill, not a borrower's connection.
            if (p == null || !Thread.currentThread().getName().endsWith("connection-adder")) return;
            var running = p.getHikariPoolMXBean();
            if (running.getThreadsAwaitingConnection() > 0 || !tracing(p) || !armed.compareAndSet(true, false)) return;
            held.countDown();
            try {
                AwaitFixture.await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(10))
                        .untilAsserted(() -> assertTrue(running.getThreadsAwaitingConnection() > 0,
                                "nothing waited for a connection while Hikari's refill was held"));
            } catch (Throwable t) {
                // Hikari's adder thread: a failure thrown here would only fail the refill, not the test.
                holdFailed.set(t);
            }
        }

        // Another loader's TelemetryDataSource: asked by name.
        private static boolean tracing(HikariDataSource pool) throws SQLException {
            var inner = TelemetryDataSource.behind(pool);
            try {
                return (boolean) inner.getClass().getMethod("instrumented").invoke(inner);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return raw.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            raw.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            raw.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return raw.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return raw.getParentLogger();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return raw.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return raw.isWrapperFor(iface);
        }
    }

    private static List<String> queries(InMemorySpanExporter exporter) {
        return exporter.getFinishedSpanItems().stream()
                .filter(s -> s.getKind() == SpanKind.CLIENT)
                .map(s -> s.getAttributes().get(DB_QUERY_TEXT))
                .filter("SELECT CURRENT_DATE"::equals)
                .toList();
    }

    private static String describe(List<SpanData> spans) {
        var sb = new StringBuilder();
        for (var s : spans) {
            sb.append("\n  ").append(s.getName()).append(" kind=").append(s.getKind())
              .append(" id=").append(s.getSpanContext().getSpanId())
              .append(" parent=").append(s.getParentSpanContext().getSpanId())
              .append(" attrs=").append(s.getAttributes().asMap());
        }
        return sb.toString();
    }
}
