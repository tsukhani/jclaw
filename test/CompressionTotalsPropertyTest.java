import controllers.ApiMetricsController.CompressionAlgorithmTotal;
import controllers.ApiMetricsController.CompressionResponse;
import controllers.ApiMetricsController.CompressionToolTotal;
import controllers.ApiMetricsController.CompressionTypeTotal;
import models.CompressionMetric;
import models.CompressionMetric.Kind;
import org.jetbrains.jetCheck.Generator;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.CompressionMetrics;
import services.Tx;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static utils.GsonHolder.GSON;

/**
 * {@code GET /api/metrics/compression} reads the hourly rollup and the raw rows of the window's partial first hour
 * (JF-659); whatever the window's start and the filters, its figures equal those computed straight from the events.
 */
class CompressionTotalsPropertyTest extends FunctionalTest {

    private static final Instant START = Instant.parse("2100-05-01T00:00:00Z");
    private static final String[] AGENTS = {"jf659p-a", "jf659p-b", "jf659p-c"};
    private static final String[] CHANNELS = {"jf659p-web", "jf659p-tg"};

    private record Query(Instant since, @Nullable String agentId, @Nullable String channel) {}

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    private static <T> T pick(Random random, T[] values) {
        return values[random.nextInt(values.length)];
    }

    private static <T> @Nullable T pickOrNull(Random random, T[] values, int nullOneIn) {
        return random.nextInt(nullOneIn) == 0 ? null : pick(random, values);
    }

    /**
     * 150 events over five hours from a fixed seed, at any nanosecond, so microsecond rounding meets the
     * window's edges; every grouped field is sometimes null, as rows saved before a field was recorded are.
     */
    private static List<CompressionMetric> recordEvents() {
        var random = new Random(659);
        var events = new ArrayList<CompressionMetric>();
        IntStream.range(0, 150).forEach(_ -> {
            var m = new CompressionMetric();
            int roll = random.nextInt(20);
            m.kind = roll < 12 ? Kind.COMPRESSION : roll < 15 ? Kind.INFLATION_GUARD : Kind.CCR_RETRIEVAL;
            m.agentId = m.kind == Kind.CCR_RETRIEVAL ? pickOrNull(random, AGENTS, 6) : pick(random, AGENTS);
            m.tokensBefore = random.nextInt(10_000);
            m.tokensAfter = random.nextInt(10_000);
            if (m.kind == Kind.CCR_RETRIEVAL) {
                m.algorithm = "ccr";
                m.ccrHit = random.nextInt(4) != 0;
                m.toolName = m.ccrHit ? pick(random, new String[]{"exec", "web_fetch"}) : null;
                m.resultHash = m.ccrHit ? pick(random, new String[]{"h1", "h2", "h3", "h4"}) : null;
            } else {
                m.channel = pickOrNull(random, CHANNELS, 4);
                m.contentType = pickOrNull(random, new String[]{"JSON", "CODE", "TEXT"}, 6);
                if (m.kind == Kind.COMPRESSION) {
                    m.algorithm = pickOrNull(random, new String[]{"json-smartcrush", "code-structural"}, 6);
                    m.toolName = pickOrNull(random, new String[]{"exec", "web_fetch"}, 5);
                    m.resultHash = pickOrNull(random, new String[]{"h1", "h2", "h3", "h4", "h5"}, 5);
                }
            }
            m.createdAt = START.plusNanos(Math.floorMod(random.nextLong(), 5 * 3600 * 1_000_000_000L));
            events.add(m);
        });
        Tx.run(() -> {
            for (var m : events) CompressionMetrics.record(m);
        });
        return events;
    }

    private static <K> List<Map.Entry<K, List<CompressionMetric>>> groupedNullsFirst(
            List<CompressionMetric> rows, Function<CompressionMetric, @Nullable K> key, Comparator<K> order) {
        var groups = new TreeMap<@Nullable K, List<CompressionMetric>>(Comparator.nullsFirst(order));
        for (var m : rows) groups.computeIfAbsent(key.apply(m), _ -> new ArrayList<>()).add(m);
        return List.copyOf(groups.entrySet());
    }

    private static long before(List<CompressionMetric> rows) {
        return rows.stream().mapToLong(m -> m.tokensBefore).sum();
    }

    private static long after(List<CompressionMetric> rows) {
        return rows.stream().mapToLong(m -> m.tokensAfter).sum();
    }

