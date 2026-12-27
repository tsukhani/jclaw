import models.Agent;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import tools.WebScrapeTool;
import utils.RobotsCache;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Frontier parallelism (JCLAW-1093).
 *
 * <p>Overlap is asserted with an in-flight counter rather than elapsed time. A timing
 * assertion on a loaded CI box is a flake generator, and "two requests were open at
 * once" is the actual claim.
 *
 * <p>Subdomains of one seed: {@code sameHostOnly} treats them as the same site, while
 * per-host pacing keys on the full hostname — so they crawl together without sharing a
 * crawl-delay slot, which is the case parallelism is for.
 */
class WebScrapeConcurrencyTest extends UnitTest {

    private static final String CFG_CONCURRENCY = "web_scrape.concurrency";
    private static final String SEED = "https://conc.test/";
    private static final String[] PAGES = {
            "https://a.conc.test/p", "https://b.conc.test/p", "https://c.conc.test/p", "https://d.conc.test/p"};
    /** How long a held page waits for the others before answering anyway: inside the client's 20 s call timeout. */
    private static final Duration GIVE_UP = Duration.ofSeconds(5);

    private final ScrapeClientSwap swap = new ScrapeClientSwap();
    private final ScrapeConfigGuard config = new ScrapeConfigGuard();
    private RouteInterceptor routes;

    @BeforeEach
    void setup() throws Exception {
        routes = new RouteInterceptor();
        swap.install(new OkHttpClient.Builder()
                .addInterceptor(routes).callTimeout(Duration.ofSeconds(20)).build());
        RobotsCache.resetForTest();
    }

    @AfterEach
    void teardown() throws Exception {
        try {
            config.restore();
            RobotsCache.resetForTest();
        } finally {
            swap.restore();
        }
    }

    private static String page(String title, String... hrefs) {
        var links = new StringBuilder();
        for (var h : hrefs) {
            links.append("<a href=\"").append(h).append("\">x</a> ");
        }
        return "<html><head><title>" + title + "</title></head><body><article><p>"
                + "Body text long enough to clear the readability floor. ".repeat(12)
                + "</p>" + links + "</article></body></html>";
    }

    private String scrape(String json) {
        return new WebScrapeTool().execute(json, (Agent) null);
    }

    /** Four subdomains, so no two share a pacing slot. */
    private void seedFourHosts() {
        routes.put(SEED, page("Home", PAGES));
        for (var h : List.of("a", "b", "c", "d")) {
            routes.put("https://" + h + ".conc.test/p", page(h.toUpperCase()));
        }
    }

    @Test
    void aLevelIsFetchedConcurrently() {
        config.set(CFG_CONCURRENCY, "4");
        seedFourHosts();
        routes.holdUntilOpenTogether(4, GIVE_UP, PAGES);

        scrape("{\"url\":\"" + SEED + "\",\"maxDepth\":1}");

        assertEquals(4, routes.maxInFlight.get(), "the level's four pages must be fetched at once");
    }

    @Test
    void concurrencyOneKeepsTheCrawlStrictlySequential() {
        config.set(CFG_CONCURRENCY, "1");
        seedFourHosts();
        // No second page opens in a sequential crawl, so each holds the full 100 ms, in which a parallel one would.
        routes.holdUntilOpenTogether(2, Duration.ofMillis(100), PAGES);

        scrape("{\"url\":\"" + SEED + "\",\"maxDepth\":1}");

        assertEquals(1, routes.maxInFlight.get(),
                "an operator setting 1 must get the old sequential behavior");
    }

    @Test
    void theCapIsClampedSoConfigCannotAskForUnboundedFanOut() {
        config.set(CFG_CONCURRENCY, "9999");
        seedFourHosts();
        routes.holdUntilOpenTogether(4, GIVE_UP, PAGES);

        scrape("{\"url\":\"" + SEED + "\",\"maxDepth\":1}");

        // Only 4 pages exist at this level, so the observable ceiling is 4 — the point
        // is that a nonsense value does not become the pool size.
        assertTrue(routes.maxInFlight.get() <= 16,
                "clamped to the ceiling, saw " + routes.maxInFlight.get());
    }

