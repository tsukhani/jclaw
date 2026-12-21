import models.Conversation;
import models.InterruptedRequest;
import org.h2.api.Trigger;
import org.jspecify.annotations.Nullable;
import play.db.DB;
import play.db.jpa.JPA;
import services.InterruptedRequests;
import services.Tx;
import utils.AppClock;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;

/** A web conversation's Interrupted list, as earlier stops filled it, and a database that refuses to shorten it. */
public final class InterruptedRequestsFixture {

    /**
     * A files column that is no JSON list: the stop that drops its row past the limit deletes it, then fails reading
     * which staged files to delete with it.
     */
    public static final String UNREADABLE_FILES = "not a list of files";

    private InterruptedRequestsFixture() {}

    /**
     * Lists {@link InterruptedRequests#MAX} stopped requests on {@code convo}, "R1" the oldest and "R20" the newest, an
     * hour back, so the next stop drops R1. R1's files column holds {@code r1Files}; null for none.
     *
     * @return R1's id
     */
    public static long fillToTheLimit(Conversation convo, @Nullable String r1Files) {
        var first = AppClock.now().minus(Duration.ofHours(1));
        return Tx.run(() -> {
            Conversation managed = Conversation.findById(convo.id);
            long r1 = -1;
            for (int i = 1; i <= InterruptedRequests.MAX; i++) {
                var row = new InterruptedRequest();
                row.conversation = managed;
                row.agent = managed.agent;
                row.channelType = managed.channelType;
                row.peerId = managed.peerId;
                row.text = "R" + i;
                row.attachments = i == 1 ? r1Files : null;
                row.interruptedAt = first.plusSeconds(i);
                row.save();
                if (i == 1) r1 = row.id;
            }
            return r1;
        });
    }

    /** Writes {@link #UNREADABLE_FILES} into the files column of the listed request {@code id}. */
    public static void damageTheFilesOf(long id) {
        int updated = Tx.run(() -> JPA.em().createQuery("UPDATE InterruptedRequest r SET r.attachments = :files "
                + "WHERE r.id = :id").setParameter("files", UNREADABLE_FILES).setParameter("id", id).executeUpdate());
        if (updated != 1) throw new IllegalStateException("No interrupted request " + id + " to damage");
    }

    /**
     * Runs {@code body} while another connection holds the listed request {@code id}'s row by {@code SELECT … FOR
     * UPDATE}, in a transaction that ends only after {@code body}: a delete of that row waits out H2's lock timeout, then
     * fails, as when an open transaction holds it.
     */
    public static void lockingTheRowOf(long id, Consumer<RowLock> body) {
        try (var connection = DB.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (var lock = connection.prepareStatement(
                        "SELECT id FROM interrupted_request WHERE id = ? FOR UPDATE")) {
                    lock.setLong(1, id);
                    try (var row = lock.executeQuery()) {
                        if (!row.next()) throw new IllegalStateException("No interrupted request " + id + " to lock");
                    }
                }
                long session;
                try (var query = connection.createStatement(); var row = query.executeQuery("SELECT SESSION_ID()")) {
                    row.next();
                    session = row.getLong(1);
                }
                body.accept(new RowLock(connection, session));
            } finally {
                connection.rollback();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A row {@link #lockingTheRowOf} holds, on {@code connection}, whose H2 session is {@code session}. */
    public record RowLock(Connection connection, long session) {
        /** Waits until a statement of another session waits on this lock, as H2 reports it; fails after 30 s. */
        public void awaitWaitedOn() {
            await().atMost(Duration.ofSeconds(30)).until(() -> waiting() > 0);
        }

        private long waiting() throws SQLException {
            try (var query = connection.prepareStatement(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = ?")) {
                query.setLong(1, session);
                try (var row = query.executeQuery()) {
                    row.next();
                    return row.getLong(1);
                }
            }
        }
    }

    /** Runs {@code body} while every delete of the listed request {@code id} fails at once. */
    public static void refusingTheDeleteOf(long id, Runnable body) {
        holdingThenRefusingTheDeleteOf(id, delete -> {
            delete.refuse();
            body.run();
        });
    }

    /**
     * Runs {@code body} while every delete of the listed request {@code id} waits until {@code body} calls
     * {@link HeldDelete#refuse}, then fails, as a write that waits out a lock fails. {@code body} must see every such
     * delete end: H2 iterates the table's triggers around each row, so the trigger dropped after it would throw into a
     * delete still inside it.
     */
    public static void holdingThenRefusingTheDeleteOf(long id, Consumer<HeldDelete> body) {
        var delete = RefusedDelete.arm(id);
        Tx.run(() -> JPA.em().createNativeQuery("CREATE TRIGGER jf1019_refused_delete BEFORE DELETE ON "
                + "interrupted_request FOR EACH ROW CALL '" + RefusedDelete.class.getName() + "'").executeUpdate());
        try {
            body.accept(delete);
        } finally {
            delete.refuse();
            RefusedDelete.disarm();
            Tx.run(() -> JPA.em().createNativeQuery("DROP TRIGGER IF EXISTS jf1019_refused_delete").executeUpdate());
        }
    }

    /** A delete {@link RefusedDelete} holds; {@link #refuse} lets it fail. */
    public record HeldDelete(CountDownLatch reached, CountDownLatch release) {
        /** Whether a delete of the row came to wait on the hold within 30 s. */
        public boolean awaitReached() throws InterruptedException {
            return reached.await(30, TimeUnit.SECONDS);
        }

        public void refuse() {
            release.countDown();
        }
    }

    /**
     * An H2 trigger that, once {@link #arm armed} on a row of {@code interrupted_request}, holds each delete of that row
     * until released, then refuses it: a wait the test ends, where a lock {@link #lockingTheRowOf} holds ends only on
     * H2's lock timeout. Its state lives in the system properties for the reason {@code ApiSideIncludeTest.RowGate}
     * gives: H2 loads the class by name, into a copy whose static fields are not the test's.
     */
    public static final class RefusedDelete implements Trigger {
        private static final String GATE = "jf1019.refusedDelete";
        private int idColumn = -1;

        static HeldDelete arm(long id) {
            var delete = new HeldDelete(new CountDownLatch(1), new CountDownLatch(1));
            System.getProperties().put(GATE, new Object[] {id, delete.reached(), delete.release()});
            return delete;
        }

        static void disarm() {
            System.getProperties().remove(GATE);
        }

        @Override
        public void init(Connection conn, String schemaName, String triggerName, String tableName, boolean before,
                         int type) throws SQLException {
            try (var columns = conn.getMetaData().getColumns(null, schemaName, tableName, "ID")) {
                if (!columns.next()) throw new SQLException("RefusedDelete found no ID column on " + tableName);
                idColumn = columns.getInt("ORDINAL_POSITION") - 1;
            }
        }

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            if (!(System.getProperties().get(GATE) instanceof Object[] gate)
                    || !(oldRow[idColumn] instanceof Number id) || id.longValue() != (long) gate[0]) {
                return;
            }
            ((CountDownLatch) gate[1]).countDown();
            try {
                if (!((CountDownLatch) gate[2]).await(60, TimeUnit.SECONDS)) {
                    throw new SQLException("RefusedDelete was never released");
                }
            } catch (InterruptedException e) {
                // The flag stays clear: this is H2's own thread, inside the statement.
                throw new SQLException("RefusedDelete's wait was interrupted", e);
            }
            throw new SQLException("The delete of interrupted request " + id + " is refused");
        }
    }
}