    /** The response the panel's semantics give, computed from the recorded events alone. */
    private static CompressionResponse expected(List<CompressionMetric> events, Query q) {
        Predicate<CompressionMetric> inWindow = m -> !m.createdAt.isBefore(q.since());
        Predicate<CompressionMetric> ofAgent = m -> q.agentId() == null || q.agentId().equals(m.agentId);
        Predicate<CompressionMetric> onChannel = m -> q.channel() == null || q.channel().equals(m.channel);
        var window = events.stream().filter(inWindow).toList();
        var compressions = window.stream().filter(m -> m.kind == Kind.COMPRESSION).filter(ofAgent).filter(onChannel).toList();
        var retrievals = window.stream().filter(m -> m.kind == Kind.CCR_RETRIEVAL).filter(ofAgent).toList();

        var hitResults = retrievals.stream().filter(m -> Boolean.TRUE.equals(m.ccrHit) && m.resultHash != null)
                .map(m -> m.resultHash).collect(Collectors.toUnmodifiableSet());
        var pairsByTool = new TreeMap<String, TreeSet<String>>();
        for (var m : compressions) {
            if (m.toolName != null && m.resultHash != null) {
                pairsByTool.computeIfAbsent(m.toolName, _ -> new TreeSet<>()).add(m.resultHash);
            }
        }

        return new CompressionResponse(q.since().toString(),
                window.stream().map(m -> m.agentId).filter(Objects::nonNull).distinct().sorted().toList(),
                window.stream().map(m -> m.channel).filter(Objects::nonNull).distinct().sorted().toList(),
                compressions.size(), before(compressions), after(compressions),
                window.stream().filter(m -> m.kind == Kind.INFLATION_GUARD).filter(ofAgent).filter(onChannel).count(),
                retrievals.size(), retrievals.stream().filter(m -> Boolean.TRUE.equals(m.ccrHit)).count(),
                groupedNullsFirst(compressions, m -> m.contentType, Comparator.<String>naturalOrder()).stream()
                        .map(e -> new CompressionTypeTotal(e.getKey(), before(e.getValue()), after(e.getValue())))
                        .toList(),
                groupedNullsFirst(compressions, m -> m.algorithm, Comparator.<String>naturalOrder()).stream()
                        .map(e -> new CompressionAlgorithmTotal(e.getKey(), e.getValue().size(), before(e.getValue()),
                                after(e.getValue())))
                        .toList(),
                pairsByTool.entrySet().stream()
                        .map(e -> new CompressionToolTotal(e.getKey(), e.getValue().size(),
                                e.getValue().stream().filter(hitResults::contains).count()))
                        .toList());
    }

    private static CompressionResponse read(Query q) {
        var url = new StringBuilder("/api/metrics/compression?since=").append(q.since());
        if (q.agentId() != null) url.append("&agentId=").append(URLEncoder.encode(q.agentId(), StandardCharsets.UTF_8));
        if (q.channel() != null) url.append("&channel=").append(URLEncoder.encode(q.channel(), StandardCharsets.UTF_8));
        var response = GET(url.toString());
        assertIsOk(response);
        return GSON.fromJson(getContent(response), CompressionResponse.class);
    }

    @Test
    void theTotalsEqualTheEventsInTheWindowForAnyStartAndFilter() {
        var events = recordEvents();
        // A start an hour either side of the events, on the hour a quarter of the time, at any nanosecond otherwise.
        var onTheHour = Generator.integers(-1, 6).map(h -> START.plusSeconds(h * 3600L));
        var anyInstant = Generator.zipWith(Generator.integers(-3600, 6 * 3600),
                Generator.sampledFrom(0, 1, 999, 1_000, 500_000, 999_999_999),
                (seconds, nanos) -> START.plusSeconds(seconds).plusNanos(nanos));
        var queries = Generator.from(env -> new Query(
                env.generate(Generator.frequency(1, onTheHour, 3, anyInstant)),
                env.generate(Generator.frequency(2, Generator.<@Nullable String>constant(null), 3, Generator.sampledFrom(
                        AGENTS[0], AGENTS[1], AGENTS[2], "jf659p-nobody"))),
                env.generate(Generator.frequency(2, Generator.<@Nullable String>constant(null), 1, Generator.sampledFrom(CHANNELS)))));

        // 60 reads, about 1.5 s with the seeding.
        PropertyInputs.check(60, queries, q -> assertEquals(expected(events, q), read(q), () -> "query " + q));
    }
}
