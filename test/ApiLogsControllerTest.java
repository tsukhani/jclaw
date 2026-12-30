import com.google.gson.JsonParser;
import models.EventLog;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.EventLogQuery;
import services.EventLogQuery.Filter;
import services.EventLogQuery.Plan;
import services.Tx;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

class ApiLogsControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    private void login() {
        var resp = POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"changeme\"}");
        assertIsOk(resp);
    }

    /** Insert an EventLog row directly via JPA, inside {@code Tx.run}. Deliberately bypasses EventLogger, whose
     *  process-global `pending` queue reaches the table only when a flush writes its batch.
     *  @PrePersist fills timestamp + createdAt. */
    private static void seedEvent(String category, String message) {
        var e = new EventLog();
        e.level = "INFO";
        e.category = category;
        e.message = message;
        e.save();
    }

    @Test
    void listRequiresAuth() {
        assertEquals(401, GET("/api/logs").status.intValue());
    }

    @Test
    void listReturnsEnvelopeWithLimitAndOffset() {
        login();
        var resp = GET("/api/logs");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"events\""));
        assertTrue(body.contains("\"limit\":100"), "default limit is 100: " + body);
        assertTrue(body.contains("\"offset\":0"), "default offset is 0: " + body);
    }

    @Test
    void listAppliesCategoryFilter() {
        login();
        Tx.run(() -> {
            seedEvent("test-cat-A", "first entry");
            seedEvent("test-cat-B", "second entry");
        });
        var resp = GET("/api/logs?category=test-cat-A");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("first entry"), "filtered result missing: " + body);
        assertFalse(body.contains("second entry"), "filter must exclude other category: " + body);
    }

    @Test
    void listAppliesSearchFilterCaseInsensitively() {
        login();
        Tx.run(() -> {
            seedEvent("search-cat", "Unique-Sentence-Marker-Alpha");
            seedEvent("search-cat", "different message");
        });
        var resp = GET("/api/logs?search=unique-sentence-marker");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("Unique-Sentence-Marker-Alpha"),
                "case-insensitive search must match: " + body);
    }

    @Test
    void listClampsExcessiveLimit() {
        login();
        // 9999 → controller clamps to 500.
        var resp = GET("/api/logs?limit=9999");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"limit\":500"),
                "limit must be clamped at 500: " + getContent(resp));
    }

    @Test
    void listIgnoresNegativeOffset() {
        login();
        var resp = GET("/api/logs?offset=-5");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"offset\":0"),
                "negative offset must default to 0: " + getContent(resp));
    }

    @Test
    void categoriesRequiresAuth() {
        assertEquals(401, GET("/api/logs/categories").status.intValue());
    }

    @Test
    void categoriesAreDistinctAndSorted() {
        login();
        Tx.run(() -> {
            seedEvent("llm-cat-test", "one");
            seedEvent("TASK_CAT_TEST", "two");
            seedEvent("CIRCUIT_CAT_TEST", "three");
            seedEvent("SUBAGENT_CAT_TEST", "four");
            seedEvent("TASK_CAT_TEST", "five");
        });
        var resp = GET("/api/logs/categories");
        assertIsOk(resp);
        var mine = List.of("CIRCUIT_CAT_TEST", "SUBAGENT_CAT_TEST", "TASK_CAT_TEST", "llm-cat-test");
        var returned = new ArrayList<String>();
        JsonParser.parseString(getContent(resp)).getAsJsonArray().forEach(e -> returned.add(e.getAsString()));
        assertEquals(returned.stream().sorted().toList(), returned, "categories come back sorted: " + returned);
        assertEquals(mine, returned.stream().filter(mine::contains).toList(),
                "each seeded category appears exactly once: " + returned);
    }

    @Test
    void aCategoryFromTheListFiltersToItsEvents() {
        login();
        Tx.run(() -> seedEvent("MCP_CAT_FILTER_TEST", "mcp filter entry"));
        assertTrue(getContent(GET("/api/logs/categories")).contains("\"MCP_CAT_FILTER_TEST\""));
        var body = getContent(GET("/api/logs?category=MCP_CAT_FILTER_TEST"));
        assertTrue(body.contains("mcp filter entry"), "filtering by a listed category returns its events: " + body);
    }

    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
    private static final String COMMON = "JF902_COMMON";
    private static final String RARE = "JF902_RARE";
    private static final String AGENT = "jf902-agent";

    record Seeded(long id, String category, String level, Instant at, String agentId, String channel, String message) {}

    private static Seeded seed(String category, String level, Instant at, String agentId, String channel,
                               String message) {
        var e = new EventLog();
        e.timestamp = at;
        e.level = level;
        e.category = category;
        e.agentId = agentId;
        e.channel = channel;
        e.message = message;
        e.save();
        return new Seeded(e.id, category, level, at, agentId, channel, message);
    }

    /**
     * 100 events of one category, two to each second so every second is a timestamp tie, with ten WARN and one
     * ERROR among them, and two ERROR events of a second category tied at one instant: 2 of 102 events, under 2%.
     */
    private static List<Seeded> seedCommonAndRare() {
        return Tx.run(() -> {
            var out = new ArrayList<Seeded>();
            IntStream.range(0, 100).forEach(i -> {
                var level = i == 41 ? "ERROR" : i % 10 == 0 ? "WARN" : "INFO";
                out.add(seed(COMMON, level, BASE.plusSeconds(i / 2), i % 3 == 0 ? AGENT : null,
                        i % 4 == 0 ? "web" : null, "event " + i + (i % 7 == 0 ? " Needle" : "")));
            });
            out.add(seed(RARE, "ERROR", BASE.plusSeconds(20), null, null, "rare one"));
            out.add(seed(RARE, "ERROR", BASE.plusSeconds(20), null, null, "rare two"));
            return out;
        });
    }

    /** The seeded events a filter matches, newest first, the higher id first where timestamps tie. */
    private static List<Long> newestFirst(List<Seeded> seeded, Predicate<Seeded> filter) {
        return seeded.stream().filter(filter)
                .sorted(Comparator.comparing(Seeded::at).reversed()
                        .thenComparing(Comparator.comparingLong(Seeded::id).reversed()))
                .map(Seeded::id).toList();
    }

    /** The ids {@code /api/logs} returns for a query, keeping only the seeded ones: other classes log too. */
    private static List<Long> listedIds(String query, List<Seeded> seeded) {
        Set<Long> mine = seeded.stream().map(Seeded::id).collect(Collectors.toUnmodifiableSet());
        var resp = GET("/api/logs?" + query);
        assertIsOk(resp);
        var ids = new ArrayList<Long>();
        JsonParser.parseString(getContent(resp)).getAsJsonObject().getAsJsonArray("events")
                .forEach(e -> ids.add(e.getAsJsonObject().get("id").getAsLong()));
        return ids.stream().filter(mine::contains).toList();
    }

    /** Count the table now, so the next request picks its plan from these counts and not older ones. */
    private static EventLogQuery.Counts refreshedCounts() {
        return Tx.run(EventLogQuery::refreshCounts);
    }

    private static Filter categoryAndLevel(String category, String level) {
        return new Filter(category, level, null, null, null, null, null);
    }

    /** The seeded ids one page holds, read by the given plan. */
    private static List<Long> pageIds(Filter filter, int limit, int offset, Plan plan, List<Seeded> seeded) {
        Set<Long> mine = seeded.stream().map(Seeded::id).collect(Collectors.toUnmodifiableSet());
        return Tx.run(() -> EventLogQuery.page(filter, limit, offset, plan).stream()
                .map(e -> e.id).filter(mine::contains).toList());
    }

    @Test
    void aCommonCategoryListsNewestFirstWithTheHigherIdFirstOnATie() {
        login();
        var seeded = seedCommonAndRare();
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(refreshedCounts(), COMMON, null));
        assertEquals(newestFirst(seeded, s -> s.category().equals(COMMON)),
                listedIds("category=" + COMMON + "&limit=500", seeded));
    }

    @Test
    void aRareCategoryListsNewestFirstWithTheHigherIdFirstOnATie() {
        login();
        var seeded = seedCommonAndRare();
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(refreshedCounts(), RARE, null));
        var expected = newestFirst(seeded, s -> s.category().equals(RARE));
        assertEquals(List.of(seeded.get(101).id(), seeded.get(100).id()), expected);
        assertEquals(expected, listedIds("category=" + RARE + "&limit=500", seeded));
    }

    @Test
    void aLevelListsNewestFirstWithTheHigherIdFirstOnATie() {
        login();
        var seeded = seedCommonAndRare();
        assertEquals(newestFirst(seeded, s -> s.level().equals("WARN")), listedIds("level=WARN&limit=500", seeded));
        assertEquals(newestFirst(seeded, s -> s.level().equals("ERROR")), listedIds("level=ERROR&limit=500", seeded));
    }

    @Test
    void aCategoryAndLevelTogetherListNewestFirst() {
        login();
        var seeded = seedCommonAndRare();
        var counts = refreshedCounts();
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(counts, COMMON, "INFO"));
        assertEquals(Plan.DATABASE_CHOICE, EventLogQuery.planFor(counts, COMMON, "ERROR"));
        assertEquals(newestFirst(seeded, s -> s.category().equals(COMMON) && s.level().equals("INFO")),
                listedIds("category=" + COMMON + "&level=INFO&limit=500", seeded));
        assertEquals(newestFirst(seeded, s -> s.category().equals(COMMON) && s.level().equals("ERROR")),
                listedIds("category=" + COMMON + "&level=ERROR&limit=500", seeded));
    }

    @Test
    void aCommonCategoryCombinesWithEveryOtherFilter() {
        login();
        var seeded = seedCommonAndRare();
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(refreshedCounts(), COMMON, null));
        assertEquals(newestFirst(seeded, s -> s.category().equals(COMMON) && AGENT.equals(s.agentId())),
                listedIds("category=" + COMMON + "&agentId=" + AGENT + "&limit=500", seeded));
        assertEquals(newestFirst(seeded, s -> s.category().equals(COMMON) && "web".equals(s.channel())),
                listedIds("category=" + COMMON + "&channel=web&limit=500", seeded));
        assertEquals(newestFirst(seeded, s -> s.category().equals(COMMON) && s.message().contains("Needle")),
                listedIds("category=" + COMMON + "&search=needle&limit=500", seeded));
        assertEquals(newestFirst(seeded, s -> s.category().equals(COMMON)
                        && !s.at().isBefore(BASE.plusSeconds(10)) && !s.at().isAfter(BASE.plusSeconds(30))),
                listedIds("category=" + COMMON + "&since=" + BASE.plusSeconds(10) + "&until=" + BASE.plusSeconds(30)
                        + "&limit=500", seeded));
    }

    @Test
    void pagesOfACommonCategoryJoinUpAcrossTimestampTies() {
        login();
        var seeded = seedCommonAndRare();
        assertEquals(Plan.TIMESTAMP_INDEX, EventLogQuery.planFor(refreshedCounts(), COMMON, null));
        var paged = new ArrayList<Long>();
        for (int offset = 0; offset < 100; offset += 3) {
            paged.addAll(listedIds("category=" + COMMON + "&limit=3&offset=" + offset, seeded));
        }
        assertEquals(newestFirst(seeded, s -> s.category().equals(COMMON)), paged);
    }

    @Test
    void bothPlansReadTheSamePagesForEveryFilter() {
        var seeded = seedCommonAndRare();
        var since = BASE.plusSeconds(10);
        var until = BASE.plusSeconds(30);
        var filters = List.of(
                categoryAndLevel(COMMON, null),
                categoryAndLevel(RARE, null),
                categoryAndLevel(null, "WARN"),
                categoryAndLevel(COMMON, "WARN"),
                categoryAndLevel(COMMON, "ERROR"),
                new Filter(COMMON, null, null, null, null, null, "NEEDLE"),
                new Filter(COMMON, null, AGENT, "web", since, until, null));
        var expectations = List.<Predicate<Seeded>>of(
                s -> s.category().equals(COMMON),
                s -> s.category().equals(RARE),
                s -> s.level().equals("WARN"),
                s -> s.category().equals(COMMON) && s.level().equals("WARN"),
                s -> s.category().equals(COMMON) && s.level().equals("ERROR"),
                s -> s.category().equals(COMMON) && s.message().contains("Needle"),
                s -> s.category().equals(COMMON) && AGENT.equals(s.agentId()) && "web".equals(s.channel())
                        && !s.at().isBefore(since) && !s.at().isAfter(until));
        IntStream.range(0, filters.size()).forEach(f -> {
            var expected = newestFirst(seeded, expectations.get(f));
            assertFalse(expected.isEmpty(), "the fixture holds events for " + filters.get(f));
            for (var plan : Plan.values()) {
                assertEquals(expected, pageIds(filters.get(f), 500, 0, plan, seeded), plan + " " + filters.get(f));
                var paged = new ArrayList<Long>();
                for (int offset = 0; offset < 100; offset += 3) {
                    paged.addAll(pageIds(filters.get(f), 3, offset, plan, seeded));
                }
                assertEquals(expected, paged, "pages of 3, " + plan + " " + filters.get(f));
            }
        });
    }

    @Test
    void theCountsHoldEachCategoryAtEachLevel() {
        seedCommonAndRare();
        var counts = refreshedCounts();
        assertEquals(89, counts.matching(COMMON, "INFO"));
        assertEquals(10, counts.matching(COMMON, "WARN"));
        assertEquals(1, counts.matching(COMMON, "ERROR"));
        assertEquals(100, counts.matching(COMMON, null));
        assertEquals(2, counts.matching(RARE, null));
        assertEquals(0, counts.matching(RARE, "INFO"));
    }

    /**
     * The category is 100 of some 100 events, but the counts were taken before it had any: until they are taken again its
     * page is not read by walking the timestamp index.
     */
    @Test
    void aPagesPlanFollowsTheCountsTakenAgainOnceTheyAreFiveMinutesOld() {
        login();
        refreshedCounts();
        var seeded = seedCommonAndRare();
        var expected = newestFirst(seeded, s -> s.category().equals(COMMON));
        long before = timestampIndexWalks();

        EventLogQuery.ageCountsForTest(Duration.ofMinutes(4));
        assertEquals(expected, listedIds("category=" + COMMON + "&limit=500", seeded));
        assertEquals(before, timestampIndexWalks(), "counts four minutes old are kept");

        EventLogQuery.ageCountsForTest(Duration.ofMinutes(1));
        assertEquals(expected, listedIds("category=" + COMMON + "&limit=500", seeded));
        assertEquals(before + 1, timestampIndexWalks(), "counts five minutes old are taken again");
    }

    /** How many pages were read by walking the timestamp index since the application started. */
    private static long timestampIndexWalks() {
        var stats = Tx.run(() -> JPA.em().getEntityManagerFactory()).unwrap(SessionFactory.class).getStatistics();
        assertTrue(stats.isStatisticsEnabled(), "precondition: hibernate.generate_statistics counts each query");
        return Arrays.stream(stats.getQueries()).filter(sql -> sql.contains("USE INDEX (" + EventLog.TIMESTAMP_INDEX + ")"))
                .mapToLong(sql -> stats.getQueryStatistics(sql).getExecutionCount()).sum();
    }

    @Test
    void theTimestampIndexPlanWalksTheIndexInsteadOfSortingTheCategory() {
        var sql = EventLogQuery.timestampIndexSql(categoryAndLevel(COMMON, null));
        var plan = Tx.run(() -> (String) JPA.em().createNativeQuery("EXPLAIN " + sql)
                .setParameter(1, COMMON).getSingleResult()).replaceAll("\\s+", " ");
        // H2 prints the ORDER BY as select-list positions, which follow the schema's column order.
        assertEquals("FROM \"PUBLIC\".\"EVENT_LOG\" USE INDEX (\"IDX_EVENT_LOG_TIMESTAMP\")"
                        + " /* PUBLIC.IDX_EVENT_LOG_TIMESTAMP */ WHERE \"CATEGORY\" = ?1",
                plan.substring(plan.indexOf("FROM "), plan.indexOf(" ORDER BY ")));
        assertEquals("DESC /* index sorted: 1 of 2 columns */", plan.substring(plan.lastIndexOf("DESC")));
    }

    @Test
    void listRejectsUnparseableSinceWith400() {
        login();
        // JCLAW-808: an unparseable ISO-8601 bound is a 400, not a 500 from a
        // bubbled DateTimeParseException.
        var resp = GET("/api/logs?since=not-a-date");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("since"),
                "error should name the offending param: " + getContent(resp));
    }
}
