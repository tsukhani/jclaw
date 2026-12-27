import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogQuery;
import services.EventLogQuery.Counts;
import services.EventLogQuery.Plan;

import java.util.Map;

class EventLogQueryTest extends UnitTest {

    /** {@code matching} events of one category, the rest of 1,000 in another, all at INFO. */
    private static Counts thousandWith(long matching) {
        return new Counts(Map.of("tool", Map.of("INFO", matching), "other", Map.of("INFO", 1000 - matching)));
    }

    @Test
    void aCategoryHoldingMoreThanTwoPercentWalksTheTimestampIndex() {
        var counts = thousandWith(21);
        assertEquals(1000, counts.total());
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(counts, "tool", null));
    }

    @Test
    void aCategoryHoldingExactlyTwoPercentKeepsTheDatabasesPlan() {
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(thousandWith(20), "tool", null));
    }

    @Test
    void aLevelIsJudgedAcrossEveryCategory() {
        var over = new Counts(Map.of("tool", Map.of("INFO", 900L, "WARN", 11L), "llm", Map.of("INFO", 79L, "WARN", 10L)));
        var at = new Counts(Map.of("tool", Map.of("INFO", 900L, "WARN", 10L), "llm", Map.of("INFO", 80L, "WARN", 10L)));
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(over, null, "WARN"));
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(at, null, "WARN"));
    }

    @Test
    void aCategoryAndLevelTogetherAreJudgedByThePairNotTheCategory() {
        var counts = new Counts(Map.of("tool", Map.of("INFO", 979L, "ERROR", 20L), "llm", Map.of("ERROR", 1L)));
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(counts, "tool", "INFO"));
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(counts, "tool", "ERROR"));
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(counts, null, "ERROR"));
    }

    @Test
    void noCategoryOrLevelKeepsTheDatabasesPlan() {
        var counts = thousandWith(1000);
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(counts, null, null));
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(counts, "", " "));
    }

    @Test
    void aBlankLevelBesideACategoryCountsEveryLevelOfIt() {
        var counts = new Counts(Map.of("tool", Map.of("INFO", 15L, "WARN", 6L), "other", Map.of("INFO", 979L)));
        assertEquals(21, counts.matching("tool", ""));
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(counts, "tool", ""));
    }

    @Test
    void aBlankCategoryCountsTheLevelInEveryCategory() {
        var counts = new Counts(Map.of("tool", Map.of("INFO", 15L, "WARN", 6L), "other", Map.of("INFO", 979L)));
        assertEquals(994, counts.matching(null, "INFO"));
        assertEquals(6, counts.matching(" ", "WARN"));
        assertEquals(1000, counts.matching(null, null));
    }

    @Test
    void aCategoryTheCountsHaveNotSeenKeepsTheDatabasesPlan() {
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(thousandWith(500), "new", null));
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(new Counts(Map.of()), "tool", null));
    }
}
