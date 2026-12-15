import models.WhatsAppAcceptedMessage;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.Tx;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * JCLAW-1520: {@link WhatsAppAcceptedMessage#claim} is the WhatsApp inbound dedup. Each claim runs
 * in its own transaction, and two racing claims run on threads of their own, as two webhook deliveries do.
 */
class WhatsAppAcceptedMessageTest extends UnitTest {

    private static String uniqueId() {
        return "wamid.claim-" + System.nanoTime();
    }

    /**
     * Whether claiming {@code id} won; a lost insert race is caught as the inbound dispatch catches it, outside the
     * claim's transaction.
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
    void aClaimRacingAnUncommittedClaimOfTheSameIdLoses() throws Exception {
        var id = uniqueId();
        var holderClaimed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = RaceFixture.fork(() -> Tx.run(() -> {
            var won = WhatsAppAcceptedMessage.claim(id, Instant.now());
            holderClaimed.countDown();
            RaceFixture.awaitLatch(release);
            return won;
        }));
        RaceFixture.awaitLatch(holderClaimed);

        var racer = RaceFixture.fork(() -> claim(id));
        // Past the pre-check, which cannot see the holder's uncommitted row: held on it at the insert.
        RaceFixture.awaitInsertRunningInto("whatsapp_accepted_message");
        release.countDown();

        assertTrue(holder.get(10, TimeUnit.SECONDS));
        assertFalse(racer.get(10, TimeUnit.SECONDS), "two concurrent deliveries of one id dispatch once");
    }
}
