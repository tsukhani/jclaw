import org.jetbrains.jetCheck.Generator;
import org.jetbrains.jetCheck.IntDistribution;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.LatencyStats;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * The hourly latency rollup gives the figures the raw samples give (JF-1520): samples split into groups, some kept as
 * samples and the rest as rollups, read back to the same count, sum, min, max, percentiles and chart buckets.
 */
class LatencyRollupPropertyTest extends UnitTest {

    /** A sample and the group it lands in; group 0 stays a raw sample, the others become rollup rows. */
    private record Sample(long valueMs, int group) {}

    // Below 2,048 ms every value is its own bucket; above, values share buckets; past an hour they are clamped.
    private static final Generator<Long> VALUES = Generator.anyOf(List.of(
            Generator.integers(0, 3_000).map(Integer::longValue),
            Generator.integers(0, 4_000_000).map(Integer::longValue),
            Generator.sampledFrom(0L, 1L, 2_047L, 2_048L, 2_049L, 3_600_000L, 3_600_001L, 9_000_000L)));

    private static final Generator<List<Sample>> SAMPLES = Generator.listsOf(IntDistribution.uniform(1, 120),
            Generator.from(env -> new Sample(env.generate(VALUES), env.generate(Generator.integers(0, 4)))));

    // 200 iterations: a few histograms each, well under a second in all.
    @Test
    void samplesSplitAcrossRollupsReadBackToTheFiguresTheSamplesGive() {
        PropertyInputs.check(200, SAMPLES, samples -> {
            var raw = new ArrayList<Long>();
            var groups = new ArrayList<List<Long>>();
            IntStream.range(0, 5).forEach(_ -> groups.add(new ArrayList<>()));
            for (var s : samples) {
                raw.add(s.valueMs());
                groups.get(s.group()).add(s.valueMs());
            }
            var merged = new LatencyStats.Segments();
            for (long v : groups.getFirst()) merged.sample("total", v);
            for (var group : groups.subList(1, groups.size())) {
                if (group.isEmpty()) continue;
                merged.rollup("total", group.stream().mapToLong(Long::longValue).sum(), LatencyStats.buckets(group));
            }
            assertEquals(LatencyStats.aggregate(Map.of("total", raw)).toString(), merged.toJson().toString(),
                    () -> "samples " + samples);
        });
    }

    @Test
    void bucketsWriteEachBucketsLowestValueOnceWithItsCountPastOne() {
        // 2,049 and 2,048 share a bucket at three significant digits, whose lowest value is 2,048.
        assertEquals("1,5:2,2048:2,3598336", LatencyStats.buckets(List.of(5L, 0L, 2_049L, 5L, 2_048L, 9_000_000L)));
    }
}
