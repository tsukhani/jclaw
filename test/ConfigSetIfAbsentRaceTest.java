import models.Config;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.Tx;

import java.util.concurrent.CountDownLatch;

/**
 * {@link ConfigService#setIfAbsent} losing the insert race, forced rather than left to timing: the winner holds its
 * insert uncommitted until the loser's insert is running into it.
 */
class ConfigSetIfAbsentRaceTest extends UnitTest {

    @Test
    void theLoserOfAForcedInsertRaceGetsFalseAndTheWinnersValueStands() {
        var key = "jf1084.setifabsent-race." + System.nanoTime();
        var winnerInserted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var winner = RaceFixture.fork(() -> Tx.run(() -> {
            var won = ConfigService.setIfAbsent(key, "winner");
            winnerInserted.countDown();
            RaceFixture.awaitLatch(release);
            return won;
        }));
        RaceFixture.awaitLatch(winnerInserted);

        var loser = RaceFixture.fork(() -> ConfigService.setIfAbsent(key, "loser"));
        // Past findByKey, which cannot see the winner's uncommitted row: held on it at the insert.
        RaceFixture.awaitInsertRunningInto("config");
        release.countDown();

        assertTrue(winner.join());
        assertFalse(loser.join());
        assertEquals("winner", Tx.run(() -> {
            var config = Config.findByKey(key);
            return config == null ? null : config.value;
        }));
    }
}
