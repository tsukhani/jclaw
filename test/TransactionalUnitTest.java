import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import play.db.jpa.JPA;
import play.test.UnitTest;

/**
 * A unit test whose every test runs in one transaction of its own, opened before the subclass's
 * {@code @BeforeEach} methods and committed after its {@code @AfterEach} ones. For a class that calls
 * code expecting its caller's transaction, as a request or a job holds one: under
 * {@code play.test.transaction=none} the runner opens none for a test.
 *
 * <p>Another thread reads only what this transaction has committed, so a test that hands rows to one
 * commits them first with {@code JPA.em().getTransaction().commit()} and then {@code begin()}s again.
 * A seed or read that must commit or look apart from this transaction, leaving its writes as they are,
 * goes through {@link SeparateTx}. Code that runs on a thread of its own in production, a turn, a fire or
 * a tool call, runs on one here too, or its {@code Tx.run} calls join this transaction.
 * A functional test opens none of these: its seeds go through {@code Tx.run}, which commits before
 * the request it sends.
 */
public abstract class TransactionalUnitTest extends UnitTest {

    @BeforeEach
    final void openTestTransaction() {
        JPA.startTx(JPA.DEFAULT, false);
    }

    @AfterEach
    final void closeTestTransaction() {
        JPA.closeTx(JPA.DEFAULT);
    }
}
