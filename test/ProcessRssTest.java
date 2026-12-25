import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.ProcessRss;

/**
 * macOS process memory comes from {@code footprint}'s {@code phys_footprint} line and from
 * nothing else on that output: not its rounded summary, not the peak.
 */
class ProcessRssTest extends UnitTest {

    /** {@code footprint -p <pid> -f bytes --noCategories} as macOS prints it, pid replaced. */
    private static final String OUTPUT = """
            ======================================================================
            java [4242]: 64-bit    Footprint: 1615317392 B (16384 bytes per page)
            ======================================================================

            Auxiliary data:
                phys_footprint: 1615317392 B
                phys_footprint_peak: 2097531664 B

            """;

    @Test
    void readsThePhysFootprintLine() {
        assertEquals(1_615_317_392L, ProcessRss.parseFootprint(OUTPUT));
    }

    @Test
    void readsNothingFromEmptyOutput() {
        assertNull(ProcessRss.parseFootprint(""));
    }

    @Test
    void takesNeitherTheSummaryLineNorThePeakForTheFootprint() {
        var withoutTheLine = OUTPUT.replace("    phys_footprint: 1615317392 B\n", "");
        assertNull(ProcessRss.parseFootprint(withoutTheLine));
    }

    /** The default format rounds to MB, which this must not read as bytes. */
    @Test
    void readsNothingFromAUnitOtherThanBytes() {
        assertNull(ProcessRss.parseFootprint("    phys_footprint: 1541 MB\n"));
    }

    @Test
    void readsNothingFromANonNumericValue() {
        assertNull(ProcessRss.parseFootprint("    phys_footprint: many B\n"));
    }

    @Test
    void readsNothingFromAValueBeyondALong() {
        assertNull(ProcessRss.parseFootprint("    phys_footprint: 99999999999999999999 B\n"));
    }
}
