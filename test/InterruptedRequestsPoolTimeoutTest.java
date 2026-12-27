import com.zaxxer.hikari.HikariDataSource;
import models.Conversation;
import models.InterruptedRequest;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.InterruptedRequests;
import services.Tx;
import utils.AppClock;

import java.lang.reflect.InvocationTargetException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The stop's drop of the interrupted requests past twenty, when the pool has no connection to give it (JF-1382). The
 * stop calls the drop after it has cancelled its turn and catches any RuntimeException the drop throws, logging it;
 * StreamingTurnEngineTest shows a drop that fails slowly, on H2's lock timeout, leaves the turn's end within 1 s.
 */
public class InterruptedRequestsPoolTimeoutTest extends UnitTest {

    @Test
    void aDropThatFindsThePoolExhaustedFailsOnHikarisTimeoutAsARuntimeExceptionAndDropsNothing() throws Exception {
        var convo = Tx.run(() -> ConversationService.create(AgentService.create(
                "jf1382-" + UUID.randomUUID().toString().substring(0, 8), "openrouter", "gpt-4.1", null, null, false),
                "web", "web-jf1382-" + UUID.randomUUID()));
        InterruptedRequestsFixture.fillToTheLimit(convo, null);
        Tx.run(() -> {
            var row = new InterruptedRequest();
            Conversation managed = Conversation.findById(convo.id);
            row.conversation = managed;
            row.agent = managed.agent;
            row.channelType = managed.channelType;
            row.peerId = managed.peerId;
            row.text = "Stopped";
            row.interruptedAt = AppClock.now();
            return row.save();
        });
        var drop = InterruptedRequests.class.getDeclaredMethod("dropOverLimit", Long.class);
        drop.setAccessible(true);

        var pool = (HikariDataSource) DB.getDataSource();
        var running = pool.getHikariPoolMXBean();
        var config = pool.getHikariConfigMXBean();
        // The running pool reads its own copy of the timeout, which its housekeeper refreshes from the config every
        // 30 s. Set both, or a refresh landing inside the test makes the drop wait the test pool's whole 10 s.
        var timeoutField = Class.forName("com.zaxxer.hikari.pool.PoolBase").getDeclaredField("connectionTimeout");
        timeoutField.setAccessible(true);
        long timeout = timeoutField.getLong(running);
        long configured = config.getConnectionTimeout();
        List<Connection> held = new ArrayList<>();
        Throwable thrown;
        config.setConnectionTimeout(250);
        timeoutField.setLong(running, 250);
        try {
            // Every connection the pool can make is the test's, so none comes back to the drop while it waits.
            AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> {
                try {
                    held.add(pool.getConnection());
                } catch (SQLException _) {
                    // a connection another thread holds; taken once it comes back
                }
                return held.size() == pool.getMaximumPoolSize();
            });
            thrown = assertThrows(InvocationTargetException.class, () -> drop.invoke(null, convo.id)).getCause();
        } finally {
            for (var connection : held) connection.close();
            config.setConnectionTimeout(configured);
            timeoutField.setLong(running, timeout);
        }

        assertInstanceOf(RuntimeException.class, thrown, "the stop catches only a RuntimeException from its drop");
        Throwable cause = thrown;
        while (cause != null && !(cause instanceof SQLTransientConnectionException)) cause = cause.getCause();
        assertNotNull(cause, () -> "no pool timeout under " + thrown);
        var timedOut = Pattern.compile(Pattern.quote(pool.getPoolName())
                + " - Connection is not available, request timed out after (\\d+)ms \\(.*").matcher(cause.getMessage());
        assertTrue(timedOut.matches(), cause::getMessage);
        long waited = Long.parseLong(timedOut.group(1));
        assertTrue(waited >= 250 && waited < timeout, () -> "the drop waited " + waited + " ms, not the shortened timeout");
        // Hibernate's wrapping of it, which the stop's warning carries.
        assertEquals("Unable to acquire JDBC Connection [" + cause.getMessage() + "] [n/a]", thrown.getMessage());
        assertEquals(InterruptedRequests.MAX + 1, InterruptedRequests.list(convo.id).size(),
                "the drop failed before it claimed or deleted a row, so R1 stays listed");
    }
}