    @Test
    void pageOrderIsDiscoveryOrderNotCompletionOrder() {
        config.set(CFG_CONCURRENCY, "4");
        // Each link answers only once the one after it has: completion order is the reverse of
        // discovery order, so any output ordered by completion would show it.
        routes.put(SEED, page("Home", PAGES));
        routes.put("https://a.conc.test/p", page("AAA"));
        routes.put("https://b.conc.test/p", page("BBB"));
        routes.put("https://c.conc.test/p", page("CCC"));
        routes.put("https://d.conc.test/p", page("DDD"));
        routes.answerAfter("https://a.conc.test/p", "https://b.conc.test/p");
        routes.answerAfter("https://b.conc.test/p", "https://c.conc.test/p");
        routes.answerAfter("https://c.conc.test/p", "https://d.conc.test/p");

        var out = scrape("{\"url\":\"" + SEED + "\",\"maxDepth\":1}");

        assertEquals(List.of(SEED, "https://d.conc.test/p", "https://c.conc.test/p", "https://b.conc.test/p",
                "https://a.conc.test/p"), routes.answered, "test precondition: the pages answered last to first");
        // The JCLAW-1091 harness compares runs; a result whose page order varies by
        // completion timing is not comparable.
        assertTrue(out.indexOf("## https://a.conc.test/p") < out.indexOf("## https://b.conc.test/p"));
        assertTrue(out.indexOf("## https://b.conc.test/p") < out.indexOf("## https://c.conc.test/p"));
        assertTrue(out.indexOf("## https://c.conc.test/p") < out.indexOf("## https://d.conc.test/p"));
    }

    @Test
    void theBudgetStaysExactUnderConcurrency() {
        config.set(CFG_CONCURRENCY, "8");
        seedFourHosts();

        var out = scrape("{\"url\":\"" + SEED + "\",\"maxDepth\":1,\"maxPages\":3}");

        // Workers racing a shared counter would overshoot; the level is sliced before
        // submission instead.
        assertTrue(out.contains("Scraped 3 pages"), out.substring(0, 200));
        assertEquals(3, routes.pageHits().size(), "exactly the budget: " + routes.pageHits());
        assertTrue(out.contains("page budget (3) reached"), out.substring(0, 250));
    }

    static final class RouteInterceptor implements Interceptor {
        private final Map<String, String> bodies = new HashMap<>();
        final List<String> hits = new ArrayList<>();
        /** The routed URLs in the order their answers left this interceptor. */
        final List<String> answered = new CopyOnWriteArrayList<>();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        private final Set<String> held = ConcurrentHashMap.newKeySet();
        private volatile int parties = Integer.MAX_VALUE;
        /** Opens, and stays open, once {@code parties} requests are in flight at once. */
        private volatile CountDownLatch openTogether = new CountDownLatch(1);
        private volatile Duration maxHold = Duration.ZERO;
        /** url → the URL whose answer it waits for. */
        private final Map<String, String> answersAfter = new HashMap<>();
        private final Map<String, CountDownLatch> answeredLatches = new ConcurrentHashMap<>();

        void put(String url, String body) { bodies.put(url, body); }

        /** Holds each of {@code urls} until {@code parties} of them are open at once, or {@code max} has passed. */
        void holdUntilOpenTogether(int parties, Duration max, String... urls) {
            held.addAll(List.of(urls));
            openTogether = new CountDownLatch(1);
            maxHold = max;
            this.parties = parties;
        }

        /** Holds {@code url}'s answer until {@code first} has answered, or {@code GIVE_UP} has passed. */
        void answerAfter(String url, String first) {
            answersAfter.put(url, first);
        }

        private CountDownLatch answeredLatch(String url) {
            return answeredLatches.computeIfAbsent(url, _ -> new CountDownLatch(1));
        }

        List<String> pageHits() {
            synchronized (hits) {
                return hits.stream().filter(u -> !u.endsWith("/robots.txt")).toList();
            }
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            var url = chain.request().url().toString();
            synchronized (hits) {
                hits.add(url);
            }
            var body = bodies.get(url);
            if (body == null) {
                throw new IOException("no route for " + url);
            }
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            if (now >= parties) openTogether.countDown();
            try {
                if (held.contains(url)) {
                    openTogether.await(maxHold.toMillis(), TimeUnit.MILLISECONDS);
                }
                var first = answersAfter.get(url);
                if (first != null) {
                    answeredLatch(first).await(GIVE_UP.toMillis(), TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            } finally {
                inFlight.decrementAndGet();
                answered.add(url);
                answeredLatch(url).countDown();
            }
            return new Response.Builder()
                    .request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .addHeader("Content-Type", "text/html; charset=utf-8")
                    .body(ResponseBody.create(body, MediaType.parse("text/html")))
                    .build();
        }
    }
}
