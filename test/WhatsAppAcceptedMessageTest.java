import jakarta.persistence.PersistenceException;
import models.WhatsAppAcceptedMessage;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.Tx;

import java.sql.SQLException;
import java.time.Instant;

/**
 * JCLAW-1520: {@link WhatsAppAcceptedMessage#claim} is the WhatsApp inbound dedup. Each claim runs
 * in its own transaction; WhatsAppInboundTest races two deliveries of one id through the dispatch.
 */
class WhatsAppAcceptedMessageTest extends UnitTest {

    private static String uniqueId() {
        return "wamid.claim-" + System.nanoTime();
    }

    /**
     * Whether claiming {@code id} won; an {@code AlreadyClaimed} is caught outside the claim's transaction, as the
     * inbound dispatch catches it. The race that throws one is
     * {@code WhatsAppInboundTest.aDeliveryRacingAnUncommittedClaimOfItsIdIsDroppedAsADuplicate}.
     */
    private static boolean claim(String id) {
        try {
            return Tx.run(() -> WhatsAppAcceptedMessage.claim(id, Instant.now()));
        } catch (WhatsAppAcceptedMessage.AlreadyClaimed _) {
            return false;
        }
    }

    private static boolean isRecorded(String id) {
        return Tx.run(() -> WhatsAppAcceptedMessage.isRecorded(id));
    }

    @Test
    void theFirstClaimOfAnIdWinsAndEveryLaterOneLoses() {
        var id = uniqueId();
        assertFalse(isRecorded(id));

        assertTrue(claim(id));
        assertTrue(isRecorded(id));
        assertFalse(claim(id));
        assertFalse(claim(id));
    }

    @Test
    void distinctIdsAreClaimedIndependently() {
        var a = uniqueId();
        var b = uniqueId();

        assertTrue(claim(a));
        assertTrue(claim(b));
        assertFalse(isRecorded(uniqueId()));
    }

    @Test
    void aClaimThatFailsForAnotherReasonThrowsItAndIsNotADuplicate() {
        var id = overlongId("wamid.claim-");
        var thrown = assertThrows(PersistenceException.class, () -> claim(id));

        assertEquals(VALUE_TOO_LONG, sqlState(thrown),
                () -> "the database's own failure, not a doomed Tx.run: " + thrown);
    }

    /** SQLSTATE 22001, string data right truncation: what H2 reports for a value longer than its column. */
    static final String VALUE_TOO_LONG = "22001";

    /** An id one character longer than the wamid column holds, read from the schema, starting with {@code prefix}. */
    static String overlongId(String prefix) {
        int length = Tx.run(() -> (Number) JPA.em().createNativeQuery("SELECT CHARACTER_MAXIMUM_LENGTH"
                        + " FROM INFORMATION_SCHEMA.COLUMNS"
                        + " WHERE UPPER(TABLE_NAME) = 'WHATSAPP_ACCEPTED_MESSAGE' AND UPPER(COLUMN_NAME) = 'WAMID'")
                .getSingleResult()).intValue();
        return prefix + "x".repeat(length + 1 - prefix.length());
    }

    /** The SQLSTATE of the first {@link SQLException} in {@code e}'s cause chain, or null when there is none. */
    static @Nullable String sqlState(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) return sql.getSQLState();
        }
        return null;
    }
}
